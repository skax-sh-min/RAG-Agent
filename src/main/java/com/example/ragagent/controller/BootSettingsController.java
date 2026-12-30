package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.boot.BootConfigRepository;
import com.example.ragagent.config.boot.BootSetting;
import com.example.ragagent.config.boot.BootSettingCatalog;
import com.example.ragagent.config.boot.BootSettingSources;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.readiness.FeatureReadinessService;
import com.example.ragagent.restart.AppRestarter;
import com.example.ragagent.security.SqliteUserDetailsService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 설정 화면의 기동 설정 — FIRST_RUN_SETUP_DESIGN §7. 카드 하나로 모으지 않고 그 값이 속한 카드마다 묶음 하나씩 놓는다. 전부 {@code /admin/**}(관리자 전용).
 *
 * <ul>
 *   <li>{@code GET /admin/boot-settings?section=} — 묶음 하나({@code BootSettingCatalog.GROUPS})</li>
 *   <li>{@code GET /admin/boot-settings/restart-bar} — 화면 위의 "재시작하면 반영되는 변경 N개". 저장·지우기의 응답에도 함께 실린다(oob)</li>
 *   <li>{@code POST /admin/boot-settings/save} — 한 줄 저장(검증 · 접속 방식 규칙 D2 · 감사 로그에는 키 이름만)</li>
 *   <li>{@code POST /admin/boot-settings/reset} — 화면 값 지우기(기본값·환경변수로 돌아간다)</li>
 *   <li>{@code POST /admin/boot/restart} — {@link AppRestarter}</li>
 * </ul>
 * 저장해도 지금 도는 앱은 바뀌지 않는다 — 다음 기동에 {@code BootConfigEnvironmentPostProcessor} 가 읽는다("재시작 후 반영").
 * 환경변수로 정해진 줄은 저장을 받지 않는다(잠김).
 */
@Controller
public class BootSettingsController {

    private final BootConfigRepository repo;
    private final BootSettingSources sources;
    private final AppRestarter restarter;
    private final AuditLogger audit;
    private final ObjectProvider<FeatureReadinessService> readiness;
    private final ObjectProvider<SqliteUserDetailsService> users;
    private final ObjectProvider<PasswordEncoder> encoder;
    private ObjectProvider<com.example.ragagent.config.boot.SecretBox> secrets;

    /** 비밀 값의 암호화 — 생성자를 테스트가 직접 부르므로 세터 주입. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setSecrets(ObjectProvider<com.example.ragagent.config.boot.SecretBox> secrets) {
        this.secrets = secrets;
    }

    /** 프로바이더 편집·API 키의 "재시작 후 반영" 도 같은 막대에 센다 — 세터 주입(위와 같은 이유). */
    private com.example.ragagent.service.ProviderCatalog providers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProviders(com.example.ragagent.service.ProviderCatalog providers) {
        this.providers = providers;
    }

    public BootSettingsController(BootConfigRepository repo, BootSettingSources sources, AppRestarter restarter,
                                  AuditLogger audit, ObjectProvider<FeatureReadinessService> readiness,
                                  ObjectProvider<SqliteUserDetailsService> users, ObjectProvider<PasswordEncoder> encoder) {
        this.repo = repo;
        this.sources = sources;
        this.restarter = restarter;
        this.audit = audit;
        this.readiness = readiness;
        this.users = users;
        this.encoder = encoder;
    }

    @GetMapping("/admin/boot-settings")
    public String section(@RequestParam String section, Model model) {
        if (!BootSettingCatalog.GROUPS.contains(section)) throw new IllegalArgumentException("없는 묶음입니다: " + section);
        fill(model, section, null, null);
        return "fragments/boot-settings :: section";
    }

    @GetMapping("/admin/boot-settings/restart-bar")
    public String restartBar(Model model) {
        bar(model, sources.rows());
        return "fragments/boot-settings :: bar";
    }

    @PostMapping("/admin/boot-settings/save")
    public String save(ThreadContext ctx, @RequestParam String name, @RequestParam(defaultValue = "") String value,
                       @RequestParam(defaultValue = "false") boolean confirmNoLogin,
                       @RequestParam(defaultValue = "") String adminPassword, Model model) {
        BootSetting setting = BootSettingCatalog.find(name).orElse(null);
        if (setting == null) return render(model, name, "boot.error.unknown");
        BootSettingSources.Row row = sources.row(name).orElseThrow();
        if (row.locked()) return render(model, name, "boot.error.locked");
        String normalized;
        try {
            normalized = setting.normalize(value);
        } catch (IllegalArgumentException e) {
            model.addAttribute("bootErrorDetail", e.getMessage());
            return render(model, name, "boot.error.invalid");
        }
        String authProblem = checkAuthChange(name, normalized, confirmNoLogin, adminPassword);
        if (authProblem != null) return render(model, name, authProblem);
        if (sameMcpKeys(name, normalized)) return render(model, name, "boot.error.mcp-same");
        // 비밀 값은 DB 밖의 키로 암호화해 둔다(D1) — 감사 로그에는 이름만
        String stored = setting.secret() ? secrets.getObject().encrypt(normalized) : normalized;
        repo.upsert(name, stored, setting.secret(), ctx == null ? null : ctx.userId());
        audit.log("boot.update", name);
        invalidateReadiness();
        return render(model, name, null);
    }

    @PostMapping("/admin/boot-settings/reset")
    public String reset(@RequestParam String name, Model model) {
        if (BootSettingCatalog.find(name).isEmpty()) return render(model, name, "boot.error.unknown");
        repo.delete(name);
        audit.log("boot.reset", name);
        invalidateReadiness();
        return render(model, name, null);
    }

    @PostMapping("/admin/boot/restart")
    @ResponseBody
    public Map<String, Object> restart() {
        AppRestarter.Method m = restarter.restart();
        audit.log("admin.boot.restart", m.name());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("method", m.name());
        body.put("restarting", m != AppRestarter.Method.MANUAL);
        return body;
    }

    /** 접속 방식 모드 — 정식 로그인 · 관리 기능만 로그인 · 로그인 없음. */
    enum AuthMode { LOGIN, MANAGEMENT_ONLY, NONE }

    static AuthMode modeOf(String authEnabled, String managementOnly) {
        if (!"false".equalsIgnoreCase(String.valueOf(authEnabled).trim())) return AuthMode.LOGIN;
        return "true".equalsIgnoreCase(String.valueOf(managementOnly).trim()) ? AuthMode.MANAGEMENT_ONLY : AuthMode.NONE;
    }

    /**
     * D2 — 로그인 없음으로 가면 확인을 받고, 로그인 없음에서 로그인이 있는 방식으로 가면 관리자 비밀번호를 받는다(로그인 없이 쓰는 동안
     * 비밀번호를 잊었다면 바꾼 뒤 아무도 관리 화면에 들어오지 못한다). 문제가 없으면 {@code null}, 있으면 문구 키.
     */
    String checkAuthChange(String name, String newValue, boolean confirmNoLogin, String adminPassword) {
        if (!name.equals("AUTH_ENABLED") && !name.equals("AUTH_MANAGEMENT_ONLY")) return null;
        String enabled = name.equals("AUTH_ENABLED") ? newValue : sources.storedOrStartup("AUTH_ENABLED");
        String mgmt = name.equals("AUTH_MANAGEMENT_ONLY") ? newValue : sources.storedOrStartup("AUTH_MANAGEMENT_ONLY");
        AuthMode now = modeOf(sources.startupValue("AUTH_ENABLED"), sources.startupValue("AUTH_MANAGEMENT_ONLY"));
        AuthMode next = modeOf(enabled, mgmt);
        if (next == AuthMode.NONE && now != AuthMode.NONE && !confirmNoLogin) return "boot.error.confirm-no-login";
        if (now == AuthMode.NONE && next != AuthMode.NONE) {
            SqliteUserDetailsService u = users.getIfAvailable();
            PasswordEncoder pe = encoder.getIfAvailable();
            var admin = u == null ? java.util.Optional.<com.example.ragagent.security.AppUserDetails>empty() : u.findFirstAdmin();
            if (admin.isEmpty() || pe == null || adminPassword.isBlank()
                    || !pe.matches(adminPassword, admin.get().getPassword())) {
                return "boot.error.admin-password";
            }
        }
        return null;
    }

    /** MCP 의 두 키가 같으면 MCP 서버가 기동을 멈춘다 — 저장 전에 막는다. */
    boolean sameMcpKeys(String name, String value) {
        String other = switch (name) {
            case "MCP_READ_API_KEY" -> "MCP_ADMIN_API_KEY";
            case "MCP_ADMIN_API_KEY" -> "MCP_READ_API_KEY";
            default -> null;
        };
        if (other == null) return false;
        BootConfigRepository.Row row = repo.findAll().get(other);
        String otherValue;
        if (row != null) {
            try {
                otherValue = row.secret() ? secrets.getObject().decrypt(row.value()) : row.value();
            } catch (RuntimeException e) {
                return false;
            }
        } else {
            otherValue = sources.startupValue(other);
        }
        return value.equals(otherValue);
    }

    private void invalidateReadiness() {
        FeatureReadinessService r = readiness.getIfAvailable();
        if (r != null) r.invalidate();
    }

    /** 저장·지우기의 응답 — 그 줄이 든 묶음과 재시작 막대. */
    private String render(Model model, String focus, String errorKey) {
        fill(model, BootSettingCatalog.find(focus).map(BootSetting::group).orElse(BootSettingCatalog.GROUPS.getFirst()), focus, errorKey);
        return "fragments/boot-settings :: saved";
    }

    private void fill(Model model, String section, String focus, String errorKey) {
        List<BootSettingSources.Row> all = sources.rows();
        List<BootSettingSources.Row> rows = all.stream().filter(r -> r.setting().group().equals(section)).filter(r -> relevant(r, all)).toList();
        model.addAttribute("bootSection", section);
        model.addAttribute("bootRows", rows.stream().filter(r -> !BootSettingCatalog.advanced(r.setting().name())).toList());
        model.addAttribute("bootAdvanced", rows.stream().filter(r -> BootSettingCatalog.advanced(r.setting().name())).toList());
        model.addAttribute("bootAdvancedOpen", focus != null && BootSettingCatalog.advanced(focus)
                || rows.stream().anyMatch(r -> r.pending() && BootSettingCatalog.advanced(r.setting().name())));
        model.addAttribute("bootShownAbove", rows.stream().map(r -> r.setting().name()).filter(BootSettingCatalog::shownAbove).toList());
        model.addAttribute("bootFocus", focus);
        model.addAttribute("bootError", errorKey);
        bar(model, all);
    }

    /** 다른 값에 기대는 줄은 그 값일 때만 — 저장해 두고 재시작을 기다리는 값으로 본다. 바꿔 둔 줄은 감추지 않는다. */
    private static boolean relevant(BootSettingSources.Row row, List<BootSettingSources.Row> all) {
        return row.pending() || BootSettingCatalog.onlyWhen(row.setting().name()).map(need -> all.stream()
                .filter(r -> r.setting().name().equals(need.getKey())).map(r -> r.stored() != null && !r.locked() ? r.stored() : r.effective())
                .anyMatch(need.getValue()::equalsIgnoreCase)).orElse(true);
    }

    private void bar(Model model, List<BootSettingSources.Row> rows) {
        model.addAttribute("bootPending", rows.stream().filter(BootSettingSources.Row::pending).count()
                + (providers == null ? 0 : providers.pendingCount()));
        model.addAttribute("restartMethod", restarter.available().name());
    }
}
