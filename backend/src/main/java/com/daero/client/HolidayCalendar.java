package com.daero.client;

import com.daero.raptor.Timetable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 공휴일 달력 — 날짜가 평일·토요일·휴일(일요일·공휴일) 중 어디인지 정한다.
 *
 * <p>함께 넣은 holidays.csv(한국천문연구원 특일 정보 2025~2027, 대체·임시 공휴일 포함)로 시작하고,
 * TAGO 키(같은 data.go.kr 계정 키)가 있으면 하루 한 번 올해·내년을 다시 받아 새로 지정된 임시공휴일을 더한다.
 * 받기에 실패하면 가진 목록을 그대로 쓴다.
 */
@Slf4j
@Component
public class HolidayCalendar {

    private static final String BASE = "http://apis.data.go.kr/B090041/openapi/service/SpcdeInfoService/getRestDeInfo";
    private static final String UA = "Mozilla/5.0 (compatible; daero/1.0; +https://daero.duckdns.org)";

    private final String serviceKey;
    private final ObjectMapper om;
    private final Map<LocalDate, String> holidays = new ConcurrentHashMap<>();
    private ScheduledExecutorService timer;

    public HolidayCalendar(@Value("${tago.service-key:}") String serviceKey, ObjectMapper om) {
        this.serviceKey = serviceKey == null ? "" : serviceKey.trim();
        this.om = om;
        loadBundled();
    }

    @PostConstruct
    void start() {
        if (serviceKey.isBlank()) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "holidays");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(this::refresh, 30, 24 * 3600, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
    }

    /** 공휴일 이름. 공휴일이 아니면 null. */
    public String holidayName(LocalDate d) {
        return holidays.get(d);
    }

    /** 날짜 → Timetable.DAY_*. 공휴일은 일요일과 같은 휴일 시각표. */
    public int dayType(LocalDate d) {
        if (holidays.containsKey(d) || d.getDayOfWeek() == DayOfWeek.SUNDAY) return Timetable.DAY_HOLIDAY;
        if (d.getDayOfWeek() == DayOfWeek.SATURDAY) return Timetable.DAY_SATURDAY;
        return Timetable.DAY_WEEKDAY;
    }

    /** 응답에 쓰는 이름: 평일·토요일·일요일·공휴일 이름. */
    public String label(LocalDate d) {
        String h = holidays.get(d);
        if (h != null) return h;
        return switch (d.getDayOfWeek()) {
            case SATURDAY -> "토요일";
            case SUNDAY -> "일요일";
            default -> "평일";
        };
    }

    public int size() {
        return holidays.size();
    }

    private void loadBundled() {
        try (InputStream is = HolidayCalendar.class.getResourceAsStream("/holidays.csv")) {
            if (is == null) return;
            BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split(",", 2);
                if (p.length < 2 || !p[0].matches("\\d{4}-\\d{2}-\\d{2}")) continue;
                holidays.put(LocalDate.parse(p[0]), p[1].trim());
            }
        } catch (Exception e) {
            log.warn("[holidays] 함께 넣은 목록을 못 읽었어요: {}", e.getMessage());
        }
    }

    void refresh() {
        int year = LocalDate.now(RealtimeEnricher.KST).getYear();
        int added = 0;
        for (int y = year; y <= year + 1; y++) {
            try {
                added += merge(get(BASE + "?serviceKey=" + URLEncoder.encode(serviceKey, StandardCharsets.UTF_8)
                        + "&solYear=" + y + "&numOfRows=100&_type=json"));
            } catch (Exception e) {
                log.info("[holidays] {}년 공휴일 받기 실패(가진 목록 사용): {}", y, e.getMessage());
            }
        }
        if (added > 0) log.info("[holidays] 새 공휴일 {}개 더함(전체 {}개)", added, holidays.size());
    }

    /** 특일 정보 응답에서 isHoliday=Y 인 날을 더한다. 새로 더한 수. */
    int merge(String body) throws Exception {
        JsonNode root = om.readTree(body);
        if (!"00".equals(root.path("response").path("header").path("resultCode").asText(""))) return 0;
        JsonNode item = root.path("response").path("body").path("items").path("item");
        int n = 0;
        for (JsonNode x : item.isArray() ? item : om.createArrayNode().add(item)) {
            if (!"Y".equals(x.path("isHoliday").asText())) continue;
            String d = x.path("locdate").asText("");
            if (d.length() != 8) continue;
            LocalDate date = LocalDate.of(Integer.parseInt(d.substring(0, 4)), Integer.parseInt(d.substring(4, 6)), Integer.parseInt(d.substring(6)));
            if (holidays.putIfAbsent(date, x.path("dateName").asText("공휴일")) == null) n++;
        }
        return n;
    }

    private String get(String apiUrl) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(apiUrl).openConnection();
        try {
            con.setRequestProperty("User-Agent", UA);
            con.setRequestProperty("Accept", "application/json");
            con.setConnectTimeout(3000);
            con.setReadTimeout(10000);
            int code = con.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream is = con.getInputStream()) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            con.disconnect();
        }
    }
}
