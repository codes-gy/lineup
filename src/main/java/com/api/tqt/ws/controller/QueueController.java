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
    // 대기열 ID는 서버가 발급한다. 클라이언트가 지어낸 userId로는 등록할 수 없다(남의 ID로 토큰을 가로채지 못하게)
    // 이미 발급받은 ID를 보내면(새로고침) 대기 중·입장 허용 상태일 때만 그 상태를 그대로 이어 준다
    @PostMapping("/register")
    public Mono<QueueResponse> register(@RequestParam(required = false) String userId) {
        return queueService.registerQueue(userId);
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