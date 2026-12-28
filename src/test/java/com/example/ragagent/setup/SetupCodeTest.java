package com.example.ragagent.setup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §5.5 · §5.8 — 앱이 만든 코드는 재시작해도 같고 입력의 공백·하이픈·대소문자를 무시한다. 환경변수 토큰은 그대로 비교한다. */
class SetupCodeTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("만든 코드 — 파일에 남고 다시 만들어도(재시작) 같다, 160비트(32글자)")
    void generatedCodePersists() {
        SetupCode a = new SetupCode("", dir.toString());
        String shown = a.displayCode().orElseThrow();
        assertThat(shown.replace("-", "")).hasSize(32);
        assertThat(Files.exists(dir.resolve(SetupCode.FILE_NAME))).isTrue();
        SetupCode b = new SetupCode("", dir.toString());
        assertThat(b.displayCode()).contains(shown);
    }

    @Test
    @DisplayName("입력 — SSH 화면에서 복사해 섞인 공백·줄바꿈·하이픈·소문자를 무시한다")
    void forgivingInput() {
        SetupCode c = new SetupCode("", dir.toString());
        String shown = c.displayCode().orElseThrow();
        String messy = "  " + shown.toLowerCase(Locale.ROOT).replace("-", " \n") + " ";
        assertThat(c.matches(messy)).isTrue();
        assertThat(c.matches(shown.substring(1))).isFalse();
        assertThat(c.matches(null)).isFalse();
    }

    @Test
    @DisplayName("환경변수 토큰 — 그대로 비교하고 파일을 만들지 않는다")
    void configuredToken() {
        String token = "test-only-token-with-32-characters";
        SetupCode c = new SetupCode(token, dir.toString());
        assertThat(c.configured()).isTrue();
        assertThat(c.displayCode()).isEmpty();
        assertThat(c.matches(token)).isTrue();
        assertThat(c.matches(token.toUpperCase(Locale.ROOT))).isFalse();
        assertThat(Files.exists(dir.resolve(SetupCode.FILE_NAME))).isFalse();
    }

    @Test
    @DisplayName("관리자를 만든 뒤 — 파일을 지운다")
    void discard() {
        SetupCode c = new SetupCode("", dir.toString());
        c.displayCode();
        c.discard();
        assertThat(Files.exists(dir.resolve(SetupCode.FILE_NAME))).isFalse();
    }
}
