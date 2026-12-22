package com.daero.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Paths;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 대안 채우기 — mini-alt: S1→S3 에 7007(08:00, 10분)과 9000(08:05, 15분) 두 노선이 있어요.
 * 파레토 경로는 7007 하나라, 대안을 더 달라고 하면 7007 을 빼고 다시 찾아 9000 을 «다른 노선»으로 붙여요.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AlternativesApiTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry reg) throws Exception {
        String alt = Paths.get(AlternativesApiTest.class.getResource("/mini-alt").toURI()).toString();
        reg.add("daero.gtfs.path", () -> alt);
        reg.add("daero.timetable.bin", () -> "");
    }

    @Autowired
    MockMvc mvc;

    @Test
    void 대안이_모자라면_쓴_노선을_빼고_더_찾아_채운다() throws Exception {
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("time", "07:50").param("alternatives", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.options[0].tag").value("추천"))
                .andExpect(jsonPath("$.options[0].legs[0].route").value("7007"))
                .andExpect(jsonPath("$.options", hasSize(3)))
                .andExpect(jsonPath("$.options[*].tag", hasItem("다른 노선")))
                .andExpect(jsonPath("$.options[?(@.tag == '다른 노선')].legs[0].route", hasItem("9000")));
    }

    @Test
    void 대안을_안_달라면_더_찾지_않는다() throws Exception {
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("time", "07:50").param("alternatives", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.options", hasSize(1)));
    }
}
