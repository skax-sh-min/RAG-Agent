package com.example.ragagent.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 접속자 IP 판정 — {@code app.trust-forwarded-for} 가 꺼져 있으면 헤더로 꾸밀 수 없어야 한다.
 *
 * <p>Spring 의 {@code ForwardedHeaderFilter}({@code server.request.header.forwarded.strategy=framework})는 누가 보냈든
 * {@code X-Forwarded-For} 로 {@code getRemoteAddr()} 를 바꾸고 그 헤더를 감춘 요청으로 감싼다. 감싼 요청을 그대로 읽던 동안
 * 신뢰를 꺼 둔 배포에서도 헤더 하나로 요청 제한을 피하고 IP 기반 방문자 구분을 흔들 수 있었다(2026-12-28 jar 로 확인).
 */
class ClientIpResolverTest {

    /** ForwardedHeaderFilter 처럼 X-Forwarded-For 로 주소를 바꾸고 헤더를 감춘 요청. */
    private static HttpServletRequest forwardedWrapper(MockHttpServletRequest raw) {
        return new HttpServletRequestWrapper(raw) {
            @Override public String getRemoteAddr() { return raw.getHeader("X-Forwarded-For").split(",")[0].trim(); }
            @Override public String getHeader(String name) {
                return name.equalsIgnoreCase("X-Forwarded-For") ? null : super.getHeader(name);
            }
        };
    }

    @Test
    @DisplayName("신뢰 끔 — 감싼 요청이 바꾼 주소가 아니라 실제 소켓 상대를 쓴다")
    void untrustedIgnoresAddressRewrittenByWrapper() {
        var raw = new MockHttpServletRequest();
        raw.setRemoteAddr("192.168.0.20");
        raw.addHeader("X-Forwarded-For", "10.9.9.9");
        assertThat(new ClientIpResolver(false).resolve(forwardedWrapper(raw))).isEqualTo("192.168.0.20");
    }

    @Test
    @DisplayName("신뢰 켬 — 감싼 요청이 헤더를 감춰도 원래 요청의 X-Forwarded-For 첫 값을 쓴다")
    void trustedReadsHeaderFromRawRequest() {
        var raw = new MockHttpServletRequest();
        raw.setRemoteAddr("127.0.0.1");
        raw.addHeader("X-Forwarded-For", "203.0.113.7, 127.0.0.1");
        assertThat(new ClientIpResolver(true).resolve(forwardedWrapper(raw))).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("감싸지 않은 요청 — 그대로, 주소가 없으면 unknown")
    void plainRequest() {
        var raw = new MockHttpServletRequest();
        raw.setRemoteAddr("10.0.0.1");
        assertThat(new ClientIpResolver(false).resolve(raw)).isEqualTo("10.0.0.1");
        raw.setRemoteAddr("");
        assertThat(new ClientIpResolver(false).resolve(raw)).isEqualTo("unknown");
    }
}
