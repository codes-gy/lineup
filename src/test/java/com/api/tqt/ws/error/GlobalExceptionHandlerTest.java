package com.api.tqt.ws.error;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 500 응답에 예외 메시지(Redis 주소 같은 내부 정보)를 그대로 내보내지 않는지 검증한다.
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void JSON_요청의_500_응답에는_예외_메시지를_넣지_않는다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/status").accept(MediaType.APPLICATION_JSON));

        ResponseEntity<?> response = handler.handleException(
                new RedisConnectionFailureException("Unable to connect to redis-internal.local:6379"), exchange);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "서버 내부 오류가 발생했습니다."));
    }

    @Test
    void 브라우저_요청이면_500_에러_화면으로_보낸다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/status").accept(MediaType.TEXT_HTML));

        ResponseEntity<?> response = handler.handleException(new RuntimeException("내부 오류"), exchange);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SEE_OTHER);
        assertThat(response.getHeaders().getLocation()).hasToString("/error/500.html");
    }

    @Test
    void 필수_파라미터가_빠진_요청은_500이_아니라_400으로_응답한다() {
        // /api/status, /api/leave에 userId가 없으면 WebFlux가 ServerWebInputException(400)을 던진다
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/status").accept(MediaType.APPLICATION_JSON));

        ResponseEntity<?> response = handler.handleNotFoundException(
                new ServerWebInputException("Required query parameter 'userId' is not present."), exchange);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "잘못된 요청입니다."));
    }

    @Test
    void 허용되지_않은_메서드는_405_상태를_그대로_돌려준다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/leave").accept(MediaType.APPLICATION_JSON));

        ResponseEntity<?> response = handler.handleNotFoundException(
                new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED), exchange);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    void 서버_쪽_ResponseStatusException은_계속_500_고정_문구로_응답한다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/status").accept(MediaType.APPLICATION_JSON));

        ResponseEntity<?> response = handler.handleNotFoundException(
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "redis-internal.local down"), exchange);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isEqualTo(Map.of("error", "서버 내부 오류가 발생했습니다."));
    }
}
