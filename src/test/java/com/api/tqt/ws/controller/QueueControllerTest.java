package com.api.tqt.ws.controller;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import com.api.tqt.ws.service.QueueService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveSetOperations;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.ReactiveZSetOperations;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 대기열 ID를 클라이언트가 정하지 못하고 서버가 추측할 수 없는 값으로 발급하는지 검증한다.
 * 클라이언트가 보낸 userId를 그대로 쓰면, 남의 ID(user_0~9999)로 /api/status를 불러 입장 토큰을 가로챌 수 있다.
 */
@SuppressWarnings("unchecked")
class QueueControllerTest {

    private WebTestClient client;

    @BeforeEach
    void setUp() {
        ReactiveRedisTemplate<String, String> redisTemplate = mock(ReactiveRedisTemplate.class);
        ReactiveZSetOperations<String, String> zSetOps = mock(ReactiveZSetOperations.class);
        ReactiveSetOperations<String, String> setOps = mock(ReactiveSetOperations.class);
        ReactiveValueOperations<String, String> valueOps = mock(ReactiveValueOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(zSetOps.add(eq("queue:ticket:wait"), anyString(), anyDouble())).thenReturn(Mono.just(true));
        when(zSetOps.rank(eq("queue:ticket:wait"), anyString())).thenReturn(Mono.just(0L));
        when(setOps.isMember(anyString(), anyString())).thenReturn(Mono.just(false));
        when(valueOps.get(anyString())).thenReturn(Mono.empty());

        QueueService service = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
        client = WebTestClient.bindToController(new QueueController(service)).build();
    }

    @Test
    void 등록하면_클라이언트가_보낸_ID가_아니라_서버가_발급한_추측_불가_ID를_돌려준다() {
        QueueResponse response = client.post().uri("/api/register?userId=user_42")
                .exchange()
                .expectStatus().isOk()
                .expectBody(QueueResponse.class)
                .returnResult().getResponseBody();

        assertThat(response).isNotNull();
        assertThat(response.getUserId()).isNotEqualTo("user_42");
        // SecureRandom 기반 v4 UUID 형식인지 확인
        assertThat(UUID.fromString(response.getUserId()).version()).isEqualTo(4);
    }

    @Test
    void userId_없이도_등록할_수_있다() {
        client.post().uri("/api/register")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void 등록할_때마다_다른_ID를_발급한다() {
        String first = register();
        String second = register();

        assertThat(first).isNotEqualTo(second);
    }

    private String register() {
        return client.post().uri("/api/register")
                .exchange()
                .expectBody(QueueResponse.class)
                .returnResult().getResponseBody().getUserId();
    }
}
