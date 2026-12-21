package com.daero.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 철도 구간의 그날 열차·운임 — TAGO 열차정보(출/도착지기반열차정보, {@code 1613000/TrainInfo}).
 *
 * <p>KTDB GTFS 의 철도역 ID 가 TAGO 역 ID 와 같아서({@code RS_TAGO_NAT010000} → {@code NAT010000}) 바로 부른다.
 * KTDB 시각표는 «평일 하루»라, 날짜를 넣어 받은 실제 열차와 출발 시각으로 맞춰 열차 번호·등급·어른 운임을 붙이고,
 * 그 시각 열차가 그날 없으면 알려 준다.
 * <ul>
 *   <li>(출발역, 도착역, 날짜)마다 6시간 캐시, 실패는 60초 동안 다시 부르지 않는다.</li>
 *   <li>크기 제한 풀(4개, 대기열 16)에서만 부르고, 경로 응답은 wait-ms(기본 3초)까지만 기다린다.
 *       못 받은 응답은 경로 캐시에 넣지 않아 다음 요청이 채운다(PlanController).</li>
 *   <li>연속 5번 실패하면 60초 쉰다(차단기).</li>
 * </ul>
 * 2026-12-21 옛 경로 {@code 1613000/TrainInfoService} 는 «서비스가 없거나 폐기됨»이에요.
 */
@Slf4j
@Component
public class RailFares {

    private static final String BASE = "http://apis.data.go.kr/1613000/TrainInfo/GetStrtpntAlocFndTrainInfo";
    private static final String UA = "Mozilla/5.0 (compatible; daero/1.0; +https://daero.duckdns.org)";
    private static final String PREFIX = "RS_TAGO_";
    private static final long TTL_MS = 6 * 3600_000L;
    private static final long FAIL_TTL_MS = 60_000L;
    private static final int MAX_CACHE = 5_000;
    /** KTDB 시각과 실제 열차 출발 시각이 이만큼 안이면 같은 열차로 본다 */
    static final int MATCH_SEC = 180;

    /** 그날 열차 하나. depSec·arrSec 는 조회 날짜 자정 기준 초(자정 넘으면 86400 이상). */
    public record Train(String no, String grade, int depSec, int arrSec, int fareKrw) {}

    private final String serviceKey;
    private final ObjectMapper om;
    private final long waitMs;
    private final ThreadPoolExecutor pool;
    private final CircuitBreaker breaker = new CircuitBreaker("train", 5, 60_000);
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final LongAdder calls = new LongAdder(), failed = new LongAdder(), matched = new LongAdder(), notRunning = new LongAdder();

    public RailFares(@Value("${tago.service-key:}") String serviceKey, ObjectMapper om,
                     @Value("${daero.rail-fare.wait-ms:3000}") long waitMs) {
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.om = om;
        this.waitMs = waitMs;
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(4, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), r -> {
            Thread t = new Thread(r, "railfare-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        this.pool.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    public boolean isEnabled() {
        return !serviceKey.isBlank();
    }

    /** KTDB 정류장 ID 가 TAGO 철도역이면 역 ID(NAT…), 아니면 null. */
    public static String stationId(String stopId) {
        return stopId != null && stopId.startsWith(PREFIX) ? stopId.substring(PREFIX.length()) : null;
    }

    private static String key(String dep, String arr, LocalDate date) {
        return dep + "|" + arr + "|" + date;
    }

    /**
     * 여러 구간을 한꺼번에 받아 둔다(캐시에 없는 것만, 동시에). wait-ms 가 지나면 기다리지 않고 돌아오고,
     * 못 받은 구간은 이번 응답에서 빠진다(받기는 풀에서 끝까지 해서 다음 응답은 빠르다).
     *
     * @param legs [출발역 NAT, 도착역 NAT, 날짜] 목록
     */
    public void prefetch(Collection<Object[]> legs) {
        if (!isEnabled() || legs.isEmpty()) return;
        long deadline = System.currentTimeMillis() + waitMs;
        List<Future<?>> fs = new ArrayList<>();
        for (Object[] l : legs) {
            String dep = (String) l[0], arr = (String) l[1];
            LocalDate date = (LocalDate) l[2];
            if (fresh(key(dep, arr, date)) != null) continue;
            if (!breaker.allow()) break;
            try {
                fs.add(pool.submit(() -> fetch(dep, arr, date)));
            } catch (RejectedExecutionException e) {
                breaker.release();
                break;
            }
        }
        for (Future<?> f : fs) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            try { f.get(left, TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
        }
    }

    /** 받아 둔 그날 열차 목록. 아직 없거나 실패했으면 null. */
    public List<Train> cached(String dep, String arr, LocalDate date) {
        Cached c = fresh(key(dep, arr, date));
        return c == null ? null : c.trains;
    }

    private Cached fresh(String k) {
        Cached c = cache.get(k);
        if (c == null) return null;
        long age = System.currentTimeMillis() - c.ts;
        return age < (c.trains == null ? FAIL_TTL_MS : TTL_MS) ? c : null;
    }

    private void fetch(String dep, String arr, LocalDate date) {
        calls.increment();
        List<Train> out = null;
        try {
            String d = date.toString().replace("-", "");
            String body = get(BASE + "?serviceKey=" + URLEncoder.encode(serviceKey, StandardCharsets.UTF_8)
                    + "&depPlaceId=" + dep + "&arrPlaceId=" + arr + "&depPlandTime=" + d
                    + "&numOfRows=300&pageNo=1&_type=json");
            out = parse(body, date);
            breaker.success();
        } catch (Exception e) {
            failed.increment();
            if (breaker.failure()) log.warn("[railfare] 연속 실패 → 차단기 열림: {}", e.getMessage());
            else log.info("[railfare] {}→{} {} 받기 실패: {}", dep, arr, date, e.getMessage());
        }
        cache.put(key(dep, arr, date), new Cached(System.currentTimeMillis(), out));
        if (cache.size() > MAX_CACHE) cache.clear();
    }

    /** 응답 → 열차 목록. resultCode 00 정상(열차 없으면 빈 목록), 그 밖은 예외. */
    List<Train> parse(String body, LocalDate date) throws Exception {
        JsonNode root = om.readTree(body);
        String code = root.path("response").path("header").path("resultCode").asText("");
        if ("03".equals(code)) return List.of();
        if (!"00".equals(code)) throw new Exception("resultCode=" + code);
        JsonNode item = root.path("response").path("body").path("items").path("item");
        List<Train> out = new ArrayList<>();
        if (item.isMissingNode() || item.isNull()) return out;
        for (JsonNode n : item.isArray() ? item : om.createArrayNode().add(item)) {
            int ds = secOf(n.path("depplandtime").asText(""), date), as = secOf(n.path("arrplandtime").asText(""), date);
            if (ds < 0) continue;
            out.add(new Train(n.path("trainno").asText("").replaceFirst("^0+(?=\\d)", ""),
                    n.path("traingradename").asText(""), ds, as, n.path("adultcharge").asInt(0)));
        }
        return out;
    }

    /** yyyyMMddHHmmss → date 자정 기준 초(다음 날이면 86400 더함). 형식이 다르면 -1. */
    static int secOf(String s, LocalDate date) {
        if (s == null || s.length() < 12) return -1;
        try {
            LocalDate d = LocalDate.of(Integer.parseInt(s.substring(0, 4)), Integer.parseInt(s.substring(4, 6)), Integer.parseInt(s.substring(6, 8)));
            int t = Integer.parseInt(s.substring(8, 10)) * 3600 + Integer.parseInt(s.substring(10, 12)) * 60;
            return (int) (d.toEpochDay() - date.toEpochDay()) * 86400 + t;
        } catch (Exception e) {
            return -1;
        }
    }

    /** depSec(조회 날짜 기준)에 MATCH_SEC 안으로 떠나는 열차 중 가장 가까운 것. 없으면 null. */
    public static Train match(List<Train> trains, int depSec) {
        Train best = null;
        for (Train t : trains) {
            int d = Math.abs(t.depSec() - depSec);
            if (d <= MATCH_SEC && (best == null || d < Math.abs(best.depSec() - depSec))) best = t;
        }
        return best;
    }

    /** depSec 뒤로 가장 먼저 떠나는 열차 n 개(그 시각 열차가 그날 없을 때 대신 보여 줄 것). */
    public static List<Train> nextAfter(List<Train> trains, int depSec, int n) {
        return trains.stream().filter(t -> t.depSec() >= depSec).sorted((a, b) -> Integer.compare(a.depSec(), b.depSec())).limit(n).toList();
    }

    public void countMatched(boolean ok) {
        (ok ? matched : notRunning).increment();
    }

    /** /api/gtfs/stats 용 집계(기동 이후 누적). */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", isEnabled());
        m.put("calls", calls.sum());
        m.put("failed", failed.sum());
        m.put("matched", matched.sum());
        m.put("notRunning", notRunning.sum());
        m.put("cached", cache.size());
        m.put("breakerOpen", breaker.isOpen());
        return m;
    }

    private String get(String apiUrl) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(apiUrl).openConnection();
        try {
            con.setRequestProperty("User-Agent", UA); // data.go.kr WAF 통과 필수
            con.setRequestProperty("Accept", "application/json");
            con.setConnectTimeout(1500);
            con.setReadTimeout(5000);
            int code = con.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream is = con.getInputStream()) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            con.disconnect();
        }
    }

    private record Cached(long ts, List<Train> trains) {}
}
