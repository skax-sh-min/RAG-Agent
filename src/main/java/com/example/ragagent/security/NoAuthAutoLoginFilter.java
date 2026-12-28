package com.example.ragagent.security;

import com.example.ragagent.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Activated only when app.auth.enabled=false.
 * Injects an identity on every request:
 *   /admin/** → first ADMIN user in DB (requires /setup on first run)
 *   everything else → a guest principal, whose id comes from {@link GuestIdentityResolver}
 *   (one shared constant under the default {@code guest-identity=shared}, per-visitor otherwise)
 *
 * §6.17 B안 (app.auth.management-only=true) changes this: {@code /admin/**} and the document-
 * management write UI ({@link #GATED_UI_DOCUMENT_ROUTES}) are excluded from auto-injection —
 * see {@link #doFilterInternal} for the exact ordering, which matters.
 */
@Component
@ConditionalOnProperty(name = "app.auth.enabled", havingValue = "false")
public class NoAuthAutoLoginFilter extends OncePerRequestFilter {

    static final String GUEST_ID = GuestIdentityResolver.SHARED_ID;
    private static final AppUserDetails GUEST_PRINCIPAL = new AppUserDetails(
            GUEST_ID, "guest@local", "", "Guest", "USER", true, false
    );

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    /** A single (method, Ant path pattern) pair gated behind a real login in management-only mode. */
    private record GatedRoute(String method, String pattern) {
    }

    // Mirrors the UI half of SecurityConfig's gateDocumentManagement() — kept in sync deliberately
    // (see hasRole("ADMIN") vs authenticated() comment there for why a drift between these two
    // lists fails safe rather than silently granting access). The REST document-write routes that
    // list also gates are deliberately NOT here: leaving them anonymous would 302 an API caller to
    // /login, where a 403 is the right answer (see gateDocumentManagement's javadoc).
    private static final List<GatedRoute> GATED_UI_DOCUMENT_ROUTES = List.of(
            new GatedRoute("POST", "/ui/documents/upload"),
            new GatedRoute("POST", "/ui/documents/progress/*/cancel"),
            new GatedRoute("DELETE", "/ui/documents/*"),
            new GatedRoute("PATCH", "/ui/documents/*/tags"),
            new GatedRoute("GET", "/ui/documents/*/tags/edit"),
            new GatedRoute("PATCH", "/ui/documents/*/display-name"),
            new GatedRoute("GET", "/ui/documents/*/display-name/edit"),
            new GatedRoute("GET", "/ui/documents/*/export"),
            new GatedRoute("GET", "/ui/documents/*/images"),
            new GatedRoute("POST", "/ui/documents/*/images/move")
    );

    private final SqliteUserDetailsService userDetailsService;
    private final AppProperties props;
    private final GuestIdentityResolver guestIdentityResolver;

    public NoAuthAutoLoginFilter(SqliteUserDetailsService userDetailsService,
                                 AppProperties props,
                                 GuestIdentityResolver guestIdentityResolver) {
        this.userDetailsService = userDetailsService;
        this.props = props;
        this.guestIdentityResolver = guestIdentityResolver;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();

        if (isPassThrough(path)) {
            chain.doFilter(request, response);
            return;
        }

        boolean managementOnly = props.authSafe().managementOnly();

        // A real login (management-only mode's /login flow) must never be stomped back to guest —
        // on ANY path, not just gated ones. Without this check, an admin who just logged in and
        // then navigates to a non-gated page (e.g. /documents) would be silently downgraded to
        // GUEST_PRINCIPAL before the controller runs, breaking role-based UI (isAdmin) and audit
        // attribution for no benefit (document storage itself is shared/userId-agnostic).
        if (managementOnly && hasRealLogin()) {
            chain.doFilter(request, response);
            return;
        }

        var adminOpt = userDetailsService.findFirstAdmin();

        if (adminOpt.isEmpty()) {
            response.sendRedirect(request.getContextPath() + "/setup");
            return;
        }

        // Admin exists but this request has no real login — for a gated path, leave Spring's own
        // AnonymousAuthenticationToken in place (don't inject anything) so authorizeHttpRequests()'s
        // hasRole("ADMIN") check denies it and ExceptionTranslationFilter redirects to /login.
        if (managementOnly && isGatedManagementPath(request)) {
            chain.doFilter(request, response);
            return;
        }

        AppUserDetails principal = (!managementOnly && path.startsWith("/admin"))
                ? adminOpt.get()
                : guestPrincipal(request, response);
        var auth = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, principal.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(auth);

        chain.doFilter(request, response);
    }

    /**
     * The guest identity for this request. Under the default {@code shared} strategy this is the same
     * constant principal every time (allocation-free, byte-for-byte the pre-existing behavior); other
     * strategies mint a per-visitor principal so chat threads separate — see {@link GuestIdentityResolver}.
     */
    private AppUserDetails guestPrincipal(HttpServletRequest request, HttpServletResponse response) {
        String id = guestIdentityResolver.resolve(request, response);
        return GUEST_ID.equals(id)
                ? GUEST_PRINCIPAL
                : new AppUserDetails(id, "guest@local", "", "Guest", "USER", true, false);
    }

    /** True when a real (non-anonymous) authenticated principal is already in the security context —
     *  i.e. this browser actually logged in via /login, as opposed to nothing having run yet. */
    private boolean hasRealLogin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
    }

    /** management-only mode's protected surface: all of /admin/** plus the document-write UI routes. */
    private boolean isGatedManagementPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.equals("/admin") || path.startsWith("/admin/")) return true;

        String method = request.getMethod();
        return GATED_UI_DOCUMENT_ROUTES.stream()
                .anyMatch(route -> route.method().equalsIgnoreCase(method)
                        && PATH_MATCHER.match(route.pattern(), path));
    }

    private boolean isPassThrough(String path) {
        return path.equals("/setup")
                || path.startsWith("/setup/")      // 첫 실행 마법사의 연결 시험·저장(확인 코드로 지킨다)
                || path.equals("/error")
                // MCP 는 API 키로 인증하는 전용 체인이 맡는다(McpSecurityConfig). 이 필터는 서블릿 필터로도 돌아서, 통과시키지 않으면
                // 관리자가 없을 때 /setup 으로 302 를 보내거나 키로 만든 principal 을 게스트로 덮어쓴다.
                || path.equals("/api/v1/mcp")
                || path.startsWith("/api/v1/mcp/")
                // app-launcher 의 정지 확인·종료·상태 확인(스타터의 전용 체인) — 관리자가 없을 때 /setup 으로 302 하면 런처가 이 앱을 죽은 것으로 본다
                || path.startsWith("/internal/")
                || path.equals("/api/v1/health")
                || path.startsWith("/actuator/")
                || path.startsWith("/webjars/")
                || path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/images/")
                || path.equals("/favicon.ico")
                // PWA assets — must stay in sync with SecurityConfig's permitAll list so they're
                // reachable before an admin exists (otherwise install banner/offline fallback
                // redirect to /setup on first run).
                || path.equals("/manifest.webmanifest")
                || path.equals("/sw.js")
                || path.equals("/offline.html")
                || path.startsWith("/icons/");
    }
}
