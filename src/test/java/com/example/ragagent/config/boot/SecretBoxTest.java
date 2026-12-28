package com.example.ragagent.config.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D1 — 키는 DB 밖(secret.key), DB 사본만으로는 풀리지 않는다. 키가 없거나 바뀌면 그 값만 버리고 기동은 막지 않는다. */
class SecretBoxTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("왕복 · 처음 암호화할 때 키 파일을 만든다 · 같은 평문도 매번 다른 암호문")
    void roundTrip() {
        SecretBox box = SecretBox.forDataDir(dir);
        assertThat(SecretBox.existing(dir)).isEmpty();
        String a = box.encrypt("sk-test-123");
        String b = box.encrypt("sk-test-123");
        assertThat(a).startsWith("v1:").isNotEqualTo(b).doesNotContain("sk-test");
        assertThat(Files.exists(dir.resolve(SecretBox.FILE_NAME))).isTrue();
        assertThat(SecretBox.existing(dir).orElseThrow().decrypt(a)).isEqualTo("sk-test-123");
    }

    @Test
    @DisplayName("다른 키로는 풀리지 않는다 · 모양이 다르면 거절")
    void otherKeyFails(@TempDir Path other) {
        String cipher = SecretBox.forDataDir(dir).encrypt("secret-value");
        SecretBox wrong = SecretBox.forDataDir(other);
        wrong.encrypt("x");
        assertThatThrownBy(() -> wrong.decrypt(cipher)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrong.decrypt("plain")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("기동 전 읽기 — 비밀 행을 풀어 넣고, 키가 없으면 그 값만 버린다")
    void preStartupRead(@TempDir Path noKey) throws Exception {
        String cipher = SecretBox.forDataDir(dir).encrypt("sk-live-abcdefgh");
        Path db = dir.resolve("memory.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE boot_config (key TEXT PRIMARY KEY, value TEXT NOT NULL, secret INTEGER NOT NULL DEFAULT 0,"
                    + " updated_at TEXT NOT NULL, updated_by TEXT)");
            st.execute("INSERT INTO boot_config VALUES ('OPENAI_API_KEY', '" + cipher + "', 1, 'x', null)");
        }
        var ok = BootConfigEnvironmentPostProcessor.read(db, dir);
        assertThat(ok.values()).containsEntry("OPENAI_API_KEY", "sk-live-abcdefgh");

        var missingKey = BootConfigEnvironmentPostProcessor.read(db, noKey);
        assertThat(missingKey.values()).isEmpty();
        assertThat(missingKey.problems()).singleElement().asString().contains("OPENAI_API_KEY").doesNotContain("sk-live");
    }

    @Test
    @DisplayName("MCP 키는 16자 이상, 공백 없음")
    void secretRules() {
        assertThatThrownBy(() -> BootSettingCatalog.find("MCP_READ_API_KEY").get().normalize("short"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BootSettingCatalog.find("OPENAI_API_KEY").get().normalize("sk with space"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(BootSettingCatalog.find("MCP_READ_API_KEY").get().normalize("0123456789abcdef")).hasSize(16);
    }
}
