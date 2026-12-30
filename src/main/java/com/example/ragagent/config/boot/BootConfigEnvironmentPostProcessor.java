package com.example.ragagent.config.boot;

import com.example.ragagent.config.DataSourceConfig;
import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 화면에서 저장한 기동 설정({@code boot_config})을 <b>기동 전에</b> 읽어 Environment 에 넣는다 — FIRST_RUN_SETUP_DESIGN §5.3.
 *
 * <p>키가 환경변수 이름이라 {@code systemEnvironment} 바로 뒤에 넣으면 {@code application.properties} 의
 * {@code ${EMBED_BASE_URLS:…}} 가 저절로 이 값을 읽고, 우선순위는
 * {@code 명령줄·시스템 속성 > 환경변수 > 화면(boot_config) > application.properties 기본값} 이 된다. 지금 {@code .env} 로 운영하는 배포는
 * 아무것도 바뀌지 않는다.
 *
 * <p>설정 파일 처리와 폴더 정하기({@link AppPathsEnvironmentPostProcessor}) 뒤에 돈다. DB 파일이 없으면 아무것도 하지 않고, 있으면 <b>읽기 전용</b>
 * 연결로 표를 읽고 닫는다(풀이 생기기 전의 짧은 연결이라 pool=1 규칙과 부딪치지 않는다). 표가 아직 없으면(Flyway 전) 빈 것으로 본다.
 * 허용 목록({@link BootSettingCatalog}) 밖의 키·틀린 값·비밀 값(4단계 전)은 버리고 WARN 한다 — 기동은 막지 않는다.
 * 등록은 {@code META-INF/spring.factories}.
 */
public class BootConfigEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** Environment 에 넣는 출처 이름 — 출처 표시({@code BootSettingSources})가 이 이름으로 찾는다. */
    public static final String SOURCE_NAME = "bootConfig";

    private final Log log;

    public BootConfigEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(BootConfigEnvironmentPostProcessor.class);
    }

    @Override
    public int getOrder() {
        return AppPathsEnvironmentPostProcessor.ORDER + 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        keepChromaOfOldDeployment(env);
        Path db = DataSourceConfig.resolveDbPath(env.getRequiredProperty(AppPathsEnvironmentPostProcessor.DATA_DIR),
                env.getProperty("app.vectorstore.type", "sqlite-vec"), env.getProperty("app.vectorstore.sqlite-vec.db-path", ""));
        Result r = read(db, Path.of(env.getRequiredProperty(AppPathsEnvironmentPostProcessor.DATA_DIR)));
        r.problems().forEach(p -> log.warn("[BOOT CONFIG] " + p));
        if (r.values().isEmpty()) return;
        MutablePropertySources sources = env.getPropertySources();
        MapPropertySource source = new MapPropertySource(SOURCE_NAME, new LinkedHashMap<>(r.values()));
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source);
        } else {
            sources.addLast(source);
        }
        log.info("[BOOT CONFIG] 화면에서 저장한 기동 설정 " + r.values().size() + "개를 읽었다(환경변수가 있으면 환경변수가 이긴다): "
                + r.values().keySet());
    }

    /** Chroma 를 이어 쓰게 하는 출처 이름 — 맨 뒤에 넣어 환경변수와 화면 값이 모두 이긴다. */
    static final String OLD_CHROMA_SOURCE = "oldChromaDeployment";

    /**
     * 기본값이 {@code chroma} 이던 때(2026-12-30 전)에 정하지 않고 쓰던 배포 — 그대로 두면 빈 sqlite-vec 로 떠서 검색이 0건이 된다. 저장소를 정하지 않았고
     * 이 DB 에 색인한 문서가 있는데 sqlite-vec 의 청크가 하나도 없으면 계속 chroma 로 띄운다.
     */
    private void keepChromaOfOldDeployment(ConfigurableEnvironment env) {
        if (env.containsProperty("VECTORSTORE_TYPE")) return;
        if (!indexedIntoChroma(DataSourceConfig.resolveDbPath(env.getRequiredProperty(AppPathsEnvironmentPostProcessor.DATA_DIR), "chroma", ""))) return;
        env.getPropertySources().addLast(new MapPropertySource(OLD_CHROMA_SOURCE, Map.of("VECTORSTORE_TYPE", "chroma")));
        log.warn("[BOOT CONFIG] VECTORSTORE_TYPE 이 없는데 이 DB 의 문서는 Chroma 에 색인되어 있어 계속 chroma 로 시작합니다. 기본값은 이제 sqlite-vec 입니다 — "
                + "계속 Chroma 를 쓰려면 설정 화면의 「벡터 DB」나 환경변수로 chroma 를 정해 두세요.");
    }

    /** 색인한 문서는 있는데 sqlite-vec 의 청크가 없는가. 읽지 못하면 거짓이다(기동을 막지 않는다). */
    static boolean indexedIntoChroma(Path dbFile) {
        if (dbFile == null || !Files.isRegularFile(dbFile)) return false;
        org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
        cfg.setReadOnly(true);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile, cfg.toProperties()); Statement st = c.createStatement()) {
            return exists(st, "SELECT 1 FROM sqlite_master WHERE type='table' AND name='doc_registry'")
                    && exists(st, "SELECT 1 FROM doc_registry WHERE chunks > 0 LIMIT 1")
                    && !(exists(st, "SELECT 1 FROM sqlite_master WHERE type='table' AND name='vec_document_chunks'")
                            && exists(st, "SELECT 1 FROM vec_document_chunks LIMIT 1"));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean exists(Statement st, String sql) throws java.sql.SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next();
        }
    }

    /** 읽은 값과 버린 사유. */
    public record Result(Map<String, Object> values, List<String> problems) {}

    /** 파일에서 읽고 검사한다 — 순수에 가깝게 떼어 테스트한다. 어떤 실패도 던지지 않는다. */
    public static Result read(Path dbFile) {
        return read(dbFile, dbFile == null ? null : dbFile.toAbsolutePath().getParent());
    }

    /** @param dataDir 비밀 값을 풀 키({@link SecretBox#FILE_NAME})가 있는 곳 */
    public static Result read(Path dbFile, Path dataDir) {
        Map<String, Object> values = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        if (dbFile == null || !Files.isRegularFile(dbFile)) return new Result(values, problems);
        org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
        cfg.setReadOnly(true);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile, cfg.toProperties());
             Statement st = c.createStatement()) {
            try (ResultSet t = st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='boot_config'")) {
                if (!t.next()) return new Result(values, problems);
            }
            try (ResultSet rs = st.executeQuery("SELECT key, value, secret FROM boot_config")) {
                while (rs.next()) {
                    String key = rs.getString(1);
                    String value = rs.getString(2);
                    boolean secret = rs.getInt(3) != 0;
                    var setting = BootSettingCatalog.find(key);
                    if (BootSettingCatalog.MOVED_LLM_KEYS.contains(key)) continue;
                    if (setting.isEmpty()) {
                        problems.add("허용 목록에 없는 키라 무시한다: " + key);
                        continue;
                    }
                    try {
                        String plain = value;
                        if (secret) {
                            // 키는 DB 밖(secret.key)이다 — 키가 없거나 바뀌었으면 그 값만 버린다(D1)
                            SecretBox box = (dataDir == null ? Optional.<SecretBox>empty() : SecretBox.existing(dataDir))
                                    .orElseThrow(() -> new IllegalArgumentException(key + ": secret.key 가 없어 풀 수 없습니다"));
                            plain = box.decrypt(value);
                        }
                        values.put(key, setting.get().normalize(plain));
                    } catch (IllegalArgumentException e) {
                        problems.add("저장된 값을 쓰지 못해 무시한다 — " + (secret ? key + " (비밀 값)" : e.getMessage()));
                    }
                }
            }
        } catch (Exception e) {
            problems.add("boot_config 를 읽지 못했다(무시하고 계속): " + e.getMessage());
        }
        return new Result(values, problems);
    }
}
