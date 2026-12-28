package com.example.ragagent.setup;

import com.example.ragagent.security.SqliteUserDetailsService;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** 새 설치 게이트를 보안 필터보다 앞에 건다 — FIRST_RUN_SETUP_DESIGN §5.2. */
@Configuration
public class SetupGateConfig {

    /** Spring Security 의 필터(기본 -100)보다 앞. */
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    @Bean
    public FilterRegistrationBean<SetupGateFilter> setupGateFilter(SqliteUserDetailsService users) {
        FilterRegistrationBean<SetupGateFilter> reg = new FilterRegistrationBean<>(new SetupGateFilter(users::anyUser));
        reg.setOrder(ORDER);
        reg.addUrlPatterns("/*");
        reg.setName("setupGateFilter");
        return reg;
    }
}
