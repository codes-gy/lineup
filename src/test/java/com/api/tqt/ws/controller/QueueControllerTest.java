package com.api.tqt.ws.controller;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.error.GlobalExceptionHandler;
import com.api.tqt.ws.metrics.QueueMetrics;
import com.api.tqt.ws.service.QueueLuaScripts;
import com.api.tqt.ws.service.QueueService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 대기열 ID를 클라이언트가 정하지 못하고 서버가 추측할 수 없는 값으로 발급하는지 검증한다.
 * 클라이언트가 보낸 userId를 그대로 쓰면, 남의 ID(user_0~9999)로 /api/status를 불러 입장 토큰을 가로챌 수 있다.
 */
@SuppressWarnings("unchecked")
class QueueControllerTest {

    private WebTestClient client;
    private ReactiveRedisTemplate<String, String> redisTemplate;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveRedisTemplate.class);
        // 새 등록은 순번 0, 그 밖의 ID(클라이언트가 지어낸 user_42 등)는 대기열에 없음
        when(redisTemplate.execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList())).thenReturn(Flux.just(0L));
        when(redisTemplate.execute(eq(QueueLuaScripts.STATUS), anyList(), anyList()))
                .thenReturn(Flux.just(List.of("NOT_FOUND")));

        QueueService service = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
        client = WebTestClient.bindToController(new QueueController(service))
                .controllerAdvice(new GlobalExceptionHandler())
                .build();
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

    @Test
    void 대기_중인_ID로_다시_등록하면_순번을_유지하고_맨_뒤로_다시_줄을_세우지_않는다() {
        String waitingId = UUID.randomUUID().toString();
        statusOf(waitingId, List.of("WAITING", "7"));

        QueueResponse response = client.post().uri("/api/register?userId=" + waitingId)
                .exchange()
                .expectStatus().isOk()
                .expectBody(QueueResponse.class)
                .returnResult().getResponseBody();

        assertThat(response.getUserId()).isEqualTo(waitingId);
        assertThat(response.getStatus()).isEqualTo("WAITING");
        assertThat(response.getRank()).isEqualTo(7L);
        // 새로고침마다 새 ID로 맨 뒤에 다시 넣지 않는다
        verify(redisTemplate, never()).execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList());
    }

    @Test
    void 입장_허용된_ID로_다시_등록하면_대기열에_다시_넣지_않고_같은_토큰을_준다() {
        String allowedId = UUID.randomUUID().toString();
        statusOf(allowedId, List.of("ALLOWED", "tok-1"));

        QueueResponse response = client.post().uri("/api/register?userId=" + allowedId)
                .exchange()
                .expectStatus().isOk()
                .expectBody(QueueResponse.class)
                .returnResult().getResponseBody();

        assertThat(response.getUserId()).isEqualTo(allowedId);
        assertThat(response.getStatus()).isEqualTo("ALLOWED");
        assertThat(response.getToken()).isEqualTo("tok-1");
        verify(redisTemplate, never()).execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList());
    }

    @Test
    void 에러_테스트_엔드포인트는_운영_코드에_없다() {
        client.get().uri("/api/test-error")
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void userId_없이_순번_조회나_이탈을_부르면_500이_아니라_400을_준다() {
        client.get().uri("/api/status")
                .exchange()
                .expectStatus().isBadRequest();
        client.post().uri("/api/leave")
                .exchange()
                .expectStatus().isBadRequest();
    }

    private void statusOf(String userId, List<String> result) {
        when(redisTemplate.execute(QueueLuaScripts.STATUS,
                List.of("queue:ticket:allow:" + userId, "queue:ticket:wait"), List.of(userId)))
                .thenReturn(Flux.just(result));
    }

    private String register() {
        return client.post().uri("/api/register")
                .exchange()
                .expectBody(QueueResponse.class)
                .returnResult().getResponseBody().getUserId();
    }
}
