package com.daero.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TAGO(국가대중교통정보센터) 버스도착정보 조회 — 정류소별 실시간 도착예정.
 * data.go.kr 게이트웨이가 User-Agent 없으면 403 → UA 필수. 갱신 10~20초라 15초 캐시.
 * 2026-12-29 국토교통부 공지로 새 주소(ArvlInfo, 오퍼레이션 첫 글자 대문자)를 써요. 옛 주소는 2027-03-29쯤 멈춰요.
 * 새 주소는 빠르지만(0.1초) 도시마다 빈틈이 있고, 옛 주소는 느려요(가운데 1.5초, 열에 하나는 4초 넘음 · 2026-12-30 실측).
 * 그래서 새 주소를 먼저 묻고, 빈틈이 있는 도시(CHECK_OLD)와 비었거나 오류인 답만 옛 주소로 확인해 더 많은 쪽을 써요.
 * 경기 31개 시·군은 새 주소의 도착 버스가 옛 주소의 절반 아래, 울산·목포·여수·군산·구미는 정상 코드로 0대, 사천은 99.
 * 제주는 코드 39 가 39010(제주시)·39020(서귀포시)로 갈렸고, 한 정류장의 버스가 두 코드에 나뉘어 나와 둘을 합쳐요.
 * 대구·창원 등 나머지는 새 주소가 같거나 더 많아요.
 * 경기·울산은 지역이 직접 내는 API({@link RegionBusClient})를 먼저 묻고, 실패했을 때만 여기 주소로 내려와요.
 * 인증키는 환경변수 TAGO_KEY(디코딩된 원본)로만 주입(코드/깃에 미포함).
 */
@Slf4j
@Component
public class TagoClient {

    private static final String BASE =
            "https://apis.data.go.kr/1613000/ArvlInfo/GetSttnAcctoArvlPrearngeInfoList";
    static final String OLD_BASE =
            "https://apis.data.go.kr/1613000/ArvlInfoInqireService/getSttnAcctoArvlPrearngeInfoList";
    /** 새 주소의 답을 믿지 못해 옛 주소를 꼭 확인하는 도시. 경기(31…)는 앞자리로 본다. */
    private static final Set<String> CHECK_OLD = Set.of(
            "26",             // 울산
            "35020",          // 군산
            "36010", "36020", // 목포 · 여수
            "37050",          // 구미
            "38060");         // 사천
    /** 정류장 자료(CSV)의 제주 코드. 옛 주소만 알아듣는다. */
    private static final String JEJU = "39";
    private static final String UA = "Mozilla/5.0 (compatible; daero/1.0; +https://daero.duckdns.org)";
    private static final long TTL_MS = 15_000;
    private static final int MAX_CACHE = 50_000;
    /** 두 주소를 합쳐 기다리는 시간. 앱이 5초에 끊으므로 그 안에 답한다. */
    static final int BUDGET_CHECK_MS = 4_300;
    /** 새 주소를 믿는 도시에서 «비었음»을 확인할 때는 짧게. */
    static final int BUDGET_EMPTY_MS = 2_000;
    /** 길찾기가 남의 결과를 나눠 쓰는 시간(daero.realtime.share-ms)과 같다. */
    private static final long PARTIAL_OVER_MS = 60_000;

    private final String serviceKey;
    private final ObjectMapper om;
    private final RegionBusClient region;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    /** 지역 API 없이 TAGO 만 쓴다. */
    public TagoClient(String serviceKey, ObjectMapper om) {
        this(serviceKey, om, new RegionBusClient("", 0, om));
    }

    @Autowired
    public TagoClient(@Value("${tago.service-key:}") String serviceKey, ObjectMapper om, RegionBusClient region) {
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.om = om;
        this.region = region;
    }

    public boolean isEnabled() {
        return !serviceKey.isBlank();
    }

    /** 원본을 부르지 않고 maxAgeMs 안에 받아 둔 결과만 돌려줘요. 없으면 null. */
    public RealtimeLookup.Aged peek(String cityCode, String nodeId, long maxAgeMs) {
        if (cityCode == null || nodeId == null) return null;
        Cached c = cache.get(cityCode + "|" + nodeId);
        if (c == null) return null;
        long age = System.currentTimeMillis() - c.ts;
        return age <= maxAgeMs ? new RealtimeLookup.Aged(c.result, age) : null;
    }

    /** 정류소(cityCode, nodeId)의 실시간 도착 목록. 미설정/실패 시 빈 목록(캐시 있으면 캐시). */
    public List<BusArrival> arrivals(String cityCode, String nodeId) {
        return lookup(cityCode, nodeId).arrivals();
    }

    /** 정류소 조회 + 결과 종류. 정상·버스 없음만 15초 캐시하고, 실패는 캐시하지 않는다(직전 캐시가 있으면 그 목록을 함께 준다). */
    public RealtimeLookup lookup(String cityCode, String nodeId) {
        if (!isEnabled() || cityCode == null || nodeId == null) return RealtimeLookup.disabled();
        String key = cityCode + "|" + nodeId;
        long now = System.currentTimeMillis();
        Cached c = cache.get(key);
        if (c != null && !c.partial && now - c.ts < TTL_MS) return c.result;
        if (region.supports(cityCode, nodeId)) {
            RealtimeLookup direct = region.lookup(cityCode, nodeId);
            if (direct.status() != RealtimeLookup.Status.ERROR) return keep(key, direct);
            // TAGO 가 모르는 번호는 물어도 «버스 없음»이라 잘못 답한다. 실패를 실패로 알린다
            if (region.onlySource(cityCode, nodeId))
                return RealtimeLookup.error(c != null ? c.result.arrivals() : null, direct.detail());
        }
        String query = query(cityCode, nodeId);
        boolean check = cityCode.startsWith("31") || CHECK_OLD.contains(cityCode);
        int budget = check ? BUDGET_CHECK_MS : BUDGET_EMPTY_MS;
        RealtimeLookup r = JEJU.equals(cityCode)
                ? merge(ask(BASE + query("39010", nodeId), BUDGET_EMPTY_MS / 2), ask(BASE + query("39020", nodeId), BUDGET_EMPTY_MS / 2))
                : ask(BASE + query, BUDGET_EMPTY_MS);
        if (check || r.status() != RealtimeLookup.Status.OK) {
            // 옛 주소를 기다리는 동안 길찾기가 먼저 쓸 수 있게 둔다(peek 만 보고, 정류장 조회는 보지 않는다)
            // 최근에 받아 둔 온전한 답이 있으면 덮지 않는다
            boolean keep = c != null && !c.partial && now - c.ts < PARTIAL_OVER_MS;
            if (r.status() == RealtimeLookup.Status.OK && !keep) cache.put(key, new Cached(System.currentTimeMillis(), r, true));
            int left = (int) Math.max(500, budget - (System.currentTimeMillis() - now));
            r = better(r, ask(OLD_BASE + query, left), check);
        }
        if (r.status() == RealtimeLookup.Status.ERROR) {
            log.warn("[tago] 도착조회 실패 city={} node={}: {}", cityCode, nodeId, r.detail());
            return RealtimeLookup.error(c != null ? c.result.arrivals() : null, r.detail());
        }
        if (r.status() == RealtimeLookup.Status.NO_ARRIVALS) log.debug("[tago] 버스 없음 city={} node={}", cityCode, nodeId);
        return keep(key, r);
    }

    private RealtimeLookup keep(String key, RealtimeLookup r) {
        cache.put(key, new Cached(System.currentTimeMillis(), r, false));
        if (cache.size() > MAX_CACHE) cache.clear();
        return r;
    }

    private String query(String cityCode, String nodeId) {
        return "?serviceKey=" + enc(serviceKey)
                + "&cityCode=" + enc(cityCode) + "&nodeId=" + enc(nodeId)
                + "&numOfRows=50&pageNo=1&_type=json";
    }

    /** 두 코드의 답을 도착이 빠른 순으로 합친다. 한쪽이 오류면 다른 쪽만, 둘 다 오류면 첫 오류. */
    static RealtimeLookup merge(RealtimeLookup a, RealtimeLookup b) {
        if (a.status() == RealtimeLookup.Status.ERROR) return b.status() == RealtimeLookup.Status.ERROR ? a : b;
        if (b.status() == RealtimeLookup.Status.ERROR) return a;
        List<BusArrival> all = new ArrayList<>(a.arrivals());
        all.addAll(b.arrivals());
        all.sort(Comparator.comparingInt(BusArrival::etaSec));
        return RealtimeLookup.of(all, a.detail());
    }

    /** 한 주소에 묻는다. 연결 실패·시간 초과·HTTP 오류·한도 초과 XML 은 그 주소만의 사정일 수 있어 던지지 않고 ERROR 로 준다. */
    private RealtimeLookup ask(String url, int readMs) {
        try {
            return parse(get(url, readMs));
        } catch (Exception e) {
            return RealtimeLookup.error(null, e.getMessage());
        }
    }

    /**
     * 새 주소와 옛 주소의 답 가운데 버스가 더 많은 쪽. 옛 주소를 못 들었으면 새 주소의 답을 쓰되,
     * 새 주소가 비어 있기로 알려진 도시(check)의 «버스 없음»은 믿을 수 없어 실패로 둔다.
     */
    static RealtimeLookup better(RealtimeLookup fresh, RealtimeLookup old, boolean check) {
        if (old.status() == RealtimeLookup.Status.ERROR)
            return check && fresh.status() == RealtimeLookup.Status.NO_ARRIVALS ? old : fresh;
        if (fresh.status() == RealtimeLookup.Status.ERROR) return old;
        return old.arrivals().size() > fresh.arrivals().size() ? old : fresh;
    }

    /**
     * 응답 본문 → 결과. resultCode 00 정상, 03 데이터 없음(버스 없음), 그 밖(22 한도 초과, 30 키 미등록 등)은 실패.
     * 한도 초과 때는 JSON 대신 XML 이 오므로 readTree 가 실패해 예외 → 실패로 센다.
     */
    RealtimeLookup parse(String body) throws Exception {
        List<BusArrival> out = new ArrayList<>();
        JsonNode root = om.readTree(body);
        // 새 주소는 오류일 때 response 껍데기 없이 {"header":{…}} 만 보낸다
        JsonNode header = root.path("response").path("header");
        if (header.isMissingNode()) header = root.path("header");
        String code = header.path("resultCode").asText("");
        String detail = "resultCode=" + code + " " + header.path("resultMsg").asText("");
        if ("03".equals(code)) return RealtimeLookup.of(out, detail);
        if (!"00".equals(code)) return RealtimeLookup.error(null, detail);
        JsonNode item = root.path("response").path("body").path("items").path("item");
        if (item.isMissingNode() || item.isNull()) return RealtimeLookup.of(out, detail);
        if (item.isArray()) { for (JsonNode n : item) out.add(toArrival(n)); }
        else out.add(toArrival(item)); // 1건이면 객체
        return RealtimeLookup.of(out, detail);
    }

    private BusArrival toArrival(JsonNode n) {
        return new BusArrival(
                n.path("routeno").asText(""),
                n.path("routetp").asText(""),
                n.path("arrprevstationcnt").asInt(0),
                n.path("arrtime").asInt(0));
    }

    /** 시험에서 바꿔 끼우려고 패키지 공개. */
    String get(String apiUrl, int readMs) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(apiUrl).openConnection();
        try {
            con.setRequestMethod("GET");
            con.setRequestProperty("User-Agent", UA); // data.go.kr WAF 통과 필수
            con.setRequestProperty("Accept", "application/json");
            con.setConnectTimeout(1500);
            con.setReadTimeout(readMs);
            int code = con.getResponseCode();
            var is = code == 200 ? con.getInputStream() : con.getErrorStream();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                if (code != 200) throw new Exception("HTTP " + code);
                return sb.toString();
            }
        } finally {
            con.disconnect();
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** partial: 새 주소의 답만 들어 있고 옛 주소를 아직 기다리는 중. */
    private record Cached(long ts, RealtimeLookup result, boolean partial) {}
}
