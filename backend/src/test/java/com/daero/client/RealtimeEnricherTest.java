package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 실시간 부착 — 지금 근처일 때만, 노선 일치 시 부착, 연속 실패 시 차단기, 집계. 원본은 가짜로 바꾼다. */
class RealtimeEnricherTest {

    /** 어디서 찾든 부산(21) 정류장 하나를 주는 가짜 인덱스. */
    static class FakeStops extends TagoStopIndex {
        final String city;
        FakeStops(String city) { super(""); this.city = city; }
        @Override public boolean isLoaded() { return true; }
        @Override public String[] nearest(double lat, double lon, double r) { return new String[]{"BSB1", city, "02005"}; }
    }

    static class FakeTago extends TagoClient {
        final AtomicInteger calls = new AtomicInteger();
        volatile RealtimeLookup next = RealtimeLookup.of(List.of(new BusArrival("26", "일반", 2, 180)), "00");
        FakeTago() { super("dummy", new ObjectMapper()); }
        @Override public RealtimeLookup lookup(String cityCode, String nodeId) { calls.incrementAndGet(); return next; }
    }

    static class FakeSeoul extends SeoulBusClient {
        String lastArs;
        FakeSeoul() { super("dummy", new ObjectMapper()); }
        @Override public RealtimeLookup lookup(String arsId) {
            lastArs = arsId;
            return RealtimeLookup.of(List.of(new BusArrival("402", "간선", 1, 60)), "0");
        }
    }

    private RealtimeEnricher enricher;

    @AfterEach
    void tearDown() {
        if (enricher != null) enricher.shutdown();
    }

    private static List<Map<String, Object>> legs(String route) {
        List<Map<String, Object>> legs = new ArrayList<>();
        Map<String, Object> walk = new LinkedHashMap<>();
        walk.put("mode", "WALK");
        legs.add(walk);
        Map<String, Object> bus = new LinkedHashMap<>();
        bus.put("mode", "BUS");
        bus.put("route", route);
        bus.put("fromLat", 35.1);
        bus.put("fromLon", 129.0);
        legs.add(bus);
        return legs;
    }

    private static int nowSec() {
        return LocalTime.now(RealtimeEnricher.KST).toSecondOfDay();
    }

    private static LocalDate today() {
        return LocalDate.now(RealtimeEnricher.KST);
    }

    @Test
    void 지금_근처인지_자정을_넘어도_맞게_판단() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 21, 0, 10, 0, 0, RealtimeEnricher.KST);
        LocalDate yesterday = LocalDate.of(2026, 12, 20);
        assertThat(RealtimeEnricher.nearNow(yesterday, 23 * 3600 + 50 * 60, now, 1800)).isTrue();  // 어제 23:50
        assertThat(RealtimeEnricher.nearNow(yesterday, 24 * 3600 + 30 * 60, now, 1800)).isTrue();  // 어제 기준 24:30
        assertThat(RealtimeEnricher.nearNow(now.toLocalDate(), 10 * 3600, now, 1800)).isFalse();   // 오늘 10:00
        assertThat(RealtimeEnricher.nearNow(now.toLocalDate(), 35 * 60, now, 1800)).isTrue();      // 00:35
        assertThat(RealtimeEnricher.nearNow(now.toLocalDate(), 41 * 60, now, 1800)).isFalse();     // 00:41
    }

    @Test
    void 노선이_맞으면_붙이고_미래_조회면_붙이지_않는다() {
        FakeTago tago = new FakeTago();
        enricher = new RealtimeEnricher(new FakeStops("21"), tago, new FakeSeoul(), 2, 4, 2000, 30, 5, 60_000);

        List<Map<String, Object>> now = legs("26");
        assertThat(enricher.enrich(now, today(), nowSec())).isTrue();
        assertThat(now.get(1)).containsEntry("realtimeMin", 3).containsEntry("realtimeStopsLeft", 2);

        List<Map<String, Object>> otherRoute = legs("99");
        assertThat(enricher.enrich(otherRoute, today(), nowSec())).isFalse();
        assertThat(otherRoute.get(1)).doesNotContainKey("realtimeMin");

        List<Map<String, Object>> future = legs("26");
        assertThat(enricher.enrich(future, today().plusDays(1), nowSec())).isFalse();
        assertThat(future.get(1)).doesNotContainKey("realtimeMin");

        Map<String, Object> st = enricher.stats();
        assertThat(st).containsEntry("attached", 1L).containsEntry("ok", 2L).containsEntry("outsideWindow", 1L);
    }

    @Test
    void 받아_둔_정류장_결과는_기다리지_않고_당겨서_붙인다() throws Exception {
        FakeTago tago = new FakeTago() {
            @Override public RealtimeLookup.Aged peek(String cityCode, String nodeId, long maxAgeMs) {
                return new RealtimeLookup.Aged(RealtimeLookup.of(List.of(new BusArrival("26", "일반", 2, 180)), "00"), 30_000);
            }
        };
        enricher = new RealtimeEnricher(new FakeStops("21"), tago, new FakeSeoul(), 2, 4, 2000, 30, 5, 60_000);
        List<Map<String, Object>> legs = legs("26");
        assertThat(enricher.enrich(legs, today(), nowSec())).isTrue();
        // 30초 전에 받은 «3분 뒤»는 지금 2분 30초 뒤예요
        assertThat(legs.get(1)).containsEntry("realtimeSec", 150).containsEntry("realtimeAgeSec", 30).containsEntry("realtimeMin", 3);
        // 15초 넘게 지난 결과라 뒤에서 한 번 새로 받아요
        for (int i = 0; i < 100 && tago.calls.get() == 0; i++) Thread.sleep(20);
        assertThat(tago.calls.get()).isEqualTo(1);
        assertThat(enricher.stats()).containsEntry("shared", 1L);
    }

    @Test
    void 서울은_서울_API에_0채운_arsId로() {
        FakeSeoul seoul = new FakeSeoul();
        enricher = new RealtimeEnricher(new FakeStops("11"), new FakeTago(), seoul, 2, 4, 2000, 30, 5, 60_000);
        List<Map<String, Object>> l = legs("402");
        assertThat(enricher.enrich(l, today(), nowSec())).isTrue();
        assertThat(seoul.lastArs).isEqualTo("02005");
    }

    @Test
    void 연속_실패하면_차단기가_열려_원본을_부르지_않는다() {
        FakeTago tago = new FakeTago();
        tago.next = RealtimeLookup.error(null, "HTTP 500");
        enricher = new RealtimeEnricher(new FakeStops("21"), tago, new FakeSeoul(), 2, 4, 2000, 30, 3, 60_000);
        for (int i = 0; i < 3; i++) assertThat(enricher.enrich(legs("26"), today(), nowSec())).isFalse();
        assertThat(tago.calls.get()).isEqualTo(3);
        for (int i = 0; i < 5; i++) enricher.enrich(legs("26"), today(), nowSec());
        assertThat(tago.calls.get()).isEqualTo(3);                 // 열린 동안 호출 없음
        Map<String, Object> st = enricher.stats();
        assertThat(st).containsEntry("failed", 3L).containsEntry("breakerSkipped", 5L)
                .containsEntry("tagoBreakerOpen", true).containsEntry("seoulBreakerOpen", false);
    }

    @Test
    void 버스가_아닌_첫_대중교통이면_조회하지_않는다() {
        FakeTago tago = new FakeTago();
        enricher = new RealtimeEnricher(new FakeStops("21"), tago, new FakeSeoul(), 2, 4, 2000, 30, 5, 60_000);
        List<Map<String, Object>> l = legs("26");
        l.get(1).put("mode", "SUBWAY");
        assertThat(enricher.enrich(l, today(), nowSec())).isFalse();
        assertThat(tago.calls.get()).isZero();
    }
}
