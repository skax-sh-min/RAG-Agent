package com.example.ragagent.config;

import com.example.ragagent.exception.FeatureNotConfiguredException;
import com.example.ragagent.readiness.Requirement;

import java.util.Optional;

/**
 * sqlite-vec 벡터 저장소가 쓸 수 있는 상태인가 — FIRST_RUN_SETUP_DESIGN §5.1.
 *
 * <p>예전에는 차원이 없거나({@code EMBED_DIMENSIONS}) 확장이 올라가지 않으면 기동이 멈췄다. 확장은 모든 커넥션의 init SQL 이라
 * DB 전체가 열리지 않았고, 그러면 고치는 화면에도 닿을 수 없다. 이제 {@link DataSourceConfig} 가 확장을 따로 한 번 시험해 보고
 * 실패하면 확장 없이 풀을 만들며, {@link SqliteVecSchemaInitializer} 는 차원이 없으면 {@code vec_embeddings} 만 만들지 않는다.
 * 그 사유를 여기 남기고 {@code VectorStoreFacade} 가 벡터 연산 앞에서 읽어 {@code RAG-CFG-001} 로 거절한다.
 * chroma 백엔드에서는 늘 "쓸 수 있음"이다(빈이 하나여도 사유가 없다).
 */
public final class SqliteVecStatus {

    /** 확장을 올리지 못한 사유 — {@code null} 이면 올라갔거나 해당 없음. */
    private volatile String extensionError;
    /** {@code EMBED_DIMENSIONS} 가 없어 표를 만들지 않았다. */
    private volatile boolean dimensionMissing;

    public void extensionFailed(String reason) {
        this.extensionError = reason == null ? "unknown" : reason;
    }

    public void dimensionMissing() {
        this.dimensionMissing = true;
    }

    public boolean extensionLoaded() {
        return extensionError == null;
    }

    public Optional<String> extensionError() {
        return Optional.ofNullable(extensionError);
    }

    public boolean isDimensionMissing() {
        return dimensionMissing;
    }

    /** 벡터를 읽고 쓸 수 있는가. */
    public boolean ready() {
        return extensionError == null && !dimensionMissing;
    }

    /** 쓸 수 없으면 그 사유의 예외 — 차원 없음은 설정 문제, 확장 실패는 환경 문제지만 둘 다 이 백엔드로는 아무것도 못 한다. */
    public Optional<FeatureNotConfiguredException> notReady() {
        if (extensionError != null) {
            return Optional.of(new FeatureNotConfiguredException(Requirement.VECTOR_STORE,
                    "sqlite-vec 확장을 올리지 못해 벡터 저장소를 쓸 수 없습니다: " + extensionError));
        }
        if (dimensionMissing) {
            return Optional.of(new FeatureNotConfiguredException(Requirement.VECTOR_STORE,
                    "벡터 차원(EMBED_DIMENSIONS)이 없어 벡터 표를 만들지 않았습니다 — 임베딩을 설정하고 다시 시작하세요"));
        }
        return Optional.empty();
    }
}
