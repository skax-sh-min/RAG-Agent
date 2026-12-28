package com.example.ragagent.web;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FIRST_RUN_SETUP_DESIGN §5.7 · R7 — <b>Tomcat 이 만든 세션 쿠키가 실제로 이 처리기를 지나는가</b>를 진짜 내장 Tomcat 으로 확인한다.
 * 목(mock) 요청으로는 그 경로(Tomcat Request → Response.addSessionCookieInternal → CookieProcessor)가 드러나지 않는다.
 */
class AutoSecureCookieProcessorTest {

    private Tomcat tomcat;

    private int start(AutoSecureCookieProcessor.Mode mode) throws Exception {
        tomcat = new Tomcat();
        tomcat.setBaseDir(Files.createTempDirectory("tc").toString());
        tomcat.setPort(0);
        Context ctx = tomcat.addContext("", null);
        ctx.setCookieProcessor(new AutoSecureCookieProcessor(mode, "JSESSIONID"));
        Tomcat.addServlet(ctx, "s", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
                req.getSession(true);
                resp.setStatus(200);
            }
        });
        ctx.addServletMappingDecoded("/", "s");
        tomcat.getConnector();
        tomcat.start();
        return tomcat.getConnector().getLocalPort();
    }

    @AfterEach
    void stop() throws Exception {
        if (tomcat != null) {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static String setCookie(int port, String forwardedProto) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"));
        if (forwardedProto != null) b.header("X-Forwarded-Proto", forwardedProto);
        HttpResponse<Void> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.discarding());
        return r.headers().firstValue("Set-Cookie").orElseThrow();
    }

    @Test
    @DisplayName("auto — HTTP 요청이면 Secure 없음, X-Forwarded-Proto: https 면 Secure")
    void autoFollowsTheRequest() throws Exception {
        int port = start(AutoSecureCookieProcessor.Mode.AUTO);
        assertThat(setCookie(port, null)).startsWith("JSESSIONID=").doesNotContainIgnoringCase("Secure");
        assertThat(setCookie(port, "https")).containsIgnoringCase("Secure");
        assertThat(setCookie(port, "http")).doesNotContainIgnoringCase("Secure");
    }

    @Test
    @DisplayName("true — HTTP 에서도 Secure")
    void trueAlways() throws Exception {
        int port = start(AutoSecureCookieProcessor.Mode.TRUE);
        assertThat(setCookie(port, null)).containsIgnoringCase("Secure");
    }

    @Test
    @DisplayName("false — 프록시가 https 라 해도 붙이지 않는다")
    void falseNever() throws Exception {
        int port = start(AutoSecureCookieProcessor.Mode.FALSE);
        assertThat(setCookie(port, "https")).doesNotContainIgnoringCase("Secure");
    }

    @Test
    @DisplayName("값 읽기 — 모르는 값·빈 값은 auto (기동을 멈추지 않는다)")
    void parse() {
        assertThat(AutoSecureCookieProcessor.parse(null)).isEqualTo(AutoSecureCookieProcessor.Mode.AUTO);
        assertThat(AutoSecureCookieProcessor.parse(" TRUE ")).isEqualTo(AutoSecureCookieProcessor.Mode.TRUE);
        assertThat(AutoSecureCookieProcessor.parse("false")).isEqualTo(AutoSecureCookieProcessor.Mode.FALSE);
        assertThat(AutoSecureCookieProcessor.parse("yes")).isEqualTo(AutoSecureCookieProcessor.Mode.AUTO);
    }
}
