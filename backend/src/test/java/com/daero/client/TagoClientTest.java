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

    private static final String TWO = """
            {"response":{"header":{"resultCode":"00"},
             "body":{"items":{"item":[{"routeno":"365","arrprevstationcnt":2,"arrtime":120},
                                      {"routeno":"7","arrprevstationcnt":9,"arrtime":700}]}}}}""";
    private static final String EMPTY = "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\",\"totalCount\":0}}}";
    private static final String XML = "<OpenAPI_ServiceResponse><cmmMsgHeader/></OpenAPI_ServiceResponse>";
    private static final String LATE = "late";

    /** 주소마다 정해 둔 답을 주고, 부른 차례를 적는다. null 이면 연결 거절, LATE 면 시간 초과. */
    private static class Fake extends TagoClient {
        final String fresh, old;
        final List<String> calls = new ArrayList<>();
        final List<Integer> waits = new ArrayList<>();
        RealtimeLookup.Aged whileOld;
        Fake(String fresh, String old) { super("dummy", new ObjectMapper()); this.fresh = fresh; this.old = old; }
        @Override String get(String url, int readMs) throws Exception {
            boolean isOld = url.startsWith(OLD_BASE);
            calls.add(isOld ? "old" : "new");
            waits.add(readMs);
            if (isOld) whileOld = peek("31010", "N1", 60_000);
            String body = isOld ? old : fresh;
            if (body == null) throw new java.net.ConnectException("Connection refused");
            if (LATE.equals(body)) throw new java.net.SocketTimeoutException("Read timed out");
            return body;
        }
        RealtimeLookup at(String city) { return lookup(city, "N1"); }
    }

    @Test
    void 믿는_도시는_새_주소가_되면_옛_주소를_안_부른다() {
        Fake f = new Fake(ONE, TWO);
        assertThat(f.at("23").arrivals()).hasSize(1);
        assertThat(f.calls).containsExactly("new");
    }

    @Test
    void 믿는_도시도_비었거나_오류면_옛_주소로_확인한다() {
        for (String fresh : new String[]{ERR99, EMPTY, XML, LATE}) {
            Fake f = new Fake(fresh, ONE);
            assertThat(f.at("23").status()).as(fresh).isEqualTo(RealtimeLookup.Status.OK);
            assertThat(f.calls).containsExactly("new", "old");
            assertThat(f.waits).allMatch(ms -> ms <= TagoClient.BUDGET_EMPTY_MS);
        }
    }

    @Test
    void 빈틈이_있는_도시는_둘_다_물어_많은_쪽을_쓴다() {
        for (String city : new String[]{"31010", "31380", "26", "35020", "36010", "36020", "37050", "38060"}) {
            Fake f = new Fake(ONE, TWO);
            assertThat(f.at(city).arrivals()).as(city).hasSize(2);
            assertThat(f.calls).as(city).containsExactly("new", "old");
        }
        assertThat(new Fake(TWO, ONE).at("31010").arrivals()).hasSize(2);
    }

    @Test
    void 옛_주소가_늦거나_멈추면_새_주소의_답을_쓴다() {
        for (String old : new String[]{LATE, ERR99, XML})
            assertThat(new Fake(ONE, old).at("31010").arrivals()).as(old).hasSize(1);
    }

    @Test
    void 빈틈이_있는_도시의_버스없음은_옛_주소를_못_들으면_실패다() {
        assertThat(new Fake(EMPTY, LATE).at("26").status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(new Fake(EMPTY, EMPTY).at("26").status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
        assertThat(new Fake(EMPTY, LATE).at("23").status()).isEqualTo(RealtimeLookup.Status.NO_ARRIVALS);
    }

    @Test
    void 옛_주소를_기다리는_동안_새_주소의_답을_미리_볼_수_있다() {
        Fake f = new Fake(ONE, TWO);
        assertThat(f.at("31010").arrivals()).hasSize(2);
        assertThat(f.whileOld.result().arrivals()).hasSize(1);
        assertThat(f.peek("31010", "N1", 60_000).result().arrivals()).hasSize(2);
    }

    @Test
    void 제주는_새_코드_둘을_도착_순으로_합친다() {
        List<String> urls = new ArrayList<>();
        TagoClient c = new TagoClient("dummy", new ObjectMapper()) {
            @Override String get(String url, int readMs) {
                urls.add(url);
                return url.contains("cityCode=39010") ? TWO : url.contains("cityCode=39020")
                        ? ONE.replace("365", "201").replace("120", "60") : ERR99;
            }
        };
        assertThat(c.lookup("39", "JEB1").arrivals()).extracting(BusArrival::routeNo).containsExactly("201", "365", "7");
        assertThat(urls).hasSize(2).noneMatch(u -> u.startsWith(TagoClient.OLD_BASE));
    }

    @Test
    void 제주도_새_코드가_다_비면_옛_코드로_확인한다() {
        Fake f = new Fake(EMPTY, ONE);
        assertThat(f.at("39").arrivals()).hasSize(1);
        assertThat(f.calls).containsExactly("new", "new", "old");
    }

    @Test
    void 한쪽_연결이_안_돼도_다른_쪽_답을_쓴다() {
        assertThat(new Fake(null, ONE).at("23").arrivals()).hasSize(1);
        assertThat(new Fake(ONE, null).at("31010").arrivals()).hasSize(1);
        assertThat(new Fake(null, null).at("23").status()).isEqualTo(RealtimeLookup.Status.ERROR);
    }

    @Test
    void 둘_다_안_되면_새_주소의_오류를_남긴다() {
        RealtimeLookup r = new Fake(ERR99, XML).at("23");
        assertThat(r.status()).isEqualTo(RealtimeLookup.Status.ERROR);
        assertThat(r.detail()).contains("99");
    }
}
