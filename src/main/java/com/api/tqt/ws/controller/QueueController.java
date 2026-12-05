package com.api.tqt.ws.controller;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.service.QueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class QueueController {

    private final QueueService queueService;

    // 대기열 등록
    // 대기열 ID는 서버가 발급한다. 클라이언트가 보낸 userId는 받지 않는다(남의 ID로 토큰을 가로채지 못하게)
    @PostMapping("/register")
    public Mono<QueueResponse> register() {
        return queueService.registerQueue();
    }

    // 순번 확인
    @GetMapping("/status")
    public Mono<QueueResponse> getStatus(@RequestParam String userId) {
        return queueService.getQueueStatus(userId);
    }

    // 대기열 이탈
    @PostMapping("/leave")
    public Mono<Long> leave(@RequestParam String userId) {
        return queueService.leaveQueue(userId);
    }

    @GetMapping("/test-error")
    public Mono<Void> testError() {
        return Mono.error(new RuntimeException("에러 핸들러 테스트"));
    }
}