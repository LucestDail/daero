package com.daero.client;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 경로 응답의 첫 버스 leg 에 실시간 도착(realtimeMin 등)을 붙인다.
 *
 * <p>전에는 요청마다 CompletableFuture.supplyAsync 로 공용 풀에 맡겨, 2코어에서 요청마다 새 스레드가 생기고
 * 0.9초 뒤에도 TAGO 를 5초까지 기다렸다. 지금은
 * <ul>
 *   <li>크기 제한 스레드 풀(기본 4개, 대기열 32)에서만 조회한다. 꽉 차면 그 요청은 실시간 없이 나간다.</li>
 *   <li>원본별 차단기: 연속 5번 실패하면 60초 동안 부르지 않는다.</li>
 *   <li>요청 시각이 지금 ±30분 안일 때만 붙인다. 미래·과거 조회에 "지금" 도착 정보를 붙이지 않는다.</li>
 *   <li>성공·버스 없음·정류장 모름·실패·늦음·거절 수를 세어 /api/gtfs/stats 의 realtime 에 내보낸다.</li>
 * </ul>
 * 설정: daero.realtime.threads / queue / wait-ms / window-min / breaker-failures / breaker-open-ms.
 */
@Slf4j
@Component
public class RealtimeEnricher {

    public static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final TagoStopIndex stops;
    private final TagoClient tago;
    private final SeoulBusClient seoul;
    private final long waitMs;
    private final long windowSec;
    private final ThreadPoolExecutor pool;
    private final CircuitBreaker tagoBreaker;
    private final CircuitBreaker seoulBreaker;

    private final LongAdder attempts = new LongAdder();     // 원본 조회를 맡긴 수
    private final LongAdder ok = new LongAdder();           // 도착 정보 받음
    private final LongAdder noArrivals = new LongAdder();   // 정상 응답, 버스 없음
    private final LongAdder notFound = new LongAdder();     // 정상 응답, 정류장 모름
    private final LongAdder failed = new LongAdder();       // 시간초과·HTTP·키·한도·파싱 실패
    private final LongAdder attached = new LongAdder();     // 응답에 실제로 붙인 수(노선 일치)
    private final LongAdder late = new LongAdder();         // 기다림(wait-ms) 넘김 → 실시간 없이 응답
    private final LongAdder rejected = new LongAdder();     // 풀·대기열 가득 → 생략
    private final LongAdder breakerSkipped = new LongAdder(); // 차단기 열림 → 생략
    private final LongAdder outsideWindow = new LongAdder();  // 요청 시각이 지금 근처가 아님 → 생략

    public RealtimeEnricher(TagoStopIndex stops, TagoClient tago, SeoulBusClient seoul,
                            @Value("${daero.realtime.threads:4}") int threads,
                            @Value("${daero.realtime.queue:32}") int queue,
                            @Value("${daero.realtime.wait-ms:1500}") long waitMs,
                            @Value("${daero.realtime.window-min:30}") int windowMin,
                            @Value("${daero.realtime.breaker-failures:5}") int breakerFailures,
                            @Value("${daero.realtime.breaker-open-ms:60000}") long breakerOpenMs) {
        this.stops = stops;
        this.tago = tago;
        this.seoul = seoul;
        this.waitMs = waitMs;
        this.windowSec = windowMin * 60L;
        int n = Math.max(1, threads);
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(n, n, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(Math.max(1, queue)), r -> {
            Thread t = new Thread(r, "realtime-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        this.pool.allowCoreThreadTimeOut(true);
        this.tagoBreaker = new CircuitBreaker("tago", breakerFailures, breakerOpenMs);
        this.seoulBreaker = new CircuitBreaker("seoul", breakerFailures, breakerOpenMs);
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /** 실시간을 붙일 수 있는 설정인지(키·정류장 CSV). */
    public boolean isEnabled() {
        return stops.isLoaded() && (tago.isEnabled() || seoul.isEnabled());
    }

    /**
     * 요청한 출발 시각(date 의 자정 기준 departSec, 24시 넘김 허용)이 지금(now)에서 window 초 안인지.
     * 날짜까지 보므로 자정 근처(23:50 요청 ↔ 00:10 현재)도 맞게 판단한다.
     */
    static boolean nearNow(LocalDate date, int departSec, ZonedDateTime now, long windowSec) {
        ZonedDateTime req = date.atStartOfDay(KST).plusSeconds(departSec);
        return Math.abs(Duration.between(now, req).getSeconds()) <= windowSec;
    }

    public boolean nearNow(LocalDate date, int departSec) {
        return nearNow(date, departSec, ZonedDateTime.now(KST), windowSec);
    }

    /**
     * 첫 대중교통 leg 가 버스면 승차 정류장의 실시간 도착을 찾아 해당 노선 ETA 를 그 leg 맵에 붙인다.
     * 서울(도시코드 11)은 서울시 API(arsId), 그 외는 TAGO(nodeId). wait-ms 안에 못 받으면 생략한다
     * (조회는 풀에서 끝까지 돌아 캐시를 채우므로 다음 요청은 빠르다).
     *
     * @return 실시간을 붙였으면 true
     */
    public boolean enrich(List<Map<String, Object>> legs, LocalDate date, int departSec) {
        if (!isEnabled()) return false;
        Map<String, Object> leg = firstBusLeg(legs);
        if (leg == null) return false;
        if (!nearNow(date, departSec)) { outsideWindow.increment(); return false; }
        Object fl = leg.get("fromLat"), fo = leg.get("fromLon");
        if (fl == null || fo == null) return false;
        String[] tn = stops.nearest(((Number) fl).doubleValue(), ((Number) fo).doubleValue(), 60);
        if (tn == null) return false;                  // 근처 정류장 없음
        String nodeId = tn[0], cityCode = tn[1], arsId = tn[2];
        boolean isSeoul = "11".equals(cityCode);
        if (isSeoul ? !seoul.isEnabled() : !tago.isEnabled()) return false;
        CircuitBreaker breaker = isSeoul ? seoulBreaker : tagoBreaker;
        if (!breaker.allow()) { breakerSkipped.increment(); return false; }

        Future<RealtimeLookup> f;
        try {
            f = pool.submit(() -> fetch(breaker, isSeoul, arsId, cityCode, nodeId));
            attempts.increment();
        } catch (RejectedExecutionException e) {
            rejected.increment();
            breaker.release(); // 시험 호출 자리를 쥐고 있지 않게 풀어 준다(원본 실패가 아님)
            return false;
        }
        RealtimeLookup r;
        try {
            r = f.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            late.increment();
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
        String routeNo = String.valueOf(leg.getOrDefault("route", ""));
        for (BusArrival a : r.arrivals()) {
            if (a.routeNo().equals(routeNo)) {
                leg.put("realtimeMin", a.etaMin());
                leg.put("realtimeSec", a.etaSec());
                leg.put("realtimeStopsLeft", a.stopsLeft());
                attached.increment();
                return true;
            }
        }
        return false;
    }

    /** 풀 스레드에서 원본 조회 + 결과 집계. 기다리던 요청이 먼저 떠나도 여기서 끝까지 센다. */
    private RealtimeLookup fetch(CircuitBreaker breaker, boolean isSeoul, String arsId, String cityCode, String nodeId) {
        RealtimeLookup r;
        try {
            r = isSeoul ? seoul.lookup(arsId) : tago.lookup(cityCode, nodeId);
        } catch (RuntimeException e) {
            r = RealtimeLookup.error(null, e.getMessage());
        }
        switch (r.status()) {
            case OK -> ok.increment();
            case NO_ARRIVALS -> noArrivals.increment();
            case NOT_FOUND -> notFound.increment();
            case ERROR -> failed.increment();
            default -> { }
        }
        if (r.status() != RealtimeLookup.Status.ERROR) breaker.success();
        else if (breaker.failure()) log.warn("[realtime] {} 연속 실패 → 차단기 열림(잠시 조회 생략)", breaker.name());
        return r;
    }

    /** 요청 시각이 지금 근처가 아니라 붙이지 않은 경우를 센다(컨트롤러가 복사 전에 미리 거른 경우). */
    public void countOutsideWindow() {
        outsideWindow.increment();
    }

    /** 접근 도보를 건너뛴 첫 대중교통 leg. 그게 버스가 아니면(지하철 등) null. */
    public static Map<String, Object> firstBusLeg(List<Map<String, Object>> legs) {
        for (Map<String, Object> leg : legs) {
            Object mode = leg.get("mode");
            if ("WALK".equals(mode)) continue;
            return "BUS".equals(mode) ? leg : null;
        }
        return null;
    }

    /** /api/gtfs/stats 용 집계(기동 이후 누적). */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", isEnabled());
        m.put("attempts", attempts.sum());
        m.put("ok", ok.sum());
        m.put("noArrivals", noArrivals.sum());
        m.put("notFound", notFound.sum());
        m.put("failed", failed.sum());
        m.put("attached", attached.sum());
        m.put("late", late.sum());
        m.put("rejected", rejected.sum());
        m.put("breakerSkipped", breakerSkipped.sum());
        m.put("outsideWindow", outsideWindow.sum());
        m.put("tagoBreakerOpen", tagoBreaker.isOpen());
        m.put("seoulBreakerOpen", seoulBreaker.isOpen());
        m.put("breakerOpens", tagoBreaker.opens() + seoulBreaker.opens());
        m.put("poolActive", pool.getActiveCount());
        m.put("poolQueued", pool.getQueue().size());
        return m;
    }
}
