package com.example.ragagent.setup;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 새 설치 게이트 — FIRST_RUN_SETUP_DESIGN §5.2. <b>새 설치 = users 가 비어 있다</b>(파일이 있는지로 가르지 않는다 — 실패한 기동도
 * {@code memory.db} 를 만든다). 사용자가 있는데 관리자가 없는 기존 배포에는 걸리지 않는다(D7).
 *
 * <p>새 설치인 동안: 화면 요청은 {@code /setup} 으로 302, {@code /api/**}·쓰기 요청은 503 + {@code RAG-CFG-002}. 마법사·정적 자산·
 * 상태 확인·런처 경로는 통과한다 — 런처는 설치 직후에도 {@code /internal/launcher/health} 를 물어야 하고, 302 를 받으면 앱이 죽은 것으로 본다.
 * 한 번 사용자가 생기면 다시 묻지 않는다.
 *
 * <p>일부러 컴포넌트가 아니다 — 필터 빈은 슬라이스 테스트({@code @WebMvcTest})에 딸려 들어와 모든 요청을 막는다. {@link SetupGateConfig} 가 등록한다.
 */
public class SetupGateFilter extends OncePerRequestFilter {

    static final String ERROR_CODE = "RAG-CFG-002";

    private static final List<String> PASS_PREFIXES = List.of(
            "/setup/", "/css/", "/js/", "/webjars/", "/images/", "/icons/", "/internal/launcher/", "/actuator/health");
    private static final List<String> PASS_EXACT = List.of(
            "/setup", "/favicon.ico", "/manifest.webmanifest", "/sw.js", "/offline.html", "/api/v1/health", "/error");

    private final BooleanSupplier anyUser;
    private volatile boolean installed;
    private volatile long checkedAtNanos;
    private static final long RECHECK_NANOS = 1_000_000_000L;

    public SetupGateFilter(BooleanSupplier anyUser) {
        this.anyUser = anyUser;
    }

    /** 새 설치인가 — 사용자가 생기면 그 뒤로는 묻지 않는다. 비어 있는 동안은 1초에 한 번만 묻는다(pool=1). */
    boolean newInstall() {
        if (installed) return false;
        long now = System.nanoTime();
        if (now - checkedAtNanos < RECHECK_NANOS) return true;
        checkedAtNanos = now;
        try {
            if (anyUser.getAsBoolean()) {
                installed = true;
                return false;
            }
        } catch (RuntimeException e) {
            return false;   // 묻지 못하면 막지 않는다 — 게이트가 앱 전체를 세우면 안 된다
        }
        return true;
    }

    static boolean passes(String path) {
        if (PASS_EXACT.contains(path)) return true;
        for (String p : PASS_PREFIXES) {
            if (path.startsWith(p)) return true;
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        if (passes(path) || !newInstall()) {
            chain.doFilter(req, res);
            return;
        }
        boolean page = "GET".equalsIgnoreCase(req.getMethod()) && !path.startsWith("/api/");
        if (page) {
            res.sendRedirect(req.getContextPath() + "/setup");
            return;
        }
        res.setStatus(503);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"errorCode\":\"" + ERROR_CODE + "\",\"title\":\"setup_required\","
                + "\"detail\":\"첫 실행 설정이 끝나지 않았습니다 — /setup 에서 관리자를 만드세요\"}");
    }
}
