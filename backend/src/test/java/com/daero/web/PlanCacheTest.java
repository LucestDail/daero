package com.daero.web;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class PlanCacheTest {

    private final AtomicLong now = new AtomicLong(0);

    @Test
    void 좌표는_소수4자리_시각은_분으로_묶인다() {
        double a = PlanCache.round4(37.554712), b = PlanCache.round4(37.554738);
        assertThat(a).isEqualTo(37.5547).isEqualTo(b);
        String k1 = PlanCache.coordsKey(a, 126.9707, 37.4979, 127.0276, 8 * 3600 + 30 * 60 + 5, 0);
        String k2 = PlanCache.coordsKey(b, 126.9707, 37.4979, 127.0276, 8 * 3600 + 30 * 60 + 59, 0);
        String k3 = PlanCache.coordsKey(b, 126.9707, 37.4979, 127.0276, 8 * 3600 + 31 * 60, 0);
        String k4 = PlanCache.coordsKey(b, 126.9707, 37.4979, 127.0276, 8 * 3600 + 30 * 60, 3);
        assertThat(k1).isEqualTo(k2);
        assertThat(k1).isNotEqualTo(k3);   // 분이 다르면 다른 키
        assertThat(k1).isNotEqualTo(k4);   // 대안 수가 다르면 다른 키
    }

    @Test
    void TTL이_지나면_없다() {
        PlanCache c = new PlanCache(true, 10, 180_000, now::get);
        c.put("k", Map.of("found", true));
        now.set(179_999);
        assertThat(c.get("k")).isNotNull();
        now.set(180_000);
        assertThat(c.get("k")).isNull();
        assertThat(c.stats()).containsEntry("hits", 1L).containsEntry("misses", 1L);
    }

    @Test
    void 상한을_넘으면_오래_안_쓴_것부터_뺀다() {
        PlanCache c = new PlanCache(true, 2, 180_000, now::get);
        c.put("a", Map.of());
        c.put("b", Map.of());
        c.get("a");              // a 를 최근에 씀
        c.put("c", Map.of());    // b 가 빠진다
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.get("a")).isNotNull();
        assertThat(c.get("b")).isNull();
        assertThat(c.get("c")).isNotNull();
    }

    @Test
    void 끄면_저장하지_않는다() {
        PlanCache c = new PlanCache(false, 10, 180_000, now::get);
        c.put("k", Map.of());
        assertThat(c.get("k")).isNull();
    }
}
