package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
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
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FollowingFeedServiceTest {
    @Mock private KnowPostMapper mapper;
    @Mock private CounterService counters;
    @Mock private StringRedisTemplate redis;
    @Mock private Cache<String, FeedPageResponse> publicCache;
    @Mock private Cache<String, FeedPageResponse> mineCache;
    @Mock private HotKeyDetector hotKey;
    private KnowPostFeedServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new KnowPostFeedServiceImpl(mapper, redis, new ObjectMapper(), counters, publicCache, mineCache, hotKey);
    }

    @Test
    void looksAheadOneRowWithoutEnrichingItAndPreservesMapperOrder() {
        when(mapper.listFeedFollowing(7L, 3, 2L)).thenReturn(List.of(row(101), row(103), row(99)));

        FeedPageResponse page = service.getFollowingFeed(7L, 2, 2);

        assertThat(page.items()).extracting(FeedItemResponse::id).containsExactly("101", "103");
        assertThat(page.hasMore()).isTrue();
        verify(counters, never()).getCounts(eq("knowpost"), eq("99"), anyList());
    }

    @Test
    void samePageUsesCurrentRelationshipAndCurrentReadersReactions() {
        when(mapper.listFeedFollowing(7L, 2, 0L)).thenReturn(List.of(row(101)), List.of());
        when(mapper.listFeedFollowing(8L, 2, 0L)).thenReturn(List.of(row(101)));
        when(counters.getCounts("knowpost", "101", List.of("like", "fav"))).thenReturn(Map.of("like", 9L, "fav", 3L));
        when(counters.isLiked("knowpost", "101", 7L)).thenReturn(true);
        when(counters.isLiked("knowpost", "101", 8L)).thenReturn(false);
        when(counters.isFaved("knowpost", "101", 7L)).thenReturn(false);
        when(counters.isFaved("knowpost", "101", 8L)).thenReturn(true);

        FeedPageResponse first = service.getFollowingFeed(7L, 1, 1);
        FeedPageResponse second = service.getFollowingFeed(8L, 1, 1);

        assertThat(first.hasMore()).isFalse();
        assertThat(first.items()).singleElement()
                .extracting(FeedItemResponse::liked, FeedItemResponse::faved, FeedItemResponse::likeCount,
                        FeedItemResponse::favoriteCount, FeedItemResponse::isTop)
                .containsExactly(true, false, 9L, 3L, null);
        assertThat(second.items()).singleElement()
                .extracting(FeedItemResponse::liked, FeedItemResponse::faved)
                .containsExactly(false, true);
        assertThat(service.getFollowingFeed(7L, 1, 1)).isEqualTo(new FeedPageResponse(List.of(), 1, 1, false));
        verifyNoInteractions(publicCache, mineCache, redis);
    }

    @Test
    void clampsBoundsAndKeepsOffsetInLongRange() {
        assertThat(service.getFollowingFeed(7L, -1, 0)).isEqualTo(new FeedPageResponse(List.of(), 1, 1, false));
        verify(mapper).listFeedFollowing(7L, 2, 0L);
        assertThat(service.getFollowingFeed(7L, Integer.MAX_VALUE, 51))
                .isEqualTo(new FeedPageResponse(List.of(), Integer.MAX_VALUE, 50, false));
        verify(mapper).listFeedFollowing(7L, 51, 107_374_182_300L);
        verifyNoInteractions(counters);
    }

    @Test
    void queryFailureDoesNotReturnEmptyOrPublicFeed() {
        IllegalStateException failure = new IllegalStateException("database unavailable");
        when(mapper.listFeedFollowing(7L, 21, 0L)).thenThrow(failure);

        assertThatThrownBy(() -> service.getFollowingFeed(7L, 1, 20)).isSameAs(failure);
        verifyNoInteractions(publicCache, mineCache, redis, counters);
    }

    private KnowPostFeedRow row(long id) {
        KnowPostFeedRow row = new KnowPostFeedRow();
        row.setId(id);
        row.setIsTop(true);
        return row;
    }
}
