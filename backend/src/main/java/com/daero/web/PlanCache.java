package com.daero.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * 같은 경로 질의의 결과 캐시(크기 상한 + 짧은 TTL, LRU).
 *
 * <p>배경(2026-12-20 평가): 외부 클라이언트 하나가 경로 요청의 90%(하루 ~3,500건)를 보내고, 그중 35%가
 * 같은 출발·도착 쌍이다. 경로탐색은 쿼리당 ~0.27초 CPU 라 같은 질의를 다시 계산하지 않는다.
 *
 * <ul>
 *   <li>키: 종류 + 좌표(소수 4자리 ≈ 11m 로 반올림) 또는 정류장 ID + 출발 시각의 분 + 대안 수.
 *       컨트롤러는 계산에도 반올림한 좌표를 써서, 같은 키면 언제 계산해도 같은 결과가 나온다.</li>
 *   <li>TTL 기본 180초. 시간표가 정적이라 결과는 바뀌지 않지만, "time 없음(지금)" 질의는 분이 바뀌면 키도 바뀐다.</li>
 *   <li>상한 기본 1,000개. 응답 하나가 경유 좌표 포함 수십 KB 라 최악 수십 MB 에서 멈춘다.</li>
 *   <li>실시간 도착은 캐시하지 않는다. 캐시에는 실시간 없는 결과만 두고, 내보낼 때마다 복사본에 붙인다
 *       (실시간 원본 캐시가 15초라 3분 묵은 ETA 를 내보내지 않기 위해서).</li>
 * </ul>
 * 설정: daero.plan-cache.enabled / max-entries / ttl-sec.
 */
@Component
public class PlanCache {

    private final boolean enabled;
    private final int maxEntries;
    private final long ttlMs;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Entry> map;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();

    @org.springframework.beans.factory.annotation.Autowired
    public PlanCache(@Value("${daero.plan-cache.enabled:true}") boolean enabled,
                     @Value("${daero.plan-cache.max-entries:1000}") int maxEntries,
                     @Value("${daero.plan-cache.ttl-sec:180}") long ttlSec) {
        this(enabled, maxEntries, ttlSec * 1000, System::currentTimeMillis);
    }

    PlanCache(boolean enabled, int maxEntries, long ttlMs, LongSupplier clock) {
        this.enabled = enabled && maxEntries > 0 && ttlMs > 0;
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlMs = ttlMs;
        this.clock = clock;
        this.map = new LinkedHashMap<>(256, 0.75f, true) { // accessOrder=true → LRU
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> e) {
                return size() > PlanCache.this.maxEntries;
            }
        };
    }

    /** 좌표를 소수 4자리로 반올림(≈ 11m). 키와 실제 계산에 같은 값을 쓴다. */
    public static double round4(double v) {
        return Math.round(v * 10_000d) / 10_000d;
    }

    /** 좌표 질의 키. 좌표는 이미 round4 된 값을 받는다. */
    public static String coordsKey(double fromLat, double fromLon, double toLat, double toLon, int departSec, int alts) {
        return "c|" + fromLat + "|" + fromLon + "|" + toLat + "|" + toLon + "|" + (departSec / 60) + "|" + alts;
    }

    public static String stopsKey(String from, String to, int departSec, int alts) {
        return "s|" + from + "|" + to + "|" + (departSec / 60) + "|" + alts;
    }

    /** 살아 있는 항목. 없거나 만료면 null. 반환 맵은 공유본이라 고치지 말고 복사해서 쓴다. */
    public Map<String, Object> get(String key) {
        if (!enabled) return null;
        long now = clock.getAsLong();
        synchronized (map) {
            Entry e = map.get(key);
            if (e != null && now < e.expiresAt) { hits.increment(); return e.value; }
            if (e != null) map.remove(key);
        }
        misses.increment();
        return null;
    }

    public void put(String key, Map<String, Object> value) {
        if (!enabled) return;
        long exp = clock.getAsLong() + ttlMs;
        synchronized (map) {
            map.put(key, new Entry(value, exp));
        }
    }

    public int size() {
        synchronized (map) { return map.size(); }
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("size", size());
        m.put("maxEntries", maxEntries);
        m.put("ttlSec", ttlMs / 1000);
        m.put("hits", hits.sum());
        m.put("misses", misses.sum());
        return m;
    }

    private record Entry(Map<String, Object> value, long expiresAt) {}
}
