package com.api.tqt.ws.service;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveSetOperations;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.ReactiveZSetOperations;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;

import static com.api.tqt.ws.service.QueueService.ADMIT_BATCH_SIZE;
import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 입장 허용이 TTL(5분) 안에서만 유효하고, 순번 조회를 반복해도 토큰을 새로 발급하지 않는지 검증한다.
 */
@SuppressWarnings("unchecked")
class QueueServiceAdmissionTest {

    private static final String ALLOW_PREFIX = "queue:ticket:allow:";
    private static final Duration FIVE_MINUTES = Duration.ofMinutes(5);

    private ReactiveZSetOperations<String, String> zSetOps;
    private ReactiveSetOperations<String, String> setOps;
    private ReactiveValueOperations<String, String> valueOps;
    private QueueService queueService;

    @BeforeEach
    void setUp() {
        ReactiveRedisTemplate<String, String> redisTemplate = mock(ReactiveRedisTemplate.class);
        zSetOps = mock(ReactiveZSetOperations.class);
        setOps = mock(ReactiveSetOperations.class);
        valueOps = mock(ReactiveValueOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(setOps.add(anyString(), any())).thenReturn(Mono.just(1L));
        when(valueOps.set(anyString(), anyString(), any(Duration.class))).thenReturn(Mono.just(true));

        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    @Test
    void 입장_허용은_5분_TTL이_걸린_키로_저장되고_토큰도_그때_한_번만_발급된다() {
        when(zSetOps.popMin(WAIT_KEY, ADMIT_BATCH_SIZE)).thenReturn(Flux.just(TypedTuple.of("u-1", 1.0)));

        StepVerifier.create(queueService.admitUsers())
                .expectNext(1L)
                .verifyComplete();

        ArgumentCaptor<String> tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq(ALLOW_PREFIX + "u-1"), tokenCaptor.capture(), eq(FIVE_MINUTES));
        verify(valueOps).set("token:" + tokenCaptor.getValue(), "u-1", FIVE_MINUTES);
        // TTL 없는 Set 멤버십으로는 더 이상 허용하지 않는다
        verify(setOps, never()).add(anyString(), any());
    }

    @Test
    void 허용된_사용자가_순번을_여러_번_조회해도_같은_토큰을_받고_새_토큰은_발급되지_않는다() {
        when(valueOps.get(ALLOW_PREFIX + "u-1")).thenReturn(Mono.just("tok-1"));
        when(setOps.isMember("queue:ticket:allow", (Object) "u-1")).thenReturn(Mono.just(true)); // 예전 방식의 멤버십

        QueueResponse first = queueService.getQueueStatus("u-1").block();
        QueueResponse second = queueService.getQueueStatus("u-1").block();

        assertThat(first.getStatus()).isEqualTo("ALLOWED");
        assertThat(first.getToken()).isEqualTo("tok-1");
        assertThat(second.getToken()).isEqualTo("tok-1");
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void 입장_허용이_만료된_뒤에는_토큰을_받을_수_없다() {
        when(valueOps.get(ALLOW_PREFIX + "u-1")).thenReturn(Mono.empty());
        when(setOps.isMember("queue:ticket:allow", (Object) "u-1")).thenReturn(Mono.just(true)); // 예전 방식의 영구 멤버십이 남아 있어도
        when(zSetOps.rank(WAIT_KEY, "u-1")).thenReturn(Mono.empty());

        StepVerifier.create(queueService.getQueueStatus("u-1"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("NOT_FOUND");
                    assertThat(response.getToken()).isNull();
                })
                .verifyComplete();
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }
}
