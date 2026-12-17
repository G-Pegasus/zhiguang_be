package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 使用真实 Redis 实例验证公共 Feed 片段缓存的顺序保持与防重复追加：
 * mvn -Dfeed.test.redis.port=6379 -Dtest=KnowPostFeedOrderRedisTest test
 */
@EnabledIfSystemProperty(named = "feed.test.redis.port", matches = "\\d+")
class KnowPostFeedOrderRedisTest {

    private static final int TEST_PAGE = 999;
    private static final int TEST_SIZE = 3;
    private static final String TEST_PAGE_KEY = "feed:public:" + TEST_SIZE + ":" + TEST_PAGE + ":v1";
    private static final List<Long> TEST_IDS = List.of(990003L, 990002L, 990001L);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    private KnowPostMapper mapper;
    private CounterService counterService;
    private HotKeyDetector hotKey;
    private Cache<String, FeedPageResponse> feedPublicCache;
    private KnowPostFeedServiceImpl service;

    @BeforeAll
    static void connect() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
                System.getProperty("feed.test.redis.host", "127.0.0.1"),
                Integer.parseInt(System.getProperty("feed.test.redis.port")));
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        assertThat(redis.execute((RedisCallback<String>) connection -> connection.ping())).isEqualTo("PONG");
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        cleanTestKeys();
        mapper = mock(KnowPostMapper.class);
        counterService = mock(CounterService.class);
        hotKey = mock(HotKeyDetector.class);
        feedPublicCache = Caffeine.newBuilder().build();
        Cache<String, FeedPageResponse> feedMineCache = Caffeine.newBuilder().build();

        when(counterService.getCounts(anyString(), anyString(), anyList()))
                .thenReturn(Map.of("like", 1L, "fav", 0L));
        when(hotKey.ttlForPublic(anyInt(), anyString())).thenReturn(60);

        service = new KnowPostFeedServiceImpl(
                mapper,
                redis,
                new ObjectMapper(),
                counterService,
                feedPublicCache,
                feedMineCache,
                hotKey
        );
    }

    @AfterEach
    void tearDown() {
        cleanTestKeys();
    }

    @Test
    void l2CacheHitPreservesDbNewestFirstOrderWithRealRedis() {
        List<KnowPostFeedRow> dbRows = List.of(
                sampleRow(990003L, "newest"),
                sampleRow(990002L, "middle"),
                sampleRow(990001L, "oldest")
        );
        when(mapper.listFeedPublic(TEST_SIZE + 1, (TEST_PAGE - 1) * TEST_SIZE)).thenReturn(dbRows);

        FeedPageResponse first = service.getPublicFeed(TEST_PAGE, TEST_SIZE, null);
        assertThat(first.items()).extracting(FeedItemResponse::id)
                .containsExactly("990003", "990002", "990001");

        String idsKey = currentIdsKey();
        assertThat(redis.opsForList().range(idsKey, 0, -1))
                .containsExactly("990003", "990002", "990001");

        // 清空 L1 本地缓存，强制走真实 Redis L2 片段缓存组装
        feedPublicCache.invalidateAll();

        FeedPageResponse fromL2 = service.getPublicFeed(TEST_PAGE, TEST_SIZE, null);
        assertThat(fromL2.items()).extracting(FeedItemResponse::id)
                .containsExactly("990003", "990002", "990001");
        verify(mapper, times(1)).listFeedPublic(TEST_SIZE + 1, (TEST_PAGE - 1) * TEST_SIZE);
    }

    @Test
    void partialItemMissRebuildDoesNotDuplicateIdsInRealRedis() {
        List<KnowPostFeedRow> dbRows = List.of(
                sampleRow(990003L, "newest"),
                sampleRow(990002L, "middle"),
                sampleRow(990001L, "oldest")
        );
        when(mapper.listFeedPublic(TEST_SIZE + 1, (TEST_PAGE - 1) * TEST_SIZE)).thenReturn(dbRows);

        service.getPublicFeed(TEST_PAGE, TEST_SIZE, null);

        // 模拟 L1 过期且单条 item 片段丢失，但 idsKey 仍在真实 Redis 中存活
        feedPublicCache.invalidateAll();
        redis.delete("feed:item:990002");

        FeedPageResponse rebuilt = service.getPublicFeed(TEST_PAGE, TEST_SIZE, null);
        assertThat(rebuilt.items()).extracting(FeedItemResponse::id)
                .containsExactly("990003", "990002", "990001");

        String idsKey = currentIdsKey();
        assertThat(redis.opsForList().range(idsKey, 0, -1))
                .containsExactly("990003", "990002", "990001");
        verify(mapper, times(2)).listFeedPublic(TEST_SIZE + 1, (TEST_PAGE - 1) * TEST_SIZE);
    }

    private String currentIdsKey() {
        long hourSlot = System.currentTimeMillis() / 3600000L;
        return "feed:public:ids:" + TEST_SIZE + ":" + hourSlot + ":" + TEST_PAGE;
    }

    private void cleanTestKeys() {
        long hourSlot = System.currentTimeMillis() / 3600000L;
        for (long slot : new long[]{hourSlot - 1, hourSlot, hourSlot + 1}) {
            redis.delete("feed:public:ids:" + TEST_SIZE + ":" + slot + ":" + TEST_PAGE);
            redis.delete("feed:public:ids:" + TEST_SIZE + ":" + slot + ":" + TEST_PAGE + ":hasMore");
            for (Long id : TEST_IDS) {
                redis.delete("feed:public:index:" + id + ":" + slot);
            }
        }
        for (Long id : TEST_IDS) {
            redis.delete("feed:item:" + id);
        }
        redis.opsForSet().remove("feed:public:pages", TEST_PAGE_KEY);
    }

    private KnowPostFeedRow sampleRow(long id, String title) {
        KnowPostFeedRow row = new KnowPostFeedRow();
        row.setId(id);
        row.setTitle(title);
        row.setDescription("desc-" + id);
        row.setTags("[\"java\"]");
        row.setImgUrls("[\"cover-" + id + ".png\"]");
        row.setAuthorAvatar("avatar.png");
        row.setAuthorNickname("author");
        row.setAuthorTagJson("[]");
        row.setIsTop(false);
        return row;
    }
}
