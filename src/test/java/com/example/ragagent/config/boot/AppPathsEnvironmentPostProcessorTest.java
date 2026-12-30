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
