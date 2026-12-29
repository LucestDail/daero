package com.daero.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TAGO(국가대중교통정보센터) 버스도착정보 조회 — 정류소별 실시간 도착예정.
 * data.go.kr 게이트웨이가 User-Agent 없으면 403 → UA 필수. 갱신 10~20초라 15초 캐시.
 * 2026-12-29 국토교통부 공지로 새 주소(ArvlInfo, 오퍼레이션 첫 글자 대문자)를 써요. 옛 주소는 2027-03-29쯤 멈춰요.
 * 새 주소는 제주 옛 코드 39(새 코드 39010)와 사천 38060 등 20개 도시에 99 로 답해요(2026-12-30 실측). 그때만 옛 주소에 한 번 더 물어요.
 * 인증키는 환경변수 TAGO_KEY(디코딩된 원본)로만 주입(코드/깃에 미포함).
 */
@Slf4j
@Component
public class TagoClient {

    private static final String BASE =
            "https://apis.data.go.kr/1613000/ArvlInfo/GetSttnAcctoArvlPrearngeInfoList";
    static final String OLD_BASE =
            "https://apis.data.go.kr/1613000/ArvlInfoInqireService/getSttnAcctoArvlPrearngeInfoList";
    private static final String UA = "Mozilla/5.0 (compatible; daero/1.0; +https://daero.duckdns.org)";
    private static final long TTL_MS = 15_000;
    private static final int MAX_CACHE = 50_000;

    private final String serviceKey;
    private final ObjectMapper om;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public TagoClient(@Value("${tago.service-key:}") String serviceKey, ObjectMapper om) {
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.om = om;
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
        if (c != null && now - c.ts < TTL_MS) return c.result;
        RealtimeLookup r;
        try {
            String query = "?serviceKey=" + enc(serviceKey)
                    + "&cityCode=" + enc(cityCode) + "&nodeId=" + enc(nodeId)
                    + "&numOfRows=50&pageNo=1&_type=json";
            r = parse(get(BASE + query));
            // 오류 «답»일 때만 옛 주소로. 연결 거절·시간 초과는 같은 관문이라 다시 물어도 같고 두 배로 기다리게 된다.
            if (r.status() == RealtimeLookup.Status.ERROR) r = askOld(query, r);
        } catch (Exception e) {
            r = RealtimeLookup.error(null, e.getMessage());
        }
        if (r.status() == RealtimeLookup.Status.ERROR) {
            log.warn("[tago] 도착조회 실패 city={} node={}: {}", cityCode, nodeId, r.detail());
            return RealtimeLookup.error(c != null ? c.result.arrivals() : null, r.detail());
        }
        if (r.status() == RealtimeLookup.Status.NO_ARRIVALS) log.debug("[tago] 버스 없음 city={} node={}", cityCode, nodeId);
        cache.put(key, new Cached(now, r));
        if (cache.size() > MAX_CACHE) cache.clear();
        return r;
    }

    private RealtimeLookup askOld(String query, RealtimeLookup fromNew) {
        try {
            RealtimeLookup old = parse(get(OLD_BASE + query));
            return old.status() == RealtimeLookup.Status.ERROR ? fromNew : old;
        } catch (Exception e) {
            return fromNew;
        }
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
    String get(String apiUrl) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(apiUrl).openConnection();
        try {
            con.setRequestMethod("GET");
            con.setRequestProperty("User-Agent", UA); // data.go.kr WAF 통과 필수
            con.setRequestProperty("Accept", "application/json");
            con.setConnectTimeout(1500);
            // TAGO 응답은 0.1~3초로 들쭉날쭉하다(2026-12-08 실측 p50 1.4초·최대 3.0초). 2.5초면 하루 155건이
            // 시간 초과였다. 경로 응답에 붙이는 쪽은 RealtimeEnricher 가 0.9초에서 따로 끊으니 여기는 넉넉히 둔다.
            con.setReadTimeout(5000);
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

    private record Cached(long ts, RealtimeLookup result) {}
}
