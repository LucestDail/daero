package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 서울 버스도착 응답 해석 — 헤더(headerCd)로 실패·정류장 모름·버스 없음을 나눈다. 네트워크 없음. */
class SeoulBusClientTest {

    private final SeoulBusClient c = new SeoulBusClient("dummy", new ObjectMapper());

    @Test
    void 정상_도착정보() throws Exception {
        RealtimeLookup r = c.parse("""
                {"msgHeader":{"headerCd":"0","headerMsg":"정상적으로 처리되었습니다."},
                 "msgBody":{"itemList":[
                   {"rtNm":"402","arrmsg1":"3분5초후[2번째 전]","busType1":"3"},
                   {"rtNm":"N15","arrmsg1":"운행종료","busType1":"3"}]}}""");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(r.arrivals()).hasSize(1);
        assertThat(r.arrivals().get(0).routeNo()).isEqualTo("402");
        assertThat(r.arrivals().get(0).etaSec()).isEqualTo(185);
        assertThat(r.arrivals().get(0).stopsLeft()).isEqualTo(2);
    }

    @Test
    void 정상이지만_모두_운행종료면_버스없음() throws Exception {
        RealtimeLookup r = c.parse("""
                {"msgHeader":{"headerCd":"0"},"msgBody":{"itemList":[{"rtNm":"402","arrmsg1":"운행종료"}]}}""");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(r.answered()).isTrue();
    }

    @Test
    void headerCd_4는_정류장_모름() throws Exception {
        RealtimeLookup r = c.parse("""
                {"msgHeader":{"headerCd":"4","headerMsg":"결과가 없습니다."},"msgBody":{"itemList":null}}""");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.NOT_FOUND);
        assertThat(r.detail()).contains("headerCd=4");
    }

    @Test
    void 인증키_한도_오류는_실패() throws Exception {
        for (String cd : new String[]{"1", "7", "8"}) {
            RealtimeLookup r = c.parse("{\"msgHeader\":{\"headerCd\":\"" + cd + "\",\"headerMsg\":\"x\"}}");
            assertThat(r.status()).as("headerCd=%s", cd).isEqualTo(RealtimeLookup.Status.ERROR);
            assertThat(r.answered()).isFalse();
        }
    }

    @Test
    void 키_없으면_조회하지_않는다() {
        SeoulBusClient off = new SeoulBusClient("", new ObjectMapper());
        assertThat(off.lookup("02005").status()).isEqualTo(RealtimeLookup.Status.DISABLED);
        assertThat(off.arrivals("02005")).isEmpty();
    }
}
