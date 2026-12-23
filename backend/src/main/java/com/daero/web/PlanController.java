package com.daero.web;

import com.daero.raptor.RaptorRouter;
import com.daero.raptor.Timetable;
import com.daero.raptor.TimetableBuilder;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 경로탐색 API: 정류장→정류장, 좌표 door-to-door, 정류장 검색. */
@RestController
@RequestMapping("/api/plan")
@RequiredArgsConstructor
public class PlanController {

    private static final double ACCESS_RADIUS_M = 1200; // 출발/도착 좌표에서 걸어갈 정류장 반경(지하철역이 성겨 확대)
    private static final double WALK_SPEED = 1.2;
    private static final int MAX_ACCESS_STOPS = 10;

    private final TimetableBuilder builder;
    private final RaptorRouter router;
    private final RoutingGate gate;
    private final com.daero.client.RealtimeEnricher realtime;
    private final PlanCache cache;
    private final com.daero.client.HolidayCalendar holidays;
    private final com.daero.client.RailFares railFares;

    /**
     * 이름으로 정류장 검색. 전에는 정류장 순서대로 앞 limit 개를 줘서 `수서`에 수서1리가 수서역보다 먼저 나왔다.
     * 지금은 전부 훑어 순위를 매긴다: 이름이 같은 역 → 이름이 같은 정류장 → 이름이 검색어로 시작하는 역 →
     * 이름에 검색어가 든 역 → 검색어로 시작하는 정류장 → 나머지. 같은 순위면 짧은 이름 먼저. "q역"도 같은 이름으로 본다.
     */
    @GetMapping("/search")
    public List<Map<String, Object>> search(@RequestParam String q, @RequestParam(defaultValue = "20") int limit) {
        if (q == null || q.isBlank()) throw new IllegalArgumentException("q(검색어)는 비어 있을 수 없습니다");
        Timetable tt = builder.getTimetable();
        List<Map<String, Object>> out = new ArrayList<>();
        if (tt == null) return out;
        String qq = q.trim();
        int lim = Math.max(1, Math.min(limit, 200));
        List<int[]> hits = new ArrayList<>(); // [rank, nameLength, stop]
        for (int s = 0; s < tt.nStops; s++) {
            String name = tt.stopName[s];
            if (name == null || !name.contains(qq)) continue;
            hits.add(new int[]{searchRank(name, qq, tt.isRailStop(s)), name.length(), s});
        }
        hits.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0])
                : a[1] != b[1] ? Integer.compare(a[1], b[1]) : Integer.compare(a[2], b[2]));
        for (int i = 0; i < hits.size() && out.size() < lim; i++) out.add(stopMap(tt, hits.get(i)[2]));
        return out;
    }

    static int searchRank(String name, String q, boolean rail) {
        boolean exact = name.equals(q) || name.equals(q + "역");
        if (exact) return rail ? 0 : 1;
        boolean prefix = name.startsWith(q);
        if (rail) return prefix ? 2 : 3;
        return prefix ? 4 : 5;
    }

    /** 좌표 근처 정류장 조회(진단용): 반경 내 정류장을 모드(ID 접두어)와 도보초와 함께. */
    @GetMapping("/near")
    public List<Map<String, Object>> near(@RequestParam double lat, @RequestParam double lon,
                                          @RequestParam(defaultValue = "800") double radius) {
        requireCoord(lat, lon, "기준");
        radius = Math.min(Math.max(radius, 0), 5000); // 과도한 스캔 방지
        Timetable tt = builder.getTimetable();
        List<Map<String, Object>> out = new ArrayList<>();
        if (tt == null) return out;
        List<int[]> near = tt.nearestStops(lat, lon, radius, WALK_SPEED);
        near.sort(Comparator.comparingInt(a -> a[1]));
        for (int[] a : near) {
            int s = a[0];
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stopId", tt.stopId[s]);
            m.put("prefix", tt.stopId[s].length() >= 2 ? tt.stopId[s].substring(0, 2) : "");
            m.put("name", tt.stopName[s]);
            m.put("walkSec", a[1]);
            out.add(m);
        }
        return out;
    }

    /** 정류장ID → 정류장ID. date 를 주면 그날(평일·토요일·휴일) 도시철도 시각표와 철도 운행으로 찾는다. */
    @GetMapping
    public ResponseEntity<?> plan(@RequestParam String fromStop, @RequestParam String toStop,
                                  @RequestParam(required = false) String time,
                                  @RequestParam(required = false) String date,
                                  @RequestParam(defaultValue = "1") int alternatives) {
        Timetable tt = builder.getTimetable();
        if (tt == null) return notBuilt();
        Integer src = tt.stopIndex.get(fromStop), dst = tt.stopIndex.get(toStop);
        if (src == null || dst == null)
            return ResponseEntity.badRequest().body(err("unknown stopId",
                    "없는 정류장 ID: " + (src == null ? fromStop : toStop) + " (/api/plan/search 로 찾을 수 있어요)"));
        int departSec = parseTime(time);
        java.time.LocalDate day = parseDate(date);
        int alts = clampAlts(alternatives);
        String key = PlanCache.stopsKey(fromStop, toStop, departSec, alts) + "|" + day;
        Map<String, Object> base = cache.get(key);
        boolean hit = base != null;
        if (!hit) {
            int[] s1 = {src}, z = {0}, d1 = {dst};
            base = search(tt, s1, z, d1, z, tt.lat[src], tt.lon[src], tt.lat[dst], tt.lon[dst], departSec, day, alts);
            if (!railPending(base)) cache.put(key, base);
        }
        return ResponseEntity.ok(respond(base, day, departSec, hit));
    }

    /** 좌표 → 좌표 door-to-door(접근·하차 도보 포함). */
    @GetMapping("/coords")
    public ResponseEntity<?> coords(@RequestParam double fromLat, @RequestParam double fromLon,
                                    @RequestParam double toLat, @RequestParam double toLon,
                                    @RequestParam(required = false) String time,
                                    @RequestParam(required = false) String date,
                                    @RequestParam(defaultValue = "1") int alternatives) {
        requireCoord(fromLat, fromLon, "출발");
        requireCoord(toLat, toLon, "도착");
        Timetable tt = builder.getTimetable();
        if (tt == null) return notBuilt();
        // 좌표를 소수 4자리(≈11m)로 맞춰 계산한다 — 캐시 키와 같은 값이라 적중해도 결과가 같다.
        double fLat = PlanCache.round4(fromLat), fLon = PlanCache.round4(fromLon);
        double tLat = PlanCache.round4(toLat), tLon = PlanCache.round4(toLon);
        int departSec = parseTime(time);
        java.time.LocalDate day = parseDate(date);
        int alts = clampAlts(alternatives);
        String key = PlanCache.coordsKey(fLat, fLon, tLat, tLon, departSec, alts) + "|" + day;
        Map<String, Object> cached = cache.get(key);
        if (cached != null) return ResponseEntity.ok(respond(cached, day, departSec, true));

        List<int[]> src = topAccess(tt.nearestStops(fLat, fLon, ACCESS_RADIUS_M, WALK_SPEED));
        List<int[]> dst = topAccess(tt.nearestStops(tLat, tLon, ACCESS_RADIUS_M, WALK_SPEED));
        if (src.isEmpty() || dst.isEmpty()) {
            Map<String, Object> e = err("no nearby stops",
                    "출발지나 도착지 " + (int) ACCESS_RADIUS_M + "m 안에 정류장이 없어요");
            e.put("srcStops", src.size());
            e.put("dstStops", dst.size());
            return ResponseEntity.badRequest().body(e);
        }

        int[] ss = new int[src.size()], sa = new int[src.size()];
        for (int i = 0; i < src.size(); i++) { ss[i] = src.get(i)[0]; sa[i] = src.get(i)[1]; }
        int[] ds = new int[dst.size()], de = new int[dst.size()];
        for (int i = 0; i < dst.size(); i++) { ds[i] = dst.get(i)[0]; de[i] = dst.get(i)[1]; }

        Map<String, Object> m = search(tt, ss, sa, ds, de, fLat, fLon, tLat, tLon, departSec, day, alts);
        m.put("accessStops", src.size());
        m.put("egressStops", dst.size());
        if (!railPending(m)) cache.put(key, m); // 철도 열차를 아직 못 받았으면 다음 요청이 다시 계산해 채우게
        return ResponseEntity.ok(respond(m, day, departSec, false));
    }

    /**
     * 경로탐색(게이트 안) → 철도 구간의 그날 열차 받기(게이트 밖, 최대 daero.rail-fare.wait-ms) → 응답 만들기.
     * 철도 조회를 기다리는 동안 경로탐색 자리를 붙잡지 않으려고 둘을 나눴다.
     */
    private Map<String, Object> search(Timetable tt, int[] ss, int[] sa, int[] ds, int[] de,
                                       double fLat, double fLon, double tLat, double tLon,
                                       int departSec, java.time.LocalDate day, int alts) {
        int dayType = holidays.dayType(day);
        RaptorRouter.Avoid avoid = RaptorRouter.Avoid.NONE;
        List<RaptorRouter.Result> normal = List.of(), rail = List.of();
        long queryMs = 0;
        // KTDB 철도 시각표는 «평일 하루»라 그날 없는 열차가 섞여요(12월 실측 28%). 그날 열차 목록과 맞지 않는 운행은
        // 막고 다시 찾아, 실제로 다니는 열차로 도착 시각과 운임을 다시 계산해요(최대 PHANTOM_ROUNDS 번).
        for (int round = 0; ; round++) {
            final RaptorRouter.Avoid av = avoid;
            Object[] found = gate.run(() -> {
                long t0 = System.nanoTime();
                return new Object[]{router.journeys(ss, sa, ds, de, departSec, false, dayType, av),
                        router.journeys(ss, sa, ds, de, departSec, true, dayType, av), (System.nanoTime() - t0) / 1_000_000};
            });
            @SuppressWarnings("unchecked") List<RaptorRouter.Result> n0 = (List<RaptorRouter.Result>) found[0];
            @SuppressWarnings("unchecked") List<RaptorRouter.Result> r0 = (List<RaptorRouter.Result>) found[1];
            normal = n0; rail = r0; queryMs += (Long) found[2];
            prefetchRail(normal, rail, day);
            if (round >= PHANTOM_ROUNDS) break;
            java.util.Set<Long> phantom = phantomTrips(normal, rail, day);
            if (phantom.isEmpty() || avoid.trips().containsAll(phantom)) break;
            avoid = avoid.withTrips(phantom);
        }
        RaptorRouter.Result walk = walkJourney(fLat, fLon, tLat, tLon, departSec, MAX_WALK_M);
        RaptorRouter.Result walkFar = walkJourney(fLat, fLon, tLat, tLon, departSec, MAX_WALK_LONG_WAIT_M);

        // 파레토 경로(도착이 빠르거나 환승이 적은 것)만으로는 대안이 모자라요. 요청 수에 못 미치면 이미 쓴
        // 주요 노선을 빼고 더 찾아 채워요(12-22 실측: 대안 4개 요청 31건 중 다 받은 건 1건).
        List<RaptorRouter.Result> extra = List.of();
        int have = distinct(normal, rail, walk);
        boolean wantMore = alts + 1 > have && !normal.isEmpty();
        boolean slot = wantMore && !gate.hasWaiters() && altSlot.tryAcquire();
        if (wantMore && !slot) altSkipped.increment();
        if (slot) try {
            altFilled.increment();
            final RaptorRouter.Avoid av = avoid;
            final List<RaptorRouter.Result> n0 = normal, r0 = rail;
            final int want = alts + 1 - have;
            Object[] more = gate.run(() -> {
                long t0 = System.nanoTime();
                return new Object[]{moreAlternatives(ss, sa, ds, de, departSec, dayType, av, n0, r0, want), (System.nanoTime() - t0) / 1_000_000};
            });
            @SuppressWarnings("unchecked") List<RaptorRouter.Result> e0 = (List<RaptorRouter.Result>) more[0];
            extra = e0; queryMs += (Long) more[1];
        } finally {
            altSlot.release();
        }
        if (!extra.isEmpty()) prefetchRail(extra, List.of(), day);
        Map<String, Object> m = renderTagged(tt, normal, rail, extra, walk, walkFar, departSec, alts, queryMs, day);
        m.put("date", day.toString());
        m.put("day", holidays.label(day));
        m.put("dayType", dayType == Timetable.DAY_HOLIDAY ? "holiday" : dayType == Timetable.DAY_SATURDAY ? "saturday" : "weekday");
        if (dayType != Timetable.DAY_WEEKDAY)
            m.put("timetableNote", tt.hasDayTypes()
                    ? "도시철도는 그날(" + holidays.label(day) + ") 시각표, 버스는 평일 시각표 기준이에요. 철도는 그날 운행 열차로 확인해요"
                    : "평일 시각표 기준이에요. 주말·공휴일엔 배차가 더 길 수 있어요");
        return m;
    }

    /** 그날 없는 열차를 막고 다시 찾는 횟수. 대안 채우기는 노선 빼기 MAX_ALT_RUNS 번, MAX_ALT_MS 안에서만 해요. */
    static final int PHANTOM_ROUNDS = 2, MAX_ALT_RUNS = 6;
    static final long MAX_ALT_MS = 700;
    /**
     * 대안 채우기는 한 번에 한 요청만, 게이트가 붐비지 않을 때만 해요. 12-22 배포 뒤 3.34.95.38 이 대안 3개를 요청하기
     * 시작해(하루 5천여 건) 중앙값 0.39 → 0.87초, 몰아 보내는 부산투어는 95% 19초까지 늘었어요(12-23 실측).
     */
    private final java.util.concurrent.Semaphore altSlot = new java.util.concurrent.Semaphore(1);
    private static final java.util.concurrent.atomic.LongAdder altFilled = new java.util.concurrent.atomic.LongAdder(),
            altSkipped = new java.util.concurrent.atomic.LongAdder();

    /** /api/gtfs/stats 용: 대안을 더 찾아 채운 수, 붐벼서 건너뛴 수(기동 이후). */
    public static Map<String, Object> alternativesStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("filled", altFilled.sum());
        m.put("skippedBusy", altSkipped.sum());
        return m;
    } // 운영(2코어)은 맥보다 두 배쯤 느려요. 대안 요청이 몰려도 게이트를 오래 쥐지 않게

    /** 그날 열차 목록을 받은 철도 구간 중 KTDB 시각에 맞는 열차가 없는 운행(막을 것). 목록이 없거나 비면 막지 않아요. */
    private java.util.Set<Long> phantomTrips(List<RaptorRouter.Result> normal, List<RaptorRouter.Result> rail, java.time.LocalDate day) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        if (!railFares.isEnabled()) return out;
        for (List<RaptorRouter.Result> rs : List.of(normal, rail))
            for (RaptorRouter.Result r : rs)
                for (RaptorRouter.Leg l : r.legs()) {
                    if (!"RAIL".equals(l.mode()) || l.pattern() < 0) continue;
                    String a = com.daero.client.RailFares.stationId(l.fromStopId()), b = com.daero.client.RailFares.stationId(l.toStopId());
                    if (a == null || b == null) continue;
                    int off = l.depSec() / 86400;
                    List<com.daero.client.RailFares.Train> trains = railFares.cached(a, b, day.plusDays(off));
                    if (trains == null || trains.isEmpty()) continue;
                    if (com.daero.client.RailFares.match(trains, l.depSec() - off * 86400) == null)
                        out.add(RaptorRouter.tripKey(l.pattern(), l.trip()));
                }
        return out;
    }

    /** 서로 다른 경로 수(중복·도보 포함). */
    private int distinct(List<RaptorRouter.Result> normal, List<RaptorRouter.Result> rail, RaptorRouter.Result walk) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (RaptorRouter.Result r : normal) keys.add(key(r));
        for (RaptorRouter.Result r : rail) keys.add(key(r));
        if (walk != null) keys.add(key(walk));
        return keys.size();
    }

    /** 가장 오래 타는 구간의 노선 이름(대안을 찾을 때 뺄 노선). 대중교통이 없으면 null. */
    static String mainRoute(RaptorRouter.Result r) {
        RaptorRouter.Leg best = null;
        for (RaptorRouter.Leg l : r.legs())
            if (!"WALK".equals(l.mode()) && (best == null || l.arrSec() - l.depSec() > best.arrSec() - best.depSec())) best = l;
        return best == null ? null : best.routeName();
    }

    /**
     * 추천에 가까운 경로부터 주요 노선을 하나씩 더 빼며 다시 찾아, 아직 없던 경로를 want 개까지 모아요.
     * 뺀 노선은 그 경로에서 이어 갈 때 계속 빼요(같은 경로로 되돌아오지 않게).
     */
    private List<RaptorRouter.Result> moreAlternatives(int[] ss, int[] sa, int[] ds, int[] de, int departSec, int dayType,
                                                       RaptorRouter.Avoid base, List<RaptorRouter.Result> normal,
                                                       List<RaptorRouter.Result> rail, int want) {
        long deadline = System.nanoTime() + MAX_ALT_MS * 1_000_000L;
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<Object[]> queue = new ArrayList<>(); // [Result, Avoid]
        List<RaptorRouter.Result> start = new ArrayList<>(normal);
        start.addAll(rail);
        start.sort(Comparator.comparingInt(router::score));
        for (RaptorRouter.Result r : start) if (seen.add(key(r))) queue.add(new Object[]{r, base});
        java.util.Set<java.util.Set<String>> tried = new java.util.HashSet<>();
        List<RaptorRouter.Result> out = new ArrayList<>();
        int runs = 0;
        long lastRun = 0; // 직전 재탐색에 든 시간 — 이번 걸 돌리면 한도를 넘을 것 같으면 시작하지 않아요(운영 실측 1.5초 → 줄임)
        for (int qi = 0; qi < queue.size() && out.size() < want && runs < MAX_ALT_RUNS && System.nanoTime() + lastRun < deadline; qi++) {
            RaptorRouter.Result r = (RaptorRouter.Result) queue.get(qi)[0];
            String main = mainRoute(r);
            if (main == null) continue;
            RaptorRouter.Avoid av = ((RaptorRouter.Avoid) queue.get(qi)[1]).withRoute(main);
            if (!tried.add(av.routes())) continue;
            runs++;
            long t0 = System.nanoTime();
            List<RaptorRouter.Result> js = new ArrayList<>(router.journeys(ss, sa, ds, de, departSec, false, dayType, av));
            lastRun = System.nanoTime() - t0;
            js.sort(Comparator.comparingInt(router::score));
            int took = 0; // 한 번 찾을 때 새 경로를 둘까지 집어 다시 찾는 횟수를 줄여요(대안 4개 요청 0.85초 → 실측 아래)
            for (RaptorRouter.Result j : js) {
                if (!seen.add(key(j))) continue;
                out.add(j);
                queue.add(new Object[]{j, av});
                if (++took >= 2 || out.size() >= want) break;
            }
        }
        return out;
    }

    /** 철도 구간(출발역·도착역·날짜)을 모아 한꺼번에 받아 둔다. */
    private void prefetchRail(List<RaptorRouter.Result> normal, List<RaptorRouter.Result> rail, java.time.LocalDate day) {
        if (!railFares.isEnabled()) return;
        Map<String, Object[]> want = new LinkedHashMap<>();
        for (List<RaptorRouter.Result> rs : List.of(normal, rail))
            for (RaptorRouter.Result r : rs)
                for (RaptorRouter.Leg l : r.legs()) {
                    String a = com.daero.client.RailFares.stationId(l.fromStopId()), b = com.daero.client.RailFares.stationId(l.toStopId());
                    if (!"RAIL".equals(l.mode()) || a == null || b == null) continue;
                    java.time.LocalDate d = day.plusDays(l.depSec() / 86400);
                    want.putIfAbsent(a + b + d, new Object[]{a, b, d});
                }
        railFares.prefetch(want.values());
    }

    /**
     * 캐시에 둔(실시간 없는) 결과 → 내보낼 응답. 실시간을 붙일 수 있으면 추천 경로의 leg 들만 복사해 거기에 붙인다
     * (공유본은 고치지 않는다). 루트의 legs 와 options[0].legs 는 원래 같은 목록이라 복사본도 함께 바꿔 끼운다.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> respond(Map<String, Object> base, java.time.LocalDate day, int departSec, boolean cacheHit) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        if (cacheHit) out.put("cached", true);
        if (!realtime.isEnabled() || !(base.get("options") instanceof List<?> opts) || opts.isEmpty()) return out;
        Map<String, Object> first = (Map<String, Object>) opts.get(0);
        List<Map<String, Object>> legs = (List<Map<String, Object>>) first.get("legs");
        if (legs == null || com.daero.client.RealtimeEnricher.firstBusLeg(legs) == null) return out;
        if (!realtime.nearNow(day, departSec)) { // 미래·과거 조회엔 "지금" 도착 정보를 붙이지 않는다
            realtime.countOutsideWindow();
            return out;
        }
        List<Map<String, Object>> legsCopy = new ArrayList<>(legs.size());
        for (Map<String, Object> l : legs) legsCopy.add(new LinkedHashMap<>(l));
        Map<String, Object> firstCopy = new LinkedHashMap<>(first);
        firstCopy.put("legs", legsCopy);
        List<Object> optsCopy = new ArrayList<>(opts);
        optsCopy.set(0, firstCopy);
        out.put("options", optsCopy);
        out.put("legs", legsCopy);
        realtime.enrich(legsCopy, day, departSec);
        return out;
    }

    private static ResponseEntity<Map<String, Object>> notBuilt() {
        return ResponseEntity.status(503).body(err("timetable not built", "시간표를 불러오는 중이에요. 잠시 후 다시 시도하세요"));
    }

    /** 오류 본문 {error, message} — ApiExceptionHandler 와 같은 모양. */
    private static Map<String, Object> err(String error, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", error);
        m.put("message", message);
        return m;
    }

    // ── 렌더링/유틸 ─────────────────────────────────────────
    private int clampAlts(int n) {
        return Math.max(0, Math.min(10, n));
    }

    /**
     * 태그된 경로 옵션 구성. 항상 추천 1개 + 대안 최대 maxAlts 개(기본 1, 최대 10).
     * 우선순위: 추천(환승 페널티 최소) → 지하철·철도 우선 → 환승 최소 → 나머지 파레토(빠름 순).
     */
    private Map<String, Object> renderTagged(Timetable tt, List<RaptorRouter.Result> normal,
                                             List<RaptorRouter.Result> rail, List<RaptorRouter.Result> extra,
                                             RaptorRouter.Result walk, RaptorRouter.Result walkFar,
                                             int departSec, int maxAlts, long queryMs, java.time.LocalDate day) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("queryMs", queryMs);
        if (normal.isEmpty() && walk == null) { m.put("found", false); return m; }

        // 추천 후보 = 전 모드 파레토 + 철도전용 파레토 + 도보.
        // 철도전용을 넣는 이유: 전 모드에선 근소하게 빠른 버스가 지하철을 파레토 지배해 탈락시키므로,
        // 지하철·철도 신뢰성 보너스(score)를 적용받을 기회를 주려면 후보에 직접 포함해야 함.
        List<RaptorRouter.Result> primaryCands = new ArrayList<>(normal);
        primaryCands.addAll(rail);
        if (walk != null) primaryCands.add(walk);
        RaptorRouter.Result primary = minScore(primaryCands);
        // 걸어서 더 빨리(같이) 닿으면 걷기를 추천해요. 첫 차를 오래 기다려야 하면(심야 등) 6km 까지 걷기도 견줘요.
        if (walk != null && primary != walk && walk.arrivalSec() <= primary.arrivalSec()) primary = walk;
        if (walkFar != null && walk == null && firstWaitSec(primary, departSec) >= LONG_WAIT_SEC
                && walkFar.arrivalSec() < primary.arrivalSec()) {
            primary = walkFar;
            walk = walkFar;
        }
        List<Map<String, Object>> opts = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        opts.add(oneJourney(tt, primary, departSec, "추천", day)); // 실시간은 respond() 에서 추천에만
        seen.add(key(primary));

        // 후보를 우선순위대로 모아 중복 제거하며 maxAlts 까지 대안 추가
        List<Object[]> cands = new ArrayList<>(); // [Result, tag]
        if (walk != null) cands.add(new Object[]{walk, "도보"});
        RaptorRouter.Result railBest = rail.isEmpty() ? null : minScore(rail);
        if (railBest != null && usesRail(railBest)) cands.add(new Object[]{railBest, "지하철·철도 우선"});
        if (!normal.isEmpty()) cands.add(new Object[]{normal.get(0), "환승 최소"}); // 파레토 첫=환승 최소
        for (int i = normal.size() - 1; i >= 0; i--) cands.add(new Object[]{normal.get(i), "대안"}); // 빠른 순
        for (RaptorRouter.Result r : rail) cands.add(new Object[]{r, "철도 대안"});
        for (RaptorRouter.Result r : extra) cands.add(new Object[]{r, "다른 노선"});

        int primDur = primary.durationSec();
        for (Object[] c : cands) {
            if (opts.size() - 1 >= maxAlts) break;
            RaptorRouter.Result r = (RaptorRouter.Result) c[0];
            String tag = (String) c[1];
            // 비현실적으로 느린 대안 제거: 추천보다 1.8배 & 30분 이상 더 걸리는 경로는 노이즈(예: 완행 철도)로 간주
            if (!"도보".equals(tag) && r.durationSec() > primDur * 1.8 && r.durationSec() - primDur > 1800) continue;
            if (seen.add(key(r))) opts.add(oneJourney(tt, r, departSec, tag, day));
        }

        demoteNotRunning(opts);
        m.put("found", true);
        m.putAll(opts.get(0));      // 추천을 루트에 펼침(하위호환)
        m.put("options", opts);      // [추천, 대안...] 항상 최소 1개
        return m;
    }

    /**
     * 추천에 그날 안 다니는 열차(trainCheck)가 있고, 철도 열차를 모두 확인한(또는 철도를 안 타는) 대안이 있으면
     * 그 대안을 추천으로 올린다. KTDB 철도 시각표는 «평일 하루»라 그날 없는 열차가 섞여요(2026-12-21 실측:
     * 평일 서울 07:03 오송행 KTX 가 TAGO 에 없음).
     */
    @SuppressWarnings("unchecked")
    static void demoteNotRunning(List<Map<String, Object>> opts) {
        if (opts.isEmpty() || !hasNotRunning(opts.get(0))) return;
        for (int i = 1; i < opts.size(); i++) {
            Map<String, Object> o = opts.get(i);
            if (hasNotRunning(o) || "도보".equals(o.get("tag"))) continue;
            Map<String, Object> old = opts.get(0);
            old.put("tag", "대안");
            o.put("tag", "추천");
            opts.set(0, o);
            opts.set(i, old);
            return;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean hasNotRunning(Map<String, Object> o) {
        Object legs = o.get("legs");
        if (!(legs instanceof List<?> ls)) return false;
        for (Object l : ls) if (l instanceof Map<?, ?> lm && lm.containsKey("trainCheck")) return true;
        return false;
    }

    /** 철도 leg 중 그날 열차를 아직 못 받은 것(열차 번호도 trainCheck 도 없음)이 있는지. */
    private boolean railPending(Map<String, Object> m) {
        if (!railFares.isEnabled() || !(m.get("options") instanceof List<?> opts)) return false;
        for (Object o : opts) {
            if (!(o instanceof Map<?, ?> om) || !(om.get("legs") instanceof List<?> ls)) continue;
            for (Object l : ls)
                if (l instanceof Map<?, ?> lm && "RAIL".equals(lm.get("mode")) && String.valueOf(lm.get("fromStopId")).startsWith("RS_TAGO_")
                        && !lm.containsKey("trainNo") && !lm.containsKey("trainCheck")) return true;
        }
        return false;
    }

    private static final double MAX_WALK_M = 2500; // 이 거리 이내면 직접 도보를 후보로 제시
    /** 첫 차를 LONG_WAIT_SEC 넘게 기다려야 할 때만 이 거리까지 걷기를 견줘요(심야 등). */
    private static final double MAX_WALK_LONG_WAIT_M = 6000;
    static final int LONG_WAIT_SEC = 40 * 60;

    /** 출발→도착 직접 도보 여정. maxM 보다 멀면 null. */
    private RaptorRouter.Result walkJourney(double fromLat, double fromLon, double toLat, double toLon, int departSec, double maxM) {
        double dist = Timetable.distanceMeters(fromLat, fromLon, toLat, toLon);
        if (dist > maxM) return null;
        int walkSec = (int) Math.round(dist / WALK_SPEED);
        List<double[]> path = List.of(new double[]{fromLat, fromLon}, new double[]{toLat, toLon});
        RaptorRouter.Leg leg = new RaptorRouter.Leg("WALK", "", "", "출발지", "", "도착지", departSec, departSec + walkSec, path);
        return new RaptorRouter.Result(true, departSec + walkSec, walkSec, 0, List.of(leg));
    }

    /** 여정 식별 키(중복 제거용). 도보만인 여정은 모두 동일 키로 취급(중복 도보 옵션 방지). */
    private String key(RaptorRouter.Result r) {
        boolean walkOnly = r.legs().stream().allMatch(l -> "WALK".equals(l.mode()));
        if (walkOnly) return "WALK-ONLY";
        String route = r.legs().stream().filter(l -> !"WALK".equals(l.mode()))
                .map(RaptorRouter.Leg::routeName).findFirst().orElse("");
        return r.arrivalSec() + "|" + r.transfers() + "|" + route;
    }

    private RaptorRouter.Result minScore(List<RaptorRouter.Result> js) {
        RaptorRouter.Result best = js.get(0);
        int bs = Integer.MAX_VALUE;
        for (RaptorRouter.Result r : js) {
            int sc = router.score(r); // 추천 선정 점수(모드별 환승 페널티 + 지하철·철도 신뢰성 보너스) 통일
            if (sc < bs) { bs = sc; best = r; }
        }
        return best;
    }

    /** 출발 시각부터 첫 대중교통이 떠날 때까지(접근 도보 포함). 대중교통이 없으면 0. */
    static int firstWaitSec(RaptorRouter.Result r, int departSec) {
        for (RaptorRouter.Leg l : r.legs()) if (!"WALK".equals(l.mode())) return Math.max(0, l.depSec() - departSec);
        return 0;
    }

    private boolean usesRail(RaptorRouter.Result r) {
        return r.legs().stream().anyMatch(l -> "SUBWAY".equals(l.mode()) || "RAIL".equals(l.mode()));
    }

    private Map<String, Object> oneJourney(Timetable tt, RaptorRouter.Result r, int departSec, String tag, java.time.LocalDate day) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tag", tag);
        m.put("departure", fmt(departSec));
        m.put("arrival", fmt(r.arrivalSec()));
        m.put("durationMin", Math.round(r.durationSec() / 60.0));
        m.put("transfers", r.transfers());
        int urban = estimateFare(tt, r);
        m.put("estimatedFareKrw", urban);
        m.put("modes", r.legs().stream().map(RaptorRouter.Leg::mode).filter(x -> !"WALK".equals(x)).distinct().toList());
        int wait = firstWaitSec(r, departSec);
        if (wait >= LONG_WAIT_SEC) { // 막차가 끊겼거나 배차가 아주 긴 곳 — 소요 시간 대부분이 기다림이에요
            RaptorRouter.Leg ride = r.legs().stream().filter(l -> !"WALK".equals(l.mode())).findFirst().orElseThrow();
            int h = (departSec % 86400) / 3600, min = Math.round(wait / 60f);
            m.put("firstWaitMin", min);
            m.put("waitNote", (h >= 23 || h < 5)
                    ? "막차가 끊겨 첫차(" + fmt(ride.depSec()) + ")까지 " + min + "분 기다려요"
                    : "타는 차가 " + fmt(ride.depSec()) + "에 떠나서 " + min + "분 기다려요");
        }
        List<Map<String, Object>> legs = new ArrayList<>();
        int railFare = 0;
        boolean railAll = true, anyRail = false, notRunning = false;
        for (RaptorRouter.Leg l : r.legs()) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("mode", l.mode());
            if (!"WALK".equals(l.mode())) lm.put("route", l.routeName());
            lm.put("from", l.fromName());
            lm.put("to", l.toName());
            lm.put("depart", fmt(l.depSec()));
            lm.put("arrive", fmt(l.arrSec()));
            lm.put("min", Math.round((l.arrSec() - l.depSec()) / 60.0));
            if (!"WALK".equals(l.mode())) { lm.put("fromStopId", l.fromStopId()); lm.put("toStopId", l.toStopId()); }
            if ("RAIL".equals(l.mode())) {
                anyRail = true;
                int f = railLeg(lm, l, day);
                if (f > 0) railFare += f; else railAll = false;
                if (lm.containsKey("trainCheck")) notRunning = true;
            }
            Integer fi = tt.stopIndex.get(l.fromStopId()), ti = tt.stopIndex.get(l.toStopId());
            if (fi != null) { lm.put("fromLat", tt.lat[fi]); lm.put("fromLon", tt.lon[fi]); }
            if (ti != null) { lm.put("toLat", tt.lat[ti]); lm.put("toLon", tt.lon[ti]); }
            if (l.path() != null && !l.path().isEmpty()) { // 정차 순서대로 경유좌표(지도 선형용)
                List<List<Double>> pts = new ArrayList<>(l.path().size());
                for (double[] pt : l.path()) pts.add(List.of(pt[0], pt[1]));
                lm.put("path", pts);
            }
            legs.add(lm);
        }
        if (anyRail) {
            if (railAll) {
                m.put("estimatedFareKrw", urban + railFare);
                m.put("railFareKrw", railFare);
                m.put("fareNote", "철도는 그날 열차의 어른 운임(TAGO), 버스·지하철은 통합요금 근사예요");
            } else {
                m.put("fareNote", notRunning
                        ? "그날 다니지 않는 열차가 있어 철도 운임은 빼고 버스·지하철 근사만 넣었어요"
                        : "철도 운임을 확인하지 못해 버스·지하철 근사만 넣었어요");
            }
        }
        m.put("legs", legs);
        return m;
    }

    /**
     * 철도 leg 에 그날 실제 열차(번호·등급·어른 운임)를 붙인다. KTDB 시각에서 3분 안에 떠나는 열차가 없으면
     * trainCheck 와 그 뒤 첫 열차 두 편을 대신 붙인다. 붙인 운임(없으면 0).
     */
    private int railLeg(Map<String, Object> lm, RaptorRouter.Leg l, java.time.LocalDate day) {
        String a = com.daero.client.RailFares.stationId(l.fromStopId()), b = com.daero.client.RailFares.stationId(l.toStopId());
        if (a == null || b == null) return 0;
        int off = l.depSec() / 86400;
        java.time.LocalDate d = day.plusDays(off);
        List<com.daero.client.RailFares.Train> trains = railFares.cached(a, b, d);
        if (trains == null) return 0; // 못 받았거나 키 없음 — 이번 응답엔 생략
        int dep = l.depSec() - off * 86400;
        var t = com.daero.client.RailFares.match(trains, dep);
        railFares.countMatched(t != null);
        if (t != null) {
            lm.put("trainNo", t.no());
            lm.put("trainGrade", t.grade());
            lm.put("fareKrw", t.fareKrw());
            return t.fareKrw();
        }
        lm.put("trainCheck", trains.isEmpty() ? "그날 이 구간 열차 정보가 없어요" : "그날 이 시각 열차가 없어요. 아래 열차를 확인하세요");
        List<Map<String, Object>> next = new ArrayList<>();
        for (var n : com.daero.client.RailFares.nextAfter(trains, dep, 2)) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("trainNo", n.no());
            x.put("trainGrade", n.grade());
            x.put("depart", fmt(n.depSec()));
            x.put("arrive", fmt(n.arrSec()));
            x.put("fareKrw", n.fareKrw());
            next.add(x);
        }
        if (!next.isEmpty()) lm.put("nextTrains", next);
        return 0;
    }

    /**
     * 도시 대중교통(버스·지하철) 구간만 통합요금 근사: 기본 1250원 + 10km 초과 5km마다 100원.
     * 철도·항공 구간은 실요금 체계가 달라 요금 산정에서 제외(거리에 포함하지 않음). 철도만 타면 0 이다.
     */
    private int estimateFare(Timetable tt, RaptorRouter.Result r) {
        double km = 0;
        boolean anyUrban = false;
        for (RaptorRouter.Leg l : r.legs()) {
            if (!("BUS".equals(l.mode()) || "SUBWAY".equals(l.mode()))) continue; // 도시 구간만
            Integer f = tt.stopIndex.get(l.fromStopId()), t = tt.stopIndex.get(l.toStopId());
            if (f == null || t == null) continue;
            anyUrban = true;
            km += Timetable.distanceMeters(tt.lat[f], tt.lon[f], tt.lat[t], tt.lon[t]) / 1000.0;
        }
        if (!anyUrban) return 0; // 도시구간 없음(도보만/철도만) → 0
        return 1250 + (int) Math.max(0, Math.ceil((km - 10) / 5.0)) * 100;
    }

    private List<int[]> topAccess(List<int[]> near) {
        near.sort(Comparator.comparingInt(a -> a[1]));
        return near.size() > MAX_ACCESS_STOPS ? new ArrayList<>(near.subList(0, MAX_ACCESS_STOPS)) : near;
    }

    private Map<String, Object> stopMap(Timetable tt, int s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stopId", tt.stopId[s]); m.put("name", tt.stopName[s]);
        m.put("lat", tt.lat[s]); m.put("lon", tt.lon[s]);
        return m;
    }

    private static int parseTime(String s) {
        if (s == null || s.isBlank()) { // 미지정 → 현재 시각(한국 표준시) 기준 출발
            java.time.LocalTime now = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Seoul"));
            return now.getHour() * 3600 + now.getMinute() * 60 + now.getSecond();
        }
        try {
            String[] p = s.split(":");
            int h = Integer.parseInt(p[0].trim());
            int m = p.length > 1 ? Integer.parseInt(p[1].trim()) : 0;
            int sec = p.length > 2 ? Integer.parseInt(p[2].trim()) : 0;
            if (h < 0 || h > 47 || m < 0 || m > 59 || sec < 0 || sec > 59)
                throw new IllegalArgumentException("time 범위 오류(HH:MM, 00~47시): " + s);
            return h * 3600 + m * 60 + sec;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("time 형식 오류(HH:MM 기대): " + s);
        }
    }

    /** yyyy-MM-dd 또는 yyyyMMdd. 비우면 오늘(한국 표준시). 시각표 달력이 덮는 2017~2030년만. */
    static java.time.LocalDate parseDate(String s) {
        java.time.LocalDate today = java.time.LocalDate.now(com.daero.client.RealtimeEnricher.KST);
        if (s == null || s.isBlank()) return today;
        String v = s.trim();
        try {
            java.time.LocalDate d = v.length() == 8 && v.chars().allMatch(Character::isDigit)
                    ? java.time.LocalDate.parse(v, java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
                    : java.time.LocalDate.parse(v);
            if (d.getYear() < 2017 || d.getYear() > 2030)
                throw new IllegalArgumentException("date 범위 오류(2017~2030년): " + s);
            return d;
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("date 형식 오류(YYYY-MM-DD 기대): " + s);
        }
    }

    /** 좌표 유효성(NaN·범위) 검증. 실패 시 IllegalArgumentException → 400. */
    private static void requireCoord(double lat, double lon, String which) {
        if (Double.isNaN(lat) || Double.isNaN(lon) || Double.isInfinite(lat) || Double.isInfinite(lon)
                || lat < -90 || lat > 90 || lon < -180 || lon > 180)
            throw new IllegalArgumentException(which + " 좌표 범위 오류: lat=" + lat + ", lon=" + lon);
    }

    private static String fmt(int sec) {
        return String.format("%02d:%02d", (sec / 3600) % 24, (sec % 3600) / 60);
    }
}
