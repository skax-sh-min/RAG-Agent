package com.example.ragagent.config.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §5.3 — 우선순위 환경변수 > boot_config > 기본값, 허용 목록 밖·틀린 값·비밀 값은 무시. */
class BootConfigEnvironmentPostProcessorTest {

    @TempDir
    Path dir;

    private Path db(String... rows) throws Exception {
        Path f = dir.resolve("memory.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + f); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE boot_config (key TEXT PRIMARY KEY, value TEXT NOT NULL, secret INTEGER NOT NULL DEFAULT 0,"
                    + " updated_at TEXT NOT NULL, updated_by TEXT)");
            for (String r : rows) st.execute("INSERT INTO boot_config(key, value, secret, updated_at) VALUES " + r);
        }
        return f;
    }

    @Test
    @DisplayName("읽기 — 허용 목록 밖·틀린 값·비밀 값은 버리고 사유를 남긴다")
    void read() throws Exception {
        Path f = db("('EMBED_BASE_URLS', 'http://e:1/v1', 0, 'x')", "('SERVER_PORT', '9999', 0, 'x')",
                "('EMBED_DIMENSIONS', 'abc', 0, 'x')", "('EMBED_API_KEY', 'cipher', 1, 'x')",
                "('OPENAI_API_KEY', 'cipher', 1, 'x')");   // V26 이 옮길 키 — 말없이 지나간다
        var r = BootConfigEnvironmentPostProcessor.read(f);
        assertThat(r.values()).containsExactly(Map.entry("EMBED_BASE_URLS", "http://e:1/v1"));
        assertThat(r.problems()).hasSize(3);
    }

    @Test
    @DisplayName("파일이 없거나 표가 없으면 빈 것 — 던지지 않는다")
    void missing() throws Exception {
        assertThat(BootConfigEnvironmentPostProcessor.read(dir.resolve("none.db")).values()).isEmpty();
        Path f = dir.resolve("empty.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + f)) { c.createStatement().execute("CREATE TABLE x(a)"); }
        assertThat(BootConfigEnvironmentPostProcessor.read(f).values()).isEmpty();
    }

    @Test
    @DisplayName("우선순위 — 환경변수가 이기고, 환경변수가 없는 이름은 화면 값이 기본값을 이긴다")
    void precedence() throws Exception {
        db("('EMBED_BASE_URLS', 'http://screen/v1', 0, 'x')", "('EMBED_MODEL', 'screen-model', 0, 'x')");
        StandardEnvironment env = new StandardEnvironment();
        var sources = env.getPropertySources();
        sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("EMBED_MODEL", "env-model")));
        sources.addLast(new MapPropertySource("application", Map.of(
                "app.data-dir", dir.toString(),
                "app.embedding.base-url", "${EMBED_BASE_URLS:http://default/v1}",
                "app.embedding.model", "${EMBED_MODEL:default-model}",
                "app.embedding.dimensions", "${EMBED_DIMENSIONS:}")));
        DeferredLogFactory logs = destination -> destination.get();
        new BootConfigEnvironmentPostProcessor(logs).postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("app.embedding.base-url")).isEqualTo("http://screen/v1");
        assertThat(env.getProperty("app.embedding.model")).isEqualTo("env-model");
        assertThat(env.getProperty("app.embedding.dimensions")).isEmpty();
    }

    private String startedType(String environment, String... sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("memory.db")); Statement st = c.createStatement()) {
            for (String x : sql) st.execute(x);
        }
        StandardEnvironment env = new StandardEnvironment();
        var sources = env.getPropertySources();
        sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment == null ? Map.of() : Map.of("VECTORSTORE_TYPE", environment)));
        sources.addLast(new MapPropertySource("application", Map.of("app.data-dir", dir.toString(), "app.vectorstore.type", "${VECTORSTORE_TYPE:sqlite-vec}")));
        DeferredLogFactory logs = destination -> destination.get();
        new BootConfigEnvironmentPostProcessor(logs).postProcessEnvironment(env, new SpringApplication());
        return env.getProperty("app.vectorstore.type");
    }

    @Test
    @DisplayName("벡터 DB 의 기본은 sqlite-vec — 다만 정하지 않고 Chroma 를 쓰던 배포는 계속 chroma 로 뜨고, 정한 값이 있으면 그것이 이긴다")
    void oldChromaDeploymentKeepsChroma() throws Exception {
        assertThat(startedType(null)).as("새 설치").isEqualTo("sqlite-vec");
        assertThat(startedType(null, "CREATE TABLE doc_registry(doc_id TEXT, chunks INTEGER)")).as("문서가 없다").isEqualTo("sqlite-vec");
        assertThat(startedType(null, "INSERT INTO doc_registry VALUES ('a', 3)")).as("색인했는데 sqlite-vec 의 청크가 없다").isEqualTo("chroma");
        assertThat(startedType(null, "CREATE TABLE vec_document_chunks(spring_doc_id TEXT)")).as("표만 있다").isEqualTo("chroma");
        assertThat(startedType("sqlite-vec")).isEqualTo("sqlite-vec");
        assertThat(startedType(null, "CREATE TABLE boot_config (key TEXT PRIMARY KEY, value TEXT NOT NULL, secret INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL, updated_by TEXT)",
                "INSERT INTO boot_config(key, value, updated_at) VALUES ('VECTORSTORE_TYPE', 'sqlite-vec', 'x')")).as("화면에서 고른 값").isEqualTo("sqlite-vec");
        assertThat(startedType(null, "DELETE FROM boot_config", "INSERT INTO vec_document_chunks VALUES ('c')")).as("sqlite-vec 를 쓰던 배포").isEqualTo("sqlite-vec");
        assertThat(startedType("chroma")).isEqualTo("chroma");
    }
}
