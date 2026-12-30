package com.example.ragagent.readiness;

/**
 * 기능이 기대는 조건 하나 — FIRST_RUN_SETUP_DESIGN §6.2. "설정 안 됨" 예외와 준비 상태 계산이 같은 이름을 쓴다.
 * 메시지 키는 {@code error.feature.not-configured.<id>}(두 번들에 함께 있어야 한다).
 */
public enum Requirement {
    LLM("llm"),
    EMBEDDING("embedding"),
    VECTOR_STORE("vector-store"),
    /** 문서가 1건 이상 — 설정이 아니라 데이터지만 "할 일"이 같은 줄에 선다(§6.3 "설정 필요(문서 없음 포함)"). */
    DOCUMENTS("documents"),
    VISION("vision"),
    MICRO_TEXT("micro-text"),
    RERANKER("reranker"),
    OCR("ocr"),
    AGENT("agent"),
    MCP("mcp"),
    /** 런처 연동이 켜져 있고 닿는다(감시·등록). */
    LAUNCHER("launcher"),
    /** 런처의 앱용 API(업데이트 적용·재시작)가 열려 있다 — 등록만 된 앱에는 없다(§5.9). */
    LAUNCHER_API("launcher-api");

    private final String id;

    Requirement(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    /** 화면 문구 키 — 요건의 이름. */
    public String labelKey() {
        return "readiness.requirement." + id;
    }

    /** [설정하기] 가 가는 곳 — 그 값을 고치는 자리(§6.5 ① — 한 값은 한 곳에서만 고친다). */
    public String fixHref() {
        return switch (this) {
            case LLM, EMBEDDING, VISION, MICRO_TEXT, RERANKER -> "/settings#llm-providers";
            case AGENT -> "/settings#pane-llm";
            case OCR -> "/settings#pane-documents";
            case MCP -> "/settings#pane-security";
            case VECTOR_STORE -> "/settings#vector-db-card";
            case DOCUMENTS -> "/documents";
            case LAUNCHER, LAUNCHER_API -> "/settings#app-manage-card";
            default -> "/settings";
        };
    }

    public String messageKey() {
        return "error.feature.not-configured." + id;
    }
}
