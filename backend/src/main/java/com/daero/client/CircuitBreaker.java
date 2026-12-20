package com.daero.client;

import java.util.function.LongSupplier;

/**
 * 아주 단순한 차단기. 연속 실패가 threshold 번 쌓이면 openMs 동안 열려(호출 생략) 원본과 우리 스레드를 쉬게 한다.
 * 열린 시간이 지나면 다음 한 번을 시험 삼아 보내고(half-open), 성공하면 닫고 실패하면 다시 연다.
 */
public final class CircuitBreaker {

    private final String name;
    private final int threshold;
    private final long openMs;
    private final LongSupplier clock;

    private int consecutiveFailures;
    private long openUntil;
    private boolean probing;
    private long opens;

    public CircuitBreaker(String name, int threshold, long openMs) {
        this(name, threshold, openMs, System::currentTimeMillis);
    }

    CircuitBreaker(String name, int threshold, long openMs, LongSupplier clock) {
        this.name = name;
        this.threshold = Math.max(1, threshold);
        this.openMs = openMs;
        this.clock = clock;
    }

    /** 지금 호출해도 되는지. 열린 시간이 지났으면 한 번만 통과시킨다(시험 호출). */
    public synchronized boolean allow() {
        if (consecutiveFailures < threshold) return true;
        if (clock.getAsLong() < openUntil || probing) return false;
        probing = true;
        return true;
    }

    public synchronized void success() {
        consecutiveFailures = 0;
        probing = false;
    }

    /** 호출을 보내지 못했을 때(풀 가득 등) 시험 호출 자리만 돌려놓는다. 실패 횟수는 그대로. */
    public synchronized void release() {
        probing = false;
    }

    /** @return 이번 실패로 차단기가 (다시) 열렸으면 true */
    public synchronized boolean failure() {
        consecutiveFailures++;
        boolean wasProbe = probing;
        probing = false;
        if (consecutiveFailures == threshold || (wasProbe && consecutiveFailures > threshold)) {
            openUntil = clock.getAsLong() + openMs;
            opens++;
            return true;
        }
        return false;
    }

    public synchronized boolean isOpen() {
        return consecutiveFailures >= threshold && clock.getAsLong() < openUntil;
    }

    public synchronized long opens() { return opens; }

    public String name() { return name; }
}
