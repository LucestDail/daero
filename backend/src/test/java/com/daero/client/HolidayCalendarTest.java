package com.daero.client;

import com.daero.raptor.Timetable;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** 공휴일 달력 — 함께 넣은 목록과 특일 정보 응답 읽기. 네트워크 없음(키 비움). */
class HolidayCalendarTest {

    private final HolidayCalendar cal = new HolidayCalendar("", new ObjectMapper());

    @Test
    void 날짜를_평일_토요일_휴일로_나눈다() {
        assertThat(cal.dayType(LocalDate.of(2026, 12, 22))).isEqualTo(Timetable.DAY_WEEKDAY);  // 화
        assertThat(cal.dayType(LocalDate.of(2026, 12, 26))).isEqualTo(Timetable.DAY_SATURDAY); // 토
        assertThat(cal.dayType(LocalDate.of(2026, 12, 27))).isEqualTo(Timetable.DAY_HOLIDAY);  // 일
        assertThat(cal.dayType(LocalDate.of(2026, 12, 25))).isEqualTo(Timetable.DAY_HOLIDAY);  // 기독탄신일(금)
        assertThat(cal.label(LocalDate.of(2026, 12, 25))).isEqualTo("기독탄신일");
        assertThat(cal.label(LocalDate.of(2026, 12, 22))).isEqualTo("평일");
    }

    @Test
    void 대체공휴일과_설날이_들어_있다() {
        assertThat(cal.dayType(LocalDate.of(2027, 2, 9))).isEqualTo(Timetable.DAY_HOLIDAY);   // 대체공휴일(설날)
        assertThat(cal.holidayName(LocalDate.of(2027, 2, 9))).contains("대체공휴일");
        assertThat(cal.size()).isGreaterThan(50);
    }

    @Test
    void 특일_정보_응답에서_새_공휴일을_더한다() throws Exception {
        String body = "{\"response\":{\"header\":{\"resultCode\":\"00\",\"resultMsg\":\"NORMAL SERVICE.\"},"
                + "\"body\":{\"items\":{\"item\":[{\"dateKind\":\"01\",\"dateName\":\"임시공휴일\",\"isHoliday\":\"Y\",\"locdate\":20261228,\"seq\":1},"
                + "{\"dateKind\":\"01\",\"dateName\":\"기독탄신일\",\"isHoliday\":\"Y\",\"locdate\":20261225,\"seq\":1}]}}}}";
        assertThat(cal.merge(body)).isEqualTo(1); // 12-25 는 이미 있음
        assertThat(cal.dayType(LocalDate.of(2026, 12, 28))).isEqualTo(Timetable.DAY_HOLIDAY);
        assertThat(cal.merge("{\"response\":{\"header\":{\"resultCode\":\"30\"}}}")).isZero();
    }
}
