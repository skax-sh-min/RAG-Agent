package com.example.ragagent.setup;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.boot.BootConfigRepository;
import com.example.ragagent.config.boot.BootSettingSources;
import com.example.ragagent.repository.ProviderOverrideRepository;
import com.example.ragagent.restart.AppRestarter;
import com.example.ragagent.security.SqliteUserDetailsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** FIRST_RUN_SETUP_DESIGN §4.5 — 저장은 한 트랜잭션이고(관리자·기동 설정·로컬 LLM), 코드가 폐기되며, 두 번째 저장은 거절된다. */
class SetupWizardCompleteTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private SetupCode code;
    private SetupWizardController controller;

    @BeforeEach
    void setUp() {
        jdbc = SqliteTestDatabase.open(dir.resolve("memory.db"));
        code = new SetupCode("", dir.toString());
        BootSettingSources sources = mock(BootSettingSources.class);
        when(sources.rows()).thenReturn(List.of());
        AppRestarter restarter = mock(AppRestarter.class);
        when(restarter.restart()).thenReturn(AppRestarter.Method.MANUAL);
        controller = new SetupWizardController(code, new SqliteUserDetailsService(jdbc), new BCryptPasswordEncoder(4),
                new BootConfigRepository(jdbc), sources, new ProviderOverrideRepository(jdbc), restarter,
                mock(AuditLogger.class), jdbc.getDataSource(), dir.toString(), new MockEnvironment());
    }

    private Map<String, Object> body() {
        Map<String, Object> b = new HashMap<>();
        b.put("code", code.displayCode().orElseThrow().toLowerCase());
        b.put("email", "admin@example.test");
        b.put("password", "Wizard#Pass1");
        b.put("passwordConfirm", "Wizard#Pass1");
        b.put("authMode", "LOGIN");
        b.put("llmBaseUrl", "http://127.0.0.1:1234");
        b.put("llmModel", "gemma");
        b.put("embedUrls", "http://127.0.0.1:1234/v1");
        b.put("embedModel", "nomic");
        b.put("embedDimensions", "768");
        b.put("vectorType", "sqlite-vec");
        return b;
    }

    @Test
    @DisplayName("한 번에 저장 — 관리자 · boot_config · 프로바이더 local, 코드 폐기, 두 번째는 409")
    void completeOnce() {
        var r = controller.complete(body(), new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).containsEntry("restartMethod", "MANUAL").containsEntry("next", "/login");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'", Integer.class)).isEqualTo(1);
        Map<String, BootConfigRepository.Row> boot = new BootConfigRepository(jdbc).findAll();
        assertThat(boot.keySet()).contains("AUTH_ENABLED", "AUTH_MANAGEMENT_ONLY", "TRUST_FORWARDED_FOR",
                "EMBED_BASE_URLS", "EMBED_MODEL", "EMBED_DIMENSIONS", "VECTORSTORE_TYPE");
        assertThat(boot.get("VECTORSTORE_TYPE").value()).isEqualTo("sqlite-vec");
        assertThat(boot).doesNotContainKey("AUTH_GUEST_IDENTITY");
        var local = new ProviderOverrideRepository(jdbc).findAll().get("local");
        assertThat(local.baseUrl()).isEqualTo("http://127.0.0.1:1234/v1");
        assertThat(local.model()).isEqualTo("gemma");
        assertThat(code.file().orElseThrow()).doesNotExist();

        var again = controller.complete(body(), new MockHttpServletRequest());
        assertThat(again.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("코드가 틀리면 403, 아무것도 쓰지 않는다")
    void badCode() {
        Map<String, Object> b = body();
        b.put("code", "WRONG");
        assertThat(controller.complete(b, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isZero();
    }

    @Test
    @DisplayName("로그인 없음은 확인이 있어야 한다 · 건너뛴 LLM·임베딩은 저장하지 않는다")
    void noLoginAndSkips() {
        Map<String, Object> b = body();
        b.put("authMode", "NONE");
        b.put("llmBaseUrl", "");
        b.put("embedUrls", "");
        assertThat(controller.complete(b, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(400);
        b.put("confirmNoLogin", true);
        assertThat(controller.complete(b, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(200);
        Map<String, BootConfigRepository.Row> boot = new BootConfigRepository(jdbc).findAll();
        assertThat(boot.get("AUTH_ENABLED").value()).isEqualTo("false");
        assertThat(boot.get("AUTH_GUEST_IDENTITY").value()).isEqualTo("hybrid");
        assertThat(boot).doesNotContainKey("EMBED_BASE_URLS");
        assertThat(new ProviderOverrideRepository(jdbc).findAll()).doesNotContainKey("local");
    }

    @Test
    @DisplayName("약한 비밀번호 — 400")
    void weakPassword() {
        Map<String, Object> b = body();
        b.put("password", "short");
        b.put("passwordConfirm", "short");
        assertThat(controller.complete(b, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("원격 API — 키를 암호화해 boot_config 에 비밀 행으로, 로컬 프로바이더 편집은 만들지 않는다")
    void remoteKey() {
        Map<String, Object> b = body();
        b.put("llmKind", "remote");
        b.put("remoteService", "openai");
        b.put("remoteKey", "sk-test-0123456789");
        assertThat(controller.complete(b, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(200);
        BootConfigRepository.Row row = new BootConfigRepository(jdbc).findAll().get("OPENAI_API_KEY");
        assertThat(row.secret()).isTrue();
        assertThat(row.value()).doesNotContain("sk-test");
        assertThat(com.example.ragagent.config.boot.SecretBox.existing(dir).orElseThrow().decrypt(row.value()))
                .isEqualTo("sk-test-0123456789");
        assertThat(new ProviderOverrideRepository(jdbc).findAll()).doesNotContainKey("local");
    }
}
