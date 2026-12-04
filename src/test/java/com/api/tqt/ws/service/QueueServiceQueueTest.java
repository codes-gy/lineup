package com.api.tqt.ws.service;

import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.ReactiveZSetOperations;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;

import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 대기열 등록 · 순번 조회 · 이탈 · 토큰 발급의 핵심 로직을 Redis 없이(목) 검증한다.
 */
@SuppressWarnings("unchecked")
class QueueServiceQueueTest {

    private static final String ALLOW_PREFIX = "queue:ticket:allow:";

    private ReactiveRedisTemplate<String, String> redisTemplate;
    private ReactiveZSetOperations<String, String> zSetOps;
    private ReactiveValueOperations<String, String> valueOps;
    private QueueService queueService;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveRedisTemplate.class);
        zSetOps = mock(ReactiveZSetOperations.class);
        valueOps = mock(ReactiveValueOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenReturn(Mono.empty());
        when(valueOps.set(anyString(), anyString(), any(Duration.class))).thenReturn(Mono.just(true));
        when(zSetOps.remove(anyString(), any())).thenReturn(Mono.just(0L));
        when(redisTemplate.delete(any(String[].class))).thenReturn(Mono.just(0L));

        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    // ---- 이탈 ----

    @Test
    void 입장_허용된_사용자가_이탈하면_입장_허용_키와_진입_토큰도_지워진다() {
        when(valueOps.get(ALLOW_PREFIX + "u-1")).thenReturn(Mono.just("tok-1"));
        when(redisTemplate.delete(ALLOW_PREFIX + "u-1", "token:tok-1")).thenReturn(Mono.just(2L));

        StepVerifier.create(queueService.leaveQueue("u-1"))
                .expectNext(1L)
                .verifyComplete();

        verify(redisTemplate).delete(ALLOW_PREFIX + "u-1", "token:tok-1");
    }

    @Test
    void 대기_중인_사용자가_이탈하면_대기열에서_빠진다() {
        when(zSetOps.remove(WAIT_KEY, "u-1")).thenReturn(Mono.just(1L));

        StepVerifier.create(queueService.leaveQueue("u-1"))
                .expectNext(1L)
                .verifyComplete();

        verify(zSetOps).remove(WAIT_KEY, "u-1");
    }

    @Test
    void 없는_ID로_이탈하면_0을_돌려준다() {
        StepVerifier.create(queueService.leaveQueue("nobody"))
                .expectNext(0L)
                .verifyComplete();
    }
}
