package com.daero.web;

import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;

import java.io.IOException;
import java.io.Writer;

/**
 * Tomcat 이 스프링까지 오기 전에 끊는 오류(예: 인코딩 안 한 한글 쿼리 `?q=서울역` → 요청줄 파싱 실패 400)도
 * HTML 대신 우리 API 와 같은 JSON({error, message})으로 답한다. 스프링이 이미 본문을 쓴 응답은 건드리지 않는다.
 * {@link TomcatErrorJsonConfig} 가 호스트의 기본 ErrorReportValve 를 이 클래스로 바꾼다.
 */
public class JsonErrorReportValve extends ErrorReportValve {

    @Override
    protected void report(Request request, Response response, Throwable t) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) return;
        String error = status == 400 ? "bad_request" : status == 404 ? "not_found" : status >= 500 ? "internal_error" : "http_" + status;
        String message = status == 400
                ? "잘못된 요청이에요. 쿼리 값(한글 등)은 URL 인코딩해서 보내 주세요. 예: q=%EC%84%9C%EC%9A%B8%EC%97%AD"
                : "요청을 처리하지 못했어요 (HTTP " + status + ")";
        try {
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            Writer w = response.getReporter();
            if (w != null) {
                w.write("{\"error\":\"" + error + "\",\"message\":\"" + message + "\"}");
                response.finishResponse();
            }
        } catch (IOException | IllegalStateException ignore) {
            // 연결이 이미 끊겼으면 쓸 곳이 없다
        }
    }
}
