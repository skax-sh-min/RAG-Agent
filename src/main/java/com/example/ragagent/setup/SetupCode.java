package com.example.ragagent.setup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;

/**
 * 설치 확인 코드 — FIRST_RUN_SETUP_DESIGN §5.5. 관리자가 없는 동안 마법사를 쓰려면 이 코드를 넣어야 한다(서버 콘솔이나 파일에 닿는
 * 사람만 관리자를 만들 수 있다).
 *
 * <ul>
 *   <li>환경변수 {@code AUTH_SETUP_TOKEN}(32자 이상)이 있으면 그 값이 코드다 — 지금처럼 <b>그대로</b> 비교한다</li>
 *   <li>없으면 무작위 160비트를 Base32 32글자로 만들어 {@code {DATA_DIR}/setup-code.txt}(소유자만 읽기)에 남기고, 관리자가 생길 때까지
 *       같은 코드를 쓴다(재시작해도). 입력은 공백·하이픈·대소문자를 무시한다 — SSH 화면에서 복사하면 공백·줄바꿈이 섞인다(§5.8)</li>
 *   <li>관리자를 만들면 {@link #discard()} 가 파일을 지운다. 비교는 상수 시간이고 감사 로그에는 남기지 않는다</li>
 * </ul>
 */
@Component
public class SetupCode {

    private static final Logger log = LoggerFactory.getLogger(SetupCode.class);

    static final String FILE_NAME = "setup-code.txt";
    private static final char[] BASE32 = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();   // 헷갈리는 I·O·0·1 없음
    private static final int LENGTH = 32;                                                     // 32 × 5비트 = 160비트

    private final String configuredToken;
    private final Path file;
    private volatile String generated;

    public SetupCode(@Value("${app.auth.setup-token:${AUTH_SETUP_TOKEN:}}") String configuredToken,
                     @Value("${app.data-dir:./data}") String dataDir) {
        this.configuredToken = configuredToken == null ? "" : configuredToken;
        this.file = Path.of(dataDir).toAbsolutePath().normalize().resolve(FILE_NAME);
    }

    /** 환경변수로 정한 토큰을 쓰는가 — 그때는 파일을 만들지 않는다. */
    public boolean configured() {
        return configuredToken.length() >= 32;
    }

    /** 코드가 남은 파일 — 배너가 가리킨다. 환경변수 토큰이면 비어 있다. */
    public Optional<Path> file() {
        return configured() ? Optional.empty() : Optional.of(file);
    }

    /** 보여 줄 코드(4글자씩 끊어). 없으면 만든다. 환경변수 토큰이면 보이지 않는다(운영자가 이미 안다). */
    public synchronized Optional<String> displayCode() {
        if (configured()) return Optional.empty();
        return Optional.of(group(ensureGenerated()));
    }

    /** 넣은 값이 맞는가. 환경변수 토큰은 그대로, 만든 코드는 공백·하이픈·대소문자를 무시하고 상수 시간으로 비교한다. */
    public boolean matches(String input) {
        if (input == null) return false;
        if (configured()) {
            return MessageDigest.isEqual(configuredToken.getBytes(StandardCharsets.UTF_8), input.getBytes(StandardCharsets.UTF_8));
        }
        String expected = ensureGenerated();
        String given = normalize(input);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    /** 관리자를 만든 뒤 — 파일을 지운다. */
    public synchronized void discard() {
        generated = null;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("[SETUP] 확인 코드 파일을 지우지 못했다 — 손으로 지우세요: {} ({})", file, e.getMessage());
        }
    }

    static String normalize(String input) {
        return input.replaceAll("[\\s\\-]", "").toUpperCase(Locale.ROOT);
    }

    static String group(String code) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < code.length(); i += 4) {
            if (i > 0) b.append('-');
            b.append(code, i, Math.min(code.length(), i + 4));
        }
        return b.toString();
    }

    private synchronized String ensureGenerated() {
        if (generated != null) return generated;
        try {
            if (Files.isRegularFile(file)) {
                String existing = normalize(Files.readString(file, StandardCharsets.UTF_8));
                if (existing.length() == LENGTH) return generated = existing;
            }
        } catch (IOException e) {
            log.warn("[SETUP] 확인 코드 파일을 읽지 못해 새로 만든다: {}", e.getMessage());
        }
        SecureRandom rnd = new SecureRandom();
        char[] c = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) c[i] = BASE32[rnd.nextInt(BASE32.length)];
        generated = new String(c);
        write(generated);
        return generated;
    }

    private void write(String code) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, group(code) + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Windows — DATA_DIR 의 권한을 따른다
            }
        } catch (IOException e) {
            log.warn("[SETUP] 확인 코드를 파일에 남기지 못했다 — 콘솔의 코드를 쓰세요: {}", e.getMessage());
        }
    }
}
