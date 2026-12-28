package com.example.ragagent.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.tomcat.util.http.Rfc6265CookieProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * 로그인 세션 쿠키의 {@code Secure} — FIRST_RUN_SETUP_DESIGN §5.7 (D5). 값은 {@code app.session-cookie-secure}
 * ({@code USE_CADDY_REVERSE_PROXY_HTTPS} = {@code auto}·{@code true}·{@code false}, 기본 {@code auto}).
 *
 * <p><b>왜 Tomcat 의 쿠키 처리기인가.</b> {@code SessionCookieConfig.setSecure()} 는 기동 뒤 바꿀 수 없어 요청마다 정하지 못한다.
 * 세션 쿠키는 Tomcat 이 직접 만들어 Spring 의 {@code ForwardedHeaderFilter}(이 앱의 {@code server.request.header.forwarded.strategy=framework})를
 * 지나지 않으므로 여기 오는 요청의 {@code isSecure()} 는 프록시 앞의 HTTPS 를 모른다 — 그래서 {@code X-Forwarded-Proto} 를 직접 읽는다.
 * 클라이언트가 HTTP 로 그 헤더를 꾸며도 자기 쿠키에 {@code Secure} 가 붙어 자기 로그인만 깨지므로 {@code TRUST_FORWARDED_FOR} 와
 * 묶지 않는다. 다른 쿠키는 건드리지 않는다(이 값이 예전부터 세션 쿠키에만 걸렸다).
 *
 * <p>{@code false} 여도 Tomcat 은 직접 TLS 로 온 요청의 세션 쿠키에 {@code Secure} 를 붙인다 — Tomcat 자신의 규칙이다.
 */
public class AutoSecureCookieProcessor extends Rfc6265CookieProcessor {

    private static final Logger log = LoggerFactory.getLogger(AutoSecureCookieProcessor.class);

    public enum Mode { AUTO, TRUE, FALSE }

    private final Mode mode;
    private final String sessionCookieName;

    public AutoSecureCookieProcessor(Mode mode, String sessionCookieName) {
        this.mode = mode;
        this.sessionCookieName = sessionCookieName == null || sessionCookieName.isBlank() ? "JSESSIONID" : sessionCookieName;
    }

    /** 설정 문자열 → 모드. 모르는 값은 WARN 뒤 {@code auto} — 예전처럼 boolean 변환에 실패해 기동이 멈추지 않게. */
    public static Mode parse(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "", "auto" -> Mode.AUTO;
            case "true" -> Mode.TRUE;
            case "false" -> Mode.FALSE;
            default -> {
                log.warn("[SESSION COOKIE] USE_CADDY_REVERSE_PROXY_HTTPS='{}' 는 모르는 값이라 auto 로 동작한다 (auto|true|false)", raw);
                yield Mode.AUTO;
            }
        };
    }

    @Override
    public String generateHeader(Cookie cookie, HttpServletRequest request) {
        if (sessionCookieName.equals(cookie.getName()) && !cookie.getSecure()) {
            if (mode == Mode.TRUE || (mode == Mode.AUTO && isHttps(request))) {
                cookie.setSecure(true);
            }
        }
        return super.generateHeader(cookie, request);
    }

    /** 직접 TLS 이거나 {@code X-Forwarded-Proto} 의 첫 값이 {@code https}. */
    public static boolean isHttps(HttpServletRequest request) {
        if (request == null) return false;
        if (request.isSecure()) return true;
        String proto = request.getHeader("X-Forwarded-Proto");
        if (proto == null) return false;
        int comma = proto.indexOf(',');
        String first = (comma >= 0 ? proto.substring(0, comma) : proto).trim();
        return "https".equalsIgnoreCase(first);
    }
}
