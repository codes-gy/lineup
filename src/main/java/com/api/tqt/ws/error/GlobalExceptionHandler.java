package com.api.tqt.ws.error;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import java.net.URI;
import java.util.List;
import java.util.Map;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler  {

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<?> handleNotFoundException(ResponseStatusException e, ServerWebExchange exchange) {
        if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
            if (isHtmlRequest(exchange)) {
                // 브라우저 요청이면 /error/404.html로 이동
                return redirect("/error/404.html");
            }
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "요청하신 리소스를 찾을 수 없습니다."));
        }
        if (e.getStatusCode().is4xxClientError()) {
            // 필수 파라미터 누락(400) · 허용되지 않은 메서드(405) 같은 클라이언트 오류는 그 상태 코드 그대로 돌려준다
            // 500으로 바꾸면 5xx 지표 · 알림이 클라이언트 실수로 울리고, 서버 로그에 스택 트레이스가 쌓인다
            log.debug("[오류] 클라이언트 요청 오류 {} - {} {}", e.getStatusCode().value(),
                    exchange.getRequest().getMethod(), exchange.getRequest().getPath());
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", "잘못된 요청입니다."));
        }
        return handleException(e, exchange);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleException(Exception e, ServerWebExchange exchange) {
        // 원인은 서버 로그에만 남기고, 응답에는 예외 메시지(Redis 주소 등 내부 정보)를 내보내지 않는다
        log.atError()
                .setCause(e)
                .addKeyValue("event", "http.error")
                .addKeyValue("method", exchange.getRequest().getMethod().name())
                .addKeyValue("path", exchange.getRequest().getPath().value())
                .log("[오류] 처리되지 않은 예외 - {} {}", exchange.getRequest().getMethod(), exchange.getRequest().getPath());
        if (isHtmlRequest(exchange)) {
            // 브라우저 요청이면 /error/500.html로 이동
            return redirect("/error/500.html");
        }

        // REST API(JSON) 요청이면 고정 문구를 JSON으로 반환
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "서버 내부 오류가 발생했습니다."));
    }

    private boolean isHtmlRequest(ServerWebExchange exchange) {
        List<MediaType> acceptHeaders = exchange.getRequest().getHeaders().getAccept();
        return acceptHeaders.stream()
                .anyMatch(mediaType -> mediaType.isCompatibleWith(MediaType.TEXT_HTML));
    }

    private ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(URI.create(location))
                .build();
    }
}