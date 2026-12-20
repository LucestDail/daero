package com.daero.web;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 Tomcat 으로 띄워, 스프링까지 오지 않는 오류(인코딩 안 한 한글 쿼리)도 JSON 400 인지 본다.
 * MockMvc 는 Tomcat 요청줄 파서를 거치지 않아 여기서는 소켓으로 날 바이트를 보낸다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RawRequestTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry reg) throws Exception {
        String mini = Paths.get(RawRequestTest.class.getResource("/mini-gtfs").toURI()).toString();
        reg.add("daero.gtfs.path", () -> mini);
        reg.add("daero.timetable.bin", () -> "");
    }

    @LocalServerPort
    int port;

    private String raw(byte[] requestLine) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            OutputStream o = s.getOutputStream();
            o.write(requestLine);
            o.write("\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            o.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            return buf.toString(StandardCharsets.UTF_8);
        }
    }

    @Test
    void 인코딩_안한_한글_쿼리도_JSON_400() throws Exception {
        String res = raw("GET /api/plan/search?q=서울역 HTTP/1.1".getBytes(StandardCharsets.UTF_8));
        assertThat(res).startsWith("HTTP/1.1 400");
        assertThat(res).containsIgnoringCase("content-type: application/json");
        assertThat(res).contains("\"error\":\"bad_request\"").contains("\"message\"");
    }

    @Test
    void 인코딩한_쿼리는_정상() throws Exception {
        String res = raw("GET /api/plan/search?q=%EC%A0%95%EB%A5%98%EC%9E%A5 HTTP/1.1".getBytes(StandardCharsets.US_ASCII));
        assertThat(res).startsWith("HTTP/1.1 200");
        assertThat(res).contains("A정류장");
    }
}
