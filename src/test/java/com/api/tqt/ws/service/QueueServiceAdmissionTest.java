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
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.api.tqt.ws.service.QueueService.ADMIT_BATCH_SIZE;
import static com.api.tqt.ws.service.QueueService.ADMIT_GATE_KEY;
import static com.api.tqt.ws.service.QueueService.ADMIT_INTERVAL_MS;
import static com.api.tqt.ws.service.QueueService.ADMIT_TOLERANCE_MS;
import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 입장 허용이 TTL(5분) 안에서만 유효하고, 토큰 발급 · 입장 허용 키 저장이 한 스크립트로 처리되며,
 * 순번 조회를 반복해도 토큰을 새로 발급하지 않는지 검증한다.
 */
@SuppressWarnings("unchecked")
class QueueServiceAdmissionTest {

    private static final String ALLOW_PREFIX = "queue:ticket:allow:";

    private ReactiveRedisTemplate<String, String> redisTemplate;
    private ReactiveZSetOperations<String, String> zSetOps;
    private ReactiveSetOperations<String, String> setOps;
    private ReactiveValueOperations<String, String> valueOps;
    private QueueService queueService;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveRedisTemplate.class);
        zSetOps = mock(ReactiveZSetOperations.class);
        setOps = mock(ReactiveSetOperations.class);
        valueOps = mock(ReactiveValueOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    @Test
    void 입장_허용은_꺼내기_토큰_허용_키_저장을_한_스크립트로_5분_TTL과_함께_처리한다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList())).thenReturn(Flux.just(1L));

        StepVerifier.create(queueService.admitUsers())
                .expectNext(1L)
                .verifyComplete();

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<String>> args = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(eq(QueueLuaScripts.ADMIT), keys.capture(), args.capture());
        assertThat(keys.getValue()).containsExactly(WAIT_KEY, ADMIT_GATE_KEY);
        List<String> argv = args.getValue();
        assertThat(argv.subList(0, 5)).containsExactly(ALLOW_PREFIX, "token:", String.valueOf(Duration.ofMinutes(5).toMillis()),
                String.valueOf(ADMIT_INTERVAL_MS), String.valueOf(ADMIT_TOLERANCE_MS));
        // 토큰 후보: 한 틱 최대 인원만큼, 모두 서로 다른 UUID v4
        List<String> tokens = argv.subList(5, argv.size());
        assertThat(tokens).hasSize((int) ADMIT_BATCH_SIZE).doesNotHaveDuplicates();
        tokens.forEach(token -> assertThat(UUID.fromString(token).version()).isEqualTo(4));
        // 따로 보내는 명령(ZPOPMIN, SET, SADD)이 없어야 중간에 실패해도 반쯤 처리된 사용자가 생기지 않는다
        verify(zSetOps, never()).popMin(anyString(), anyLong());
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
        verify(setOps, never()).add(anyString(), any());
    }

    @Test
    void 틱마다_새_토큰_후보를_만든다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList())).thenReturn(Flux.just(1L));

        queueService.admitUsers().block();
        queueService.admitUsers().block();

        ArgumentCaptor<List<String>> args = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate, org.mockito.Mockito.times(2)).execute(eq(QueueLuaScripts.ADMIT), anyList(), args.capture());
        assertThat(args.getAllValues().get(0).get(5)).isNotEqualTo(args.getAllValues().get(1).get(5));
    }

    @Test
    void 허용된_사용자가_순번을_여러_번_조회해도_같은_토큰을_받고_새_토큰은_발급되지_않는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("ALLOWED", "tok-1")));

        QueueResponse first = queueService.getQueueStatus("u-1").block();
        QueueResponse second = queueService.getQueueStatus("u-1").block();

        assertThat(first.getStatus()).isEqualTo("ALLOWED");
        assertThat(first.getToken()).isEqualTo("tok-1");
        assertThat(second.getToken()).isEqualTo("tok-1");
        verify(redisTemplate, never()).execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList());
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void 입장_허용이_만료된_뒤에는_토큰을_받을_수_없다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("NOT_FOUND")));

        StepVerifier.create(queueService.getQueueStatus("u-1"))
                .assertNext(response -> {
                    assertThat(response.getStatus()).isEqualTo("NOT_FOUND");
                    assertThat(response.getToken()).isNull();
                })
                .verifyComplete();
    }
}
