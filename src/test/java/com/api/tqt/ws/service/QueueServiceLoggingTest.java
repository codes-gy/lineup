package com.api.tqt.ws.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.api.tqt.ws.dto.QueueResponse;
import com.api.tqt.ws.metrics.QueueMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 대기열 이벤트가 구조화 로그(키-값 필드)로 남는지, 로그에 대기열 ID(bearer 비밀값)를 남기지 않는지 검증한다.
 * 키-값 필드는 LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash|ecs일 때 JSON 필드로 나간다.
 */
@SuppressWarnings("unchecked")
class QueueServiceLoggingTest {

    private ReactiveRedisTemplate<String, String> redisTemplate;
    private QueueService queueService;
    private Logger logger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveRedisTemplate.class);
        queueService = new QueueService(redisTemplate, new QueueMetrics(new SimpleMeterRegistry()));

        logger = (Logger) LoggerFactory.getLogger(QueueService.class);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
    }

    @Test
    void 입장_허용은_INFO_구조화_로그로_인원과_함께_남는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList())).thenReturn(Flux.just(3L));

        queueService.admitUsers().block();

        ILoggingEvent event = only("queue.admit");
        assertThat(event.getLevel()).isEqualTo(Level.INFO);
        assertThat(fields(event))
                .containsEntry("outcome", "admitted")
                .containsEntry("admitted", 3L)
                .containsEntry("batchSize", QueueService.ADMIT_BATCH_SIZE);
    }

    @Test
    void 빈_틱은_DEBUG로만_남는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList())).thenReturn(Flux.just(0L));

        queueService.admitUsers().block();

        ILoggingEvent event = only("queue.admit");
        assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
        assertThat(fields(event)).containsEntry("outcome", "empty");
    }

    @Test
    void 게이트에_막힌_틱은_빈_틱과_구분해_DEBUG로_남는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList()))
                .thenReturn(Flux.just(QueueLuaScripts.ADMIT_GATED));

        queueService.admitUsers().block();

        ILoggingEvent event = only("queue.admit");
        assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
        assertThat(fields(event)).containsEntry("outcome", "gated");
    }

    @Test
    void 입장_처리_실패는_ERROR_구조화_로그와_원인_예외로_남는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.ADMIT), anyList(), anyList()))
                .thenReturn(Flux.error(new RedisConnectionFailureException("연결 실패")));

        queueService.allowUsers();

        ILoggingEvent event = only("queue.admit");
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(fields(event)).containsEntry("outcome", "failed");
        assertThat(event.getThrowableProxy().getClassName()).isEqualTo(RedisConnectionFailureException.class.getName());
    }

    @Test
    void 등록_로그에는_결과와_순번만_남고_대기열_ID는_남지_않는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.REGISTER), anyList(), anyList())).thenReturn(Flux.just(7L));

        QueueResponse response = queueService.registerQueue().block();

        ILoggingEvent event = only("queue.register");
        assertThat(fields(event)).containsEntry("outcome", "new").containsEntry("rank", 7L);
        assertThat(event.getFormattedMessage()).doesNotContain(response.getUserId());
        assertThat(fields(event).values()).doesNotContain(response.getUserId());
    }

    @Test
    void 이탈_로그에는_지웠는지만_남는다() {
        when(redisTemplate.execute(eq(QueueLuaScripts.LEAVE), anyList(), anyList())).thenReturn(Flux.just(1L));

        queueService.leaveQueue("u-secret").block();

        ILoggingEvent event = only("queue.leave");
        assertThat(fields(event)).containsEntry("removed", true);
        assertThat(fields(event).values()).doesNotContain("u-secret");
        assertThat(event.getFormattedMessage()).doesNotContain("u-secret");
    }

    private ILoggingEvent only(String eventName) {
        List<ILoggingEvent> matched = appender.list.stream()
                .filter(e -> eventName.equals(fields(e).get("event")))
                .toList();
        assertThat(matched).as("event=%s 로그", eventName).hasSize(1);
        return matched.get(0);
    }

    private static Map<String, Object> fields(ILoggingEvent event) {
        Map<String, Object> fields = new LinkedHashMap<>();
        List<KeyValuePair> pairs = event.getKeyValuePairs();
        if (pairs != null) {
            pairs.forEach(pair -> fields.put(pair.key, pair.value));
        }
        return fields;
    }
}
