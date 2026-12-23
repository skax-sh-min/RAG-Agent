package com.example.ragagent.security;

import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Component
public class SessionCurrentUser implements CurrentUser {

    @Override
    public String userId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AppUserDetails user) {
            return user.getId();
        }
        return "anonymous";
    }

    @Override
    public boolean isAuthenticated() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AppUserDetails;
    }

    @Override
    public Locale locale() {
        return LocaleContextHolder.getLocale();     // 이 요청의 언어(lang 쿠키, 없으면 한국어) — 요청 스레드에서만 맞다
    }
}
