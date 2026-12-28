package com.example.ragagent.config.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 출처 · 재시작 후 반영 · 가려짐 — 화면 한 줄의 판정. */
class BootSettingSourcesTest {

    private static StandardEnvironment env(Map<String, Object> sysEnv, Map<String, Object> screen) {
        StandardEnvironment env = new StandardEnvironment();
        var s = env.getPropertySources();
        s.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, sysEnv));
        if (!screen.isEmpty()) {
            s.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new MapPropertySource(BootConfigEnvironmentPostProcessor.SOURCE_NAME, screen));
        }
        s.addLast(new MapPropertySource("application", Map.of(
                "app.embedding.base-url", "${EMBED_BASE_URLS:}", "app.embedding.model", "${EMBED_MODEL:nomic}")));
        return env;
    }

    private static BootConfigRepository repo(Map<String, String> stored) {
        BootConfigRepository r = mock(BootConfigRepository.class);
        Map<String, BootConfigRepository.Row> rows = new LinkedHashMap<>();
        stored.forEach((k, v) -> rows.put(k, new BootConfigRepository.Row(v, false)));
        when(r.findAll()).thenReturn(rows);
        return r;
    }

    @Test
    @DisplayName("기본값에서 화면 값을 저장 — 재시작 후 반영, 출처는 기본값 그대로")
    void savedButNotApplied() {
        var src = new BootSettingSources(env(Map.of(), Map.of()), repo(Map.of("EMBED_BASE_URLS", "http://e/v1")));
        var row = src.row("EMBED_BASE_URLS").orElseThrow();
        assertThat(row.source()).isEqualTo(BootSettingSources.Source.DEFAULT);
        assertThat(row.pending()).isTrue();
        assertThat(src.pendingValue("EMBED_BASE_URLS")).isTrue();
        assertThat(src.pendingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("화면 값으로 기동했고 그대로 — 반영됨, 출처 화면")
    void applied() {
        var src = new BootSettingSources(env(Map.of(), Map.of("EMBED_BASE_URLS", "http://e/v1")),
                repo(Map.of("EMBED_BASE_URLS", "http://e/v1")));
        var row = src.row("EMBED_BASE_URLS").orElseThrow();
        assertThat(row.source()).isEqualTo(BootSettingSources.Source.SCREEN);
        assertThat(row.effective()).isEqualTo("http://e/v1");
        assertThat(row.pending()).isFalse();
    }

    @Test
    @DisplayName("화면 값을 지움 — 재시작 후 반영(기본값으로)")
    void cleared() {
        var src = new BootSettingSources(env(Map.of(), Map.of("EMBED_MODEL", "m2")), repo(Map.of()));
        assertThat(src.row("EMBED_MODEL").orElseThrow().pending()).isTrue();
        assertThat(src.pendingValue("EMBED_MODEL")).as("지운 것은 값이 생기는 것이 아니다").isFalse();
    }

    @Test
    @DisplayName("환경변수로 정해짐 — 잠기고 화면 값은 가려져 재시작해도 바뀌지 않는다")
    void lockedByEnv() {
        var src = new BootSettingSources(env(Map.of("EMBED_MODEL", "env"), Map.of()), repo(Map.of("EMBED_MODEL", "screen")));
        var row = src.row("EMBED_MODEL").orElseThrow();
        assertThat(row.locked()).isTrue();
        assertThat(row.pending()).isFalse();
        assertThat(row.effective()).isEqualTo("env");
    }
}
