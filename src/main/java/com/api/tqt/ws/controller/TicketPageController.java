package com.api.tqt.ws.controller;

import com.api.tqt.ws.metrics.QueueMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.net.URI;

/**
 * 입장 화면. 진입 토큰을 확인한 뒤에만 화면 파일을 내보낸다.
 * 파일을 정적 자원 폴더(static) 밖에 두어 이 메서드가 화면으로 가는 유일한 길이다.
 * 정적 자원으로 두고 필터에서 경로를 비교하면 //ticket.html처럼 표기만 바꾼 주소가 검증을 지나친다(ADR 0009)
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class TicketPageController {

    private static final Resource PAGE = new ClassPathResource("pages/ticket.html");

    private final ReactiveRedisTemplate<String, String> redisTemplate;
    private final QueueMetrics queueMetrics;

    // HEAD 요청도 스프링이 이 메서드로 보낸다
    @GetMapping("/ticket.html")
    public Mono<ResponseEntity<Resource>> ticketPage(@RequestParam(required = false) String token) {
        if (token == null || token.isBlank()) {
            queueMetrics.recordMissingToken();
            log.atDebug().addKeyValue("event", "entry.reject").addKeyValue("reason", QueueMetrics.REASON_MISSING)
                    .log("[진입 검증] 토큰 없음, 401 화면으로 이동");
            return Mono.just(redirect("/error/401.html"));
        }

        return redisTemplate.hasKey("token:" + token)
                .map(hasKey -> {
                    if (hasKey) {
                        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(PAGE);
                    }
                    queueMetrics.recordInvalidToken();
                    log.atDebug().addKeyValue("event", "entry.reject").addKeyValue("reason", QueueMetrics.REASON_INVALID)
                            .log("[진입 검증] 만료되었거나 유효하지 않은 토큰, 403 화면으로 이동");
                    return redirect("/error/403.html");
                });
    }

    private static ResponseEntity<Resource> redirect(String location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(location)).build();
    }
}
