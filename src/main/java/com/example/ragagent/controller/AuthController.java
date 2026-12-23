package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.security.SqliteUserDetailsService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.regex.Pattern;

@Controller
public class AuthController {

    // 10–72 chars: BCrypt silently truncates beyond 72 bytes
    private static final Pattern PASSWORD_PATTERN = Pattern.compile(
            "^(?=.*[a-zA-Z])(?=.*\\d)(?=.*[!@#$%^&*()_+\\-=\\[\\]{};':\"\\\\|,.<>/?`~]).{10,72}$"
    );
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"
    );

    private final SqliteUserDetailsService userDetailsService;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties props;
    private final String setupToken;

    public AuthController(SqliteUserDetailsService userDetailsService,
                          PasswordEncoder passwordEncoder,
                          AppProperties props,
                          @Value("${app.auth.setup-token:${AUTH_SETUP_TOKEN:}}") String setupToken) {
        this.userDetailsService = userDetailsService;
        this.passwordEncoder = passwordEncoder;
        this.props = props;
        this.setupToken = setupToken;
    }

    // ── First-run setup (all auth modes) ────────────────────────────────

    /**
     * 최초 관리자 계정 생성 — <b>모든 모드</b>에서 열린다(관리자가 아직 없을 때만).
     *
     * <p>예전에는 no-auth 계열에서만 열렸는데, {@link SqliteUserDetailsService#createAdminUser} 를
     * 부르는 곳이 이 컨트롤러뿐이고 {@code /signup} 은 {@code ROLE_USER} 만 만든다. 그래서
     * full-auth 모드에는 관리자를 만들 방법이 아예 없었고, {@code /admin/**} 은 <b>아무도</b> 통과할
     * 수 없는 문이었다(문서 관리까지 {@code ROLE_ADMIN} 으로 묶은 지금은 그쪽도 함께 막힌다).
     *
     * <p>관리자가 하나라도 있으면 리다이렉트한다. 실제 생성에는 초기화 토큰이 필요하다.
     */
    @GetMapping("/setup")
    public String setupPage(Model model) {
        if (userDetailsService.findFirstAdmin().isPresent()) return "redirect:/";
        model.addAttribute("setupAvailable", setupAvailable());
        return "auth/setup";
    }

    @PostMapping("/setup")
    public String setup(@RequestParam String email,
                        @RequestParam(defaultValue = "") String displayName,
                        @RequestParam String password,
                        @RequestParam String passwordConfirm,
                        @RequestParam(defaultValue = "") String setupToken,
                        RedirectAttributes redirectAttributes) {
        if (userDetailsService.adminExists()) return "redirect:/";
        if (!setupAvailable() || !MessageDigest.isEqual(
                this.setupToken.getBytes(StandardCharsets.UTF_8), setupToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid or unavailable setup token");
        }

        String trimmedEmail   = email.trim();
        String trimmedDisplay = displayName.trim();

        if (!EMAIL_PATTERN.matcher(trimmedEmail).matches()) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.email.invalid");
            return "redirect:/setup";
        }
        if (!PASSWORD_PATTERN.matcher(password).matches()) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.password.weak");
            return "redirect:/setup";
        }
        if (!password.equals(passwordConfirm)) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.password.mismatch");
            return "redirect:/setup";
        }

        try {
            userDetailsService.createAdminUser(
                    UUID.randomUUID().toString(),
                    trimmedEmail,
                    passwordEncoder.encode(password),
                    trimmedDisplay.isEmpty() ? null : trimmedDisplay
            );
        } catch (DataIntegrityViolationException e) {
            if (!userDetailsService.emailExists(trimmedEmail)) throw e;
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.email.taken");
            return "redirect:/setup";
        }
        return "redirect:/";
    }

    private boolean setupAvailable() {
        return !setupToken.isBlank() && setupToken.length() >= 32;
    }

    // ── Auth endpoints ───────────────────────────────────────────────────

    @GetMapping("/login")
    public String loginPage(@RequestParam(required = false) String error,
                            @RequestParam(required = false) String logout,
                            @RequestParam(required = false) String expired,
                            Model model) {
        // Plain no-auth mode disables CSRF entirely (SecurityConfig), but the template
        // unconditionally reads _csrf.token — reaching this page there would NPE. §6.17 B안
        // management-only mode is the one no-auth submode where CSRF is active and real login is
        // meaningful, so it's the one exception that's allowed through here.
        var authCfg = props.authSafe();
        if (!authCfg.enabled() && !authCfg.managementOnly()) return "redirect:/";
        if (error != null) model.addAttribute("error", true);
        if (logout != null) model.addAttribute("logout", true);
        if (expired != null) model.addAttribute("expired", true);
        return "auth/login";
    }

    @GetMapping("/signup")
    public String signupPage() {
        if (!props.authSafe().enabled()) return "redirect:/";
        return "auth/signup";
    }

    @PostMapping("/signup")
    public String signup(@RequestParam String email,
                         @RequestParam(defaultValue = "") String displayName,
                         @RequestParam String password,
                         @RequestParam String passwordConfirm,
                         HttpServletRequest request,
                         RedirectAttributes redirectAttributes) {

        String trimmedEmail = email.trim();
        String trimmedDisplay = displayName.trim();

        if (!EMAIL_PATTERN.matcher(trimmedEmail).matches()) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.email.invalid");
            return "redirect:/signup";
        }
        if (userDetailsService.emailExists(trimmedEmail)) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.email.taken");
            return "redirect:/signup";
        }
        if (!PASSWORD_PATTERN.matcher(password).matches()) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.password.weak");
            return "redirect:/signup";
        }
        if (!password.equals(passwordConfirm)) {
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.password.mismatch");
            return "redirect:/signup";
        }

        String id = UUID.randomUUID().toString();
        String hash = passwordEncoder.encode(password);
        try {
            userDetailsService.createUser(id, trimmedEmail, hash, trimmedDisplay.isEmpty() ? null : trimmedDisplay);
        } catch (DataIntegrityViolationException e) {
            // Concurrent signup with same email slipped past emailExists() check
            redirectAttributes.addFlashAttribute("error", "auth.signup.error.email.taken");
            return "redirect:/signup";
        }

        // Auto-login after registration
        AppUserDetails userDetails = (AppUserDetails) userDetailsService.loadUserByUsername(trimmedEmail);
        UsernamePasswordAuthenticationToken auth =
                UsernamePasswordAuthenticationToken.authenticated(userDetails, null, userDetails.getAuthorities());
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(auth);
        SecurityContextHolder.setContext(ctx);
        HttpSession old = request.getSession(false);
        if (old != null) old.invalidate();
        HttpSession session = request.getSession(true);
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, ctx);

        return "redirect:/";
    }
}
