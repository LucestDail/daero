package com.daero.web;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 공개 API 전역 예외 처리 — 잘못된 요청에 스택 노출 없이 일관된 JSON({error, message})을 반환한다.
 * (예외처리 이전에는 파라미터 누락/형식오류가 HTML 400 또는 500 스택으로 노출됐음)
 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    /**
     * Content-Type 을 JSON 으로 못박는다 — 정해 두면 Accept 협상을 건너뛰어, 이미지를 기대하는 요청(파비콘)에도
     * 오류 본문을 쓸 수 있다(전에는 협상 실패가 HttpMediaTypeNotAcceptableException → 500 으로 번졌음).
     */
    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String error, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", error);
        m.put("message", message);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(m);
    }

    /** 없는 주소(스캐너·파비콘·/api/mcp 등) → 404. 스택을 남기지 않는다(전에는 500 + ERROR 로그가 하루 수백 건). */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND, "not_found", "없는 주소");
    }

    /** 공개 API 는 GET 만 받는다 → 405. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> methodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return body(HttpStatus.METHOD_NOT_ALLOWED, "method_not_allowed", "지원하지 않는 메서드: " + e.getMethod());
    }

    /** 받을 수 없는 형식을 요구(Accept) → 406. */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Map<String, Object>> notAcceptable(HttpMediaTypeNotAcceptableException e) {
        return body(HttpStatus.NOT_ACCEPTABLE, "not_acceptable", "JSON 으로만 응답해요");
    }

    /** 필수 파라미터 누락 (예: /api/plan/coords 에 fromLat 없음). */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> missingParam(MissingServletRequestParameterException e) {
        return body(HttpStatus.BAD_REQUEST, "missing_parameter",
                "필수 파라미터 누락: " + e.getParameterName());
    }

    /** 파라미터 타입 불일치 (예: fromLat=abc — double 기대). */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> typeMismatch(MethodArgumentTypeMismatchException e) {
        return body(HttpStatus.BAD_REQUEST, "invalid_parameter",
                "파라미터 형식 오류: " + e.getName());
    }

    /** 값 검증 실패 (좌표 범위·시각 형식 등 컨트롤러에서 던진 것). */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> illegalArg(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, "invalid_input", e.getMessage());
    }

    /** 라우팅 게이트 대기 초과(서버 혼잡) → 503. */
    @ExceptionHandler(RoutingGate.BusyException.class)
    public ResponseEntity<Map<String, Object>> busy(RoutingGate.BusyException e) {
        return body(HttpStatus.SERVICE_UNAVAILABLE, "server_busy", e.getMessage());
    }

    /** 그 외 — 스택 트레이스는 로그로만, 응답엔 일반 메시지. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> generic(Exception e) {
        if (isClientAbort(e)) {
            // 클라이언트가 응답을 받기 전에 끊음(Broken pipe 등). 우리 쪽 오류가 아니고 쓸 곳도 없다 → 조용히.
            log.debug("[api] 클라이언트 연결 끊김: {}", e.toString());
            return null;
        }
        log.error("[api] 처리되지 않은 예외", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "서버 내부 오류");
    }

    /** 원인 사슬에 클라이언트 끊김(Tomcat ClientAbortException, Broken pipe, Connection reset)이 있는지. */
    static boolean isClientAbort(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if ("org.apache.catalina.connector.ClientAbortException".equals(t.getClass().getName())) return true;
            if (t instanceof java.io.IOException) {
                String msg = t.getMessage();
                if (msg != null && (msg.contains("Broken pipe") || msg.contains("Connection reset by peer"))) return true;
            }
        }
        return false;
    }
}
