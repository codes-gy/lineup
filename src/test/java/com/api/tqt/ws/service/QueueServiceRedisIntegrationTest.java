package com.api.tqt.ws.service;

import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static com.api.tqt.ws.service.QueueService.ADMIT_BATCH_SIZE;
import static com.api.tqt.ws.service.QueueService.ADMIT_GATE_KEY;
import static com.api.tqt.ws.service.QueueService.ADMIT_INTERVAL_MS;
import static com.api.tqt.ws.service.QueueService.WAIT_KEY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 Redis에서 대기열 핵심 흐름(순번 · 재등록 · 입장 허용 TTL · 이탈)을 검증한다.
 * 목으로는 확인할 수 없는 ZSET 순서, TTL, 키 삭제를 본다.
 *
 * <p>LINEUP_TEST_REDIS_PORT가 있을 때만 돈다(없으면 건너뜀). 이 테스트는 그 Redis를 FLUSHDB하니 비어 있는 Redis를 쓰세요.
 * <pre>
 * docker run -d --name lineup-test-redis -p 6390:6379 redis:7-alpine
 * LINEUP_TEST_REDIS_PORT=6390 ./gradlew test --tests '*QueueServiceRedisIntegrationTest'
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "LINEUP_TEST_REDIS_PORT", matches = "\\d+")
class QueueServiceRedisIntegrationTest {

    private static LettuceConnectionFactory connectionFactory;
    private static ReactiveRedisTemplate<String, String> redisTemplate;
    private QueueService queueService;

    @BeforeAll
    static void connect() {
        String host = System.getenv().getOrDefault("LINEUP_TEST_REDIS_HOST", "localhost");
        int port = Integer.parseInt(System.getenv("LINEUP_TEST_REDIS_PORT"));
        connectionFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new ReactiveRedisTemplate<>(connectionFactory, RedisSerializationContext.string());
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void setUp() {
        redisTemplate.execute(connection -> connection.serverCommands().flushDb()).blockLast();
        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    @Test
    void 등록한_순서대로_0부터_순번이_매겨진다() throws InterruptedException {
        String first = register().getUserId();
        Thread.sleep(2); // 점수가 밀리초 단위라 같은 밀리초에 등록하면 순서가 ID 문자열 순이 된다
        String second = register().getUserId();
        Thread.sleep(2);
        String third = register().getUserId();

        assertThat(rank(first)).isZero();
        assertThat(rank(second)).isEqualTo(1L);
        assertThat(rank(third)).isEqualTo(2L);
    }

    @Test
    void 대기_중인_ID로_다시_등록해도_순번이_그대로고_대기_인원이_늘지_않는다() throws InterruptedException {
        String first = register().getUserId();
        Thread.sleep(2);
        register();

        QueueResponse again = queueService.registerQueue(first).block();

        assertThat(again.getUserId()).isEqualTo(first);
        assertThat(again.getRank()).isZero();
        assertThat(redisTemplate.opsForZSet().size(WAIT_KEY).block()).isEqualTo(2L);
    }

    @Test
    void 입장_허용되면_대기열에서_빠지고_토큰과_허용_키에_5분_TTL이_걸린다() {
        String userId = register().getUserId();

        assertThat(queueService.admitUsers().block()).isEqualTo(1L);

        QueueResponse status = queueService.getQueueStatus(userId).block();
        assertThat(status.getStatus()).isEqualTo("ALLOWED");
        assertThat(redisTemplate.opsForZSet().rank(WAIT_KEY, userId).block()).isNull();
        assertThat(redisTemplate.opsForValue().get("token:" + status.getToken()).block()).isEqualTo(userId);
        assertThat(ttl("token:" + status.getToken())).isBetween(Duration.ofSeconds(290), Duration.ofMinutes(5));
        assertThat(ttl("queue:ticket:allow:" + userId)).isBetween(Duration.ofSeconds(290), Duration.ofMinutes(5));
    }

    @Test
    void 한_번에_5명까지만_입장시키고_나머지는_순번이_당겨진다() throws InterruptedException {
        String sixth = null;
        for (int i = 0; i < ADMIT_BATCH_SIZE + 1; i++) {
            sixth = register().getUserId();
            Thread.sleep(2);
        }

        assertThat(queueService.admitUsers().block()).isEqualTo(ADMIT_BATCH_SIZE);
        QueueResponse status = queueService.getQueueStatus(sixth).block();
        assertThat(status.getStatus()).isEqualTo("WAITING");
        assertThat(status.getRank()).isZero();
    }

    @Test
    void 입장_허용된_ID로_다시_등록해도_대기열에_다시_들어가지_않고_같은_토큰을_받는다() {
        String userId = register().getUserId();
        queueService.admitUsers().block();
        String token = queueService.getQueueStatus(userId).block().getToken();

        QueueResponse again = queueService.registerQueue(userId).block();

        assertThat(again.getStatus()).isEqualTo("ALLOWED");
        assertThat(again.getToken()).isEqualTo(token);
        assertThat(redisTemplate.opsForZSet().size(WAIT_KEY).block()).isZero();
    }

    @Test
    void 입장_허용된_사용자가_이탈하면_허용_키와_토큰이_지워져_NOT_FOUND가_된다() {
        String userId = register().getUserId();
        queueService.admitUsers().block();
        String token = queueService.getQueueStatus(userId).block().getToken();

        assertThat(queueService.leaveQueue(userId).block()).isEqualTo(1L);

        assertThat(redisTemplate.hasKey("token:" + token).block()).isFalse();
        assertThat(queueService.getQueueStatus(userId).block().getStatus()).isEqualTo("NOT_FOUND");
    }

    @Test
    void 동시에_등록해도_대기열_점수가_겹치지_않는다() {
        // 점수가 겹치면(같은 밀리초) ZSET은 ID 문자열 순서로 줄을 세운다. 도착 순서를 지키려면 점수가 모두 달라야 한다
        int users = 200;
        Flux.range(0, users)
                .flatMap(i -> queueService.registerQueue(), 64)
                .then()
                .block(Duration.ofSeconds(30));

        List<Double> scores = redisTemplate.opsForZSet().rangeWithScores(WAIT_KEY, org.springframework.data.domain.Range.unbounded())
                .map(tuple -> tuple.getScore())
                .collectList().block();
        assertThat(scores).hasSize(users);
        assertThat(scores).doesNotHaveDuplicates();
    }

    @Test
    void 쉬지_않고_연달아_등록해도_등록한_순서대로_순번이_매겨진다() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ids.add(register().getUserId());
        }

        for (int i = 0; i < ids.size(); i++) {
            assertThat(rank(ids.get(i))).as("%d번째로 등록한 ID의 순번", i).isEqualTo((long) i);
        }
    }

    @Test
    void 시퀀스가_없을_때도_예전_시각_점수로_기다리던_사람보다_뒤에_선다() {
        // 배포 전 코드는 등록 시각(밀리초)을 점수로 썼다. 배포 직후 새로 온 사람이 그 앞에 끼어들면 안 된다
        redisTemplate.opsForZSet().add(WAIT_KEY, "legacy-user", (double) Instant.now().toEpochMilli()).block();

        String newcomer = register().getUserId();

        assertThat(rank("legacy-user")).isZero();
        assertThat(rank(newcomer)).isEqualTo(1L);
    }

    @Test
    void 입장_허용_때_토큰_키와_허용_키는_같은_시각에_만료된다() {
        String userId = register().getUserId();
        queueService.admitUsers().block();
        String token = queueService.getQueueStatus(userId).block().getToken();

        Long tokenExpireAt = pexpiretime("token:" + token);
        Long allowExpireAt = pexpiretime("queue:ticket:allow:" + userId);

        assertThat(tokenExpireAt).isPositive();
        assertThat(tokenExpireAt).isEqualTo(allowExpireAt);
    }

    @Test
    void 입장_처리와_이탈이_겹쳐도_이탈한_사람에게_입장_허용이나_토큰이_남지_않는다() {
        int users = 200;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < users; i++) {
            ids.add(register().getUserId());
        }

        // 입장 처리(5명씩)를 계속 돌리면서 동시에 모두 이탈시킨다
        Mono<Void> admitting = Flux.range(0, users / (int) ADMIT_BATCH_SIZE + 5)
                // 입장 간격 게이트에 막히면 경합이 한 번만 일어나므로 틱마다 게이트를 지운다
                .concatMap(i -> redisTemplate.delete(ADMIT_GATE_KEY).then(queueService.admitUsers()))
                .then()
                .subscribeOn(Schedulers.parallel());
        Mono<Void> leaving = Flux.fromIterable(ids)
                .flatMap(id -> queueService.leaveQueue(id), 32)
                .then()
                .subscribeOn(Schedulers.parallel());
        Mono.when(admitting, leaving).block(Duration.ofSeconds(30));

        for (String id : ids) {
            assertThat(redisTemplate.hasKey("queue:ticket:allow:" + id).block()).as("이탈한 %s의 허용 키", id).isFalse();
        }
        assertThat(redisTemplate.keys("token:*").collectList().block()).isEmpty();
        assertThat(redisTemplate.opsForZSet().size(WAIT_KEY).block()).isZero();
    }

    @Test
    void 서버_두_대가_같은_주기에_틱을_돌려도_5명만_입장한다() {
        registerMany(12);
        QueueService serverB = anotherServer();

        long admitted = queueService.admitUsers().block() + serverB.admitUsers().block();

        assertThat(admitted).isEqualTo(ADMIT_BATCH_SIZE);
        assertThat(redisTemplate.opsForZSet().size(WAIT_KEY).block()).isEqualTo(12 - ADMIT_BATCH_SIZE);
    }

    @Test
    void 서버_여덟_대가_동시에_틱을_돌려도_5명만_입장한다() {
        registerMany(50);

        Long admitted = Flux.range(0, 8)
                .map(i -> anotherServer())
                .flatMap(server -> server.admitUsers().subscribeOn(Schedulers.parallel()), 8)
                .reduce(0L, Long::sum)
                .block(Duration.ofSeconds(10));

        assertThat(admitted).isEqualTo(ADMIT_BATCH_SIZE);
    }

    @Test
    void 서버들의_틱_시각이_어긋나_있어도_오래_돌리면_3초에_5명을_넘지_않는다() {
        // 100ms마다 번갈아 틱을 돌린다(서버 30대가 0.1초씩 어긋난 것과 같다)
        // 허용 오차(0.3초) 덕에 첫 간격만 짧아질 수 있고, 그 뒤로는 3초 간격이 쌓여 8.3초 동안 최대 3번이다
        registerMany(60);
        QueueService serverB = anotherServer();

        Long admitted = Flux.interval(Duration.ZERO, Duration.ofMillis(100))
                .take(Duration.ofMillis(8_300))
                .concatMap(i -> i % 2 == 0 ? queueService.admitUsers() : serverB.admitUsers())
                .reduce(0L, Long::sum)
                .block(Duration.ofSeconds(20));

        assertThat(admitted).isEqualTo(3 * ADMIT_BATCH_SIZE);
    }

    @Test
    void 입장시키던_서버가_죽어도_다음_주기에_다른_서버가_이어서_입장시킨다() throws InterruptedException {
        registerMany(12);
        QueueService serverB = anotherServer();

        assertThat(queueService.admitUsers().block()).isEqualTo(ADMIT_BATCH_SIZE);
        // 여기서 서버 A가 죽었다고 보고 더는 부르지 않는다. 게이트를 풀어 주는 사람도 없다
        assertThat(serverB.admitUsers().block()).isZero();
        Thread.sleep(ADMIT_INTERVAL_MS);

        assertThat(serverB.admitUsers().block()).isEqualTo(ADMIT_BATCH_SIZE);
    }

    @Test
    void 아무도_입장하지_않은_틱은_차례를_쓰지_않아_새로_온_사람이_다음_틱에_바로_입장한다() {
        assertThat(queueService.admitUsers().block()).isZero();
        register();

        assertThat(anotherServer().admitUsers().block()).isEqualTo(1L);
    }

    // 같은 Redis에 붙은 다른 서버
    private static QueueService anotherServer() {
        return new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));
    }

    private void registerMany(int users) {
        for (int i = 0; i < users; i++) {
            register();
        }
    }

    private Long pexpiretime(String key) {
        // 키의 절대 만료 시각(Unix ms). Redis 7 이상
        return redisTemplate.execute(
                        org.springframework.data.redis.core.script.RedisScript.of(
                                "return redis.call('PEXPIRETIME', KEYS[1])", Long.class),
                        List.of(key))
                .next().block();
    }

    private QueueResponse register() {
        return queueService.registerQueue().block();
    }

    private Long rank(String userId) {
        return queueService.getQueueStatus(userId).block().getRank();
    }

    private Duration ttl(String key) {
        return redisTemplate.getExpire(key).block();
    }
}
