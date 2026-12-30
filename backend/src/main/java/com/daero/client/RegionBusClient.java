package com.daero.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 경기도·울산이 직접 내는 버스도착 API(디지털융합플랫폼 api.koreaconnect.kr 경유).
 * TAGO 보다 빠르고(0.1초) 새 값을 준다. 2026-12-30 실측: 경기 84곳에서 333대(TAGO 옛 주소 102대),
 * 울산은 대수가 같지만 TAGO 옛 주소는 1.5~4분 묵은 값을 되풀이한다.
 * 실패(ERROR)면 부르는 쪽({@link TagoClient})이 TAGO 로 넘어간다. 하루 상한을 넘거나 연속 실패로 쉬는 동안도 ERROR 다.
 * 인증키는 환경변수 KOREACONNECT_API_KEY 로만 주입하고 머리말에 실어, 주소나 로그에 남지 않는다.
 */
@Slf4j
@Component
public class RegionBusClient {

    /** 플랫폼이 공공데이터포털 API 에 함께 쓰는 앞자리(우리 계정 번호가 아니다). */
    private static final String BASE = "https://api.koreaconnect.kr/01/1/2603101713597416530PDP";
    static final String GYEONGGI = BASE + "/LOGIS/6410000/busarrivalservice/v2/getBusArrivalListv2?format=json&stationId=";
    static final String ULSAN = BASE + "/PUBAD/UlsanAPI/getBusArrivalInfo.xo?pageNo=1&numOfRows=50&stopid=";
    private static final String KEY_HEADER = "api_user_key_id";
    private static final String UA = "Mozilla/5.0 (compatible; daero/1.0; +https://daero.duckdns.org)";
    private static final Pattern GYEONGGI_NODE = Pattern.compile("GGB\\d{6,12}");
    private static final Pattern ULSAN_NODE = Pattern.compile("USB\\d{6,12}");
    static final int CONNECT_MS = 800;
    static final int READ_MS = 1_200;
    /**
     * 플랫폼 서버 여러 대 중 일부가 멀쩡한 키를 401(AGW-E40102)로 거절할 때가 있다. 2026-12-31 02시: 새 연결 20번 중 10번,
     * 거절한 서버는 시계도 3~13분 늦었다. 거절은 0.06초 만에 오니 바로 다시 물어 다른 서버로 간다.
     */
    static final int TRIES_ON_REFUSAL = 3;
    static final int BREAKER_FAILURES = 5;
    private static final long BREAKER_OPEN_MS = 300_000;
    /** 경기도 노선 종류 번호 → TAGO 가 쓰던 이름. 모르는 번호는 비워 둔다. */
    private static final Map<Integer, String> GYEONGGI_TYPES = Map.of(
            11, "직행좌석버스", 12, "좌석버스", 13, "일반버스", 14, "광역급행버스",
            21, "직행좌석버스", 22, "좌석버스", 23, "일반버스", 30, "마을버스");

    private final String apiKey;
    private final int dailyCap;
    private final ObjectMapper om;
    private final CircuitBreaker breaker = new CircuitBreaker("region-bus", BREAKER_FAILURES, BREAKER_OPEN_MS);
    private LocalDate day;
    private int used;

    @Autowired
    public RegionBusClient(@Value("${koreaconnect.api-key:}") String apiKey,
                           @Value("${koreaconnect.daily-cap:3000}") int dailyCap, ObjectMapper om) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.dailyCap = dailyCap;
        this.om = om;
    }

    /** 키가 있고, 이 API 가 아는 도시·정류장 번호인지. */
    public boolean supports(String cityCode, String nodeId) {
        return !apiKey.isEmpty() && (isGyeonggi(cityCode, nodeId) || isUlsan(cityCode, nodeId));
    }

    /**
     * 경기도 번호(GGB…)인데 정류장 자료에 서울·인천으로 적힌 곳이 6,572곳 있다. TAGO 는 이 번호를 몰라 늘 «버스 없음»이라
     * 하고 경기도 API 는 답한다(2026-12-30, 50곳에서 0대와 291대). 그 밖의 도시로 적힌 곳은 경기도 API 에도 자료가 없다.
     */
    private static boolean isGyeonggi(String cityCode, String nodeId) {
        return (cityCode.startsWith("31") || "11".equals(cityCode) || "23".equals(cityCode))
                && GYEONGGI_NODE.matcher(nodeId).matches();
    }

    /** TAGO 가 모르는 번호(서울·인천으로 적힌 경기도 번호)라 넘어갈 곳이 없는지. */
    boolean onlySource(String cityCode, String nodeId) {
        return !cityCode.startsWith("31") && isGyeonggi(cityCode, nodeId);
    }

    private static boolean isUlsan(String cityCode, String nodeId) {
        return "26".equals(cityCode) && ULSAN_NODE.matcher(nodeId).matches();
    }

    /** 도착이 빠른 순. 던지지 않고, 답을 못 받으면 ERROR 를 준다. */
    public RealtimeLookup lookup(String cityCode, String nodeId) {
        if (!supports(cityCode, nodeId)) return RealtimeLookup.disabled();
        if (!breaker.allow()) return RealtimeLookup.error(null, "잠시 쉬는 중");
        if (!take(LocalDate.now(RealtimeEnricher.KST))) {
            breaker.release();
            return RealtimeLookup.error(null, "하루 상한 " + dailyCap + "번을 다 씀");
        }
        RealtimeLookup r;
        try {
            String id = nodeId.substring(3);
            r = isUlsan(cityCode, nodeId) ? parseUlsan(fetch(ULSAN + id)) : parseGyeonggi(fetch(GYEONGGI + id));
        } catch (Exception e) {
            r = RealtimeLookup.error(null, e.getClass().getSimpleName() + " " + e.getMessage());
        }
        if (r.status() != RealtimeLookup.Status.ERROR) {
            breaker.success();
            return r;
        }
        log.warn("[region-bus] 도착조회 실패 city={} node={}: {}", cityCode, nodeId, r.detail());
        if (breaker.failure()) log.warn("[region-bus] 연속 실패 → {}분 동안 TAGO 만 써요", BREAKER_OPEN_MS / 60_000);
        return r;
    }

    /** 오늘 몫에서 한 번을 쓴다. 다 썼으면 false. 날이 바뀌면 어제 쓴 수를 남기고 다시 센다. */
    synchronized boolean take(LocalDate today) {
        if (!today.equals(day)) {
            if (day != null) log.info("[region-bus] {} 하루 {}번 불렀어요(상한 {})", day, used, dailyCap);
            day = today;
            used = 0;
        }
        if (used >= dailyCap) return false;
        if (++used == dailyCap) log.warn("[region-bus] 오늘 상한 {}번을 다 썼어요. 자정까지 TAGO 만 써요", dailyCap);
        return true;
    }

    /** resultCode 0 정상, 4 결과 없음(버스 없음), 그 밖은 실패. 노선마다 한 줄에 버스가 두 대까지 들어 있다. */
    RealtimeLookup parseGyeonggi(String body) throws Exception {
        JsonNode res = om.readTree(body).path("response");
        String code = res.path("msgHeader").path("resultCode").asText("");
        String detail = "resultCode=" + code + " " + res.path("msgHeader").path("resultMessage").asText("");
        if ("4".equals(code)) return RealtimeLookup.of(List.of(), detail);
        if (!"0".equals(code)) return RealtimeLookup.error(null, detail);
        List<BusArrival> out = new ArrayList<>();
        JsonNode list = res.path("msgBody").path("busArrivalList");
        if (list.isArray()) { for (JsonNode n : list) addGyeonggi(n, out); }
        else if (list.isObject()) addGyeonggi(list, out); // 1건이면 객체
        return sorted(out, detail);
    }

    private static void addGyeonggi(JsonNode n, List<BusArrival> out) {
        String type = GYEONGGI_TYPES.getOrDefault(n.path("routeTypeCd").asInt(0), "");
        for (String i : new String[]{"1", "2"}) {
            // 오는 버스가 없으면 빈 글자다. 초가 없고 분만 있으면 분을 쓴다
            int sec = n.path("predictTimeSec" + i).asInt(-1);
            if (sec < 0) {
                int min = n.path("predictTime" + i).asInt(-1);
                if (min < 0) continue;
                sec = min * 60;
            }
            out.add(new BusArrival(n.path("routeName").asText(""), type, n.path("locationNo" + i).asInt(0), sec));
        }
    }

    /** resultCode 200 정상. 오는 버스가 없으면 줄이 없거나, 정류장 이름만 있고 노선·시각이 빠진 줄이 하나 온다. */
    RealtimeLookup parseUlsan(String body) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setExpandEntityReferences(false);
        Element root = f.newDocumentBuilder().parse(new InputSource(new StringReader(body))).getDocumentElement();
        String code = text(root, "resultCode");
        String detail = "resultCode=" + code + " " + text(root, "resultMsg");
        if (!"200".equals(code)) return RealtimeLookup.error(null, detail);
        List<BusArrival> out = new ArrayList<>();
        NodeList rows = root.getElementsByTagName("row");
        for (int i = 0; i < rows.getLength(); i++) {
            Element row = (Element) rows.item(i);
            String route = text(row, "ROUTENM"), sec = text(row, "ARRIVALTIME"), left = text(row, "PREVSTOPCNT");
            if (route.isEmpty() || !sec.matches("\\d{1,6}")) continue;
            out.add(new BusArrival(route, "", left.matches("\\d{1,4}") ? Integer.parseInt(left) : 0, Integer.parseInt(sec)));
        }
        return sorted(out, detail);
    }

    private static RealtimeLookup sorted(List<BusArrival> out, String detail) {
        out.sort(Comparator.comparingInt(BusArrival::etaSec));
        return RealtimeLookup.of(out, detail);
    }

    private static String text(Element e, String tag) {
        NodeList l = e.getElementsByTagName(tag);
        return l.getLength() == 0 ? "" : l.item(0).getTextContent().trim();
    }

    /** 키 거절(401)만 바로 다시 묻는다. 시간 초과나 다른 오류는 기다림이 길어지니 한 번으로 끝낸다. 다시 묻는 것도 하루 몫에 센다. */
    private String fetch(String url) throws Exception {
        for (int i = 1; ; i++) {
            try {
                return get(url);
            } catch (KeyRefused e) {
                if (i >= TRIES_ON_REFUSAL || !take(LocalDate.now(RealtimeEnricher.KST))) throw e;
            }
        }
    }

    static class KeyRefused extends java.io.IOException {
        KeyRefused() { super("HTTP 401"); }
    }

    /** 시험에서 바꿔 끼우려고 패키지 공개. */
    String get(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            con.setInstanceFollowRedirects(false); // 키를 실은 머리말이 다른 곳으로 가지 않게
            con.setRequestProperty(KEY_HEADER, apiKey);
            con.setRequestProperty("User-Agent", UA);
            con.setConnectTimeout(CONNECT_MS);
            con.setReadTimeout(READ_MS);
            int code = con.getResponseCode();
            if (code == 401) throw new KeyRefused();
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            try (InputStream in = con.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            con.disconnect();
        }
    }
}
