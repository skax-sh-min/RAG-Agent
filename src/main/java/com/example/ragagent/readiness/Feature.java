package com.example.ragagent.readiness;

import java.util.List;

import static com.example.ragagent.readiness.Requirement.*;

/**
 * 사용자가 알아보는 기능 단위와 그 요건 — FIRST_RUN_SETUP_DESIGN §6.1·§6.2 의 표 그대로.
 * {@code required} 가 없으면 쓸 수 없고, {@code optional} 이 없으면 일부 제한이다. 알림줄은 {@link #core()} 만 다룬다.
 */
public enum Feature {
    CHAT("chat", true, List.of(LLM), List.of()),
    RAG("rag", true, List.of(LLM, EMBEDDING, VECTOR_STORE, DOCUMENTS), List.of()),
    UPLOAD("upload", true, List.of(EMBEDDING, VECTOR_STORE), List.of(Requirement.LLM, Requirement.OCR)),
    VISION_DESCRIPTION("vision", false, List.of(VISION), List.of()),
    OCR_SCAN("ocr", false, List.of(Requirement.OCR), List.of()),
    RERANK("reranker", false, List.of(RERANKER), List.of()),
    SUMMARY_OFFLOAD("micro-text", false, List.of(MICRO_TEXT), List.of()),
    CURATED("curated", false, List.of(EMBEDDING, VECTOR_STORE), List.of()),
    AGENT_TOOLS("agent", false, List.of(Requirement.LLM, EMBEDDING, VECTOR_STORE, DOCUMENTS, AGENT), List.of()),
    MCP_SERVER("mcp", false, List.of(MCP), List.of());

    private final String id;
    private final boolean core;
    private final List<Requirement> required;
    private final List<Requirement> optional;

    Feature(String id, boolean core, List<Requirement> required, List<Requirement> optional) {
        this.id = id;
        this.core = core;
        this.required = required;
        this.optional = optional;
    }

    public String id() { return id; }

    public boolean core() { return core; }

    public List<Requirement> required() { return required; }

    public List<Requirement> optional() { return optional; }

    public String messageKey() { return "readiness.feature." + id; }
}
