package com.daero.client;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final CircuitBreaker b = new CircuitBreaker("t", 3, 60_000, now::get);

    @Test
    void 연속_실패가_쌓이면_열리고_시간이_지나면_한번_시험한다() {
        assertThat(b.failure()).isFalse();
        assertThat(b.failure()).isFalse();
        assertThat(b.allow()).isTrue();
        assertThat(b.failure()).isTrue();     // 3번째 → 열림
        assertThat(b.allow()).isFalse();
        assertThat(b.isOpen()).isTrue();

        now.addAndGet(60_001);
        assertThat(b.allow()).isTrue();       // 시험 호출 1번
        assertThat(b.allow()).isFalse();      // 시험 중에는 더 안 보냄
        assertThat(b.failure()).isTrue();     // 시험 실패 → 다시 열림
        assertThat(b.allow()).isFalse();
        assertThat(b.opens()).isEqualTo(2);

        now.addAndGet(60_001);
        assertThat(b.allow()).isTrue();
        b.success();                          // 시험 성공 → 닫힘
        assertThat(b.isOpen()).isFalse();
        assertThat(b.allow()).isTrue();
        assertThat(b.allow()).isTrue();
    }

    @Test
    void 중간_성공은_연속_실패를_끊는다() {
        b.failure();
        b.failure();
        b.success();
        b.failure();
        b.failure();
        assertThat(b.allow()).isTrue();
    }

    @Test
    void 보내지_못한_시험호출은_자리만_돌려준다() {
        b.failure(); b.failure(); b.failure();
        now.addAndGet(60_001);
        assertThat(b.allow()).isTrue();
        b.release();
        assertThat(b.allow()).isTrue();       // 다시 시험 가능
        assertThat(b.isOpen()).isFalse();     // 열린 시간은 지났고
    }
}
