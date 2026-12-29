package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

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

    @Test
    void 껍데기_없는_오류도_코드를_남긴다() throws Exception {
        RealtimeLookup r = c.parse("{\"header\":{\"resultCode\":\"99\",\"resultMsg\":\"UNKNOWN_ERROR.\"}}");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(r.detail()).contains("99");
    }

    private static final String ERR99 = "{\"header\":{\"resultCode\":\"99\",\"resultMsg\":\"UNKNOWN_ERROR.\"}}";
    private static final String ONE = """
            {"response":{"header":{"resultCode":"00"},
             "body":{"items":{"item":{"routeno":"365","arrprevstationcnt":2,"arrtime":120}}}}}""";

    /** 주소마다 정해 둔 답을 주고, 부른 차례를 적는다. null 이면 연결 실패. */
    private static class Fake extends TagoClient {
        final String fresh, old;
        final List<String> calls = new ArrayList<>();
        Fake(String fresh, String old) { super("dummy", new ObjectMapper()); this.fresh = fresh; this.old = old; }
        @Override String get(String url) throws Exception {
            boolean isOld = url.startsWith(OLD_BASE);
            calls.add(isOld ? "old" : "new");
            String body = isOld ? old : fresh;
            if (body == null) throw new java.net.ConnectException("Connection refused");
            return body;
        }
    }

    @Test
    void 새_주소가_오류로_답하면_옛_주소에_묻는다() {
        Fake f = new Fake(ERR99, ONE);
        RealtimeLookup r = f.lookup("39", "JEB405001478");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(r.arrivals()).extracting(BusArrival::routeNo).containsExactly("365");
        assertThat(f.calls).containsExactly("new", "old");
    }

    @Test
    void 새_주소가_되면_옛_주소는_안_부른다() {
        Fake f = new Fake(ONE, null);
        assertThat(f.lookup("23", "ICB1").status()).isEqualTo(RealtimeLookup.Status.OK);
        assertThat(f.calls).containsExactly("new");
    }

    @Test
    void 연결_실패는_옛_주소로_넘기지_않는다() {
        Fake f = new Fake(null, ONE);
        assertThat(f.lookup("23", "ICB1").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(f.calls).containsExactly("new");
    }

    @Test
    void 둘_다_안_되면_새_주소의_오류를_남긴다() {
        for (String old : new String[]{ERR99, null}) {
            Fake f = new Fake(ERR99, old);
            RealtimeLookup r = f.lookup("39", "JEB1");
            assertThat(r.status()).isEqualTo(RealtimeLookup.Status.ERROR);
            assertThat(r.detail()).contains("99");
            assertThat(f.calls).containsExactly("new", "old");
        }
    }
}
