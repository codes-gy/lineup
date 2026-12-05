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
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;

import static com.api.tqt.ws.service.QueueService.SEQ_KEY;
import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 대기열 등록 · 순번 조회 · 이탈의 Java 쪽 로직(어떤 스크립트를 어떤 키로 부르는지, 결과 해석, 재등록 판단)을
 * Redis 없이(목) 검증한다. 스크립트 자체의 동작(순서 · TTL · 원자성)은 QueueServiceRedisIntegrationTest가 본다.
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
        when(redisTemplate.execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList())).thenReturn(Flux.just(0L));
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("NOT_FOUND")));
        when(redisTemplate.execute(eq(QueueLuaScripts.LEAVE), anyList(), anyList())).thenReturn(Flux.just(0L));

        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    // ---- 등록 ----

    @Test
    void 새로_등록하면_UUID_ID를_시퀀스_점수_스크립트로_대기열에_넣고_WAITING과_순번을_돌려준다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList())).thenReturn(Flux.just(3L));

        QueueResponse response = queueService.registerQueue().block();

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<String>> args = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(eq(QueueLuaScripts.REGISTER), keys.capture(), args.capture());
        assertThat(keys.getValue()).containsExactly(WAIT_KEY, SEQ_KEY);
        assertThat(args.getValue()).containsExactly(response.getUserId());
        assertThat(UUID.fromString(response.getUserId()).version()).isEqualTo(4);
        assertThat(response.getStatus()).isEqualTo("WAITING");
        assertThat(response.getRank()).isEqualTo(3L);
        assertThat(response.getToken()).isNull();
        // 등록 시각(밀리초) 점수로 따로 ZADD하지 않는다
        verifyNoInteractions(zSetOps);
    }

    @Test
    void 빈_ID를_보내면_새로_등록한다() {
        queueService.registerQueue(" ").block();

        verify(redisTemplate).execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList());
        verify(redisTemplate, never()).execute(eq(QueueLuaScripts.STATUS), anyList(), anyList());
    }

    @Test
    void 대기열에_없는_ID로_등록하면_그_ID는_쓰지_않고_새_ID를_발급한다() {
        QueueResponse response = queueService.registerQueue("made-up-id").block();

        assertThat(response.getUserId()).isNotEqualTo("made-up-id");
        verify(redisTemplate).execute(QueueLuaScripts.REGISTER, List.of(WAIT_KEY, SEQ_KEY), List.of(response.getUserId()));
    }

    @Test
    void 대기_중인_ID로_다시_등록하면_새로_넣지_않고_지금_순번을_돌려준다() {
        when(redisTemplate.execute(QueueLuaScripts.STATUS, List.of(ALLOW_PREFIX + "u-1", WAIT_KEY), List.of("u-1")))
                .thenReturn(Flux.just(List.of("WAITING", "12")));

        StepVerifier.create(queueService.registerQueue("u-1"))
                .assertNext(response -> {
                    assertThat(response.getUserId()).isEqualTo("u-1");
                    assertThat(response.getStatus()).isEqualTo("WAITING");
                    assertThat(response.getRank()).isEqualTo(12L);
                })
                .verifyComplete();
        verify(redisTemplate, never()).execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList());
    }

    // ---- 순번 조회 ----

    @Test
    void 대기_중이면_스크립트가_준_순번을_0부터_시작하는_순번으로_돌려준다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("WAITING", "0")));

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
    void 순번_조회는_입장_허용_키와_대기열을_한_스크립트로_읽는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("ALLOWED", "tok-1")));

        StepVerifier.create(queueService.getQueueStatus("u-1"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("ALLOWED");
                    assertThat(response.getRank()).isZero();
                    assertThat(response.getToken()).isEqualTo("tok-1");
                })
                .verifyComplete();
        verify(redisTemplate).execute(QueueLuaScripts.STATUS, List.of(ALLOW_PREFIX + "u-1", WAIT_KEY), List.of("u-1"));
        // GET과 ZRANK를 따로 보내면 그 사이에 입장 처리가 끼어 NOT_FOUND로 보일 수 있다
        verify(valueOps, never()).get(anyString());
        verify(zSetOps, never()).rank(anyString(), any());
    }

    // ---- 이탈 ----

    @Test
    void 이탈은_대기열_키와_입장_허용_키를_한_스크립트로_지운다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.LEAVE), anyList(), anyList())).thenReturn(Flux.just(1L));

        StepVerifier.create(queueService.leaveQueue("u-1"))
                .expectNext(1L)
                .verifyComplete();

        verify(redisTemplate).execute(QueueLuaScripts.LEAVE, List.of(WAIT_KEY, ALLOW_PREFIX + "u-1"), List.of("u-1", "token:"));
        verify(zSetOps, never()).remove(anyString(), any());
        verify(redisTemplate, never()).delete(any(String[].class));
    }

    @Test
    void 없는_ID로_이탈하면_0을_돌려준다() {
        StepVerifier.create(queueService.leaveQueue("nobody"))
                .expectNext(0L)
                .verifyComplete();
    }
}
