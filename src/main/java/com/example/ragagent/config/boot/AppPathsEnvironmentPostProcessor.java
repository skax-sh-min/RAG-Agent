package com.example.ragagent.config.boot;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 앱이 쓰는 폴더를 기동할 때 <b>한 번, 절대 경로로</b> 정한다(APP_HOME_DESIGN §3). 기본값은 {@code application.properties} 에 있고 여기서는
 * 그 값을 풀어 다시 넣을 뿐이라, 쓰는 쪽({@code props.dataDir()} · {@code AppPaths} · 로그 설정)은 값이 어디서 왔는지 모른다.
 *
 * <p>배치는 둘이다. 앱 홈({@code RAG_AGENT_HOME})을 정했으면 그 아래 {@code data/} · {@code backup/} · {@code logs/} · {@code cache/} 로 나뉘고,
 * 아니면 예전처럼 백업과 로그가 데이터 폴더 안에 있다 — 다시 띄운 뒤에도 쓰던 백업과 로그가 그 자리에 있어야 하므로.
 * {@code BACKUP_DIR} · {@code LOG_DIR} · {@code DB_BACKUP_DIR} 를 직접 정하면 어느 배치에서든 그 값이 이긴다.
 *
 * <p>{@link BootConfigEnvironmentPostProcessor} 가 데이터 폴더의 DB 를 열어 기동 설정을 읽으므로 그보다 먼저 돈다.
 */
public class AppPathsEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "appPaths";
    static final int ORDER = ConfigDataEnvironmentPostProcessor.ORDER + 1;

    public static final String DATA_DIR = "app.data-dir";

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        if (!env.containsProperty(DATA_DIR)) return;   // 이 앱의 설정 파일이 없는 환경(다른 도구가 이 클래스를 클래스패스에서 만난 경우)
        Path home = path(env, "app.home-dir");
        Path data = path(env, DATA_DIR);
        // .env 에 "RAG_AGENT_HOME=" 이나 "DATA_DIR=" 처럼 빈 값이 적힌 경우 — 정하지 않은 것으로 본다(그대로 풀면 /data 가 된다)
        if (data == null || (env.containsProperty("RAG_AGENT_HOME") && home == null && path(env, "DATA_DIR") == null)) {
            data = home != null ? home.resolve("data") : absolute("data");
        }
        Path backup = path(env, "app.backup-dir");
        Path logs = path(env, "app.log-dir");
        Path dbBackups = path(env, "app.backup.dir");
        boolean split = home != null;
        if (backup == null && split) backup = home.resolve("backup");

        Map<String, Object> out = new LinkedHashMap<>();
        if (split) out.put("app.paths.home", home.toString());
        out.put(DATA_DIR, data.toString());
        out.put("app.backup.dir", or(dbBackups, backup != null ? backup.resolve("db") : data.resolve("db-backups")));
        out.put("app.paths.document-backups", or(backup == null ? null : backup.resolve("documents"), data.resolve("documents").resolve("backup")));
        out.put("app.paths.logs", or(logs, split ? home.resolve("logs") : data.resolve("logs")));
        out.put("app.paths.audit", or(logs == null && !split ? null : (logs != null ? logs : home.resolve("logs")).resolve("audit"), data.resolve("audit")));
        out.put("app.paths.native", (split ? home.resolve("cache") : data).resolve("native").toString());
        env.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, out));
        if (split) createPrivate(home);
    }

    /** 앱 홈을 소유자만 여는 폴더로 만든다 — DB · 비밀 키 · 로그가 함께 있다. 이미 있으면 그대로 두고, 실패는 데이터 폴더를 만들 때 드러난다. */
    private static void createPrivate(Path home) {
        try {
            if (Files.exists(home)) return;
            if (home.getParent() != null) Files.createDirectories(home.getParent());
            if (home.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectory(home);   // Windows — 사용자 폴더의 권한을 따른다
            }
        } catch (IOException | SecurityException e) {
            // 쓸 수 없는 자리면 DataSourceConfig.verifyWritable 이 무엇을 정하면 되는지와 함께 멈춘다
        }
    }

    private static String or(Path chosen, Path fallback) {
        return (chosen != null ? chosen : fallback).toString();
    }

    private static Path path(ConfigurableEnvironment env, String key) {
        String v = env.getProperty(key);
        return v == null || v.isBlank() ? null : absolute(v);
    }

    /** 상대 경로는 작업 폴더 기준으로 푼다. 맨 앞의 {@code ~} 는 사용자 폴더다 — Java 는 풀어 주지 않아 {@code ~} 라는 폴더가 생긴다. */
    static Path absolute(String path) {
        String p = path.strip();
        if (p.equals("~") || p.startsWith("~/") || p.startsWith("~\\")) p = System.getProperty("user.home") + p.substring(1);
        return Path.of(p).toAbsolutePath().normalize();
    }
}
