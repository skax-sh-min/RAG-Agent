package com.example.ragagent.config.boot;

import com.example.ragagent.config.HomeMover;
import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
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
 * <p>앱 홈({@code RAG_AGENT_HOME}, 기본 {@code ~/.rag-agent}) 아래 {@code data/} · {@code backup/} · {@code logs/} · {@code cache/} 로 나뉜다.
 * <b>다시 띄운 뒤 여는 DB = 지금 데이터가 있는 DB</b> 여야 하므로 두 경우는 예전 배치(백업과 로그가 데이터 폴더 안)를 지킨다: {@code DATA_DIR} 만
 * 정한 배포, 그리고 아무것도 정하지 않았는데 작업 폴더의 {@code ./data} 에 데이터가 있고 새 자리에는 없는 배포.
 * {@code BACKUP_DIR} · {@code LOG_DIR} · {@code DB_BACKUP_DIR} 를 직접 정하면 어느 배치에서든 그 값이 이긴다.
 *
 * <p>{@link BootConfigEnvironmentPostProcessor} 가 데이터 폴더의 DB 를 열어 기동 설정을 읽으므로 그보다 먼저 돈다.
 */
public class AppPathsEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "appPaths";
    static final int ORDER = ConfigDataEnvironmentPostProcessor.ORDER + 1;

    public static final String DATA_DIR = "app.data-dir";

    private final Log log;
    private final Path workDir;

    public AppPathsEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        this(logFactory.getLog(AppPathsEnvironmentPostProcessor.class), Path.of("").toAbsolutePath());
    }

    AppPathsEnvironmentPostProcessor(Log log, Path workDir) {
        this.log = log;
        this.workDir = workDir;
    }

    /** 이 앱이 쓰던 데이터 폴더인가 — 옛 스위치(SQLITE_VEC_DB_PATH)로 DB 만 다른 데 둔 배포는 문서 폴더로 알아본다. */
    private static boolean hasData(Path dir) {
        return Files.isRegularFile(dir.resolve("memory.db")) || Files.isDirectory(dir.resolve("documents"));
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        if (!env.containsProperty(DATA_DIR)) return;   // 이 앱의 설정 파일이 없는 환경(다른 도구가 이 클래스를 클래스패스에서 만난 경우)
        Path standardHome = absolute(env.getProperty("user.home", System.getProperty("user.home"))).resolve(".rag-agent");
        // .env 에 "RAG_AGENT_HOME=" 이나 "DATA_DIR=" 처럼 빈 값이 적히면 정하지 않은 것으로 본다(그대로 풀면 /data 가 된다)
        Path chosenHome = path(env, "app.home-dir");
        Path home = chosenHome != null ? chosenHome : standardHome;
        Path data = path(env, DATA_DIR);
        boolean homeChosen = path(env, "RAG_AGENT_HOME") != null || !home.equals(standardHome);
        boolean dataChosen = path(env, "DATA_DIR") != null || (chosenHome != null && data != null && !data.equals(home.resolve("data")));
        if (!dataChosen) data = home.resolve("data");
        boolean split = homeChosen || !dataChosen;
        if (!homeChosen && !dataChosen) {
            Path old = workDir.resolve("data");
            Path moved = hasData(data) ? null : HomeMover.movedTo(old);
            if (moved != null) {
                // 기본이 아닌 자리로 옮기고 RAG_AGENT_HOME 을 정하지 않았다 — 기본 자리를 열면 빈 앱이 뜬다
                home = moved;
                data = home.resolve("data");
                log.warn("[DATA-DIR] 옮겨 둔 앱 홈을 엽니다: " + home + ". 이 폴더가 아닌 곳에서도 띄우려면 RAG_AGENT_HOME 으로 정해 두세요.");
            }
            if (hasData(old) && !hasData(data)) {
                split = false;
                log.warn("[DATA-DIR] 쓰던 폴더를 계속 엽니다: " + old + ". 새 기본 위치는 " + home + " 입니다 — 옮기려면 앱을 끄고 java -jar rag-agent.jar --move-home");
                data = old;
            } else if (hasData(old)) {
                log.warn("[DATA-DIR] " + data + " 를 엽니다. 예전 폴더에도 데이터가 남아 있지만 읽지 않습니다: " + old);
            }
        }
        log.info("[DATA-DIR] 데이터 폴더: " + data);
        Path backup = path(env, "app.backup-dir");
        Path logs = path(env, "app.log-dir");
        Path dbBackups = path(env, "app.backup.dir");
        if (backup == null && split) backup = home.resolve("backup");

        Map<String, Object> out = new LinkedHashMap<>();
        if (split) out.put("app.paths.home", home.toString());
        out.put(DATA_DIR, data.toString());
        out.put("app.backup.dir", or(dbBackups, backup != null ? backup.resolve("db") : data.resolve("db-backups")));
        out.put("app.paths.document-backups", or(backup == null ? null : backup.resolve("documents"), data.resolve("documents").resolve("backup")));
        out.put("app.paths.logs", or(logs, split ? home.resolve("logs") : data.resolve("logs")));
        out.put("app.paths.audit", (logs != null ? logs.resolve("audit") : split ? home.resolve("logs").resolve("audit") : data.resolve("audit")).toString());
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
