package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 경기도·울산 응답 해석과 TAGO 로 넘어가는 조건. 네트워크 없음. */
class RegionBusClientTest {

    private static final String GG = """
            {"response":{"comMsgHeader":"","msgHeader":{"resultCode":0,"resultMessage":"정상적으로 처리되었습니다."},
             "msgBody":{"busArrivalList":[
              {"flag":"PASS","locationNo1":7,"locationNo2":12,"predictTime1":8,"predictTime2":15,"predictTimeSec1":502,"predictTimeSec2":930,"routeName":"062A","routeTypeCd":30},
              {"flag":"PASS","locationNo1":3,"locationNo2":"","predictTime1":4,"predictTime2":"","predictTimeSec1":249,"predictTimeSec2":"","routeName":56,"routeTypeCd":13},
              {"flag":"PASS","locationNo1":2,"locationNo2":"","predictTime1":3,"predictTime2":"","predictTimeSec1":"","predictTimeSec2":"","routeName":"M4101","routeTypeCd":14},
              {"flag":"PASS","locationNo1":"","locationNo2":"","predictTime1":"","predictTime2":"","predictTimeSec1":"","predictTimeSec2":"","routeName":"99","routeTypeCd":13}]}}}""";
    private static final String GG_ONE = """
            {"response":{"msgHeader":{"resultCode":0},"msgBody":{"busArrivalList":
              {"locationNo1":1,"locationNo2":"","predictTimeSec1":0,"predictTimeSec2":"","routeName":"3-1","routeTypeCd":77}}}}""";
    private static final String GG_NONE = """
            {"response":{"comMsgHeader":"","msgHeader":{"resultCode":4,"resultMessage":"결과가 존재하지 않습니다."}}}""";
    private static final String US = """
            <tableInfo><totalCnt>2</totalCnt><resultCode>200</resultCode><resultMsg>SUCCESS</resultMsg><list>
              <row><PREVSTOPCNT>6</PREVSTOPCNT><ARRIVALTIME>541</ARRIVALTIME><ROUTENM>134</ROUTENM></row>
              <row><PREVSTOPCNT>5</PREVSTOPCNT><ARRIVALTIME>418</ARRIVALTIME><ROUTENM>2100(노포동 방면)</ROUTENM></row>
            </list></tableInfo>""";
    private static final String US_NAME_ONLY = """
            <tableInfo><totalCnt>1</totalCnt><resultCode>200</resultCode><list>
              <row><RNUM>1</RNUM><STOPID>195027907</STOPID><STOPNM>제전입구</STOPNM></row></list></tableInfo>""";
    private static final String TAGO_ONE = """
            {"response":{"header":{"resultCode":"00"},
             "body":{"items":{"item":{"routeno":"365","arrprevstationcnt":2,"arrtime":120}}}}}""";

    /** 정해 둔 답을 주고 부른 주소를 적는다. null 이면 연결 거절. */
    private static class Fake extends RegionBusClient {
        String body;
        int refusals;
        final List<String> urls = new ArrayList<>();
        Fake(String body, int cap) { super("dummy", cap, new ObjectMapper()); this.body = body; }
        @Override String get(String url) throws Exception {
            urls.add(url);
            if (refusals-- > 0) throw new KeyRefused();
            if (body == null) throw new java.net.ConnectException("Connection refused");
            return body;
        }
    }

    private static class Tago extends TagoClient {
        int calls;
        Tago(RegionBusClient region) { super("dummy", new ObjectMapper(), region); }
        @Override String get(String url, int readMs) { calls++; return TAGO_ONE; }
    }

    private final RegionBusClient c = new RegionBusClient("dummy", 10, new ObjectMapper());

    @Test
    void 경기도는_노선마다_두_대까지_빠른_순으로_읽는다() throws Exception {
        RealtimeLookup r = c.parseGyeonggi(GG);
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(r.arrivals()).containsExactly(
                new BusArrival("M4101", "광역급행버스", 2, 180),
                new BusArrival("56", "일반버스", 3, 249),
                new BusArrival("062A", "마을버스", 7, 502),
                new BusArrival("062A", "마을버스", 12, 930));
        assertThat(c.parseGyeonggi(GG_ONE).arrivals()).containsExactly(new BusArrival("3-1", "", 1, 0));
    }

    @Test
    void 결과_없음은_버스없음이고_다른_코드는_실패() throws Exception {
        assertThat(c.parseGyeonggi(GG_NONE).status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(c.parseGyeonggi("{\"response\":{\"msgHeader\":{\"resultCode\":1}}}").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(c.parseGyeonggi("{\"errorCode\":\"E403\"}").status()).isEqualTo(RealtimeLookup.Status.ERROR);
    }

    @Test
    void 울산은_시각이_빠진_줄을_버스없음으로_읽는다() throws Exception {
        assertThat(c.parseUlsan(US).arrivals()).containsExactly(
                new BusArrival("2100(노포동 방면)", "", 5, 418), new BusArrival("134", "", 6, 541));
        assertThat(c.parseUlsan(US_NAME_ONLY).status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(c.parseUlsan("<tableInfo><resultCode>200</resultCode><list/></tableInfo>").status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(c.parseUlsan("<tableInfo><resultCode>500</resultCode></tableInfo>").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThatThrownBy(() -> c.parseUlsan("<!DOCTYPE a [<!ENTITY x SYSTEM \"file:///etc/hostname\">]><a>&x;</a>")).isInstanceOf(Exception.class);
    }

    @Test
    void 키가_있고_아는_정류장일_때만_맡는다() {
        assertThat(c.supports("31010", "GGB201000156")).isTrue();
        assertThat(c.supports("26", "USB195030614")).isTrue();
        assertThat(c.supports("23", "ICB168000001")).isFalse();
        // 서울·인천으로 적힌 경기도 번호는 맡고, 서울 번호나 먼 도시로 적힌 것은 맡지 않는다
        assertThat(c.supports("11", "GGB114000223")).isTrue();
        assertThat(c.supports("23", "GGB163000502")).isTrue();
        assertThat(c.supports("11", "SEB101000230")).isFalse();
        assertThat(c.supports("32390", "GGB277103918")).isFalse();
        assertThat(c.supports("31010", "GGB1&x=2")).isFalse();
        assertThat(new RegionBusClient("", 10, new ObjectMapper()).supports("31010", "GGB201000156")).isFalse();
    }

    @Test
    void 지역이_답하면_TAGO를_부르지_않고_15초_동안_나눠_쓴다() {
        Fake f = new Fake(GG, 10);
        Tago t = new Tago(f);
        assertThat(t.lookup("31010", "GGB201000156").arrivals()).hasSize(4);
        assertThat(t.lookup("31010", "GGB201000156").arrivals()).hasSize(4);
        assertThat(f.urls).containsExactly(RegionBusClient.GYEONGGI + "201000156");
        assertThat(t.calls).isZero();
        f.body = US;
        assertThat(t.lookup("26", "USB195030614").arrivals()).hasSize(2);
        assertThat(f.urls).last().isEqualTo(RegionBusClient.ULSAN + "195030614");
        // 버스 없음도 그대로 믿는다
        f.body = GG_NONE;
        assertThat(t.lookup("31010", "GGB201000157").status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(t.calls).isZero();
    }

    @Test
    void 지역이_실패하면_TAGO로_넘어가고_거듭_실패하면_쉰다() {
        Fake f = new Fake(null, 100);
        Tago t = new Tago(f);
        for (int i = 0; i < 8; i++)
            assertThat(t.lookup("31010", "GGB20100010" + i).arrivals()).hasSize(1);
        assertThat(f.urls).hasSize(RegionBusClient.BREAKER_FAILURES);
    }

    @Test
    void TAGO가_모르는_번호는_실패를_버스없음으로_바꾸지_않는다() {
        Fake f = new Fake("{\"response\":{\"msgHeader\":{\"resultCode\":1}}}", 100);
        Tago t = new Tago(f);
        assertThat(t.lookup("23", "GGB166000323").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(t.lookup("11", "GGB114000223").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(t.calls).isZero();
        assertThat(t.lookup("31010", "GGB201000156").status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(t.calls).isPositive();
    }

    @Test
    void 키_거절만_바로_다시_묻고_세_번이면_그만둔다() {
        Fake f = new Fake(GG, 100);
        f.refusals = 2;
        assertThat(f.lookup("31010", "GGB201000008").status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(f.urls).hasSize(3);

        f.refusals = 99;
        RealtimeLookup r = f.lookup("31010", "GGB201000008");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(r.detail()).contains("HTTP 401");
        assertThat(f.urls).hasSize(3 + RegionBusClient.TRIES_ON_REFUSAL);

        Fake down = new Fake(null, 100);
        down.lookup("31010", "GGB201000008");
        assertThat(down.urls).as("연결 실패는 한 번만").hasSize(1);

        Fake capped = new Fake(GG, 2);
        capped.refusals = 99;
        capped.lookup("31010", "GGB201000008");
        assertThat(capped.urls).as("다시 묻는 것도 하루 상한 안에서").hasSize(2);
    }

    @Test
    void 하루_상한을_넘으면_TAGO로_묻고_다음_날_다시_부른다() {
        Fake f = new Fake(GG, 2);
        Tago t = new Tago(f);
        for (int i = 0; i < 4; i++) t.lookup("31010", "GGB20100010" + i);
        assertThat(f.urls).hasSize(2);
        assertThat(t.calls).isPositive();
        LocalDate tomorrow = LocalDate.now(RealtimeEnricher.KST).plusDays(1);
        assertThat(f.take(tomorrow)).isTrue();
        assertThat(f.take(tomorrow)).isTrue();
        assertThat(f.take(tomorrow)).isFalse();
    }
}
