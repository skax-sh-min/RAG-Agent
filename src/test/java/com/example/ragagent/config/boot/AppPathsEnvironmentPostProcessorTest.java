package com.example.ragagent.config.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** APP_HOME_DESIGN §3 — 앱이 쓰는 폴더는 기동할 때 절대 경로로 정한다. */
class AppPathsEnvironmentPostProcessorTest {

    private static String dataDir(String value) {
        MockEnvironment env = new MockEnvironment().withProperty("app.data-dir", value);
        new AppPathsEnvironmentPostProcessor().postProcessEnvironment(env, null);
        return env.getProperty("app.data-dir");
    }

    @Test
    @DisplayName("상대 경로는 작업 폴더, ~ 는 사용자 폴더 기준의 절대 경로가 된다")
    void resolvesToAbsolute() {
        assertThat(dataDir("./data")).isEqualTo(Path.of("").toAbsolutePath().resolve("data").toString());
        assertThat(dataDir("~/rag/data")).isEqualTo(Path.of(System.getProperty("user.home"), "rag", "data").toString());
        String abs = Path.of("target").toAbsolutePath().toString();
        assertThat(dataDir(abs)).isEqualTo(abs);
    }

    /** 실제 {@code application.properties} 의 줄을 이 환경변수들로 풀어 본다. */
    private static org.springframework.core.env.ConfigurableEnvironment paths(String... env) throws IOException {
        var e = new org.springframework.core.env.StandardEnvironment();
        e.getPropertySources().remove("systemEnvironment");
        java.util.Map<String, Object> vars = new java.util.HashMap<>();
        for (int i = 0; i < env.length; i += 2) vars.put(env[i], env[i + 1]);
        e.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("vars", vars));
        e.getPropertySources().addLast(new org.springframework.core.env.PropertiesPropertySource("app",
                org.springframework.core.io.support.PropertiesLoaderUtils.loadProperties(new org.springframework.core.io.FileSystemResource("src/main/resources/application.properties"))));
        new AppPathsEnvironmentPostProcessor().postProcessEnvironment(e, null);
        return e;
    }

    private static void assertPath(org.springframework.core.env.Environment e, String key, Path expected) {
        assertThat(e.getProperty(key)).as(key).isEqualTo(expected.toAbsolutePath().normalize().toString());
    }

    @Test
    @DisplayName("RAG_AGENT_HOME 을 정하면 데이터 · 백업 · 로그 · 캐시가 갈라진다")
    void splitsUnderTheHome() throws IOException {
        Path home = Path.of("target/x-home");
        var e = paths("RAG_AGENT_HOME", home.toString());
        assertPath(e, "app.data-dir", home.resolve("data"));
        assertPath(e, "app.backup.dir", home.resolve("backup/db"));
        assertPath(e, "app.paths.document-backups", home.resolve("backup/documents"));
        assertPath(e, "app.paths.logs", home.resolve("logs"));
        assertPath(e, "app.paths.audit", home.resolve("logs/audit"));
        assertPath(e, "app.paths.native", home.resolve("cache/native"));
    }

    @Test
    @DisplayName("DATA_DIR 만 정한 배포는 백업과 로그가 지금 자리에 그대로 있다")
    void dataDirAloneKeepsTheOldPlaces() throws IOException {
        Path data = Path.of("target/x-data");
        var e = paths("DATA_DIR", data.toString());
        assertPath(e, "app.data-dir", data);
        assertPath(e, "app.backup.dir", data.resolve("db-backups"));
        assertPath(e, "app.paths.document-backups", data.resolve("documents/backup"));
        assertPath(e, "app.paths.audit", data.resolve("audit"));
        assertPath(e, "app.paths.native", data.resolve("native"));
        assertThat(e.getProperty("app.paths.home")).isNull();
    }

    @Test
    @DisplayName("직접 정한 폴더가 이기고, 빈 값은 정하지 않은 것과 같다")
    void explicitFoldersWinAndBlankIsUnset() throws IOException {
        var e = paths("RAG_AGENT_HOME", "target/x-home", "DATA_DIR", "target/d", "BACKUP_DIR", "target/b", "LOG_DIR", "target/l", "DB_BACKUP_DIR", "target/db");
        assertPath(e, "app.data-dir", Path.of("target/d"));
        assertPath(e, "app.backup.dir", Path.of("target/db"));
        assertPath(e, "app.paths.document-backups", Path.of("target/b/documents"));
        assertPath(e, "app.paths.audit", Path.of("target/l/audit"));
        assertPath(paths("DATA_DIR", ""), "app.data-dir", Path.of(paths().getProperty("app.data-dir")));
        assertPath(paths("RAG_AGENT_HOME", ""), "app.data-dir", Path.of(paths().getProperty("app.data-dir")));
    }

    @Test
    @DisplayName("데이터 폴더의 DB 를 여는 기동 설정보다 먼저 돈다")
    void runsBeforeTheBootConfig() {
        assertThat(new AppPathsEnvironmentPostProcessor().getOrder())
                .isLessThan(new BootConfigEnvironmentPostProcessor(java.util.function.Supplier::get).getOrder());
    }

    @Test
    @DisplayName("코드에 데이터 폴더의 기본값을 다시 적지 않는다 — 출처는 application.properties 하나")
    void noSecondDefaultInTheCode() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main"))) {
            List<Path> offenders = files.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".xml"))
                    .filter(p -> read(p).contains("app.data-dir:") || read(p).contains("\"./data\"")).toList();
            assertThat(offenders).isEmpty();
        }
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
