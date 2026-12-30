package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.boot.SecretBox;
import com.example.ragagent.llm.ProviderConnectivity;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.model.SettingsView.ProviderEdit;
import com.example.ragagent.repository.ApiKeyRepository;
import com.example.ragagent.repository.ProviderOverrideRepository;
import com.example.ragagent.service.ProviderCatalog.ApiKeyRow;
import com.example.ragagent.service.ProviderCatalog.Edit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 이름을 붙여 등록한 API 키와 그것을 고르는 프로바이더 — {@code catalog()} 를 다시 부르면 재기동이다. */
@ResourceLock("global-state")
class ProviderApiKeysTest {

    private static final String KEY_A = "sk-aaaaaaaaaaaaaaaaaaaa";
    private static final String KEY_B = "sk-bbbbbbbbbbbbbbbbbbbb";

    @TempDir Path tmp;
    private JdbcTemplate jdbc;
    private final AuditLogger audit = mock(AuditLogger.class);
    private final List<AppProperties.ProviderConfig> asked = new ArrayList<>();
    private Boolean listed = true;

    @BeforeEach
    void open() {
        jdbc = SqliteTestDatabase.open(tmp.resolve("t.db"));
    }

    @AfterEach
    void unbind() {
        AppProperties.unbindProviderOverlay();
    }

    /** 지금 묶인 설정 — 라우터가 보는 목록을 여기서 읽는다. */
    private AppProperties props;

    /** 설정 파일: 키 없는 로컬 하나, 같은 키를 찾는 원격 둘. */
    private ProviderCatalog catalog(String openAiEnv, String mode) {
        AppProperties.unbindProviderOverlay();
        var llm = new AppProperties.LlmConfig(List.of(
                new AppProperties.ProviderConfig("local", "http://a:1/v1", "no-key", "m", "BOTH", "LOCAL", 1, true, null, null, null),
                new AppProperties.ProviderConfig("mini", "https://api.openai.com", openAiEnv, "gpt-mini", "TEXT", "NORMAL", 3, true, null, null, null),
                new AppProperties.ProviderConfig("big", "https://api.openai.com", openAiEnv, "gpt-big", "TEXT", "PREMIUM", 5, true, null, null, null)),
                2, 2, 2, mode, 3, 20, 0.0, 0.1, 0.0, 0.7, true, 12_000, 1);
        props = new AppProperties(
                "./data", 2, 800, 100, 100, 7, 0.0, true, 0, false, true, false, 3,
                null, llm, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        ApiKeyStore store = new ApiKeyStore(new ApiKeyRepository(jdbc), SecretBox.forDataDir(tmp));
        store.load();
        ProviderCatalog c = new ProviderCatalog(new ProviderOverrideRepository(jdbc), props, new ProviderContextWindows(), audit,
                cfg -> { asked.add(cfg); return new ProviderConnectivity.Result(true, 5L, listed, null, Instant.now()); },
                cfg -> Optional.empty());
        c.useKeys(store, Map.of("local", "LOCAL_LLM_KEY", "mini", "OPENAI_API_KEY", "big", "OPENAI_API_KEY"));
        c.init();
        return c;
    }

    private ProviderCatalog catalog() {
        return catalog("", "COST_FIRST");
    }

    private AppProperties.ProviderConfig running(String name) {
        return props.llmSafe().providers().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    private static ApiKeyRow row(ProviderCatalog c, String name) {
        return c.apiKeys().stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
    }

    private static Edit remote(String name, String url, String key, boolean create, boolean confirm) {
        return new Edit(name, url, "some-model", "TEXT", "NORMAL", 2, null, create, key, confirm);
    }

    @Test
    @DisplayName("원격 프로바이더를 추가하고 등록한 키를 골라 준다 — 재기동하면 그 키로 등록된다")
    void addsARemoteProviderWithANamedKey() {
        ProviderCatalog c = catalog();
        c.saveKey("MY_KEY", KEY_A, true, "admin");
        var r = c.save(remote("cloud", "https://llm.example.com/v1", "MY_KEY", true, false));

        assertThat(r.notes()).containsExactly(ProviderCatalog.NOTE_SAVED, ProviderCatalog.NOTE_RESTART);
        assertThat(asked).singleElement().satisfies(cfg -> assertThat(cfg.apiKey()).as("저장 전 확인도 그 키로 묻는다").isEqualTo(KEY_A));
        assertThat(c.editOf("cloud").pending()).isEqualTo(ProviderEdit.Pending.ADD);
        assertThat(c.editOf("cloud").keyName()).isEqualTo("MY_KEY");
        assertThat(row(c, "MY_KEY").usedBy()).containsExactly("cloud");
        assertThat(c.pendingCount()).isEqualTo(1);
        assertThat(c.gainsProviderAfterRestart()).isTrue();

        ProviderCatalog after = catalog();
        assertThat(running("cloud").apiKey()).isEqualTo(KEY_A);
        assertThat(running("cloud").isEnabled()).isTrue();
        assertThat(after.pendingCount()).isZero();
    }

    @Test
    @DisplayName("설정 파일의 프로바이더는 같은 이름으로 등록한 키를 저절로 쓴다 — 값이 없어도 넣을 이름이 목록에 보인다")
    void theFileProviderFindsTheKeyByName() {
        ProviderCatalog c = catalog();
        ApiKeyRow missing = row(c, "OPENAI_API_KEY");
        assertThat(missing.state()).isEqualTo(ApiKeyRow.State.MISSING);
        assertThat(missing.usedBy()).containsExactly("mini", "big");
        assertThat(c.apiKeys()).as("키 없는 로컬이 찾는 이름은 보이지 않는다").extracting(ApiKeyRow::name).doesNotContain("LOCAL_LLM_KEY");

        c.saveKey("OPENAI_API_KEY", KEY_A, true, null);
        assertThat(running("mini").isEnabled()).as("키는 기동 때 굳는다").isFalse();
        assertThat(c.editOf("mini").pendingFields()).containsExactly(ProviderCatalog.F_API_KEY);
        assertThat(row(c, "OPENAI_API_KEY").pending()).isTrue();

        catalog();
        assertThat(running("mini").apiKey()).isEqualTo(KEY_A);
        assertThat(running("big").apiKey()).isEqualTo(KEY_A);
    }

    @Test
    @DisplayName("환경변수가 이긴다 — 화면에서 못 바꾸고, 같은 이름으로 저장된 값은 가려진다")
    void theEnvironmentWins() {
        catalog().saveKey("OPENAI_API_KEY", KEY_B, true, null);

        ProviderCatalog c = catalog(KEY_A, "COST_FIRST");
        assertThat(running("mini").apiKey()).isEqualTo(KEY_A);
        ApiKeyRow r = row(c, "OPENAI_API_KEY");
        assertThat(r.state()).isEqualTo(ApiKeyRow.State.ENV);
        assertThat(r.shadowed()).isTrue();
        assertThatThrownBy(() -> c.saveKey("OPENAI_API_KEY", KEY_B, false, null)).hasMessageContaining("환경변수");
    }

    @Test
    @DisplayName("LOCAL_LLM_KEY 라는 이름으로 등록해도 설정 파일의 로컬에는 저절로 실리지 않는다 — 틀린 키가 기동을 막지 않게")
    void aStoredKeyNeverReachesAFileLocalByItself() {
        catalog().saveKey("LOCAL_LLM_KEY", KEY_A, true, null);
        ProviderCatalog c = catalog();
        assertThat(running("local").apiKey()).isEqualTo("no-key");

        c.save(new Edit("local", "http://a:1/v1", "m", "BOTH", "LOCAL", 1, null, false, "LOCAL_LLM_KEY", false));
        ProviderCatalog after = catalog();
        assertThat(running("local").apiKey()).isEqualTo(KEY_A);
        assertThat(after.editedLocalProviders()).as("고른 것이면 기동 검증에 실패해도 되돌릴 수 있다")
                .extracting(AppProperties.ProviderConfig::name).containsExactly("local");
    }

    @Test
    @DisplayName("쓰던 키가 새 호스트로 나가면 확인을 받는다 — 확인하면 저장되고, 같은 호스트와 처음 쓰는 키는 묻지 않는다")
    void askBeforeSendingAKeyElsewhere() {
        catalog().saveKey("OPENAI_API_KEY", KEY_A, true, null);
        ProviderCatalog c = catalog();

        assertThatThrownBy(() -> c.save(remote("copy", "https://elsewhere.example/v1", "OPENAI_API_KEY", true, false)))
                .isInstanceOf(ProviderCatalog.KeyHostNotConfirmed.class).hasMessageContaining("elsewhere.example").hasMessageNotContaining(KEY_A);
        assertThat(asked).as("확인 전에는 그 서버에 묻지도 않는다").isEmpty();
        assertThatThrownBy(() -> c.save(new Edit("mini", "https://elsewhere.example/v1", "gpt-mini", "TEXT", "NORMAL", 3, null, false)))
                .as("프로바이더의 주소만 옮겨도 같다").isInstanceOf(ProviderCatalog.KeyHostNotConfirmed.class);

        c.save(remote("same", "https://api.openai.com/v1", "OPENAI_API_KEY", true, false));
        c.save(remote("copy", "https://elsewhere.example/v1", "OPENAI_API_KEY", true, true));
        assertThat(c.pendingAdditions()).extracting(AppProperties.ProviderConfig::name).containsExactlyInAnyOrder("same", "copy");
    }

    @Test
    @DisplayName("고른 프로바이더가 있는 키는 지울 수 없다 · 설정 파일이 찾는 키는 지울 수 있고 그 프로바이더가 꺼진다")
    void deletingKeys() {
        ProviderCatalog c = catalog();
        c.saveKey("MY_KEY", KEY_A, true, null);
        c.save(remote("cloud", "https://llm.example.com/v1", "MY_KEY", true, false));
        assertThatThrownBy(() -> c.deleteKey("MY_KEY")).hasMessageContaining("cloud");
        c.delete("cloud");
        c.deleteKey("MY_KEY");
        assertThat(c.apiKeys()).extracting(ApiKeyRow::name).containsExactly("OPENAI_API_KEY");

        c.saveKey("OPENAI_API_KEY", KEY_B, true, null);
        ProviderCatalog next = catalog();
        next.deleteKey("OPENAI_API_KEY");
        assertThat(next.editOf("mini").pendingFields()).containsExactly(ProviderCatalog.F_API_KEY);
        catalog();
        assertThat(running("mini").isEnabled()).isFalse();
    }

    @Test
    @DisplayName("값은 암호문으로만 남는다 — 목록·감사 기록에는 이름과 가린 값뿐이고, 암호 키를 잃으면 '읽을 수 없음'이다")
    void valuesStaySecret() throws Exception {
        ProviderCatalog c = catalog();
        c.saveKey("MY_KEY", KEY_A, true, "admin");
        assertThat(jdbc.queryForObject("SELECT value FROM llm_api_key", String.class)).startsWith("v1:").doesNotContain(KEY_A);
        assertThat(c.apiKeys().toString()).doesNotContain(KEY_A).contains("sk-•••aaaa");
        org.mockito.Mockito.verify(audit).log("settings.api-key.save", "MY_KEY", Map.of("create", true));

        java.nio.file.Files.delete(tmp.resolve(SecretBox.FILE_NAME));
        ProviderCatalog lost = catalog();
        assertThat(row(lost, "MY_KEY").state()).isEqualTo(ApiKeyRow.State.BROKEN);
        lost.saveKey("MY_KEY", KEY_B, false, null);
        assertThat(row(lost, "MY_KEY").state()).isEqualTo(ApiKeyRow.State.STORED);
    }

    @Test
    @DisplayName("이름·값 검사 — 중복 이름, 없는 키 고르기, 공백·짧은 값은 거절하고 사유에 값을 싣지 않는다")
    void validation() {
        ProviderCatalog c = catalog();
        c.saveKey("MY_KEY", KEY_A, true, null);
        assertThatThrownBy(() -> c.saveKey("MY_KEY", KEY_B, true, null)).hasMessageContaining("이미 등록된");
        assertThatThrownBy(() -> c.saveKey("bad name", KEY_B, true, null)).hasMessageContaining("키 이름");
        assertThatThrownBy(() -> c.saveKey("K2", "short", true, null)).hasMessageNotContaining("short");
        assertThatThrownBy(() -> c.saveKey("K2", "with a space inside", true, null)).hasMessageNotContaining("inside");
        assertThatThrownBy(() -> c.saveKey("K2", "한글이 든 키 값입니다", true, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> c.save(remote("cloud", "https://x.example/v1", "NOPE", true, false))).hasMessageContaining("등록되지 않은");
    }

    @Test
    @DisplayName("원격은 모델이 목록에 없어도 알리기만 한다 · 키가 없으면 미설정 · 로컬 전용이면 밖에 묻지 않는다")
    void remoteNotes() {
        ProviderCatalog c = catalog();
        c.saveKey("MY_KEY", KEY_A, true, null);
        listed = false;
        assertThat(c.save(remote("cloud", "https://x.example/v1", "MY_KEY", true, false)).notes()).contains(ProviderCatalog.NOTE_MODEL_NOT_LISTED);
        assertThat(c.save(remote("nokey", "https://y.example/v1", "", true, false)).notes()).contains(ProviderCatalog.NOTE_NO_KEY);

        asked.clear();
        ProviderCatalog localOnly = catalog("", "LOCAL_ONLY");
        assertThat(localOnly.save(remote("cloud2", "https://z.example/v1", "MY_KEY", true, true)).notes()).contains(ProviderCatalog.NOTE_LOCAL_ONLY);
        assertThat(asked).isEmpty();
        assertThat(localOnly.pendingCount()).as("등록되지 않을 원격은 세지 않는다").isZero();
    }
}
