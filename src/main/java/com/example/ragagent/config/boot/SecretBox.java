package com.example.ragagent.config.boot;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

/**
 * 화면에서 넣은 비밀 값(API 키)의 암복호 — FIRST_RUN_SETUP_DESIGN D1.
 *
 * <p>AES-256-GCM. 암호 키는 <b>DB 밖</b>의 {@code {DATA_DIR}/secret.key}(무작위 32바이트, POSIX 600)에 두어 {@code memory.db} 사본(정기 백업·
 * 런처의 업데이트 전 백업)만으로는 풀리지 않는다. 키 파일은 처음 암호화할 때 만든다. 키 파일을 잃으면 저장된 비밀 값은 못 쓰게 되고
 * (기동은 막지 않고 WARN), 화면에서 다시 넣으면 된다. 암호문 모양은 {@code v1:<base64(iv 12바이트 | 암호문+태그)>}.
 */
public final class SecretBox {

    public static final String FILE_NAME = "secret.key";
    private static final String PREFIX = "v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final Path keyFile;
    private volatile byte[] key;

    private SecretBox(Path keyFile, byte[] key) {
        this.keyFile = keyFile;
        this.key = key;
    }

    /** 데이터 폴더의 상자 — 키 파일은 필요할 때(처음 암호화할 때) 만든다. */
    public static SecretBox forDataDir(Path dataDir) {
        return new SecretBox(dataDir.toAbsolutePath().normalize().resolve(FILE_NAME), null);
    }

    /** 키 파일이 있을 때만 — 기동 전 읽기가 쓴다(풀 것이 있는데 키가 없으면 새로 만들어 봐야 못 푼다). */
    public static Optional<SecretBox> existing(Path dataDir) {
        Path f = dataDir.toAbsolutePath().normalize().resolve(FILE_NAME);
        if (!Files.isRegularFile(f)) return Optional.empty();
        try {
            return Optional.of(new SecretBox(f, readKey(f)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("비밀 값을 암호화하지 못했다: " + e.getMessage(), e);
        }
    }

    /** 풀지 못하면(키가 바뀜·모양이 다름·변조) {@link IllegalArgumentException}. */
    public String decrypt(String token) {
        if (token == null || !token.startsWith(PREFIX)) throw new IllegalArgumentException("암호문 모양이 아니다");
        try {
            byte[] all = Base64.getDecoder().decode(token.substring(PREFIX.length()));
            if (all.length <= IV_BYTES) throw new IllegalArgumentException("암호문이 짧다");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
            return new String(c.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalArgumentException("비밀 값을 풀지 못했다(secret.key 가 바뀌었을 수 있다): " + e.getClass().getSimpleName(), e);
        }
    }

    private synchronized byte[] key() throws IOException {
        if (key != null) return key;
        if (Files.isRegularFile(keyFile)) return key = readKey(keyFile);
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        Files.createDirectories(keyFile.getParent());
        Files.writeString(keyFile, Base64.getEncoder().encodeToString(k) + System.lineSeparator(), StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Windows — DATA_DIR 의 권한을 따른다
        }
        return key = k;
    }

    private static byte[] readKey(Path f) throws IOException {
        byte[] k = Base64.getDecoder().decode(Files.readString(f, StandardCharsets.UTF_8).strip());
        if (k.length != 32) throw new IOException("secret.key 의 길이가 32바이트가 아니다");
        return k;
    }
}
