package com.example.ragagent.readiness;

/**
 * 기능이 기대는 조건 하나 — FIRST_RUN_SETUP_DESIGN §6.2. "설정 안 됨" 예외와 준비 상태 계산이 같은 이름을 쓴다.
 * 메시지 키는 {@code error.feature.not-configured.<id>}(두 번들에 함께 있어야 한다).
 */
public enum Requirement {
    LLM("llm"),
    EMBEDDING("embedding"),
    VECTOR_STORE("vector-store");

    private final String id;

    Requirement(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public String messageKey() {
        return "error.feature.not-configured." + id;
    }
}
