package com.api.tqt.ws.controller;

import com.api.tqt.ws.error.GlobalExceptionHandler;
import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 입장 화면의 토큰 확인과 거절 사유별 카운터를 검증한다.
 */
@SuppressWarnings("unchecked")
class TicketPageControllerTest {

    private ReactiveRedisTemplate<String, String> redisTemplate;
    private SimpleMeterRegistry registry;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveRedisTemplate.class);
        registry = new SimpleMeterRegistry();
        client = WebTestClient.bindToController(new TicketPageController(redisTemplate, new QueueMetrics(registry)))
                .controllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void 토큰이_없으면_401로_보내고_missing으로_센다() {
        open("/ticket.html").expectStatus().isSeeOther().expectHeader().location("/error/401.html");

        assertThat(rejected("missing", "401")).isEqualTo(1.0);
        assertThat(rejected("invalid", "403")).isZero();
    }

    @Test
    void 만료되었거나_유효하지_않은_토큰이면_403으로_보내고_invalid로_센다() {
        when(redisTemplate.hasKey("token:expired")).thenReturn(Mono.just(false));

        open("/ticket.html?token=expired").expectStatus().isSeeOther().expectHeader().location("/error/403.html");

        assertThat(rejected("invalid", "403")).isEqualTo(1.0);
        assertThat(rejected("missing", "401")).isZero();
    }

    @Test
    void 유효한_토큰이면_화면을_열고_거절로_세지_않는다() {
        when(redisTemplate.hasKey("token:valid")).thenReturn(Mono.just(true));

        open("/ticket.html?token=valid").expectStatus().isOk()
                .expectHeader().contentType(MediaType.TEXT_HTML)
                .expectBody(String.class).value(body -> assertThat(body).contains("입장 완료"));

        assertThat(rejected("missing", "401")).isZero();
        assertThat(rejected("invalid", "403")).isZero();
    }

    @Test
    void 토큰을_확인하지_못하면_화면을_열지_않고_500_화면으로_보낸다() {
        when(redisTemplate.hasKey("token:valid")).thenReturn(Mono.error(new RedisConnectionFailureException("down")));

        open("/ticket.html?token=valid").expectStatus().isSeeOther().expectHeader().location("/error/500.html");
    }

    private WebTestClient.ResponseSpec open(String uri) {
        return client.get().uri(uri).accept(MediaType.TEXT_HTML).exchange();
    }

    private double rejected(String reason, String status) {
        return registry.get(QueueMetrics.ENTRY_REJECTED)
                .tags("reason", reason, "status", status)
                .counter().count();
    }
}
