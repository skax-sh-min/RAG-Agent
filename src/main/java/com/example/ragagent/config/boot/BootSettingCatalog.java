package com.example.ragagent.config.boot;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    /** 묶음마다 설정 화면의 카드 하나에 놓인다({@link #GROUPS}) — 순서가 화면 순서다. */
    public static final List<BootSetting> ALL = List.of(
            // LLM 라우팅 카드 — 프로바이더 표 아래
            choice("LLM_ROUTING_MODE", "providers", "COST_FIRST", "QUALITY_FIRST", "PROGRESSIVE", "LOCAL_ONLY"),
            secret("OPENAI_API_KEY", "providers", 8),
            secret("GEMINI_API_KEY1", "providers", 8),
            secret("GEMINI_API_KEY2", "providers", 8),
            // LLM 라우팅 카드 — 임베딩·리랭커 표 아래
            urls("EMBED_BASE_URLS", "embedding"),
            text("EMBED_MODEL", "embedding"),
            secret("EMBED_API_KEY", "embedding", 1),
            urls("RERANK_BASE_URLS", "embedding"),
            text("RERANK_MODEL", "embedding"),
            secret("RERANK_API_KEY", "embedding", 1),
            integer("EMBED_CONNECT_TIMEOUT_SECONDS", "embedding", 1, 120),
            integer("EMBED_READ_TIMEOUT_SECONDS", "embedding", 10, 3600),
            bool("EMBED_USAGE_FALLBACK_ENABLED", "embedding"),
            integer("RERANK_CONNECT_TIMEOUT_SECONDS", "embedding", 1, 120),
            integer("RERANK_TIMEOUT_SECONDS", "embedding", 1, 600),
            integer("RERANK_MAX_CONCURRENT", "embedding", 1, 64),
            // 벡터 DB 카드 — 기본은 sqlite-vec. 차원은 sqlite-vec, CHROMA_* 는 chroma 를 골랐을 때만 보인다
            choice("VECTORSTORE_TYPE", "vectorstore", "sqlite-vec", "chroma"),
            integer("EMBED_DIMENSIONS", "vectorstore", 1, 16384),
            text("CHROMA_HOST", "vectorstore"),
            integer("CHROMA_PORT", "vectorstore", 1, 65535),
            integer("CHROMA_CONNECT_TIMEOUT_SECONDS", "vectorstore", 1, 120),
            integer("CHROMA_READ_TIMEOUT_SECONDS", "vectorstore", 10, 3600),
            // LLM 튜닝 카드 — 라우터·HTTP 클라이언트·동시 호출 자리가 기동 때 만들어진다
            bool("AGENT_ENABLED", "llm"),
            integer("LLM_CONNECT_TIMEOUT_SECONDS", "llm", 1, 120),
            integer("LLM_READ_TIMEOUT_SECONDS", "llm", 10, 3600),
            integer("LLM_DEFAULT_PROVIDER_CONCURRENCY", "llm", 1, 64),
            integer("LLM_CIRCUIT_BREAKER_MINUTES", "llm", 1, 60),
            // 리랭크 카드
            bool("SEARCH_RERANK_ENABLED", "rerank"),
            // 검색 튜닝 카드
            bool("SEARCH_QUERY_EMBED_CACHE_ENABLED", "search"),
            integer("SEARCH_QUERY_EMBED_CACHE_MAX_SIZE", "search", 1, 100_000),
            integer("SEARCH_QUERY_EMBED_CACHE_TTL_SECONDS", "search", 1, 86_400),
            // 문서 변환 카드 — 변환기 빈이 있느냐를 정한다
            bool("IMAGE_DESCRIPTION_ENABLED", "conversion"),
            bool("IMAGE_OCR_ENABLED", "conversion"),
            text("IMAGE_OCR_TESSDATA_PATH", "conversion"),
            bool("DOCX_EMF_CONVERT", "conversion"),
            bool("DOCX_WMF_CONVERT", "conversion"),
            // 백업 카드 · 로그 카드(시간대는 백업 시각에도 쓰인다)
            cron("DB_BACKUP_CRON", "backup"),
            zone("APP_TIME_ZONE", "logging"),
            // 보안·접속 카드 — 보안 체인이 기동 때 굳힌다. 비밀 값(D1)은 암호화해 두고 화면에 다시 보이지 않는다
            bool("AUTH_ENABLED", "security"),
            bool("AUTH_MANAGEMENT_ONLY", "security"),
            choice("AUTH_GUEST_IDENTITY", "security", "shared", "ip", "cookie", "hybrid"),
            bool("TRUST_FORWARDED_FOR", "security"),
            choice("USE_CADDY_REVERSE_PROXY_HTTPS", "security", "auto", "true", "false"),
            bool("MCP_SERVER_ENABLED", "security"),
            secret("MCP_READ_API_KEY", "security", 16),
            secret("MCP_ADMIN_API_KEY", "security", 16));

    /** 거의 바꿀 일이 없는 것 — 화면에서 "고급"으로 접어 둔다. */
    private static final Set<String> ADVANCED = Set.of("EMBED_CONNECT_TIMEOUT_SECONDS", "EMBED_READ_TIMEOUT_SECONDS", "EMBED_USAGE_FALLBACK_ENABLED",
            "RERANK_CONNECT_TIMEOUT_SECONDS", "RERANK_TIMEOUT_SECONDS", "RERANK_MAX_CONCURRENT", "CHROMA_CONNECT_TIMEOUT_SECONDS", "CHROMA_READ_TIMEOUT_SECONDS",
            "LLM_CONNECT_TIMEOUT_SECONDS", "LLM_READ_TIMEOUT_SECONDS", "LLM_DEFAULT_PROVIDER_CONCURRENCY", "LLM_CIRCUIT_BREAKER_MINUTES",
            "SEARCH_QUERY_EMBED_CACHE_MAX_SIZE", "SEARCH_QUERY_EMBED_CACHE_TTL_SECONDS");

    /** 바로 위의 임베딩·리랭커 표가 지금 값을 상태와 함께 보인다 — 줄에는 값을 되풀이하지 않는다. */
    private static final Set<String> SHOWN_ABOVE = Set.of("EMBED_BASE_URLS", "EMBED_MODEL", "RERANK_BASE_URLS", "RERANK_MODEL");

    /** 다른 값이 이것일 때만 뜻이 있는 줄 — 이름 앞머리 → (다른 이름, 그 값). */
    private static final Map<String, Map.Entry<String, String>> ONLY_WHEN = Map.of(
            "CHROMA_", Map.entry("VECTORSTORE_TYPE", "chroma"),
            "EMBED_DIMENSIONS", Map.entry("VECTORSTORE_TYPE", "sqlite-vec"),
            "IMAGE_OCR_TESSDATA_PATH", Map.entry("IMAGE_OCR_ENABLED", "true"));

    public static boolean advanced(String name) {
        return ADVANCED.contains(name);
    }

    public static boolean shownAbove(String name) {
        return SHOWN_ABOVE.contains(name);
    }

    /** 이 줄이 기대는 값 — 늘 보이는 줄이면 빈 값. */
    public static Optional<Map.Entry<String, String>> onlyWhen(String name) {
        return ONLY_WHEN.entrySet().stream().filter(e -> name.startsWith(e.getKey())).map(Map.Entry::getValue).findFirst();
    }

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
            Map.entry("RERANK_MAX_CONCURRENT", "app.reranker.max-concurrent"),
            Map.entry("SEARCH_RERANK_ENABLED", "app.search-rerank-enabled"),
            Map.entry("SEARCH_QUERY_EMBED_CACHE_ENABLED", "app.search-query-embed-cache-enabled"),
            Map.entry("SEARCH_QUERY_EMBED_CACHE_MAX_SIZE", "app.search-query-embed-cache-max-size"),
            Map.entry("SEARCH_QUERY_EMBED_CACHE_TTL_SECONDS", "app.search-query-embed-cache-ttl-seconds"),
            Map.entry("EMBED_USAGE_FALLBACK_ENABLED", "app.embedding.usage-fallback-enabled"),
            Map.entry("LLM_CIRCUIT_BREAKER_MINUTES", "app.llm.circuit-breaker-minutes"),
            Map.entry("LLM_CONNECT_TIMEOUT_SECONDS", "app.llm.connect-timeout-seconds"),
            Map.entry("LLM_READ_TIMEOUT_SECONDS", "app.llm.read-timeout-seconds"),
            Map.entry("LLM_DEFAULT_PROVIDER_CONCURRENCY", "app.llm.default-provider-concurrency"),
            Map.entry("DB_BACKUP_CRON", "app.backup.cron"),
            Map.entry("IMAGE_DESCRIPTION_ENABLED", "app.image-description.enabled"),
            Map.entry("DOCX_EMF_CONVERT", "app.image-description.docx-emf-convert"),
            Map.entry("DOCX_WMF_CONVERT", "app.image-description.docx-wmf-convert"),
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

    /** 화면 순서의 묶음 — 카드마다 {@code GET /admin/boot-settings?section=} 으로 하나씩 불러온다. */
    public static final List<String> GROUPS = List.of("providers", "embedding", "vectorstore", "llm", "search", "rerank", "conversion", "backup", "logging", "security");
}
