package com.api.tqt.ws.service;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class QueueService {

    private final ReactiveRedisTemplate<String, String> redisTemplate;
    private final QueueMetrics queueMetrics;

    static final String WAIT_KEY = "queue:ticket:wait";
    // 등록 순번 시퀀스(INCR). 대기열 점수로 써서 같은 밀리초에 와도 도착 순서대로 줄을 세운다
    static final String SEQ_KEY = "queue:ticket:seq";
    static final String TOKEN_KEY_PREFIX = "token:";
    // 입장 허용 키: queue:ticket:allow:{userId} = 진입 토큰. TTL이 지나면 입장 허용도 끝난다
    static final String ALLOW_KEY_PREFIX = "queue:ticket:allow:";
    static final Duration ENTRY_TTL = Duration.ofMinutes(5);
    static final long ADMIT_BATCH_SIZE = 5;
    static final long ADMIT_INTERVAL_MS = 3000;
    // 틱이 스케줄러 사정으로 조금 일찍 와도 한 주기를 통째로 거르지 않게 봐주는 시간
    static final long ADMIT_TOLERANCE_MS = 300;
    // 입장 간격 게이트: 다음 배치를 들여보낼 예정 시각(Redis 시계, epoch ms). 모든 서버가 함께 본다
    static final String ADMIT_GATE_KEY = "queue:ticket:admit:next";

    // 1. 대기열 등록
    // 대기열 ID는 추측할 수 없는 무작위 UUID(SecureRandom 기반 v4)로 서버가 발급한다
    // 이 ID를 아는 사람만 순번 조회·토큰 수령·이탈을 할 수 있다
    public Mono<QueueResponse> registerQueue() {
        return registerQueue(null);
    }

    // 이미 받은 대기열 ID를 함께 보내면(새로고침·재시도) 그 ID가 대기 중이거나 입장 허용된 동안에는
    // 대기열에 다시 넣지 않고 지금 상태를 그대로 돌려준다(순번 유지, 같은 토큰)
    // 대기열에 없는 ID(지어낸 ID, 이탈·만료된 ID)면 그 값은 쓰지 않고 새 ID를 발급한다
    public Mono<QueueResponse> registerQueue(String existingUserId) {
        if (existingUserId == null || existingUserId.isBlank()) {
            return registerNew("new");
        }
        return getQueueStatus(existingUserId)
                .flatMap(status -> {
                    if ("NOT_FOUND".equals(status.getStatus())) {
                        // 보낸 ID가 대기열에 없다(지어낸 ID, 이탈 · 만료된 ID): 그 값은 버리고 새로 발급한다
                        return registerNew("unknown_id");
                    }
                    log.atDebug()
                            .addKeyValue("event", "queue.register")
                            .addKeyValue("outcome", "resumed")
                            .addKeyValue("status", status.getStatus())
                            .log("대기열 재등록: 기존 상태 유지");
                    return Mono.just(status);
                });
    }

    // 새 ID를 시퀀스 점수로 대기열 맨 뒤에 넣는다(QueueLuaScripts.REGISTER)
    // 로그에는 대기열 ID를 남기지 않는다. ID가 곧 순번 조회 · 토큰 수령 권한(bearer)이라서
    private Mono<QueueResponse> registerNew(String outcome) {
        String userId = UUID.randomUUID().toString();
        return redisTemplate.execute(QueueLuaScripts.REGISTER, List.of(WAIT_KEY, SEQ_KEY), List.of(userId))
                .next()
                .map(rank -> {
                    log.atDebug()
                            .addKeyValue("event", "queue.register")
                            .addKeyValue("outcome", outcome)
                            .addKeyValue("rank", rank)
                            .log("대기열 등록");
                    return new QueueResponse(userId, rank, "WAITING", null);
                });
    }

    // 2. 대기 순번 조회
    public Mono<QueueResponse> getQueueStatus(String userId) {
        // 이미 승인(입장)된 유저면 입장 허용 때 발급한 토큰을 그대로 돌려준다 (조회할 때마다 새로 발급하지 않음)
        // 아니면 대기열 순번(0부터). 두 값을 한 스크립트로 읽어서 입장 처리 도중에 NOT_FOUND로 보이지 않게 한다
        return redisTemplate.execute(QueueLuaScripts.STATUS, List.of(ALLOW_KEY_PREFIX + userId, WAIT_KEY), List.of(userId))
                .next()
                .map(result -> toResponse(userId, result));
    }

    private static QueueResponse toResponse(String userId, List<String> result) {
        return switch (result.get(0)) {
            case "ALLOWED" -> new QueueResponse(userId, 0L, "ALLOWED", result.get(1));
            case "WAITING" -> new QueueResponse(userId, Long.parseLong(result.get(1)), "WAITING", null);
            default -> new QueueResponse(userId, -1L, "NOT_FOUND", null);
        };
    }

    // 3. 대기열 이탈 (취소)
    // 대기열(ZSET)에서 빼고, 이미 입장 허용된 사용자면 입장 허용 키와 진입 토큰도 지운다
    // 무언가 지웠으면 1, 대기열에도 입장 허용에도 없던 ID면 0
    // 한 스크립트(QueueLuaScripts.LEAVE)로 처리해서, 입장 처리와 겹쳐도 이탈한 사람에게 입장 허용이 남지 않는다
    public Mono<Long> leaveQueue(String userId) {
        return redisTemplate.execute(QueueLuaScripts.LEAVE,
                        List.of(WAIT_KEY, ALLOW_KEY_PREFIX + userId), List.of(userId, TOKEN_KEY_PREFIX))
                .next()
                .doOnNext(removed -> log.atDebug()
                        .addKeyValue("event", "queue.leave")
                        .addKeyValue("removed", removed > 0)
                        .log("대기열 이탈"));
    }

    // 4. 스케줄러: 3초마다 대기열 상위 5명을 입장 허용(토큰 발급 + 5분 TTL 입장 허용 키 저장)
    // 서버마다 돌지만, 입장 간격은 Redis의 ADMIT_GATE_KEY로 함께 지켜서 몇 대를 띄워도 3초에 5명이다
    @Scheduled(fixedRate = ADMIT_INTERVAL_MS)
    public void allowUsers() {
        // 스케줄러 스레드를 막지 않도록 구독만 하고 바로 반환한다
        admitUsers().subscribe(
                null,
                error -> log.atError()
                        .setCause(error)
                        .addKeyValue("event", "queue.admit")
                        .addKeyValue("outcome", "failed")
                        .addKeyValue("batchSize", ADMIT_BATCH_SIZE)
                        .log("[스케줄러] 입장 처리 실패 - waitKey={}, allowKeyPrefix={}", WAIT_KEY, ALLOW_KEY_PREFIX));
    }

    // 한 틱: 상위 N명을 입장 허용하고 입장 수를 기록한다
    // 꺼내기 · 토큰 키 · 입장 허용 키 저장을 한 스크립트(QueueLuaScripts.ADMIT)로 해서, 중간에 실패해도
    // "대기열에서는 빠졌는데 입장 허용은 없는" 사용자가 생기지 않는다
    // 오류 없이 끝났을 때만 마지막 성공 시각을 갱신한다
    // 다른 서버가 먼저 처리해 게이트에 막힌 틱도 Redis까지 다녀온 정상 틱이라 성공으로 친다
    Mono<Long> admitUsers() {
        List<String> args = new ArrayList<>();
        args.add(ALLOW_KEY_PREFIX);
        args.add(TOKEN_KEY_PREFIX);
        args.add(String.valueOf(ENTRY_TTL.toMillis()));
        args.add(String.valueOf(ADMIT_INTERVAL_MS));
        args.add(String.valueOf(ADMIT_TOLERANCE_MS));
        for (int i = 0; i < ADMIT_BATCH_SIZE; i++) {
            args.add(UUID.randomUUID().toString()); // 꺼낸 인원만큼만 쓰인다
        }
        return redisTemplate.execute(QueueLuaScripts.ADMIT, List.of(WAIT_KEY, ADMIT_GATE_KEY), args)
                .next()
                .defaultIfEmpty(0L)
                .doOnNext(admitted -> {
                    queueMetrics.recordAdmitted(admitted);
                    queueMetrics.markSchedulerSuccess();
                    if (admitted > 0) {
                        // 사람이 들어갈 때만 INFO로 남긴다(빈 틱은 3초마다라 DEBUG)
                        log.atInfo()
                                .addKeyValue("event", "queue.admit")
                                .addKeyValue("outcome", "admitted")
                                .addKeyValue("admitted", admitted)
                                .addKeyValue("batchSize", ADMIT_BATCH_SIZE)
                                .log("[스케줄러] 입장 허용 {}명", admitted);
                    } else {
                        log.atDebug()
                                .addKeyValue("event", "queue.admit")
                                .addKeyValue("outcome", admitted == QueueLuaScripts.ADMIT_GATED ? "gated" : "empty")
                                .addKeyValue("admitted", 0L)
                                .log("[스케줄러] 입장 허용 0명");
                    }
                })
                .map(admitted -> Math.max(admitted, 0L));
    }

    // 5. 대기 인원 측정: 5초마다 ZCARD 값을 게이지에 반영
    // 게이지 콜백에서 Redis를 조회(블로킹)하지 않으려고 따로 측정해 둔다
    // 입장 스케줄러와 분리해서, 입장 처리가 멈춰도 대기 인원 변화는 계속 보이게 한다
    @Scheduled(fixedRate = 5000)
    public void sampleWaitingCount() {
        measureWaitingCount().subscribe(
                null,
                error -> log.atWarn()
                        .setCause(error)
                        .addKeyValue("event", "queue.waiting.sample")
                        .addKeyValue("outcome", "failed")
                        .log("[지표] 대기 인원 측정 실패 - waitKey={}", WAIT_KEY));
    }

    Mono<Long> measureWaitingCount() {
        return redisTemplate.opsForZSet().size(WAIT_KEY)
                .doOnNext(queueMetrics::updateWaiting);
    }
}
