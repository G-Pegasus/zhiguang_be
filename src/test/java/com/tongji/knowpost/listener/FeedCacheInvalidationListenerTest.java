package com.tongji.knowpost.listener;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.counter.event.CounterEvent;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FeedCacheInvalidationListenerTest {

    private Cache<String, FeedPageResponse> feedPublicCache;

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private SetOperations<String, String> setOps;

    @Mock
    private UserCounterService userCounterService;

    @Mock
    private KnowPostMapper knowPostMapper;

    private FeedCacheInvalidationListener listener;

    @BeforeEach
    void setUp() {
        feedPublicCache = Caffeine.newBuilder().build();
        listener = new FeedCacheInvalidationListener(feedPublicCache, redis, userCounterService, knowPostMapper);
    }

    @Test
    void likeEventUpdatesLocalCacheAndPreservesReverseIndex() {
        String pageKey = "feed:public:20:1:v1";
        FeedItemResponse target = sampleItem("101", 5L, 2L, true, false);
        FeedItemResponse other = sampleItem("202", 10L, 3L, false, true);
        feedPublicCache.put(pageKey, new FeedPageResponse(List.of(target, other), 1, 20, true));

        KnowPost post = mock(KnowPost.class);
        when(post.getCreatorId()).thenReturn(888L);
        when(knowPostMapper.findById(101L)).thenReturn(post);

        long curSlot = System.currentTimeMillis() / 3600000L;
        when(redis.opsForSet()).thenReturn(setOps);
        when(setOps.members("feed:public:index:101:" + curSlot)).thenReturn(Set.of(pageKey));
        when(setOps.members("feed:public:index:101:" + (curSlot - 1))).thenReturn(Set.of());

        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "like", 0, 1L, 1));

        FeedPageResponse updated = feedPublicCache.getIfPresent(pageKey);
        assertThat(updated).isNotNull();
        assertThat(updated.items()).hasSize(2);
        assertThat(updated.items().get(0).likeCount()).isEqualTo(6L);
        assertThat(updated.items().get(0).favoriteCount()).isEqualTo(2L);
        assertThat(updated.items().get(0).liked()).isTrue();
        assertThat(updated.items().get(0).faved()).isFalse();
        assertThat(updated.items().get(1).likeCount()).isEqualTo(10L);

        verify(userCounterService).incrementLikesReceived(888L, 1);
        verify(setOps, never()).remove(anyString(), any());
        verify(redis, never()).opsForValue();
    }

    @Test
    void unlikeAndUnfavClampCountsAtZero() {
        String pageKey = "feed:public:20:1:v1";
        FeedItemResponse target = sampleItem("101", 0L, 1L, false, true);
        feedPublicCache.put(pageKey, new FeedPageResponse(List.of(target), 1, 20, false));

        long curSlot = System.currentTimeMillis() / 3600000L;
        when(redis.opsForSet()).thenReturn(setOps);
        when(setOps.members("feed:public:index:101:" + curSlot)).thenReturn(Set.of(pageKey));
        when(setOps.members("feed:public:index:101:" + (curSlot - 1))).thenReturn(Set.of());

        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "like", 0, 1L, -1));
        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "fav", 1, 1L, -1));

        FeedPageResponse updated = feedPublicCache.getIfPresent(pageKey);
        assertThat(updated).isNotNull();
        assertThat(updated.items().get(0).likeCount()).isEqualTo(0L);
        assertThat(updated.items().get(0).favoriteCount()).isEqualTo(0L);
        verify(setOps, never()).remove(anyString(), any());
    }

    @Test
    void updatesPagesAcrossCurrentAndPreviousHourSlots() {
        String curPageKey = "feed:public:20:1:v1";
        String prevPageKey = "feed:public:20:2:v1";
        feedPublicCache.put(curPageKey, new FeedPageResponse(List.of(sampleItem("101", 1L, 4L, false, false)), 1, 20, true));
        feedPublicCache.put(prevPageKey, new FeedPageResponse(List.of(sampleItem("101", 1L, 4L, false, false)), 2, 20, false));

        KnowPost post = mock(KnowPost.class);
        when(post.getCreatorId()).thenReturn(999L);
        when(knowPostMapper.findById(101L)).thenReturn(post);

        long curSlot = System.currentTimeMillis() / 3600000L;
        when(redis.opsForSet()).thenReturn(setOps);
        when(setOps.members("feed:public:index:101:" + curSlot)).thenReturn(Set.of(curPageKey));
        when(setOps.members("feed:public:index:101:" + (curSlot - 1))).thenReturn(Set.of(prevPageKey));

        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "fav", 1, 2L, 1));

        assertThat(feedPublicCache.getIfPresent(curPageKey).items().get(0).favoriteCount()).isEqualTo(5L);
        assertThat(feedPublicCache.getIfPresent(prevPageKey).items().get(0).favoriteCount()).isEqualTo(5L);
        verify(userCounterService).incrementFavsReceived(999L, 1);
        verify(setOps, never()).remove(anyString(), any());
    }

    @Test
    void localCacheMissDoesNotDeleteSharedReverseIndex() {
        String pageKey = "feed:public:20:1:v1";
        long curSlot = System.currentTimeMillis() / 3600000L;
        when(redis.opsForSet()).thenReturn(setOps);
        when(setOps.members("feed:public:index:101:" + curSlot)).thenReturn(Set.of(pageKey));
        when(setOps.members("feed:public:index:101:" + (curSlot - 1))).thenReturn(Set.of());

        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "like", 0, 1L, 1));

        assertThat(feedPublicCache.getIfPresent(pageKey)).isNull();
        verify(setOps, never()).remove(anyString(), any());
        verify(redis, never()).opsForValue();
    }

    @Test
    void ignoresNonKnowPostEntityAndUnsupportedMetric() {
        listener.onCounterChanged(CounterEvent.of("comment", "101", "like", 0, 1L, 1));
        listener.onCounterChanged(CounterEvent.of("knowpost", "101", "view", 0, 1L, 1));

        verifyNoInteractions(knowPostMapper, userCounterService, redis);
    }

    private FeedItemResponse sampleItem(String id, Long likeCount, Long favoriteCount, Boolean liked, Boolean faved) {
        return new FeedItemResponse(
                id,
                "title-" + id,
                "desc-" + id,
                "cover-" + id + ".png",
                List.of("java"),
                "avatar.png",
                "author",
                "[]",
                likeCount,
                favoriteCount,
                liked,
                faved,
                false
        );
    }
}
