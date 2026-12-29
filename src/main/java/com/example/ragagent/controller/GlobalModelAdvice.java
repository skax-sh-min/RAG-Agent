package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice
public class GlobalModelAdvice {

    private final AppProperties props;
    private org.springframework.beans.factory.ObjectProvider<com.example.ragagent.readiness.FeatureReadinessService> readiness;

    public GlobalModelAdvice(AppProperties props) {
        this.props = props;
    }

    /** 준비 상태 — 슬라이스 테스트(@WebMvcTest)에는 빈이 없으므로 선택이다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReadiness(org.springframework.beans.factory.ObjectProvider<com.example.ragagent.readiness.FeatureReadinessService> readiness) {
        this.readiness = readiness;
    }

    /** 문서 버전 목록 — 슬라이스 테스트에는 빈이 없으므로 선택이다. */
    private com.example.ragagent.service.DocumentVersions versions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentVersions(com.example.ragagent.service.DocumentVersions versions) {
        this.versions = versions;
    }

    /** 문서 버전이 둘 이상인가 — 화면은 그때만 버전 배지를 붙인다. */
    @ModelAttribute("multipleDocVersions")
    public boolean multipleDocVersions() {
        return versions != null && versions.multiple();
    }

    /**
     * 화면 위 알림줄 · 기능 자리(FIRST_RUN_SETUP_DESIGN §6.5 ②·③). 계산은 5초 캐시라 화면마다 다시 재지 않는다. 빈이 없거나 계산이
     * 실패하면 {@code null} — 템플릿은 아무것도 그리지 않는다(알림이 화면을 깨뜨리면 안 된다).
     */
    @ModelAttribute("readinessBanner")
    public com.example.ragagent.readiness.ReadinessBanner readinessBanner() {
        var svc = readiness == null ? null : readiness.getIfAvailable();
        if (svc == null) return null;
        try {
            return com.example.ragagent.readiness.ReadinessBanner.of(svc.snapshot(), viewerIsAdmin());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 실제 관리자인가 — {@link #isAdmin()} 은 정식 인증 모드에서 누구에게나 참이라 그 모드에서는 {@code ROLE_ADMIN} 을 따로 본다
     * ({@code SettingsController.viewerIsAdmin} 과 같은 규칙). 로그인 없는 평문 모드는 단일 운영자 전제라 참.
     */
    @ModelAttribute("viewerAdmin")
    public boolean viewerIsAdmin() {
        if (!isAdmin()) return false;
        if (!authEnabled()) return true;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated()
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    @ModelAttribute("authEnabled")
    public boolean authEnabled() {
        var cfg = (props != null) ? props.authSafe() : null;
        return cfg == null || cfg.enabled(); // null → default true (auth enabled)
    }

    /** §6.17 B안 — true only when app.auth.management-only=true (implies auth.enabled=false). */
    @ModelAttribute("managementOnly")
    public boolean managementOnly() {
        var cfg = (props != null) ? props.authSafe() : null;
        return cfg != null && cfg.managementOnly();
    }

    /**
     * Drives role-based UI gating (admin nav link, document upload/delete controls). Deliberately
     * scoped to management-only mode only — full-auth and plain no-auth modes both keep today's
     * "show everything" behavior unchanged (no regression, no scope creep into §6.15.2/§7.3's
     * territory, which own RBAC for those other modes).
     */
    @ModelAttribute("isAdmin")
    public boolean isAdmin() {
        if (!managementOnly()) return true;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated()
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
