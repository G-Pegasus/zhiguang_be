package com.tongji.relation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.service.UserCounterService;
import com.tongji.relation.event.RelationEvent;
import com.tongji.relation.mapper.RelationMapper;
import com.tongji.relation.outbox.OutboxMapper;
import com.tongji.relation.processor.RelationEventProcessor;
import com.tongji.relation.service.impl.RelationServiceImpl;
import com.tongji.user.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 关系写路径到异步事件消费的去重行为测试。
 * 验证短时间内反复关注/取关不会被去重误拦截，同时同一条事件重复投递仍保持幂等。
 */
@ExtendWith(MockitoExtension.class)
class RelationEventDedupTest {

    private static final long FROM_USER_ID = 1001L;
    private static final long TO_USER_ID = 2002L;

    @Mock
    private RelationMapper relationMapper;
    @Mock
    private OutboxMapper outboxMapper;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private ZSetOperations<String, String> zSetOperations;
    @Mock
    private UserMapper userMapper;
    @Mock
    private UserCounterService userCounterService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<String> outboxPayloads = new ArrayList<>();
    private final Set<String> dedupKeys = new HashSet<>();

    private RelationServiceImpl relationService;
    private RelationEventProcessor eventProcessor;

    @BeforeEach
    void setUp() {
        outboxPayloads.clear();
        dedupKeys.clear();

        relationService = new RelationServiceImpl(relationMapper, outboxMapper, redis, objectMapper, userMapper);
        eventProcessor = new RelationEventProcessor(relationMapper, redis, userCounterService);

        lenient().when(redis.opsForValue()).thenReturn(valueOperations);
        lenient().when(redis.opsForZSet()).thenReturn(zSetOperations);
        lenient().when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        lenient().when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        lenient().when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(inv -> dedupKeys.add(inv.getArgument(0)));
        lenient().when(zSetOperations.add(anyString(), anyString(), anyDouble())).thenReturn(true);
        lenient().when(zSetOperations.remove(anyString(), any(Object[].class))).thenReturn(1L);

        lenient().when(relationMapper.insertFollowing(anyLong(), anyLong(), anyLong(), anyInt())).thenReturn(1);
        lenient().when(relationMapper.cancelFollowing(anyLong(), anyLong())).thenReturn(1);
        lenient().when(outboxMapper.insert(any(), any(), any(), any(), anyString()))
                .thenAnswer(inv -> {
                    outboxPayloads.add(inv.getArgument(4));
                    return 1;
                });
    }

    @Test
    void repeatedUnfollowWithinDedupWindowIsNotDropped() throws Exception {
        assertTrue(relationService.follow(FROM_USER_ID, TO_USER_ID));
        assertTrue(relationService.unfollow(FROM_USER_ID, TO_USER_ID));
        assertTrue(relationService.follow(FROM_USER_ID, TO_USER_ID));
        assertTrue(relationService.unfollow(FROM_USER_ID, TO_USER_ID));

        assertEquals(4, outboxPayloads.size());
        for (String payload : outboxPayloads) {
            eventProcessor.process(objectMapper.readValue(payload, RelationEvent.class));
        }

        verify(relationMapper, times(2)).insertFollower(anyLong(), eq(TO_USER_ID), eq(FROM_USER_ID), eq(1));
        verify(relationMapper, times(2)).cancelFollower(TO_USER_ID, FROM_USER_ID);
        verify(userCounterService, times(2)).incrementFollowings(FROM_USER_ID, 1);
        verify(userCounterService, times(2)).incrementFollowings(FROM_USER_ID, -1);
        verify(userCounterService, times(2)).incrementFollowers(TO_USER_ID, 1);
        verify(userCounterService, times(2)).incrementFollowers(TO_USER_ID, -1);
    }

    @Test
    void duplicateDeliveryOfSameUnfollowEventIsDeduplicated() throws Exception {
        assertTrue(relationService.unfollow(FROM_USER_ID, TO_USER_ID));
        assertEquals(1, outboxPayloads.size());

        RelationEvent event = objectMapper.readValue(outboxPayloads.getFirst(), RelationEvent.class);
        eventProcessor.process(event);
        eventProcessor.process(event);

        verify(relationMapper, times(1)).cancelFollower(TO_USER_ID, FROM_USER_ID);
        verify(userCounterService, times(1)).incrementFollowings(FROM_USER_ID, -1);
        verify(userCounterService, times(1)).incrementFollowers(TO_USER_ID, -1);
    }
}
