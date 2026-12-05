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

import static com.api.tqt.ws.service.QueueService.ADMIT_BATCH_SIZE;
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
