package com.example.ragagent.config.boot;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.example.ragagent.config.boot.BootSetting.*;

/**
 * 화면에서 고칠 수 있는 기동 설정의 <b>허용 목록</b> — FIRST_RUN_SETUP_DESIGN §5.3. 여기 없는 이름은 저장하지도 읽지도 않는다
 * ({@code SERVER_PORT}·{@code DATA_DIR}·{@code spring.*} 는 넣을 수 없다 — 마법사가 이미 그 포트·폴더에서 돌고 있다).
 * LLM 프로바이더는 여기가 아니라 기존 프로바이더 편집({@code ProviderCatalog})에 쓴다.
 */
public final class BootSettingCatalog {

    private BootSettingCatalog() {}

    public static final List<BootSetting> ALL = List.of(
            // 접속·보안 — 보안 체인이 기동 때 굳힌다
            bool("AUTH_ENABLED", "security"),
            bool("AUTH_MANAGEMENT_ONLY", "security"),
            choice("AUTH_GUEST_IDENTITY", "security", "shared", "ip", "cookie", "hybrid"),
            bool("TRUST_FORWARDED_FOR", "security"),
            choice("USE_CADDY_REVERSE_PROXY_HTTPS", "security", "auto", "true", "false"),
            // 문서 검색 — 임베딩·벡터 저장소·리랭커
            urls("EMBED_BASE_URLS", "search"),
            text("EMBED_MODEL", "search"),
            integer("EMBED_DIMENSIONS", "search", 1, 16384),
            choice("VECTORSTORE_TYPE", "search", "sqlite-vec", "chroma"),
            text("CHROMA_HOST", "search"),
            integer("CHROMA_PORT", "search", 1, 65535),
            integer("EMBED_CONNECT_TIMEOUT_SECONDS", "search", 1, 120),
            integer("EMBED_READ_TIMEOUT_SECONDS", "search", 10, 3600),
            integer("CHROMA_CONNECT_TIMEOUT_SECONDS", "search", 1, 120),
            integer("CHROMA_READ_TIMEOUT_SECONDS", "search", 10, 3600),
            urls("RERANK_BASE_URLS", "search"),
            text("RERANK_MODEL", "search"),
            integer("RERANK_CONNECT_TIMEOUT_SECONDS", "search", 1, 120),
            integer("RERANK_TIMEOUT_SECONDS", "search", 1, 600),
            // 운영
            choice("LLM_ROUTING_MODE", "operations", "COST_FIRST", "QUALITY_FIRST", "PROGRESSIVE", "LOCAL_ONLY"),
            integer("LLM_CIRCUIT_BREAKER_MINUTES", "operations", 1, 60),
            zone("APP_TIME_ZONE", "operations"),
            bool("IMAGE_OCR_ENABLED", "operations"),
            text("IMAGE_OCR_TESSDATA_PATH", "operations"),
            bool("AGENT_ENABLED", "operations"),
            // 비밀 값(D1) — 암호화해 두고 화면에 다시 보이지 않는다
            secret("OPENAI_API_KEY", "secrets", 8),
            secret("GEMINI_API_KEY1", "secrets", 8),
            secret("GEMINI_API_KEY2", "secrets", 8),
            secret("EMBED_API_KEY", "secrets", 1),
            secret("RERANK_API_KEY", "secrets", 1),
            bool("MCP_SERVER_ENABLED", "secrets"),
            secret("MCP_READ_API_KEY", "secrets", 16),
            secret("MCP_ADMIN_API_KEY", "secrets", 16));

    private static final Map<String, BootSetting> BY_NAME =
            ALL.stream().collect(Collectors.toUnmodifiableMap(BootSetting::name, Function.identity()));

    public static Optional<BootSetting> find(String name) {
        return Optional.ofNullable(name == null ? null : BY_NAME.get(name));
    }

    /**
     * 이름 → 그 값을 받는 속성 — 화면이 "지금 쓰는 값"(기본값 포함)을 읽는 자리. {@code application.properties} 의 그 줄이
     * {@code ${이름:…}} 을 담고 있어야 한다({@code BootSettingCatalogTest}).
     */
    public static final Map<String, String> PROPERTY_OF = Map.ofEntries(
            Map.entry("AUTH_ENABLED", "app.auth.enabled"),
            Map.entry("AUTH_MANAGEMENT_ONLY", "app.auth.management-only"),
            Map.entry("AUTH_GUEST_IDENTITY", "app.auth.guest-identity"),
            Map.entry("TRUST_FORWARDED_FOR", "app.trust-forwarded-for"),
            Map.entry("USE_CADDY_REVERSE_PROXY_HTTPS", "app.session-cookie-secure"),
            Map.entry("EMBED_BASE_URLS", "app.embedding.base-url"),
            Map.entry("EMBED_MODEL", "app.embedding.model"),
            Map.entry("EMBED_DIMENSIONS", "app.embedding.dimensions"),
            Map.entry("VECTORSTORE_TYPE", "app.vectorstore.type"),
            Map.entry("CHROMA_HOST", "spring.ai.vectorstore.chroma.client.host"),
            Map.entry("CHROMA_PORT", "spring.ai.vectorstore.chroma.client.port"),
            Map.entry("EMBED_CONNECT_TIMEOUT_SECONDS", "app.embedding.connect-timeout-seconds"),
            Map.entry("EMBED_READ_TIMEOUT_SECONDS", "app.embedding.read-timeout-seconds"),
            Map.entry("CHROMA_CONNECT_TIMEOUT_SECONDS", "app.chroma.connect-timeout-seconds"),
            Map.entry("CHROMA_READ_TIMEOUT_SECONDS", "app.chroma.read-timeout-seconds"),
            Map.entry("RERANK_BASE_URLS", "app.reranker.base-url"),
            Map.entry("RERANK_MODEL", "app.reranker.model"),
            Map.entry("RERANK_CONNECT_TIMEOUT_SECONDS", "app.reranker.connect-timeout-seconds"),
            Map.entry("RERANK_TIMEOUT_SECONDS", "app.reranker.timeout-seconds"),
            Map.entry("LLM_CIRCUIT_BREAKER_MINUTES", "app.llm.circuit-breaker-minutes"),
            Map.entry("LLM_ROUTING_MODE", "app.llm.default-routing-mode"),
            Map.entry("APP_TIME_ZONE", "app.time-zone"),
            Map.entry("IMAGE_OCR_ENABLED", "app.image-description.ocr-enabled"),
            Map.entry("IMAGE_OCR_TESSDATA_PATH", "app.image-description.tessdata-path"),
            Map.entry("AGENT_ENABLED", "app.agent.enabled"),
            Map.entry("OPENAI_API_KEY", "app.llm.providers[5].api-key"),
            Map.entry("GEMINI_API_KEY1", "app.llm.providers[3].api-key"),
            Map.entry("GEMINI_API_KEY2", "app.llm.providers[4].api-key"),
            Map.entry("EMBED_API_KEY", "app.embedding.api-key"),
            Map.entry("RERANK_API_KEY", "app.reranker.api-key"),
            Map.entry("MCP_SERVER_ENABLED", "spring.ai.mcp.server.enabled"),
            Map.entry("MCP_READ_API_KEY", "app.mcp.read-api-key"),
            Map.entry("MCP_ADMIN_API_KEY", "app.mcp.admin-api-key"));

    /** 화면 순서의 칸 이름. */
    public static final List<String> GROUPS = List.of("security", "search", "operations", "secrets");
}
