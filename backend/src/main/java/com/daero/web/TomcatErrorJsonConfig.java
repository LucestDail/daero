package com.daero.web;

import org.apache.catalina.core.StandardHost;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/** 내장 Tomcat 호스트의 오류 페이지 밸브를 JSON 판({@link JsonErrorReportValve})으로 바꾼다. */
@Component
public class TomcatErrorJsonConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextCustomizers(ctx -> {
            if (ctx.getParent() instanceof StandardHost host)
                host.setErrorReportValveClass(JsonErrorReportValve.class.getName());
        });
    }
}
