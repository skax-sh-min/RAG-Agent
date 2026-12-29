package com.example.ragagent.config;

import java.util.List;

/**
 * Canonical keys for the runtime settings-override layer.
 *
 * <p>Each key is the {@code application.properties} suffix (without the {@code app.} prefix) of a
 * <b>hot-editable</b> value — one whose consumer re-reads it from {@code props.xxxSafe()} on every
 * use, so an override applied here takes effect without a restart. Two families:
 * <ul>
 *   <li><b>search tuning</b> — {@code RetrievalService} re-reads them per retrieval → apply on the
 *       next search (similarity threshold, RRF, candidate multipliers, multiquery, topK, hybrid);</li>
 *   <li><b>indexing/chunking</b> — {@code DocumentIndexer} re-reads them per index → apply on the
 *       next indexing or {@code /admin} ↺ re-index (chunk size/overlap/min, file concurrency).</li>
 * </ul>
 * The same string is used three ways, kept in one place so they never drift:
 * <ol>
 *   <li>the {@code settings_override.key} column ({@code SettingsOverrideRepository}),</li>
 *   <li>the lookup {@link AppProperties} does inside each hot {@code xxxSafe()} accessor,</li>
 *   <li>the catalog {@code SettingsService} builds the {@code /settings} view/validation from.</li>
 * </ol>
 *
 * <p>Restart-required values (rerank/hybrid enabled, vectorstore type, embedding dimensions, auth,
 * DB paths) are intentionally absent — they are decided at bean-creation time and cannot be
 * hot-swapped, so the settings page shows them read-only rather than storing an override that would
 * silently do nothing.
 */
public final class SettingsKeys {

    private SettingsKeys() {}

    // ── Search tuning (apply on the next search) ─────────────────────────────
    public static final String SEARCH_SIMILARITY_THRESHOLD    = "search-similarity-threshold";
    public static final String SEARCH_RRF_KEYWORD_WEIGHT      = "search-rrf-keyword-weight";
    public static final String SEARCH_RRF_K                   = "search-rrf-k";
    public static final String SEARCH_CANDIDATE_MULTIPLIER    = "search-candidate-multiplier";
    public static final String SEARCH_TAG_CANDIDATE_MULTIPLIER = "search-tag-candidate-multiplier";
    public static final String SEARCH_MULTIQUERY_MIN_LENGTH   = "search-multiquery-min-length";
    public static final String SEARCH_RETRY_ESCALATE          = "search-retry-escalate";
    public static final String SEARCH_TOP_K                   = "search-top-k";
    public static final String SEARCH_MULTIQUERY_ENABLED      = "search-multiquery-enabled";
    public static final String SEARCH_HYBRID_ENABLED          = "search-hybrid-enabled";
    public static final String SEARCH_CURATED_QA_ENABLED      = "search-curated-qa-enabled"; // §10.10
    public static final String SEARCH_CURATED_QA_WEIGHT       = "search-curated-qa-weight";  // §10.10
    public static final String SEARCH_CURATED_QA_MIN_SIMILARITY = "search-curated-qa-min-similarity"; // 큐레이션 축 벡터 절반의 최소 유사도
    public static final String SEARCH_RERANK_MIN_SCORE        = "search-rerank-min-score";  // §6.33 재검색 문턱(리랭커 1위 점수)
    public static final String SEARCH_MAX_ATTEMPTS            = "search-max-attempts";      // §6.33 한 턴의 검색 횟수 상한(첫 검색 포함)

    // ── Indexing / chunking (apply on the next indexing / ↺ re-index) ────────
    public static final String CHUNK_SIZE                     = "chunk-size";
    public static final String CHUNK_OVERLAP                  = "chunk-overlap";
    public static final String MIN_CHUNK_SIZE                 = "min-chunk-size";
    public static final String CHUNK_SPLIT_GRANULAR           = "chunk-split-granular";
    public static final String INDEXING_MAX_CONCURRENT_FILES  = "indexing.max-concurrent-files";
    public static final String INDEXING_MAX_CONCURRENT_LLM    = "indexing.max-concurrent-llm-calls";
    public static final String INDEXING_KEYWORD_BATCH_SIZE    = "indexing.keyword-batch-size";
    public static final String INDEXING_KEYWORD_TIMEOUT       = "indexing.keyword-timeout-seconds";
    public static final String EMBEDDING_MAX_CHUNK_CHARS      = "embedding.max-chunk-chars";
    public static final String EMBEDDING_MAX_CONCURRENT_BATCHES = "embedding.max-concurrent-batches";
    /** 새로 인덱싱하는 문서의 그림을 둘 곳 — {@code local}(디스크) / {@code db}. 다음 업로드부터, 이미 있는 그림은 그대로({@code ImageStorage}). */
    public static final String IMAGE_STORAGE                  = "image-storage";

    // ── Document conversion (apply on the next upload) ────────────────────────
    public static final String PPTX_REMOVE_DUPLICATE_SLIDES   = "pptx-remove-duplicate-slides";
    public static final String PPTX_DROP_DIVIDER_SLIDES       = "pptx-drop-divider-slides";
    public static final String PPTX_DROP_REDUNDANT_TITLE_SLIDES = "pptx-drop-redundant-title-slides";
    public static final String PPTX_DROP_ENDING_SLIDE         = "pptx-drop-ending-slide";
    public static final String PPTX_IMAGE_MIN_SHAPE_DIMENSION = "pptx-image.min-shape-dimension-pt";
    public static final String PPTX_IMAGE_CLUSTER_PADDING     = "pptx-image.cluster-proximity-padding-pt";
    public static final String PPTX_IMAGE_MERGE_ANNOTATED     = "pptx-image.merge-annotated-pictures";
    public static final String PPTX_IMAGE_RASTERIZE_SHAPES    = "pptx-image.rasterize-shapes";
    public static final String DOCX_IMAGE_MERGE_ANNOTATED     = "docx-image.merge-annotated-shapes";
    public static final String MD_DEFAULT_CODE_LANGUAGE       = "md-correction.default-code-language"; // java / bash / sql

    // ── Operations (apply immediately / on the next scheduled backup) ────────
    /**
     * 로그 수준 — {@code LOGGING_LEVEL} 이 정하는 두 로거({@link #LOGGED_PACKAGES})에 같은 값을 건다. {@code app.} 아래 값이 아니라
     * {@code AppProperties} 가 읽지 않고, {@code SettingsService} 가 저장·초기화·기동 때 Spring 의 {@code LoggingSystem} 에 직접 건다.
     */
    public static final String LOGGING_LEVEL                  = "logging.level";
    public static final String BACKUP_ENABLED                 = "backup.enabled";   // DatabaseBackupService — 다음 정기 실행부터
    public static final String BACKUP_KEEP                    = "backup.keep";      // DatabaseBackupService — 다음 백업의 정리부터

    /** 삭제한 문서의 원본({@code documents/backup/})을 남겨 둘 일수 — {@code DocumentBackupCleaner} 가 정리할 때마다 다시 읽는다. */
    public static final String BACKUP_RETENTION_DAYS          = "upload.backup-retention-days";
    /** 용량 둘 — 값은 {@code 20GB} 같은 크기 문자열({@code 0} = 무제한). 쓰는 쪽({@code StorageQuotaService}·{@code DocumentBackupCleaner})이 매번 다시 읽는다. */
    public static final String UPLOAD_MAX_TOTAL_SIZE          = "upload.max-total-size";
    public static final String BACKUP_MAX_SIZE                = "upload.backup-max-size";
    /** 감사 로그 — {@code AuditLogger} 가 기록할 때마다 다시 읽는다. 끄는 변경 자체는 끈 뒤에도 남는다({@code AuditLogger.logAlways}). */
    public static final String AUDIT_ENABLED                  = "audit.enabled";

    // ── Rate limit (apply on the next request — RateLimitFilter 가 요청마다 다시 읽고, 한도가 바뀌면 새 버킷으로 센다) ──
    public static final String RATE_LIMIT_ENABLED             = "rate-limit.enabled";
    public static final String RATE_LIMIT_CHAT                = "rate-limit.chat-per-minute";
    public static final String RATE_LIMIT_UPLOAD              = "rate-limit.upload-per-minute";
    public static final String RATE_LIMIT_SYNC                = "rate-limit.sync-per-minute";
    public static final String RATE_LIMIT_IMAGE               = "rate-limit.image-per-minute";
    public static final String RATE_LIMIT_DEFAULT             = "rate-limit.default-per-minute";
    public static final String RATE_LIMIT_MCP                 = "rate-limit.mcp-per-minute";

    /** {@code application.properties} 에서 {@code ${LOGGING_LEVEL}} 을 받는 로거들 — 화면의 로그 수준이 이 둘에 함께 걸린다. */
    public static final List<String> LOGGED_PACKAGES = List.of(
            "com.example.ragagent", "org.springframework.ai.openai");

    // ── LLM (apply on the next LLM call) ─────────────────────────────────────
    public static final String LLM_TEMPERATURE                = "llm.temperature";
    public static final String LLM_DIRECT_TEMPERATURE         = "llm.direct-temperature";
    public static final String LLM_INDEXING_TEMPERATURE       = "llm.indexing-temperature";
    public static final String LLM_CREATIVE_MODE_ENABLED      = "llm.creative-mode-enabled"; // §6.24 C(응용) 모드 자체의 on/off
    public static final String LLM_CREATIVE_TEMPERATURE       = "llm.creative-temperature"; // §6.24 C(응용) 모드
    public static final String LLM_MAX_TOKENS                 = "llm.max-tokens"; // §6.26 A6 — 예전엔 조회 전용이었다
    public static final String LLM_SHRINK_STEP                = "llm.shrink-step"; // §6.26-9 컨텍스트 초과 재시도에서 한 번에 덜어낼 문서 수
    public static final String LLM_CLARIFIED_QUESTION_ENABLED = "llm.clarified-question-enabled"; // 답변 뒤 질문 다듬기(PostAnswerService) on/off
    public static final String LLM_FOLLOW_UP_QUESTIONS_ENABLED = "llm.follow-up-questions-enabled"; // 답변 아래 추가 질문 제안(PostAnswerService) on/off
    public static final String LLM_FOLLOW_UP_QUESTIONS_COUNT  = "llm.follow-up-questions-count"; // 추가 질문 개수(2~5, 기본 3)

    // SSE 타임아웃 — 스트림을 열 때 읽으므로 다음 질문·다음 작업부터(진행 중인 스트림은 시작할 때의 값 그대로)
    public static final String SSE_IDLE_TIMEOUT               = "sse-idle-timeout-seconds";
    public static final String SSE_TIMEOUT                    = "sse-timeout-seconds";

    // 대화 — 다음 질문부터. 요약 셋은 다음에 만드는 요약부터(만들어 둔 요약은 그때의 원문 턴 수를 함께 들고 있다).
    public static final String MAX_RETRY_COUNT                = "max-retry-count";
    public static final String CHAT_MAX_QUESTION_CHARS        = "chat.max-question-chars";
    public static final String MEMORY_FETCH_LIMIT_TURNS       = "memory.fetch-limit-turns";
    public static final String SUMMARY_MAX_CACHED_THREADS     = "summary.max-cached-threads";
    public static final String SUMMARY_MAX_SUMMARY_CHARS      = "summary.max-summary-chars";
    public static final String SUMMARY_RECENT_RAW_TURNS       = "summary.recent-raw-turns";
    public static final String LLM_PERMIT_WAIT_TIMEOUT        = "llm.permit-wait-timeout-seconds"; // LlmRouter — 다음 호출이 자리를 기다릴 때부터

    // ── UI (apply on next page render) ───────────────────────────────────────
    public static final String UI_SOURCE_PREVIEW_ENABLED      = "ui.source-preview-enabled";
    public static final String UI_RETRIEVAL_METRICS_ENABLED   = "ui.retrieval-metrics-enabled";
    /**
     * 준비 상태에서 "쓰지 않음"으로 표시한 기능 id(쉼표, {@code readiness.Feature.id()}) — FIRST_RUN_SETUP_DESIGN §6.5 ①.
     * 일반 항목 격자·{@link #HOT_EDITABLE} 에는 넣지 않는다: 고치는 자리는 준비 상태 카드의 [쓰지 않음] 하나다(생각 수준 키와 같은 선례).
     */
    public static final String UI_READINESS_MUTED             = "ui.readiness-muted";

    // ── 호출 지점별 생각 수준 (PLAN §6.29 ⑦-아) ───────────────────────────────────────────────────
    // 키는 ThinkingSite 가 만든다(llm.thinking.<id>) — 사이트를 더할 때 여기·SPECS·llmSafe() 분기를 손으로 맞추지 않게 하기
    // 위해서다. 아래 HOT_EDITABLE 에는 넣지 않는다: 그 목록은 일반 항목 격자에 한 줄씩 나오는 키들이고, 이 키들의 유일한 편집
    // 자리는 /settings 의 "생각(추론) 수준" 카드다(같은 키를 두 곳에서 고칠 수 있으면 한쪽 화면이 낡는다).

    /** All hot-editable keys, in the order they are grouped on the settings page. */
    public static final List<String> HOT_EDITABLE = List.of(
            LLM_TEMPERATURE,
            LLM_DIRECT_TEMPERATURE,
            LLM_INDEXING_TEMPERATURE,
            LLM_CREATIVE_TEMPERATURE,
            LLM_CREATIVE_MODE_ENABLED,
            LLM_CLARIFIED_QUESTION_ENABLED,
            LLM_FOLLOW_UP_QUESTIONS_ENABLED,
            LLM_FOLLOW_UP_QUESTIONS_COUNT,
            LLM_SHRINK_STEP,
            LLM_MAX_TOKENS,
            SSE_IDLE_TIMEOUT,
            SSE_TIMEOUT,
            LLM_PERMIT_WAIT_TIMEOUT,
            MAX_RETRY_COUNT,
            CHAT_MAX_QUESTION_CHARS,
            MEMORY_FETCH_LIMIT_TURNS,
            SUMMARY_MAX_CACHED_THREADS,
            SUMMARY_MAX_SUMMARY_CHARS,
            SUMMARY_RECENT_RAW_TURNS,
            UI_SOURCE_PREVIEW_ENABLED,
            UI_RETRIEVAL_METRICS_ENABLED,
            SEARCH_SIMILARITY_THRESHOLD,
            SEARCH_RRF_KEYWORD_WEIGHT,
            SEARCH_RRF_K,
            SEARCH_CANDIDATE_MULTIPLIER,
            SEARCH_TAG_CANDIDATE_MULTIPLIER,
            SEARCH_MULTIQUERY_MIN_LENGTH,
            SEARCH_RETRY_ESCALATE,
            SEARCH_TOP_K,
            SEARCH_MULTIQUERY_ENABLED,
            SEARCH_HYBRID_ENABLED,
            SEARCH_CURATED_QA_ENABLED,
            SEARCH_CURATED_QA_WEIGHT,
            SEARCH_CURATED_QA_MIN_SIMILARITY,
            SEARCH_RERANK_MIN_SCORE,
            SEARCH_MAX_ATTEMPTS,
            CHUNK_SIZE,
            CHUNK_OVERLAP,
            MIN_CHUNK_SIZE,
            CHUNK_SPLIT_GRANULAR,
            INDEXING_MAX_CONCURRENT_FILES,
            INDEXING_MAX_CONCURRENT_LLM,
            INDEXING_KEYWORD_BATCH_SIZE,
            INDEXING_KEYWORD_TIMEOUT,
            EMBEDDING_MAX_CHUNK_CHARS,
            EMBEDDING_MAX_CONCURRENT_BATCHES,
            IMAGE_STORAGE,
            PPTX_REMOVE_DUPLICATE_SLIDES,
            PPTX_DROP_DIVIDER_SLIDES,
            PPTX_DROP_REDUNDANT_TITLE_SLIDES,
            PPTX_DROP_ENDING_SLIDE,
            PPTX_IMAGE_MIN_SHAPE_DIMENSION,
            PPTX_IMAGE_CLUSTER_PADDING,
            PPTX_IMAGE_MERGE_ANNOTATED,
            PPTX_IMAGE_RASTERIZE_SHAPES,
            DOCX_IMAGE_MERGE_ANNOTATED,
            MD_DEFAULT_CODE_LANGUAGE,
            LOGGING_LEVEL,
            BACKUP_ENABLED,
            BACKUP_KEEP,
            BACKUP_RETENTION_DAYS,
            BACKUP_MAX_SIZE,
            UPLOAD_MAX_TOTAL_SIZE,
            AUDIT_ENABLED,
            RATE_LIMIT_ENABLED,
            RATE_LIMIT_CHAT,
            RATE_LIMIT_UPLOAD,
            RATE_LIMIT_SYNC,
            RATE_LIMIT_IMAGE,
            RATE_LIMIT_DEFAULT,
            RATE_LIMIT_MCP
    );
}
