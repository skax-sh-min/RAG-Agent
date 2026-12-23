package com.example.ragagent.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.web.authentication.session.ConcurrentSessionControlAuthenticationStrategy;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 동시 로그인 제한이 계정마다 센다 — 로그인할 때마다 {@link AppUserDetails} 가 새로 읽혀도 같은 사람이다. */
class ConcurrentLoginLimitTest {

    private final SessionRegistryImpl registry = new SessionRegistryImpl();
    private final ConcurrentSessionControlAuthenticationStrategy limit = new ConcurrentSessionControlAuthenticationStrategy(registry);

    private void login(String userId, String session) {
        AppUserDetails user = new AppUserDetails(userId, userId + "@example.com", "hash", null, "USER", true, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(new MockHttpSession(null, session));
        limit.onAuthentication(new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()), request, new MockHttpServletResponse());
        registry.registerNewSession(session, user);
        registry.refreshLastRequest(session);
    }

    @Test
    @DisplayName("한도를 넘으면 그 계정의 오래된 로그인만 끝난다")
    void oldestLoginsOfTheSameAccountEnd() throws InterruptedException {
        limit.setMaximumSessions(SecurityConfig.MAX_SESSIONS);
        login("other", "x");
        for (int i = 1; i <= 5; i++) {
            login("me", "s" + i);
            Thread.sleep(5);
        }

        assertThat(IntStream.rangeClosed(1, 5).filter(i -> !registry.getSessionInformation("s" + i).isExpired())).containsExactly(3, 4, 5);
        assertThat(registry.getSessionInformation("x").isExpired()).isFalse();
    }
}
