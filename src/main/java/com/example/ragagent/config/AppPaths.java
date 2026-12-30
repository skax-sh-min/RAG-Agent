package com.example.ragagent.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 데이터 말고 앱이 쓰는 폴더(APP_HOME_DESIGN §1) — {@code AppPathsEnvironmentPostProcessor} 가 기동 때 정한 절대 경로를 그대로 나른다.
 *
 * @param home            앱 홈. 쓰던 배치면 {@code null}
 * @param data            잃으면 안 되는 것 — 런처가 백업할 폴더
 * @param dbBackups       DB 백업
 * @param documentBackups 지운 문서의 원본
 * @param logs            앱 로그(감사 로그는 {@code audit/})
 */
@Component
public record AppPaths(@Value("${app.paths.home:#{null}}") Path home,
                       @Value("${app.data-dir}") Path data,
                       @Value("${app.backup.dir}") Path dbBackups,
                       @Value("${app.paths.document-backups}") Path documentBackups,
                       @Value("${app.paths.logs}") Path logs) {

    /** 데이터 · 백업 · 로그가 한 폴더에 섞인 예전 배치인가. */
    public boolean oldLayout() {
        return home == null;
    }
}
