package com.daero.web;

import com.daero.gtfs.GtfsLoader;
import com.daero.gtfs.model.GtfsFeed;
import com.daero.raptor.Timetable;
import com.daero.raptor.TimetableBuilder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 로드된 GTFS 피드 / 빌드된 Timetable 상태 확인(검증/헬스). */
@RestController
@RequestMapping("/api/gtfs")
@RequiredArgsConstructor
public class GtfsController {

    private final GtfsLoader loader;
    private final TimetableBuilder builder;
    private final com.daero.client.RealtimeEnricher realtime;
    private final PlanCache planCache;
    private final com.daero.client.RailFares railFares;
    private final com.daero.client.HolidayCalendar holidays;

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        GtfsFeed f = loader.getFeed();
        Map<String, Object> m = new LinkedHashMap<>();
        // 원본 피드가 해제(빌드 후)되었거나 스냅샷 로드 모드면, Timetable 기준으로 응답.
        if (f.isEmpty() && builder.getTimetable() != null) {
            Timetable t = builder.getTimetable();
            m.put("loaded", true);
            m.put("mode", "prebuilt/released");
            m.put("stops", t.nStops);
            m.put("patterns", t.nPatterns);
            m.put("note", "원본 피드 해제됨 — routes/trips/stopTimes 카운트는 /api/gtfs/timetable 참조");
            m.put("dayTypes", t.hasDayTypes());
            m.put("holidays", holidays.size());
            m.put("realtime", realtime.stats());
            m.put("railFare", railFares.stats());
            m.put("planCache", planCache.stats());
            m.put("alternatives", PlanController.alternativesStats());
            return m;
        }
        m.put("loaded", !f.isEmpty());
        m.put("stops", f.stops().size());
        m.put("routes", f.routes().size());
        m.put("trips", f.trips().size());
        m.put("stopTimes", f.stopTimes().size());
        m.put("calendars", f.calendars().size());
        m.put("transfers", f.transfers().size());
        m.put("holidays", holidays.size());
        m.put("realtime", realtime.stats());
        m.put("railFare", railFares.stats());
        m.put("planCache", planCache.stats());
        return m;
    }

    /** 컬럼형 Timetable(RAPTOR 입력) 빌드 상태. */
    @GetMapping("/timetable")
    public Map<String, Object> timetable() {
        Timetable t = builder.getTimetable();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("built", t != null);
        m.put("buildMs", builder.getBuildMs());
        if (t != null) {
            m.put("stops", t.nStops);
            m.put("patterns", t.nPatterns);
            m.put("timeEntries", t.arr.length);
            m.put("transferEdges", t.transferTarget.length);
            // 모드별 패턴 분포(지하철/버스/철도 데이터가 실제 들어왔는지 확인)
            Map<String, Integer> byMode = new LinkedHashMap<>();
            for (int p = 0; p < t.nPatterns; p++) {
                String mode = com.daero.gtfs.model.Route.Mode.values()[t.patternMode[p]].name();
                byMode.merge(mode, 1, Integer::sum);
            }
            m.put("patternsByMode", byMode);
            // 요일별 패턴 수(평일만·토요일만·휴일만·모든 요일 …). 요일별 도시철도를 덧붙였는지 확인용
            Map<String, Integer> byDays = new LinkedHashMap<>();
            for (int p = 0; p < t.nPatterns; p++) byDays.merge(daysName(t.patternDays[p]), 1, Integer::sum);
            m.put("patternsByDays", byDays);
            Map<String, Integer> tripsByDays = new LinkedHashMap<>();
            for (byte d : t.tripDays) tripsByDays.merge(daysName(d), 1, Integer::sum);
            m.put("tripsByDays", tripsByDays);
        }
        return m;
    }

    private static String daysName(int d) {
        if (d == Timetable.DAY_ALL) return "all";
        StringBuilder b = new StringBuilder();
        if ((d & Timetable.DAY_WEEKDAY) != 0) b.append("weekday");
        if ((d & Timetable.DAY_SATURDAY) != 0) b.append(b.isEmpty() ? "" : "+").append("saturday");
        if ((d & Timetable.DAY_HOLIDAY) != 0) b.append(b.isEmpty() ? "" : "+").append("holiday");
        return b.toString();
    }
}
