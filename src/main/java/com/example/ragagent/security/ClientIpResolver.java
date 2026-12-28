package com.example.ragagent.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The single place that decides what "this request's client IP" is, for every decision that keys off
 * it (per-IP rate limiting, no-auth guest identity). PLAN §6.19.3.
 *
 * <p>{@code X-Forwarded-For} is attacker-controlled unless a reverse proxy overwrites it, so it is
 * honored only when {@code app.trust-forwarded-for=true} — an explicit opt-in the operator sets when
 * the app really does sit behind Caddy/nginx. Direct-exposure (air-gapped, no proxy) deployments keep
 * the default {@code false} and read {@link HttpServletRequest#getRemoteAddr()} only, so forging the
 * header can neither bypass a per-IP rate limit nor — once
 * {@code app.auth.guest-identity} derives identity from the IP — impersonate another visitor.
 *
 * <p>Conversely, behind a proxy the flag must be ON: without it every request reports the proxy's own
 * address, collapsing all visitors into one identity and one shared rate-limit bucket.
 */
@Component
public class ClientIpResolver {

    private final boolean trustForwardedFor;

    public ClientIpResolver(@Value("${app.trust-forwarded-for:false}") boolean trustForwardedFor) {
        this.trustForwardedFor = trustForwardedFor;
    }

    public boolean isTrustingForwardedFor() {
        return trustForwardedFor;
    }

    /**
     * Best-effort client IP. Never null or blank — falls back to {@code "unknown"} when the container
     * reports no remote address, so callers can use the value as a map/hash key unconditionally.
     */
    public String resolve(HttpServletRequest req) {
        HttpServletRequest raw = raw(req);
        if (trustForwardedFor) {
            String forwarded = raw.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                // Left-most entry is the original client; the rest are proxy hops.
                String first = forwarded.split(",")[0].trim();
                if (!first.isEmpty()) return first;
            }
        }
        String remote = raw.getRemoteAddr();
        return (remote == null || remote.isBlank()) ? "unknown" : remote;
    }

    /**
     * 컨테이너가 준 요청 그대로 — 감싼 요청을 모두 벗긴다.
     *
     * <p><b>왜 필요한가.</b> {@code server.request.header.forwarded.strategy=framework} 가 거는 Spring 의
     * {@code ForwardedHeaderFilter} 는 <b>누가 보냈든</b> {@code X-Forwarded-For} 로 {@code getRemoteAddr()} 를 바꾸고
     * 그 헤더를 지운 요청으로 감싼다. 그래서 감싼 요청의 {@code getRemoteAddr()} 를 읽으면 {@code app.trust-forwarded-for=false}
     * 여도 헤더 하나로 IP 를 꾸밀 수 있었다(2026-12-28 jar 로 확인 — 요청 제한 우회·IP 기반 방문자 구분 흔들림). 가장 안쪽 요청의
     * 주소가 실제 소켓의 상대이고, 헤더도 거기에는 남아 있다.
     */
    public static HttpServletRequest raw(HttpServletRequest req) {
        jakarta.servlet.ServletRequest cur = req;
        while (cur instanceof jakarta.servlet.ServletRequestWrapper w) {
            cur = w.getRequest();
        }
        return cur instanceof HttpServletRequest http ? http : req;
    }
}
