package com.api.tqt.ws.service;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.ReactiveZSetOperations;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        when(zSetOps.add(eq(WAIT_KEY), anyString(), anyDouble())).thenReturn(Mono.just(true));
        when(zSetOps.rank(eq(WAIT_KEY), anyString())).thenReturn(Mono.empty());
        when(redisTemplate.delete(any(String[].class))).thenReturn(Mono.just(0L));

        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    // ---- 등록 ----

    @Test
    void 새로_등록하면_UUID_ID를_등록_시각_점수로_대기열에_넣고_WAITING과_순번을_돌려준다() {
        when(zSetOps.rank(eq(WAIT_KEY), anyString())).thenReturn(Mono.just(3L));
        long before = Instant.now().toEpochMilli();

        QueueResponse response = queueService.registerQueue().block();

        ArgumentCaptor<String> idCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Double> scoreCaptor = ArgumentCaptor.forClass(Double.class);
        verify(zSetOps).add(eq(WAIT_KEY), idCaptor.capture(), scoreCaptor.capture());
        assertThat(response.getUserId()).isEqualTo(idCaptor.getValue());
        assertThat(UUID.fromString(response.getUserId()).version()).isEqualTo(4);
        assertThat(scoreCaptor.getValue()).isBetween((double) before, (double) Instant.now().toEpochMilli());
        assertThat(response.getStatus()).isEqualTo("WAITING");
        assertThat(response.getRank()).isEqualTo(3L);
        assertThat(response.getToken()).isNull();
    }

    @Test
    void 빈_ID를_보내면_새로_등록한다() {
        queueService.registerQueue(" ").block();

        verify(zSetOps).add(eq(WAIT_KEY), anyString(), anyDouble());
    }

    @Test
    void 대기열에_없는_ID로_등록하면_그_ID는_쓰지_않고_새_ID를_발급한다() {
        QueueResponse response = queueService.registerQueue("made-up-id").block();

        assertThat(response.getUserId()).isNotEqualTo("made-up-id");
        verify(zSetOps, never()).add(eq(WAIT_KEY), eq("made-up-id"), anyDouble());
        verify(zSetOps).add(eq(WAIT_KEY), eq(response.getUserId()), anyDouble());
    }

    @Test
    void 대기_중인_ID로_다시_등록하면_ZADD를_하지_않고_지금_순번을_돌려준다() {
        when(zSetOps.rank(WAIT_KEY, "u-1")).thenReturn(Mono.just(12L));

        StepVerifier.create(queueService.registerQueue("u-1"))
                .assertNext(response -> {
                    assertThat(response.getUserId()).isEqualTo("u-1");
                    assertThat(response.getStatus()).isEqualTo("WAITING");
                    assertThat(response.getRank()).isEqualTo(12L);
                })
                .verifyComplete();
        verify(zSetOps, never()).add(anyString(), anyString(), anyDouble());
    }

    // ---- 순번 조회 ----

    @Test
    void 대기_중이면_ZRANK_값을_0부터_시작하는_순번으로_돌려준다() {
        when(zSetOps.rank(WAIT_KEY, "u-1")).thenReturn(Mono.just(0L));

        StepVerifier.create(queueService.getQueueStatus("u-1"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("WAITING");
                    assertThat(response.getRank()).isZero();
                    assertThat(response.getToken()).isNull();
                })
                .verifyComplete();
    }

    @Test
    void 대기열에도_입장_허용에도_없으면_NOT_FOUND와_순번_마이너스1() {
        StepVerifier.create(queueService.getQueueStatus("nobody"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("NOT_FOUND");
                    assertThat(response.getRank()).isEqualTo(-1L);
                })
                .verifyComplete();
    }

    @Test
    void 입장_허용_키가_있으면_대기열은_보지_않고_ALLOWED와_토큰을_돌려준다() {
        when(valueOps.get(ALLOW_PREFIX + "u-1")).thenReturn(Mono.just("tok-1"));

        StepVerifier.create(queueService.getQueueStatus("u-1"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("ALLOWED");
                    assertThat(response.getRank()).isZero();
                    assertThat(response.getToken()).isEqualTo("tok-1");
                })
                .verifyComplete();
        verify(zSetOps, never()).rank(anyString(), any());
    }

    // ---- 토큰 발급 ----

    @Test
    void 토큰은_UUID로_만들고_token_키에_사용자_ID를_5분_TTL로_저장한다() {
        String token = queueService.generateToken("u-1").block();

        assertThat(UUID.fromString(token).version()).isEqualTo(4);
        verify(valueOps).set("token:" + token, "u-1", Duration.ofMinutes(5));
    }

    @Test
    void 토큰은_발급할_때마다_다르다() {
        String first = queueService.generateToken("u-1").block();
        String second = queueService.generateToken("u-1").block();

        assertThat(first).isNotEqualTo(second);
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
