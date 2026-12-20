package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** TAGO 응답 해석 — resultCode 로 정상·버스 없음·실패를 나눈다. 네트워크 없음. */
class TagoClientTest {

    private final TagoClient c = new TagoClient("dummy", new ObjectMapper());

    @Test
    void 여러건과_한건_모두_읽는다() throws Exception {
        RealtimeLookup many = c.parse("""
                {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},
                 "body":{"items":{"item":[
                   {"routeno":"1003","routetp":"급행버스","arrprevstationcnt":3,"arrtime":240},
                   {"routeno":26,"routetp":"일반버스","arrprevstationcnt":1,"arrtime":60}]}}}}""");
        assertThat(many.status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(many.arrivals()).extracting(BusArrival::routeNo).containsExactly("1003", "26");

        RealtimeLookup one = c.parse("""
                {"response":{"header":{"resultCode":"00"},
                 "body":{"items":{"item":{"routeno":"5-1","arrprevstationcnt":2,"arrtime":120}}}}}""");
        assertThat(one.arrivals()).hasSize(1);
        assertThat(one.arrivals().get(0).etaMin()).isEqualTo(2);
    }

    @Test
    void 정상인데_목록이_비면_버스없음() throws Exception {
        RealtimeLookup r = c.parse("""
                {"response":{"header":{"resultCode":"00"},"body":{"items":"","totalCount":0}}}""");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        RealtimeLookup nodata = c.parse("{\"response\":{\"header\":{\"resultCode\":\"03\",\"resultMsg\":\"NODATA_ERROR\"}}}");
        assertThat(nodata.status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
    }

    @Test
    void 한도초과_코드는_실패() throws Exception {
        RealtimeLookup r = c.parse("{\"response\":{\"header\":{\"resultCode\":\"22\",\"resultMsg\":\"LIMITED\"}}}");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.ERROR);
    }

    @Test
    void XML_오류응답은_파싱_예외() {
        assertThatThrownBy(() -> c.parse("<OpenAPI_ServiceResponse><cmmMsgHeader/></OpenAPI_ServiceResponse>"))
                .isInstanceOf(Exception.class);
    }
}
