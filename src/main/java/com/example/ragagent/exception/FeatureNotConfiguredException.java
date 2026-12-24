package com.example.ragagent.exception;

import com.example.ragagent.readiness.Requirement;

/**
 * 기능에 필요한 설정(임베딩 주소·벡터 저장소)이 없다 — 503 + {@code RAG-CFG-001}. 장애가 아니라 "설정 안 됨"이라
 * {@code Retry-After} 를 싣지 않는다: 기다린다고 풀리지 않는다. LLM 은 {@link LlmNotConfiguredException}(소진의 하위 타입).
 */
public final class FeatureNotConfiguredException extends RagException implements FeatureNotConfigured {

    private final Requirement requirement;

    public FeatureNotConfiguredException(Requirement requirement, String message) {
        super(ERROR_CODE, message);
        this.requirement = requirement;
    }

    @Override public Requirement requirement() { return requirement; }

    @Override public int httpStatus() { return 503; }
}
