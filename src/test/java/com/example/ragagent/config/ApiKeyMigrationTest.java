package com.example.ragagent.config;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.repository.ApiKeyRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** V26 — 예전에 기동 설정으로 저장한 LLM 키가 같은 이름·같은 암호문으로 키 보관함에 옮겨진다. */
class ApiKeyMigrationTest {

    @TempDir Path dir;

    @Test
    @DisplayName("OpenAI·Gemini 키는 옮기고, 임베딩 키와 다른 설정은 그대로 둔다")
    void movesOnlyTheLlmKeys() {
        Path file = dir.resolve("old.db");
        SqliteTestDatabase.appFlyway(file, "25").migrate();
        var jdbc = SqliteTestDatabase.jdbc(file);
        for (String[] r : new String[][]{{"OPENAI_API_KEY", "v1:aaa", "1"}, {"GEMINI_API_KEY2", "v1:bbb", "1"},
                {"EMBED_API_KEY", "v1:ccc", "1"}, {"EMBED_MODEL", "bge-m3", "0"}}) {
            jdbc.update("INSERT INTO boot_config(key, value, secret, updated_at, updated_by) VALUES (?, ?, ?, 't', 'admin')", r[0], r[1], r[2]);
        }

        SqliteTestDatabase.appFlyway(file, "26").migrate();

        assertThat(new ApiKeyRepository(jdbc).findAll()).containsOnly(
                java.util.Map.entry("GEMINI_API_KEY2", "v1:bbb"), java.util.Map.entry("OPENAI_API_KEY", "v1:aaa"));
        assertThat(jdbc.queryForList("SELECT key FROM boot_config ORDER BY key", String.class)).containsExactly("EMBED_API_KEY", "EMBED_MODEL");
    }
}
