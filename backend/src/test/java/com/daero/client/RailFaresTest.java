package com.daero.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** TAGO 열차정보 응답 읽기와 KTDB 시각 맞추기. 네트워크 없음. */
class RailFaresTest {

    private final RailFares fares = new RailFares("", new ObjectMapper(), 100);
    private static final LocalDate D = LocalDate.of(2026, 12, 24);

    @Test
    void 철도역_ID_를_TAGO_역_ID_로() {
        assertThat(RailFares.stationId("RS_TAGO_NAT010000")).isEqualTo("NAT010000");
        assertThat(RailFares.stationId("RS_ACC1_S-1-0150")).isNull();
        assertThat(RailFares.stationId(null)).isNull();
    }

    @Test
    void 응답을_읽고_자정_넘는_도착을_다음날로_센다() throws Exception {
        String body = "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":{\"item\":["
                + "{\"trainno\":\"00001\",\"traingradename\":\"KTX\",\"depplandtime\":\"20261224051300\",\"arrplandtime\":\"20261224075000\",\"adultcharge\":\"54400\"},"
                + "{\"trainno\":\"00275\",\"traingradename\":\"KTX\",\"depplandtime\":\"20261224223000\",\"arrplandtime\":\"20261225010500\",\"adultcharge\":\"54400\"}]}}}}";
        List<RailFares.Train> ts = fares.parse(body, D);
        assertThat(ts).hasSize(2);
        assertThat(ts.get(0).no()).isEqualTo("1");
        assertThat(ts.get(0).depSec()).isEqualTo(5 * 3600 + 13 * 60);
        assertThat(ts.get(0).fareKrw()).isEqualTo(54400);
        assertThat(ts.get(1).arrSec()).isEqualTo(86400 + 3900);
        // 한 건이면 객체, 열차 없으면 03
        assertThat(fares.parse("{\"response\":{\"header\":{\"resultCode\":\"03\"}}}", D)).isEmpty();
        assertThatThrownBy(() -> fares.parse("{\"response\":{\"header\":{\"resultCode\":\"30\"}}}", D)).hasMessageContaining("30");
    }

    @Test
    void 삼분_안_가장_가까운_열차를_맞추고_없으면_다음_열차를_준다() {
        List<RailFares.Train> ts = List.of(
                new RailFares.Train("1", "KTX", 5 * 3600 + 13 * 60, 0, 54400),
                new RailFares.Train("1001", "ITX-새마을", 5 * 3600 + 54 * 60, 0, 42600),
                new RailFares.Train("5", "KTX", 5 * 3600 + 58 * 60, 0, 54000));
        assertThat(RailFares.match(ts, 5 * 3600 + 15 * 60).no()).isEqualTo("1");
        assertThat(RailFares.match(ts, 5 * 3600 + 57 * 60).no()).isEqualTo("5");
        assertThat(RailFares.match(ts, 5 * 3600 + 30 * 60)).isNull();
        assertThat(RailFares.nextAfter(ts, 5 * 3600 + 30 * 60, 2)).extracting(RailFares.Train::no).containsExactly("1001", "5");
    }
}
