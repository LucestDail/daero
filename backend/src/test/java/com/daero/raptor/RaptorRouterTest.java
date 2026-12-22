package com.daero.raptor;

import com.daero.gtfs.GtfsLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RAPTOR 엔진 결정적 회귀 테스트 — 미니 GTFS로 Timetable을 빌드해
 * 알려진 소형 노선의 도착시각·환승·무경로가 기대대로인지 검증.
 *
 * <p>미니망: 버스 BR_001 (S1 08:00 → S2 08:05 → S3 08:10),
 * 지하철 RR_001 (S4 08:15 → S5 08:20 → S6 08:25), 환승 S3↔S4(90초, 좌표 ~11m 근접),
 * S7은 고립 정류장(무경로). 서비스 캘린더는 라우팅에서 필터하지 않으므로 날짜 독립적.
 */
class RaptorRouterTest {

    private Timetable tt;
    private RaptorRouter router;

    private static final int DEPART_0750 = 7 * 3600 + 50 * 60; // 07:50

    @BeforeEach
    void setup() throws Exception {
        String mini = Paths.get(getClass().getResource("/mini-gtfs").toURI()).toString();
        GtfsLoader loader = new GtfsLoader(mini, "");
        loader.loadOnStartup();
        TimetableBuilder builder = new TimetableBuilder(loader, "");
        builder.build();
        tt = builder.getTimetable();
        router = new RaptorRouter(builder);
    }

    private int idx(String stopId) {
        Integer i = tt.stopIndex.get(stopId);
        assertThat(i).as("정류장 %s 인덱스", stopId).isNotNull();
        return i;
    }

    @Test
    void 직행_버스경로_도착시각과_무환승() {
        RaptorRouter.Result r = router.query(idx("S1"), idx("S3"), DEPART_0750);
        assertThat(r.found()).isTrue();
        assertThat(r.arrivalSec()).isEqualTo(8 * 3600 + 10 * 60); // 08:10
        assertThat(r.transfers()).isEqualTo(0);
    }

    @Test
    void 버스_환승_지하철_경로() {
        // S1 → (버스) → S3 → (환승 90초) → S4 → (지하철) → S6, 08:25 도착, 환승 1회
        RaptorRouter.Result r = router.query(idx("S1"), idx("S6"), DEPART_0750);
        assertThat(r.found()).isTrue();
        assertThat(r.arrivalSec()).isEqualTo(8 * 3600 + 25 * 60); // 08:25
        assertThat(r.transfers()).isEqualTo(1);
        assertThat(r.legs()).isNotEmpty();
    }

    /** mini-alt: S1→S3 에 7007(08:00·08:30 출발, 10분)과 9000(08:05 출발, 15분) 두 노선이 있어요. */
    private RaptorRouter altRouter(Timetable[] out) throws Exception {
        String alt = Paths.get(getClass().getResource("/mini-alt").toURI()).toString();
        GtfsLoader loader = new GtfsLoader(alt, "");
        loader.loadOnStartup();
        TimetableBuilder builder = new TimetableBuilder(loader, "");
        builder.build();
        out[0] = builder.getTimetable();
        return new RaptorRouter(builder);
    }

    @Test
    void 노선을_빼면_다른_노선으로_찾는다() throws Exception {
        Timetable[] t = new Timetable[1];
        RaptorRouter r = altRouter(t);
        int[] src = {t[0].stopIndex.get("S1")}, dst = {t[0].stopIndex.get("S3")}, zero = {0};
        List<RaptorRouter.Result> best = r.journeys(src, zero, dst, zero, DEPART_0750, false, Timetable.DAY_WEEKDAY);
        assertThat(best).isNotEmpty();
        assertThat(best.get(0).legs().get(0).routeName()).isEqualTo("7007");
        assertThat(best.get(0).arrivalSec()).isEqualTo(8 * 3600 + 10 * 60);

        List<RaptorRouter.Result> alt = r.journeys(src, zero, dst, zero, DEPART_0750, false, Timetable.DAY_WEEKDAY,
                RaptorRouter.Avoid.NONE.withRoute("7007"));
        assertThat(alt).isNotEmpty();
        assertThat(alt.get(0).legs()).noneMatch(l -> "7007".equals(l.routeName()));
        assertThat(alt.get(0).arrivalSec()).isEqualTo(8 * 3600 + 20 * 60); // 9000 이 08:20 도착
    }

    @Test
    void 막은_운행은_건너뛰고_다음_운행을_탄다() throws Exception {
        Timetable[] t = new Timetable[1];
        RaptorRouter r = altRouter(t);
        int[] src = {t[0].stopIndex.get("S1")}, dst = {t[0].stopIndex.get("S3")}, zero = {0};
        RaptorRouter.Leg first = r.journeys(src, zero, dst, zero, DEPART_0750, false, Timetable.DAY_WEEKDAY).get(0).legs().get(0);
        assertThat(first.pattern()).isNotNegative();
        assertThat(first.depSec()).isEqualTo(8 * 3600);

        // 08:00 7007 운행을 막으면(그날 없는 열차 같은 경우) 9000(08:20 도착)이 7007 다음 운행(08:40)보다 먼저예요
        RaptorRouter.Avoid avoid = RaptorRouter.Avoid.NONE.withTrips(List.of(RaptorRouter.tripKey(first.pattern(), first.trip())));
        List<RaptorRouter.Result> js = r.journeys(src, zero, dst, zero, DEPART_0750, false, Timetable.DAY_WEEKDAY, avoid);
        assertThat(js).isNotEmpty();
        assertThat(js.get(0).arrivalSec()).isEqualTo(8 * 3600 + 20 * 60);
        assertThat(js.get(0).legs()).noneMatch(l -> l.pattern() == first.pattern() && l.trip() == first.trip());

        // 9000 도 빼면 7007 의 다음 운행(08:30 출발)을 타요
        List<RaptorRouter.Result> later = r.journeys(src, zero, dst, zero, DEPART_0750, false, Timetable.DAY_WEEKDAY,
                avoid.withRoute("9000"));
        assertThat(later.get(0).legs().get(0).depSec()).isEqualTo(8 * 3600 + 30 * 60);
    }

    @Test
    void 고립_정류장은_무경로() {
        RaptorRouter.Result r = router.query(idx("S1"), idx("S7"), DEPART_0750);
        assertThat(r.found()).isFalse();
    }

    @Test
    void 요일별_도시철도_운행을_가려_탄다() throws Exception {
        // 덧붙인 GTFS: 지하철 T_SUB_1(08:15)은 평일만, 토요일엔 T_SUB_SAT1(08:35), 휴일 지하철은 없음
        String mini = Paths.get(getClass().getResource("/mini-gtfs").toURI()).toString();
        String overlay = Paths.get(getClass().getResource("/mini-overlay").toURI()).toString();
        GtfsLoader loader = new GtfsLoader(mini, "", overlay);
        loader.loadOnStartup();
        TimetableBuilder builder = new TimetableBuilder(loader, "");
        builder.build();
        Timetable t = builder.getTimetable();
        RaptorRouter r = new RaptorRouter(builder);
        int[] src = {t.stopIndex.get("S1")}, dst = {t.stopIndex.get("S6")}, z = {0};

        assertThat(t.hasDayTypes()).isTrue();
        assertThat(r.query(src, z, dst, z, DEPART_0750, Timetable.DAY_WEEKDAY).arrivalSec()).isEqualTo(8 * 3600 + 25 * 60);
        assertThat(r.query(src, z, dst, z, DEPART_0750, Timetable.DAY_SATURDAY).arrivalSec()).isEqualTo(8 * 3600 + 45 * 60);
        assertThat(r.query(src, z, dst, z, DEPART_0750, Timetable.DAY_HOLIDAY).found()).isFalse();
        // 버스(모든 요일)는 휴일에도 탄다
        assertThat(r.query(src, z, new int[]{t.stopIndex.get("S3")}, z, DEPART_0750, Timetable.DAY_HOLIDAY).found()).isTrue();
    }

    @Test
    void 운행별_요일로_버스_주말_감회를_가린다() throws Exception {
        // 버스 T_BUS_1 을 월~토만 다니게(휴일 감회) 바꿔도 패턴은 그대로이고, 휴일엔 그 운행을 타지 않는다
        String mini = Paths.get(getClass().getResource("/mini-gtfs").toURI()).toString();
        String bus = Paths.get(getClass().getResource("/mini-overlay-bus").toURI()).toString();
        GtfsLoader loader = new GtfsLoader(mini, "", bus);
        loader.loadOnStartup();
        TimetableBuilder builder = new TimetableBuilder(loader, "");
        builder.build();
        Timetable t = builder.getTimetable();
        RaptorRouter r = new RaptorRouter(builder);
        int[] src = {t.stopIndex.get("S1")}, dst = {t.stopIndex.get("S3")}, z = {0};
        assertThat(t.nPatterns).isEqualTo(tt.nPatterns);
        assertThat(r.query(src, z, dst, z, DEPART_0750, Timetable.DAY_SATURDAY).found()).isTrue();
        assertThat(r.query(src, z, dst, z, DEPART_0750, Timetable.DAY_HOLIDAY).found()).isFalse();
    }

    @Test
    void 스냅샷은_운행일을_지키고_옛_판도_읽는다() throws Exception {
        String mini = Paths.get(getClass().getResource("/mini-gtfs").toURI()).toString();
        String overlay = Paths.get(getClass().getResource("/mini-overlay").toURI()).toString();
        GtfsLoader loader = new GtfsLoader(mini, "", overlay);
        loader.loadOnStartup();
        TimetableBuilder builder = new TimetableBuilder(loader, "");
        builder.build();
        java.nio.file.Path bin = java.nio.file.Files.createTempFile("daero-tt", ".bin");
        try {
            TimetableIO.save(builder.getTimetable(), bin);
            Timetable back = TimetableIO.load(bin);
            assertThat(back.patternDays).containsExactly(builder.getTimetable().patternDays);
            assertThat(back.tripDays).containsExactly(builder.getTimetable().tripDays);
            assertThat(back.hasDayTypes()).isTrue();
        } finally {
            java.nio.file.Files.deleteIfExists(bin);
        }
    }

    @Test
    void 막차_이후_출발은_무경로() {
        // 09:00 출발 — 모든 trip(08:25까지)이 지난 뒤라 경로 없음
        RaptorRouter.Result r = router.query(idx("S1"), idx("S3"), 9 * 3600);
        assertThat(r.found()).isFalse();
    }
}
