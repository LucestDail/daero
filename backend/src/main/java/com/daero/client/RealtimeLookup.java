package com.daero.client;

import java.util.List;

/**
 * 실시간 도착 조회 한 번의 결과. 빈 목록 하나로는 "버스가 없다"와 "조회가 실패했다"를 가를 수 없어서 상태를 함께 돌려준다.
 *
 * @param status   결과 종류
 * @param arrivals 도착 목록(실패면 직전 캐시가 있을 때 그 값, 없으면 빈 목록)
 * @param detail   원본이 준 결과코드·메시지(로그·진단용)
 */
public record RealtimeLookup(Status status, List<BusArrival> arrivals, String detail) {

    public enum Status {
        /** 정상 응답, 도착 정보 있음. */
        OK,
        /** 정상 응답, 지금 다가오는 버스 없음(운행종료·출발대기만 있거나 목록이 비었음). */
        NO_ARRIVALS,
        /** 원본이 그 정류장을 모름(번호 불일치 등). */
        NOT_FOUND,
        /** 시간초과·HTTP 오류·인증키·한도 초과·파싱 실패. */
        ERROR,
        /** 키 미설정 등으로 조회하지 않음. */
        DISABLED
    }

    /** 캐시에 받아 둔 결과와 받은 지 지난 시간(ms). 여러 경로 요청이 같은 정류장 결과를 나눠 쓸 때 써요. */
    public record Aged(RealtimeLookup result, long ageMs) {}

    public static RealtimeLookup of(List<BusArrival> list, String detail) {
        return new RealtimeLookup(list.isEmpty() ? Status.NO_ARRIVALS : Status.OK, list, detail);
    }

    public static RealtimeLookup error(List<BusArrival> stale, String detail) {
        return new RealtimeLookup(Status.ERROR, stale == null ? List.of() : stale, detail);
    }

    public static RealtimeLookup disabled() {
        return new RealtimeLookup(Status.DISABLED, List.of(), "disabled");
    }

    /** 원본이 정상으로 답했는지(버스 없음·정류장 모름 포함). 차단기는 이것만 성공으로 센다. */
    public boolean answered() {
        return status == Status.OK || status == Status.NO_ARRIVALS || status == Status.NOT_FOUND;
    }
}
