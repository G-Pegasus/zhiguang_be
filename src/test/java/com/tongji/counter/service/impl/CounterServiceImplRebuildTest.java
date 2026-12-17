package com.tongji.counter.service.impl;

import com.tongji.counter.event.CounterEventProducer;
import com.tongji.counter.schema.CounterKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 使用真实 Redis 验证：部分指标触发重建时，不能把未请求指标清 0。
 * mvn -Dcounter.test.redis.port=16379 -Dtest=CounterServiceImplRebuildTest test
 */
@EnabledIfSystemProperty(named = "counter.test.redis.port", matches = "\\d+")
class CounterServiceImplRebuildTest {

    private static final String ENTITY = "101";
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;
    private CounterServiceImpl service;

    @BeforeAll
    static void connect() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
                System.getProperty("counter.test.redis.host", "127.0.0.1"),
                Integer.parseInt(System.getProperty("counter.test.redis.port")));
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        assertThat(redis.execute((RedisCallback<String>) c -> c.ping())).isEqualTo("PONG");
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) connectionFactory.destroy();
    }

    @BeforeEach
    void setUp() throws Exception {
        redis.delete(List.of(
                CounterKeys.sdsKey("knowpost", ENTITY),
                CounterKeys.aggKey("knowpost", ENTITY)
        ));
        redis.keys("bm:*:knowpost:" + ENTITY + ":*").forEach(redis::delete);

        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        RRateLimiter limiter = mock(RRateLimiter.class);
        @SuppressWarnings("unchecked")
        RBucket<Object> bucket = mock(RBucket.class);

        when(redisson.getLock(anyString())).thenReturn(lock);
        when(redisson.getRateLimiter(anyString())).thenReturn(limiter);
        when(redisson.getBucket(anyString())).thenReturn(bucket);
        when(bucket.get()).thenReturn(null);
        when(limiter.tryAcquire(anyLong())).thenReturn(true);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);

        service = new CounterServiceImpl(
                redis,
                mock(CounterEventProducer.class),
                mock(ApplicationEventPublisher.class),
                redisson
        );
    }

    @Test
    void partialRebuildPreservesUnrequestedMetrics() throws Exception {
        setBit("like", 1);
        setBit("like", 2);
        setBit("fav", 3);

        assertThat(service.getCounts("knowpost", ENTITY, List.of("like")))
                .containsEntry("like", 2L);

        // 若重建只写请求的 like，这里 fav 会被读成 0
        assertThat(service.getCounts("knowpost", ENTITY, List.of("like", "fav")))
                .containsEntry("like", 2L)
                .containsEntry("fav", 1L);
    }

    @Test
    void emptyMetricsMustNotWriteZeroSnapshot() {
        redis.delete(CounterKeys.sdsKey("knowpost", ENTITY));

        assertThat(service.getCounts("knowpost", ENTITY, List.of())).isEmpty();
        assertThat(redis.hasKey(CounterKeys.sdsKey("knowpost", ENTITY))).isFalse();
    }

    @Test
    void unsupportedMetricsMustNotTriggerRebuild() {
        redis.delete(CounterKeys.sdsKey("knowpost", ENTITY));

        assertThat(service.getCounts("knowpost", ENTITY, List.of("unknown"))).isEmpty();
        assertThat(redis.hasKey(CounterKeys.sdsKey("knowpost", ENTITY))).isFalse();
    }

    private void setBit(String metric, long userId) {
        String key = CounterKeys.bitmapKey(metric, "knowpost", ENTITY, userId / 32768);
        redis.opsForValue().setBit(key, userId % 32768, true);
    }
}
