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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KnowPostFeedServiceImplTest {

    @Mock
    private KnowPostMapper mapper;

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ListOperations<String, String> listOps;

    @Mock
    private ValueOperations<String, String> valueOps;

    @Mock
    private SetOperations<String, String> setOps;

    @Mock
    private CounterService counterService;

    @Mock
    private HotKeyDetector hotKey;

    private Cache<String, FeedPageResponse> feedPublicCache;
    private Cache<String, FeedPageResponse> feedMineCache;
    private KnowPostFeedServiceImpl service;

    private Map<String, List<String>> redisLists;
    private Map<String, String> redisValues;

    @BeforeEach
    void setUp() {
        feedPublicCache = Caffeine.newBuilder().build();
        feedMineCache = Caffeine.newBuilder().build();
        redisLists = new HashMap<>();
        redisValues = new HashMap<>();

        service = new KnowPostFeedServiceImpl(
                mapper,
                redis,
                new ObjectMapper(),
                counterService,
                feedPublicCache,
                feedMineCache,
                hotKey
        );

        lenient().when(redis.opsForList()).thenReturn(listOps);
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForSet()).thenReturn(setOps);
        lenient().when(redis.getExpire(anyString())).thenReturn(60L);
        lenient().when(hotKey.ttlForPublic(any(Integer.class), anyString())).thenReturn(60);

        lenient().when(redis.delete(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            boolean removed = redisLists.remove(key) != null || redisValues.remove(key) != null;
            return removed;
        });

        lenient().when(listOps.rightPushAll(anyString(), anyCollection())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            Collection<String> vals = inv.getArgument(1);
            List<String> list = redisLists.computeIfAbsent(key, k -> new ArrayList<>());
            list.addAll(vals);
            return (long) list.size();
        });

        lenient().when(listOps.range(anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long start = inv.getArgument(1);
            long end = inv.getArgument(2);
            List<String> list = redisLists.get(key);
            if (list == null || list.isEmpty() || start >= list.size()) {
                return List.of();
            }
            int from = (int) Math.max(0, start);
            int to = (int) Math.min(list.size() - 1, end);
            return new ArrayList<>(list.subList(from, to + 1));
        });

        lenient().doAnswer(inv -> {
            redisValues.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> redisValues.get(inv.getArgument(0)));

        lenient().when(valueOps.multiGet(anyCollection())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            List<String> res = new ArrayList<>(keys.size());
            for (String k : keys) {
                res.add(redisValues.get(k));
            }
            return res;
        });

        lenient().when(counterService.getCounts(anyString(), anyString(), anyList()))
                .thenReturn(Map.of("like", 1L, "fav", 0L));
    }

    @Test
    void publicFeedPreservesDbOrderAcrossL2CacheHit() {
        List<KnowPostFeedRow> dbRows = List.of(
                sampleRow(300L, "newest"),
                sampleRow(200L, "middle"),
                sampleRow(100L, "oldest")
        );
        when(mapper.listFeedPublic(21, 0)).thenReturn(dbRows);

        FeedPageResponse first = service.getPublicFeed(1, 20, null);
        assertThat(first.items()).extracting(FeedItemResponse::id)
                .containsExactly("300", "200", "100");

        verify(listOps, never()).leftPushAll(anyString(), anyCollection());
        verify(listOps, times(1)).rightPushAll(anyString(), anyCollection());

        // 清空 L1 本地缓存，强制下一次请求走 L2 Redis 片段缓存组装
        feedPublicCache.invalidateAll();

        FeedPageResponse fromL2 = service.getPublicFeed(1, 20, null);
        assertThat(fromL2.items()).extracting(FeedItemResponse::id)
                .containsExactly("300", "200", "100");
        verify(mapper, times(1)).listFeedPublic(21, 0);
    }

    @Test
    void partialItemCacheMissRebuildsIdsListWithoutDuplicates() {
        List<KnowPostFeedRow> dbRows = List.of(
                sampleRow(300L, "newest"),
                sampleRow(200L, "middle"),
                sampleRow(100L, "oldest")
        );
        when(mapper.listFeedPublic(21, 0)).thenReturn(dbRows);

        service.getPublicFeed(1, 20, null);
        assertThat(redisLists).hasSize(1);
        String idsKey = redisLists.keySet().iterator().next();
        assertThat(redisLists.get(idsKey)).containsExactly("300", "200", "100");

        // 模拟 L1 过期且单条 item 片段缓存缺失，而 idsKey 尚未过期，触发回源重写
        feedPublicCache.invalidateAll();
        redisValues.remove("feed:item:200");

        FeedPageResponse rebuilt = service.getPublicFeed(1, 20, null);
        assertThat(rebuilt.items()).extracting(FeedItemResponse::id)
                .containsExactly("300", "200", "100");
        assertThat(redisLists.get(idsKey)).containsExactly("300", "200", "100");
        verify(redis, times(2)).delete(idsKey);
        verify(mapper, times(2)).listFeedPublic(21, 0);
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
