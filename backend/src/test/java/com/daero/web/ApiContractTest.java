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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 계약 통합 테스트 — 미니 GTFS로 실제 컨텍스트를 띄워(ApplicationReady 빌드 포함)
 * 엔드포인트 상태코드·응답 필드를 검증. 운영 GTFS/스냅샷은 절대 건드리지 않는다
 * (daero.gtfs.path=미니, daero.timetable.bin= 을 동적 주입).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApiContractTest {

    @DynamicPropertySource
    static void miniGtfsProps(DynamicPropertyRegistry reg) throws Exception {
        String mini = Paths.get(ApiContractTest.class.getResource("/mini-gtfs").toURI()).toString();
        reg.add("daero.gtfs.path", () -> mini);
        reg.add("daero.timetable.bin", () -> "");
    }

    @Autowired
    MockMvc mvc;

    @Test
    void stats_는_로드된_정류장수를_반환() throws Exception {
        mvc.perform(get("/api/gtfs/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loaded").value(true))
                .andExpect(jsonPath("$.stops").value(7));
    }

    @Test
    void search_는_이름부분일치_정류장을_반환() throws Exception {
        mvc.perform(get("/api/plan/search").param("q", "역"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$[0].stopId").exists())
                .andExpect(jsonPath("$[0].name").exists())
                .andExpect(jsonPath("$[0].lat").exists());
    }

    @Test
    void coords_는_좌표간_경로를_찾는다() throws Exception {
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "37.5000").param("fromLon", "127.0000")
                        .param("toLat", "37.5400").param("toLon", "127.0000")
                        .param("time", "07:50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.options").isArray())
                .andExpect(jsonPath("$.queryMs").exists());
    }

    @Test
    void 필수파라미터_누락시_400_JSON() throws Exception {
        mvc.perform(get("/api/plan/coords"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("missing_parameter"));
    }

    @Test
    void 좌표_형식오류시_400() throws Exception {
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "abc").param("fromLon", "127.0")
                        .param("toLat", "37.5").param("toLon", "127.0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_parameter"));
    }

    @Test
    void 좌표_범위초과시_400() throws Exception {
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "999").param("fromLon", "127.0")
                        .param("toLat", "37.5").param("toLon", "127.0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_input"));
    }

    @Test
    void 잘못된_시각형식시_400() throws Exception {
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "37.5000").param("fromLon", "127.0000")
                        .param("toLat", "37.5400").param("toLon", "127.0000")
                        .param("time", "빠른시각"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_input"));
    }

    @Test
    void 빈검색어시_400() throws Exception {
        mvc.perform(get("/api/plan/search").param("q", "  "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_input"));
    }

    @Test
    void 없는_주소는_500이_아니라_404_JSON() throws Exception {
        mvc.perform(get("/api/mcp"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void 이미지를_기대하는_파비콘_요청도_404() throws Exception {
        // 브라우저는 Accept: image/* 로 묻는다 — 오류 본문(JSON)이 협상에 실패해 406/500 으로 번지면 안 된다
        mvc.perform(get("/favicon.ico").accept("image/avif", "image/webp"))
                .andExpect(status().isNotFound());
    }

    @Test
    void GET_외_메서드는_405() throws Exception {
        mvc.perform(post("/api/plan/search").param("q", "역"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error").value("method_not_allowed"));
    }

    @Test
    void 없는_정류장ID도_message를_준다() throws Exception {
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "NOPE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("unknown stopId"))
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void 근처_정류장이_없으면_message를_준다() throws Exception {
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "33.0").param("fromLon", "124.0")
                        .param("toLat", "37.54").param("toLon", "127.0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("no nearby stops"))
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.srcStops").value(0));
    }

    @Test
    void 정류장_검색은_이름이_같은_역을_먼저() throws Exception {
        // "Y" → "Y역"(지하철역, 이름 = 검색어+역)이 맨 앞
        mvc.perform(get("/api/plan/search").param("q", "Y"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Y역"));
        // "정류장" → 이름이 정확히 같은 것은 없고 모두 버스 정류장 → 짧은 이름 먼저(외딴정류장은 뒤로)
        mvc.perform(get("/api/plan/search").param("q", "정류장").param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[*].name", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("외딴정류장"))));
    }

    @Test
    void 같은_좌표질의는_캐시에서_답한다() throws Exception {
        // 소수 5자리 차이(≈1m)는 같은 키
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "37.50001").param("fromLon", "127.0000")
                        .param("toLat", "37.5400").param("toLon", "127.0000")
                        .param("time", "07:40").param("alternatives", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").doesNotExist());
        mvc.perform(get("/api/plan/coords")
                        .param("fromLat", "37.50002").param("fromLon", "127.0000")
                        .param("toLat", "37.5400").param("toLon", "127.0000")
                        .param("time", "07:40").param("alternatives", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.found").value(true));
    }

    @Test
    void stats에_실시간과_캐시_집계가_있다() throws Exception {
        mvc.perform(get("/api/gtfs/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.realtime.enabled").value(false))
                .andExpect(jsonPath("$.realtime.failed").exists())
                .andExpect(jsonPath("$.planCache.hits").exists());
    }

    @Test
    void 클라이언트_끊김은_오류로_세지_않는다() {
        Exception abort = new RuntimeException(new java.io.IOException("Broken pipe"));
        org.assertj.core.api.Assertions.assertThat(ApiExceptionHandler.isClientAbort(abort)).isTrue();
        org.assertj.core.api.Assertions.assertThat(new ApiExceptionHandler().generic(abort)).isNull();
        org.assertj.core.api.Assertions.assertThat(ApiExceptionHandler.isClientAbort(new IllegalStateException("x"))).isFalse();
    }

    @Test
    void date_를_주면_그날_요일을_알려_준다() throws Exception {
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("time", "07:50").param("date", "2026-12-25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value("2026-12-25"))
                .andExpect(jsonPath("$.dayType").value("holiday"))
                .andExpect(jsonPath("$.day").value("기독탄신일"))
                .andExpect(jsonPath("$.legs[0].fromStopId").value("S1"));
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("time", "07:50").param("date", "20261222"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dayType").value("weekday"))
                .andExpect(jsonPath("$.timetableNote").doesNotExist());
    }

    @Test
    void 잘못된_date_는_400() throws Exception {
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("date", "12월25일"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S3").param("date", "2031-01-01"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 그날_없는_열차가_든_추천은_확인된_대안과_바꾼다() {
        java.util.List<java.util.Map<String, Object>> opts = new java.util.ArrayList<>();
        java.util.Map<String, Object> a = new java.util.LinkedHashMap<>(java.util.Map.of("tag", "추천",
                "legs", java.util.List.of(java.util.Map.of("mode", "RAIL", "trainCheck", "그날 이 시각 열차가 없어요"))));
        java.util.Map<String, Object> b = new java.util.LinkedHashMap<>(java.util.Map.of("tag", "환승 최소",
                "legs", java.util.List.of(java.util.Map.of("mode", "RAIL", "trainNo", "13"))));
        opts.add(a); opts.add(b);
        PlanController.demoteNotRunning(opts);
        org.assertj.core.api.Assertions.assertThat(opts.get(0)).isSameAs(b);
        org.assertj.core.api.Assertions.assertThat(opts.get(0).get("tag")).isEqualTo("추천");
        org.assertj.core.api.Assertions.assertThat(opts.get(1).get("tag")).isEqualTo("대안");
    }

    @Test
    void 첫_차를_오래_기다려야_하면_걷기를_추천한다() throws Exception {
        // S1→S6 은 4.4km. 06:00 에는 첫 버스가 08:00 이라 2시간을 기다려요 → 걸어서 62분이 더 빨라요
        mvc.perform(get("/api/plan").param("fromStop", "S1").param("toStop", "S6").param("time", "06:00").param("alternatives", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.options[0].tag").value("추천"))
                .andExpect(jsonPath("$.options[0].legs[0].mode").value("WALK"))
                .andExpect(jsonPath("$.options[0].durationMin").value(62));
    }
}
