package com.example.ragagent.config.boot;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;
import java.util.Map;

/**
 * 앱이 쓰는 폴더를 기동할 때 <b>한 번, 절대 경로로</b> 정한다(APP_HOME_DESIGN §3). 기본값은 {@code application.properties} 에 있고 여기서는
 * 그 값을 풀어 다시 넣을 뿐이라, 쓰는 쪽({@code props.dataDir()} · {@code @Value} · 로그 설정)은 값이 어디서 왔는지 모른다.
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
        String data = env.getProperty(DATA_DIR);
        if (data == null || data.isBlank()) return;   // 이 앱의 설정 파일이 없는 환경(다른 도구가 이 클래스를 클래스패스에서 만난 경우)
        env.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, Map.of(DATA_DIR, absolute(data).toString())));
    }

    /** 상대 경로는 작업 폴더 기준으로 푼다. 맨 앞의 {@code ~} 는 사용자 폴더다 — Java 는 풀어 주지 않아 {@code ~} 라는 폴더가 생긴다. */
    static Path absolute(String path) {
        String p = path.strip();
        if (p.equals("~") || p.startsWith("~/") || p.startsWith("~\\")) p = System.getProperty("user.home") + p.substring(1);
        return Path.of(p).toAbsolutePath().normalize();
    }
}
