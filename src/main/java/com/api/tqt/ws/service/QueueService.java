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
import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class QueueService {

    private final ReactiveRedisTemplate<String, String> redisTemplate;
    private final QueueMetrics queueMetrics;

    static final String WAIT_KEY = "queue:ticket:wait";
    // 입장 허용 키: queue:ticket:allow:{userId} = 진입 토큰. TTL이 지나면 입장 허용도 끝난다
    static final String ALLOW_KEY_PREFIX = "queue:ticket:allow:";
    static final Duration ENTRY_TTL = Duration.ofMinutes(5);
    static final long ADMIT_BATCH_SIZE = 5;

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
            return registerNew();
        }
        return getQueueStatus(existingUserId)
                .flatMap(status -> "NOT_FOUND".equals(status.getStatus()) ? registerNew() : Mono.just(status));
    }

    private Mono<QueueResponse> registerNew() {
        String userId = UUID.randomUUID().toString();
        long timestamp = Instant.now().toEpochMilli();
        return redisTemplate.opsForZSet()
                .add(WAIT_KEY, userId, timestamp)
                .flatMap(success -> getQueueStatus(userId));
    }

    // 2. 대기 순번 조회
    public Mono<QueueResponse> getQueueStatus(String userId) {
        // 이미 승인(입장)된 유저면 입장 허용 때 발급한 토큰을 그대로 돌려준다 (조회할 때마다 새로 발급하지 않음)
        return redisTemplate.opsForValue().get(ALLOW_KEY_PREFIX + userId)
                .map(token -> new QueueResponse(userId, 0L, "ALLOWED", token))
                // 대기열 순번 조회 (0부터 시작)
                .switchIfEmpty(Mono.defer(() -> redisTemplate.opsForZSet().rank(WAIT_KEY, userId)
                        .map(rank -> new QueueResponse(userId, rank, "WAITING", null))
                        .defaultIfEmpty(new QueueResponse(userId, -1L, "NOT_FOUND", null))));
    }

    // 3. 대기열 이탈 (취소)
    // 대기열(ZSET)에서 빼고, 이미 입장 허용된 사용자면 입장 허용 키와 진입 토큰도 지운다
    // 무언가 지웠으면 1, 대기열에도 입장 허용에도 없던 ID면 0
    public Mono<Long> leaveQueue(String userId) {
        String allowKey = ALLOW_KEY_PREFIX + userId;
        Mono<Long> revoked = redisTemplate.opsForValue().get(allowKey)
                .flatMap(token -> redisTemplate.delete(allowKey, "token:" + token))
                .defaultIfEmpty(0L);
        return redisTemplate.opsForZSet().remove(WAIT_KEY, userId)
                .zipWith(revoked, (removed, deleted) -> removed > 0 || deleted > 0 ? 1L : 0L);
    }

    // 4. 스케줄러: 3초마다 대기열 상위 5명을 입장 허용(토큰 발급 + 5분 TTL 입장 허용 키 저장)
    @Scheduled(fixedRate = 3000)
    public void allowUsers() {
        // 스케줄러 스레드를 막지 않도록 구독만 하고 바로 반환한다
        admitUsers().subscribe(
                null,
                error -> log.error("[스케줄러] 입장 처리 실패 - waitKey={}, allowKeyPrefix={}, batchSize={}",
                        WAIT_KEY, ALLOW_KEY_PREFIX, ADMIT_BATCH_SIZE, error));
    }

    // 한 틱: 상위 N명을 입장 허용하고 입장 수를 기록한다
    // 오류 없이 끝났을 때만 마지막 성공 시각을 갱신한다
    Mono<Long> admitUsers() {
        return redisTemplate.opsForZSet().popMin(WAIT_KEY, ADMIT_BATCH_SIZE)
                .flatMap(tuple -> admit(tuple.getValue()))
                .count()
                .doOnNext(admitted -> {
                    queueMetrics.recordAdmitted(admitted);
                    queueMetrics.markSchedulerSuccess();
                    log.debug("[스케줄러] 입장 허용 {}명", admitted);
                });
    }

    // 5. 대기 인원 측정: 5초마다 ZCARD 값을 게이지에 반영
    // 게이지 콜백에서 Redis를 조회(블로킹)하지 않으려고 따로 측정해 둔다
    // 입장 스케줄러와 분리해서, 입장 처리가 멈춰도 대기 인원 변화는 계속 보이게 한다
    @Scheduled(fixedRate = 5000)
    public void sampleWaitingCount() {
        measureWaitingCount().subscribe(
                null,
                error -> log.warn("[지표] 대기 인원 측정 실패 - waitKey={}", WAIT_KEY, error));
    }

    Mono<Long> measureWaitingCount() {
        return redisTemplate.opsForZSet().size(WAIT_KEY)
                .doOnNext(queueMetrics::updateWaiting);
    }

    // 입장 허용: 토큰을 한 번만 발급하고, 같은 TTL로 입장 허용 키에 저장한다
    // 토큰을 먼저 저장해서, 입장 허용 키가 보이면 그 토큰은 이미 유효하다
    private Mono<Boolean> admit(String userId) {
        return generateToken(userId)
                .flatMap(token -> redisTemplate.opsForValue().set(ALLOW_KEY_PREFIX + userId, token, ENTRY_TTL));
    }

    // 승인 처리 시 토큰 생성 및 저장
    public Mono<String> generateToken(String userId) {
        String token = UUID.randomUUID().toString();
        return redisTemplate.opsForValue()
                .set("token:" + token, userId, ENTRY_TTL)
                .thenReturn(token);
    }
}