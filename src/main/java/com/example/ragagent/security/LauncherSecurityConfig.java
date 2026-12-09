package com.example.ragagent.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * app-launcher 가 부르는 {@code /internal/**} 전용 보안 체인({@code LauncherEndpointController}). 세 인증 모드의 체인보다 앞서 이 경로만
 * 잡아 CSRF·세션·로그인 리다이렉트 없이 통과시킨다 — 확인(루프백 + {@code X-Launcher-Token})은 컨트롤러가 한다. 이 체인이 없으면
 * full-auth 모드에서 CSRF 토큰이 없다고 403, 세션 체인이 로그인 페이지로 302 를 보내 런처의 hook 이 언제나 실패한다.
 * MCP 체인({@code @Order(1)})과 경로가 겹치지 않는다.
 */
@Configuration
public class LauncherSecurityConfig {

    @Bean
    @Order(2)
    SecurityFilterChain launcherFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/internal/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
