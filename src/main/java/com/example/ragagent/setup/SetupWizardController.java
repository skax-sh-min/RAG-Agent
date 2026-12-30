package com.example.ragagent.setup;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.ProviderOverride;
import com.example.ragagent.config.boot.BootConfigRepository;
import com.example.ragagent.config.boot.BootSettingCatalog;
import com.example.ragagent.config.boot.BootSettingSources;
import com.example.ragagent.repository.ApiKeyRepository;
import com.example.ragagent.repository.ProviderOverrideRepository;
import com.example.ragagent.restart.AppRestarter;
import com.example.ragagent.security.AccountRules;
import com.example.ragagent.security.SqliteUserDetailsService;
import com.example.ragagent.service.ApiKeyStore;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 첫 실행 마법사의 요청들 — FIRST_RUN_SETUP_DESIGN §4.5. 화면({@code GET /setup})은 {@code AuthController} 가 그린다.
 *
 * <p><b>세션을 쓰지 않는다.</b> 요청마다 확인 코드({@link SetupCode})를 싣고, 그 코드가 CSRF 토큰 노릇을 한다({@code /setup/**} 는 CSRF
 * 예외). 그래서 세션 쿠키가 어떻게 설정돼 있든 동작한다. 관리자가 이미 있으면 모든 요청이 409 다(스스로 닫히는 문).
 *
 * <ul>
 *   <li>{@code POST /setup/verify} — 코드 확인 + 데이터 위치·포트·접속 감지·환경변수로 정해진 값·내장 벡터 저장소 가능 여부</li>
 *   <li>{@code POST /setup/test/{llm,embedding,vector}} — 연결 시험({@link SetupProbe})</li>
 *   <li>{@code POST /setup/complete} — <b>한 트랜잭션</b>으로 관리자 · 기동 설정({@code boot_config}) · 로컬 LLM(프로바이더 {@code local} 의
 *       편집)을 쓰고 코드를 지운 뒤 다시 시작한다({@link AppRestarter}). 동시에 두 사람이 저장하면 한쪽만 이긴다</li>
 * </ul>
 */
@RestController
public class SetupWizardController {

    private static final Logger log = LoggerFactory.getLogger(SetupWizardController.class);

    private final SetupCode code;
    private final SqliteUserDetailsService users;
    private final PasswordEncoder encoder;
    private final BootConfigRepository bootRepo;
    private final BootSettingSources sources;
    private final ProviderOverrideRepository providerRepo;
    private final AppRestarter restarter;
    private final AuditLogger audit;
    private final DataSource dataSource;
    private final String dataDir;
    private final org.springframework.core.env.Environment env;
    private final ApiKeyRepository apiKeys;

    public SetupWizardController(SetupCode code, SqliteUserDetailsService users, PasswordEncoder encoder,
                                 BootConfigRepository bootRepo, BootSettingSources sources,
                                 ProviderOverrideRepository providerRepo, AppRestarter restarter, AuditLogger audit,
                                 DataSource dataSource,
                                 @Value("${app.data-dir}") String dataDir,
                                 org.springframework.core.env.Environment env) {
        this.code = code;
        this.users = users;
        this.encoder = encoder;
        this.bootRepo = bootRepo;
        this.sources = sources;
        this.providerRepo = providerRepo;
        this.restarter = restarter;
        this.audit = audit;
        this.dataSource = dataSource;
        this.apiKeys = new ApiKeyRepository(new org.springframework.jdbc.core.JdbcTemplate(dataSource));
        this.dataDir = dataDir;
        this.env = env;
    }

    /** 문이 열려 있고 코드가 맞는가 — 아니면 그 응답. */
    private ResponseEntity<Map<String, Object>> guard(Map<String, Object> body) {
        if (users.adminExists()) return error(HttpStatus.CONFLICT, "already-set-up", "이미 설정되었습니다 — 로그인하세요");
        if (!code.matches(str(body, "code"))) return error(HttpStatus.FORBIDDEN, "bad-code", "확인 코드가 맞지 않습니다");
        return null;
    }

    @PostMapping("/setup/verify")
    public ResponseEntity<Map<String, Object>> verify(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        var denied = guard(body);
        if (denied != null) return denied;
        Map<String, Object> out = new LinkedHashMap<>();
        Path dir = Path.of(dataDir).toAbsolutePath().normalize();
        out.put("dataDir", dir.toString());
        out.put("dataDirWarning", looksLikeSystemFolder(dir));
        try {
            out.put("freeBytes", Files.getFileStore(dir).getUsableSpace());
        } catch (Exception e) {
            out.put("freeBytes", null);
        }
        // 실제로 받는 포트 — 웹 서버가 뜬 뒤에야 알 수 있어 요청마다 읽는다
        out.put("port", env.getProperty("local.server.port", env.getProperty("server.port", "8080")));
        AccessDetector.Access a = AccessDetector.detect(req);
        out.put("https", a.https());
        out.put("behindProxy", a.behindProxy());
        out.put("sameMachine", a.sameMachine());
        out.put("llmCandidate", a.llmCandidate());
        Map<String, String> locked = new LinkedHashMap<>();
        sources.rows().stream().filter(BootSettingSources.Row::locked)
                .forEach(r -> locked.put(r.setting().name(), r.setting().secret() ? "•••" : r.effective()));
        out.put("locked", locked);
        SetupProbe.Result vec = SetupProbe.sqliteVec(dir);
        out.put("sqliteVecAvailable", vec.ok());
        out.put("sqliteVecMessage", vec.message());
        return ResponseEntity.ok(out);
    }

    @PostMapping("/setup/test/llm")
    public ResponseEntity<Map<String, Object>> testLlm(@RequestBody Map<String, Object> body) {
        var denied = guard(body);
        if (denied != null) return denied;
        if ("remote".equals(str(body, "kind"))) {
            return ResponseEntity.ok(result(SetupProbe.remote(str(body, "service"), str(body, "apiKey"))));
        }
        return ResponseEntity.ok(result(SetupProbe.llm(str(body, "baseUrl"), str(body, "model"))));
    }

    /** 비밀 값의 암호화(D1) — 생성자를 테스트가 직접 부르므로 세터 주입, 없으면 데이터 폴더의 상자. */
    private com.example.ragagent.config.boot.SecretBox secrets;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSecrets(com.example.ragagent.config.boot.SecretBox secrets) {
        this.secrets = secrets;
    }

    private com.example.ragagent.config.boot.SecretBox secrets() {
        return secrets != null ? secrets : com.example.ragagent.config.boot.SecretBox.forDataDir(Path.of(dataDir));
    }

    /** 원격 API 키 → 등록할 이름(설정 파일의 프로바이더가 찾는 이름)과 값. 원격을 고르지 않았으면 {@code null}. */
    static Map.Entry<String, String> remoteKey(Map<String, Object> body) {
        if (!"remote".equals(str(body, "llmKind"))) return null;
        String name = switch (str(body, "remoteService").toLowerCase(Locale.ROOT)) {
            case "openai" -> "OPENAI_API_KEY";
            case "gemini" -> "GEMINI_API_KEY1";
            default -> throw new IllegalArgumentException("원격 서비스는 openai 또는 gemini 입니다");
        };
        String value = ApiKeyStore.normalizeValue(str(body, "remoteKey"));
        return Map.entry(name, value);
    }

    @PostMapping("/setup/test/embedding")
    public ResponseEntity<Map<String, Object>> testEmbedding(@RequestBody Map<String, Object> body) {
        var denied = guard(body);
        if (denied != null) return denied;
        return ResponseEntity.ok(result(SetupProbe.embedding(str(body, "baseUrl"), str(body, "model"))));
    }

    @PostMapping("/setup/test/vector")
    public ResponseEntity<Map<String, Object>> testVector(@RequestBody Map<String, Object> body) {
        var denied = guard(body);
        if (denied != null) return denied;
        if ("chroma".equalsIgnoreCase(str(body, "type"))) {
            int p;
            try {
                p = Integer.parseInt(str(body, "chromaPort").isBlank() ? "8001" : str(body, "chromaPort"));
            } catch (NumberFormatException e) {
                return ResponseEntity.ok(result(SetupProbe.Result.fail("invalid", "포트는 숫자여야 합니다")));
            }
            return ResponseEntity.ok(result(SetupProbe.chroma(str(body, "chromaHost"), p)));
        }
        return ResponseEntity.ok(result(SetupProbe.sqliteVec(Path.of(dataDir))));
    }

    @PostMapping("/setup/complete")
    public ResponseEntity<Map<String, Object>> complete(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        var denied = guard(body);
        if (denied != null) return denied;
        String email = str(body, "email").strip();
        String password = str(body, "password");
        if (!AccountRules.EMAIL.matcher(email).matches()) return error(HttpStatus.BAD_REQUEST, "email", "이메일 형식이 아닙니다");
        if (!AccountRules.PASSWORD.matcher(password).matches()) {
            return error(HttpStatus.BAD_REQUEST, "password", "비밀번호는 10~72자, 영문·숫자·기호를 모두 넣으세요");
        }
        if (!password.equals(str(body, "passwordConfirm"))) return error(HttpStatus.BAD_REQUEST, "password-confirm", "비밀번호 확인이 다릅니다");

        Map<String, String> boot;
        ProviderOverride llm;
        Map.Entry<String, String> remote;
        try {
            boot = bootValues(body);
            remote = remoteKey(body);
            llm = remote == null ? localLlm(body) : null;
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid", e.getMessage());
        }
        String remoteCipher = remote == null ? null : secrets().encrypt(remote.getValue());

        String displayName = str(body, "displayName").strip();
        String adminId = UUID.randomUUID().toString();
        String hash = encoder.encode(password);
        Boolean created = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(tx -> {
            if (users.adminExists()) return false;            // 동시에 둘이 저장하면 한쪽만 이긴다(pool=1 이 직렬로 만든다)
            users.createAdminUser(adminId, email, hash, displayName.isEmpty() ? null : displayName);
            boot.forEach((k, v) -> bootRepo.upsert(k, v, false, adminId));
            if (remote != null) apiKeys.upsert(remote.getKey(), remoteCipher, adminId);
            if (llm != null) providerRepo.upsert(llm);
            return true;
        });
        if (!Boolean.TRUE.equals(created)) return error(HttpStatus.CONFLICT, "already-set-up", "이미 설정되었습니다 — 로그인하세요");
        code.discard();
        audit.log("setup.complete", adminId, Map.of("bootKeys", List.copyOf(boot.keySet()), "localLlm", llm != null,
                "remoteKey", remote == null ? "" : remote.getKey()));
        log.info("[SETUP] 첫 실행 설정을 마쳤다 — 관리자 {} · 기동 설정 {}개 · 로컬 LLM {}", email, boot.size(), llm != null);

        AppRestarter.Method m = restarter.restart();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("restartMethod", m.name());
        out.put("restarting", m != AppRestarter.Method.MANUAL);
        out.put("next", "NONE".equals(str(body, "authMode")) ? "/" : "/login");
        return ResponseEntity.ok(out);
    }

    /** 마법사 입력 → 저장할 기동 설정. 환경변수로 정해진 이름은 넣지 않는다(가려질 뿐이다). 값은 목록의 검사를 지난다. */
    Map<String, String> bootValues(Map<String, Object> body) {
        Map<String, String> raw = new LinkedHashMap<>();
        String mode = str(body, "authMode").toUpperCase(Locale.ROOT);
        switch (mode.isBlank() ? "LOGIN" : mode) {
            case "LOGIN" -> { raw.put("AUTH_ENABLED", "true"); raw.put("AUTH_MANAGEMENT_ONLY", "false"); }
            case "MANAGEMENT_ONLY" -> { raw.put("AUTH_ENABLED", "false"); raw.put("AUTH_MANAGEMENT_ONLY", "true"); }
            case "NONE" -> {
                if (!Boolean.TRUE.equals(body.get("confirmNoLogin"))) {
                    throw new IllegalArgumentException("로그인 없음을 고르려면 위험을 확인해야 합니다");
                }
                raw.put("AUTH_ENABLED", "false");
                raw.put("AUTH_MANAGEMENT_ONLY", "false");
            }
            default -> throw new IllegalArgumentException("접속 방식이 올바르지 않습니다");
        }
        if (!mode.equals("LOGIN") && !mode.isBlank()) raw.put("AUTH_GUEST_IDENTITY", or(str(body, "guestIdentity"), "hybrid"));
        raw.put("TRUST_FORWARDED_FOR", Boolean.TRUE.equals(body.get("trustForwardedFor")) ? "true" : "false");
        if (!str(body, "embedUrls").isBlank()) {
            raw.put("EMBED_BASE_URLS", str(body, "embedUrls"));
            if (!str(body, "embedModel").isBlank()) raw.put("EMBED_MODEL", str(body, "embedModel"));
            if (!str(body, "embedDimensions").isBlank()) raw.put("EMBED_DIMENSIONS", str(body, "embedDimensions"));
        }
        // 벡터 저장소는 새 설치에서 언제나 명시한다 — 기본값이 나중에 바뀌어도 이 배포는 흔들리지 않는다(§4.3)
        String type = or(str(body, "vectorType"), "sqlite-vec").toLowerCase(Locale.ROOT);
        raw.put("VECTORSTORE_TYPE", type);
        if (type.equals("chroma")) {
            if (!str(body, "chromaHost").isBlank()) raw.put("CHROMA_HOST", str(body, "chromaHost"));
            if (!str(body, "chromaPort").isBlank()) raw.put("CHROMA_PORT", str(body, "chromaPort"));
        }
        Map<String, String> out = new LinkedHashMap<>();
        List<String> lockedNames = new ArrayList<>();
        sources.rows().stream().filter(BootSettingSources.Row::locked).forEach(r -> lockedNames.add(r.setting().name()));
        for (var e : raw.entrySet()) {
            if (lockedNames.contains(e.getKey())) continue;
            var setting = BootSettingCatalog.find(e.getKey()).orElseThrow();
            out.put(e.getKey(), setting.normalize(e.getValue()));
        }
        return out;
    }

    /** 로컬 LLM → 프로바이더 {@code local} 의 주소·모델 편집(§5.3 — 기동 검증·되돌림·사유 표시가 이미 거기 있다). 비었으면 건너뛴다. */
    static ProviderOverride localLlm(Map<String, Object> body) {
        String rawBase = str(body, "llmBaseUrl");
        if (rawBase.isBlank()) return null;
        String base = SetupProbe.normalizeBase(rawBase);
        if (base == null) throw new IllegalArgumentException("LLM 주소는 http(s) 주소여야 합니다");
        String model = str(body, "llmModel").strip();
        if (model.isEmpty()) throw new IllegalArgumentException("LLM 모델을 고르세요");
        return new ProviderOverride("local", base, model, null, null, null, null, false, false);
    }

    static boolean looksLikeSystemFolder(Path dir) {
        String s = dir.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return s.contains("/windows/") || (dir.getParent() != null && dir.getParent().getParent() == null);
    }

    private static Map<String, Object> result(SetupProbe.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        if (!r.ok()) {
            out.put("failure", r.failure());
            out.put("message", r.message());
        }
        out.putAll(r.data());
        return out;
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String reason, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", reason);
        out.put("message", message);
        return ResponseEntity.status(status).body(out);
    }

    static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static String or(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }
}
