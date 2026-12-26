package com.api.tqt.ws.controller;

import com.api.tqt.ws.service.QueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 주소 표기를 바꿔도 토큰 없이 입장 화면이 열리지 않는지 실제 서버(Netty)에 확인한다.
 * HTTP 클라이언트는 주소를 정리해서 보내므로(curl의 --path-as-is가 필요한 이유) 소켓에 요청 줄을 그대로 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TicketPageBypassTest {

    // ticket.html에만 있는 문구
    private static final String TICKET_PAGE_TEXT = "이제 이렇게 예매해요";

    @LocalServerPort
    private int port;

    @MockitoBean(name = "reactiveRedisTemplate")
    private ReactiveRedisTemplate<String, String> redisTemplate;

    // 스케줄러가 테스트 중에 Redis를 부르지 않게 한다
    @MockitoBean
    private QueueService queueService;

    @BeforeEach
    void setUp() {
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        when(redisTemplate.hasKey("token:valid")).thenReturn(Mono.just(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/ticket.html",
            // 슬래시와 점
            "//ticket.html", "///ticket.html", "/ticket.html/", "/ticket.html//", "/./ticket.html", "/ticket.html/.",
            "/css/../ticket.html", "/x/../ticket.html", "/%2e/ticket.html", "/css/%2e%2e/ticket.html",
            // 인코딩, 중복 인코딩
            "/%74icket.html", "/ticket%2ehtml", "/%2574icket.html", "/ticket%252ehtml", "/%2fticket.html", "/%252fticket.html",
            "/ticket.html%2f", "/ticket.html%20", "/ticket.html%00", "/ticket.html.",
            // 세미콜론 매개변수
            "/ticket.html;a=b", "/ticket.html;", "/;a=b/ticket.html", "/ticket.html%3ba=b",
            // 역슬래시
            "/\\ticket.html", "\\ticket.html", "/%5cticket.html", "/.\\ticket.html", "/css\\..\\ticket.html",
            "/css%5c..%5cticket.html", "/%255cticket.html",
            // 대소문자(Windows 파일 시스템은 구분하지 않는다)
            "/TICKET.HTML", "/Ticket.html", "//TICKET.html",
            // 화면 파일이 실제로 놓인 자리
            "/pages/ticket.html", "/../pages/ticket.html", "/%2e%2e/pages/ticket.html", "/..%2fpages/ticket.html",
            "/..\\pages\\ticket.html", "/%252e%252e/pages/ticket.html", "/static/ticket.html",
            // 전체 주소 형식의 요청 줄
            "http://localhost/ticket.html", "http://localhost//ticket.html"
    })
    void 토큰_없이는_주소를_어떻게_적어도_입장_화면이_열리지_않는다(String target) throws IOException {
        String get = send("GET", target);
        String head = send("HEAD", target);

        assertThat(get).startsWith("HTTP/1.1 ").doesNotStartWith("HTTP/1.1 200").doesNotContain(TICKET_PAGE_TEXT);
        assertThat(head).startsWith("HTTP/1.1 ").doesNotStartWith("HTTP/1.1 200");
    }

    @ParameterizedTest
    @CsvSource({"/ticket.html, 401", "/ticket.html?token=, 401", "/ticket.html?token=expired, 403"})
    void HEAD_요청도_GET과_같은_오류_화면으로_보낸다(String target, String page) throws IOException {
        for (String method : new String[]{"GET", "HEAD"}) {
            assertThat(send(method, target)).startsWith("HTTP/1.1 303")
                    .containsIgnoringCase("location: /error/" + page + ".html");
        }
    }

    @Test
    void 유효한_토큰이면_입장_화면이_열린다() throws IOException {
        assertThat(send("GET", "/ticket.html?token=valid")).startsWith("HTTP/1.1 200")
                .containsIgnoringCase("content-type: text/html").contains(TICKET_PAGE_TEXT);
        assertThat(send("HEAD", "/ticket.html?token=valid")).startsWith("HTTP/1.1 200")
                .doesNotContain(TICKET_PAGE_TEXT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/index.html", "/css/lineup.css", "/error/401.html", "/error/403.html", "/error/404.html", "/error/500.html"})
    void 나머지_화면은_토큰_없이_그대로_열린다(String target) throws IOException {
        assertThat(send("GET", target)).startsWith("HTTP/1.1 200");
    }

    private String send(String method, String target) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            String request = method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nAccept: text/html\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
