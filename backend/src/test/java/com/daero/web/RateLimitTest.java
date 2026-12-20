package com.daero.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 레이트리밋 필터 검증 — capacity=3, refill=0(테스트 창 내 무회복)으로 띄워
 * 같은 IP의 연속 요청이 상한 초과 시 429가 나는지 확인.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RateLimitTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry reg) throws Exception {
        String mini = Paths.get(RateLimitTest.class.getResource("/mini-gtfs").toURI()).toString();
        reg.add("daero.gtfs.path", () -> mini);
        reg.add("daero.timetable.bin", () -> "");
        reg.add("daero.ratelimit.enabled", () -> "true");
        reg.add("daero.ratelimit.capacity", () -> "3");
        reg.add("daero.ratelimit.refill-per-sec", () -> "0");
    }

    @Autowired
    MockMvc mvc;

    @Test
    void X_Forwarded_For를_바꿔도_한도를_피하지_못한다() throws Exception {
        // 프록시 뒤라면 nginx 가 X-Real-IP 를 덮어쓰므로 같은 클라이언트는 같은 X-Real-IP 다
        int limited = 0;
        for (int i = 0; i < 6; i++) {
            int status = mvc.perform(get("/api/gtfs/stats")
                            .header("X-Real-IP", "203.0.113.7")
                            .header("X-Forwarded-For", "198.51.100." + i + ", 203.0.113.7"))
                    .andReturn().getResponse().getStatus();
            if (status == 429) limited++;
        }
        assertThat(limited).isEqualTo(3);
    }

    @Test
    void 프록시가_준_X_Real_IP별로_따로_센다() throws Exception {
        for (int i = 0; i < 3; i++)
            assertThat(mvc.perform(get("/api/gtfs/stats").header("X-Real-IP", "203.0.113.20"))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mvc.perform(get("/api/gtfs/stats").header("X-Real-IP", "203.0.113.20"))
                .andReturn().getResponse().getStatus()).isEqualTo(429);
        assertThat(mvc.perform(get("/api/gtfs/stats").header("X-Real-IP", "203.0.113.21"))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void 바깥에서_바로_온_요청의_X_Real_IP는_믿지_않는다() {
        MockHttpServletRequest direct = new MockHttpServletRequest();
        direct.setRemoteAddr("198.51.100.9");
        direct.addHeader("X-Real-IP", "1.2.3.4");
        assertThat(RateLimitFilter.clientIp(direct)).isEqualTo("198.51.100.9");

        MockHttpServletRequest viaNginx = new MockHttpServletRequest();
        viaNginx.setRemoteAddr("127.0.0.1");
        viaNginx.addHeader("X-Real-IP", "1.2.3.4");
        viaNginx.addHeader("X-Forwarded-For", "9.9.9.9, 1.2.3.4");
        assertThat(RateLimitFilter.clientIp(viaNginx)).isEqualTo("1.2.3.4");

        MockHttpServletRequest noHeader = new MockHttpServletRequest();
        noHeader.setRemoteAddr("127.0.0.1");
        noHeader.addHeader("X-Forwarded-For", "9.9.9.9");
        assertThat(RateLimitFilter.clientIp(noHeader)).isEqualTo("127.0.0.1");
    }

    @Test
    void 상한_초과요청은_429() throws Exception {
        int ok = 0, limited = 0;
        for (int i = 0; i < 8; i++) {
            int status = mvc.perform(get("/api/gtfs/stats").header("X-Real-IP", "203.0.113.30"))
                    .andReturn().getResponse().getStatus();
            if (status == 200) ok++;
            else if (status == 429) limited++;
        }
        // capacity 3 → 처음 3건 통과, 이후 429
        assertThat(ok).isEqualTo(3);
        assertThat(limited).isEqualTo(5);
    }
}
