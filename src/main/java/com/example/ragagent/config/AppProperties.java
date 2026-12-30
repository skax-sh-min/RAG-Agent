package com.example.ragagent.config;

import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.ThinkingDialect;
import com.example.ragagent.llm.ThinkingLevel;
import com.example.ragagent.llm.ThinkingSite;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.util.unit.DataSize;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String dataDir,
        int maxRetryCount,
        int chunkSize,
        int chunkOverlap,
    int minChunkSize,
        int searchTopK,
        double searchSimilarityThreshold,
        boolean searchMultiqueryEnabled,
        int searchMultiqueryMinLength,
        boolean searchHybridEnabled,
        boolean searchRetryEscalate,
        boolean searchRerankEnabled,
        int searchCandidateMultiplier,
        Integer sseTimeoutSeconds,
        LlmConfig llm,
        IndexingConfig indexing,
        ChromaHttpConfig chroma,
        ImageDescriptionProperties imageDescription,
        EmbeddingConfig embedding,
        RateLimitConfig rateLimit,
        AuditConfig audit,
        AuthConfig auth,
        VectorStoreConfig vectorstore,
        MemoryConfig memory,
        SummaryConfig summary,
        Integer searchTagCandidateMultiplier,  // 태그 선택 시 후보확대 배수 (기본 2)
        Integer sseIdleTimeoutSeconds,          // SSE 무활동(토큰/노드 이벤트 없음) 감시 타임아웃. application.properties 기본 1800초, 미설정 시 코드 폴백 120초
        Double searchRrfKeywordWeight,          // 가중 RRF — 키워드(BM25) 축 가중치 (기본 0.5; 벡터축은 그룹 정규화되어 1.0이 동등 비중이므로 BM25를 절반으로 낮춘 값)
        Integer searchRrfK,                     // 가중 RRF — RRF 상수 k (기본 60, 원논문 표준값)
        Boolean searchQueryEmbedCacheEnabled,   // 쿼리 임베딩 캐시 on/off (기본 true)
        Integer searchQueryEmbedCacheMaxSize,   // 쿼리 임베딩 캐시 최대 엔트리 수 (기본 500)
        Integer searchQueryEmbedCacheTtlSeconds, // 쿼리 임베딩 캐시 TTL 초 (기본 600 = 10분)
        PptxShapeExtractionConfig pptxImage,    // PPTX 그리기 도구 도형 래스터라이즈/클러스터링 튜닝
        String mdCorrectionDefaultCodeLanguage, // MD 교정 시 LLM이 미펜스 코드를 감쌀 때 언어 판단이 어려우면 붙일 기본 언어 (java/bash/sql, 기본 java)
        DocxShapeExtractionConfig docxImage,    // DOCX 레거시 VML 도형 + 사진 합성 튜닝
        Boolean pptxRemoveDuplicateSlides,      // PPTX 변환 시 완전 동일 슬라이드 + 목차형 슬라이드 제거 (기본 true) — PptxToMarkdownConverter
        Boolean pptxDropDividerSlides,          // PPTX 변환 시 본문·이미지 없이 '구분용 제목'만 있는 섹션 구분 슬라이드 제거 (기본 true, 문장형/키 메시지 제목은 유지) — PptxToMarkdownConverter
        Boolean searchCuratedQaEnabled,          // §10.10/§10.11 — 승인된 지식 제안(큐레이션 Q&A)을 RRF 축으로 반영할지 여부 (기본 true). 핫에디터블 — RetrievalService가 매 검색마다 재조회
        Double searchCuratedQaWeight,            // §10.10 — 큐레이션 축 RRF 가중치 (기본 1.0 = 그룹정규화된 벡터축과 동등. 예전 1.2 에서 내렸다 — 이 축은 후보가 적어 웬만하면 자기 축 상위를 받는데 거기에 가산점까지 주면 관련 없는 큐레이션 항목이 끌려 올라온다). §10.11 에서 지식 제안 축과 합쳐져 이 값 하나가 큐레이션 전체를 다룬다. 핫에디터블
        Boolean pptxDropRedundantTitleSlides,    // PPTX 변환 시 이미지·도형 없이 짧은 제목 한 줄만 있고 그 내용이 바로 다음 슬라이드에 그대로 포함되는 "예고 제목" 슬라이드 제거 (기본 true) — PptxToMarkdownConverter
        Boolean pptxDropEndingSlide,             // PPTX 변환 시 마지막 슬라이드가 이미지 없이 '끝'/'END'/'The End' 같은 종료 표시만 담고 있으면 제거 (기본 true) — PptxToMarkdownConverter
        Boolean chunkSplitGranular,              // 청크 분할 전략: true=소제목 기준 최대 분할(min-chunk-size 무시), false=크기 기준 병합(기본, 기존 동작). 핫에디터블 — 다음 인덱싱/↺ 재인덱싱부터 적용
        UploadConfig upload,                     // §6.15 — 전역 저장 상한(문서 업로드가 늘리는 디스크 사용량의 총량 캡). 미설정/0 = 무제한(기본)
        Double searchCuratedQaMinSimilarity,     // 큐레이션 축 벡터 절반의 최소 유사도 — 문서 축의 임계값보다 높게 둔다(큐레이션 풀은 작아서 문턱만 넘으면 RRF 1위를 받는다). 0 = 문서 임계값만. 핫에디터블 — searchCuratedQaMinSimilaritySafe()
        RerankerConfig reranker,                 // 교차 인코더 리랭커 서버 접속(AGENT_MCP_DESIGN §4.3). base-url 이 비면 꺼짐. 후보 수·최종 컷은 여기 없다 — search-top-k 에서 파생한다(effectiveRerankCandidates/effectiveRerankTopK)
        Double searchRerankMinScore,             // §6.33 재검색 문턱 — 리랭커 1위 점수가 이 값 미만이면 다시 찾는다(기본 0.0, 모델 원점수라 음수도 된다). 핫에디터블 — searchRerankMinScoreSafe()
        Integer searchMaxAttempts                // §6.33 한 턴의 검색 횟수 상한(첫 검색 포함, 기본 3, 1이면 재검색 끔). 핫에디터블 — searchMaxAttemptsSafe()
) {
    /**
     * MANDATORY once this record has more than one constructor — see {@link AuthConfig}: without it Spring Boot
     * cannot tell which one to bind with.
     */
    @ConstructorBinding
    public AppProperties {
    }

    /** Back-compat form without {@code searchCuratedQaMinSimilarity} (its shipped default applies). Test convenience;
     *  never used for property binding (see {@code @ConstructorBinding} above). */
    public AppProperties(String dataDir,
                         int maxRetryCount,
                         int chunkSize,
                         int chunkOverlap,
                         int minChunkSize,
                         int searchTopK,
                         double searchSimilarityThreshold,
                         boolean searchMultiqueryEnabled,
                         int searchMultiqueryMinLength,
                         boolean searchHybridEnabled,
                         boolean searchRetryEscalate,
                         boolean searchRerankEnabled,
                         int searchCandidateMultiplier,
                         Integer sseTimeoutSeconds,
                         LlmConfig llm,
                         IndexingConfig indexing,
                         ChromaHttpConfig chroma,
                         ImageDescriptionProperties imageDescription,
                         EmbeddingConfig embedding,
                         RateLimitConfig rateLimit,
                         AuditConfig audit,
                         AuthConfig auth,
                         VectorStoreConfig vectorstore,
                         MemoryConfig memory,
                         SummaryConfig summary,
                         Integer searchTagCandidateMultiplier,
                         Integer sseIdleTimeoutSeconds,
                         Double searchRrfKeywordWeight,
                         Integer searchRrfK,
                         Boolean searchQueryEmbedCacheEnabled,
                         Integer searchQueryEmbedCacheMaxSize,
                         Integer searchQueryEmbedCacheTtlSeconds,
                         PptxShapeExtractionConfig pptxImage,
                         String mdCorrectionDefaultCodeLanguage,
                         DocxShapeExtractionConfig docxImage,
                         Boolean pptxRemoveDuplicateSlides,
                         Boolean pptxDropDividerSlides,
                         Boolean searchCuratedQaEnabled,
                         Double searchCuratedQaWeight,
                         Boolean pptxDropRedundantTitleSlides,
                         Boolean pptxDropEndingSlide,
                         Boolean chunkSplitGranular,
                         UploadConfig upload) {
        this(dataDir, maxRetryCount, chunkSize, chunkOverlap, minChunkSize, searchTopK, searchSimilarityThreshold,
                searchMultiqueryEnabled, searchMultiqueryMinLength, searchHybridEnabled, searchRetryEscalate,
                searchRerankEnabled, searchCandidateMultiplier, sseTimeoutSeconds, llm, indexing, chroma,
                imageDescription, embedding, rateLimit, audit, auth, vectorstore, memory, summary,
                searchTagCandidateMultiplier, sseIdleTimeoutSeconds, searchRrfKeywordWeight, searchRrfK,
                searchQueryEmbedCacheEnabled, searchQueryEmbedCacheMaxSize, searchQueryEmbedCacheTtlSeconds, pptxImage,
                mdCorrectionDefaultCodeLanguage, docxImage, pptxRemoveDuplicateSlides, pptxDropDividerSlides,
                searchCuratedQaEnabled, searchCuratedQaWeight, pptxDropRedundantTitleSlides, pptxDropEndingSlide,
                chunkSplitGranular, upload, null, null, null, null);
    }

    /** Back-compat form without {@code reranker} (the reranker stays off). Test convenience;
     *  never used for property binding (see {@code @ConstructorBinding} above). */
    public AppProperties(String dataDir,
                         int maxRetryCount,
                         int chunkSize,
                         int chunkOverlap,
                         int minChunkSize,
                         int searchTopK,
                         double searchSimilarityThreshold,
                         boolean searchMultiqueryEnabled,
                         int searchMultiqueryMinLength,
                         boolean searchHybridEnabled,
                         boolean searchRetryEscalate,
                         boolean searchRerankEnabled,
                         int searchCandidateMultiplier,
                         Integer sseTimeoutSeconds,
                         LlmConfig llm,
                         IndexingConfig indexing,
                         ChromaHttpConfig chroma,
                         ImageDescriptionProperties imageDescription,
                         EmbeddingConfig embedding,
                         RateLimitConfig rateLimit,
                         AuditConfig audit,
                         AuthConfig auth,
                         VectorStoreConfig vectorstore,
                         MemoryConfig memory,
                         SummaryConfig summary,
                         Integer searchTagCandidateMultiplier,
                         Integer sseIdleTimeoutSeconds,
                         Double searchRrfKeywordWeight,
                         Integer searchRrfK,
                         Boolean searchQueryEmbedCacheEnabled,
                         Integer searchQueryEmbedCacheMaxSize,
                         Integer searchQueryEmbedCacheTtlSeconds,
                         PptxShapeExtractionConfig pptxImage,
                         String mdCorrectionDefaultCodeLanguage,
                         DocxShapeExtractionConfig docxImage,
                         Boolean pptxRemoveDuplicateSlides,
                         Boolean pptxDropDividerSlides,
                         Boolean searchCuratedQaEnabled,
                         Double searchCuratedQaWeight,
                         Boolean pptxDropRedundantTitleSlides,
                         Boolean pptxDropEndingSlide,
                         Boolean chunkSplitGranular,
                         UploadConfig upload,
                         Double searchCuratedQaMinSimilarity) {
        this(dataDir, maxRetryCount, chunkSize, chunkOverlap, minChunkSize, searchTopK, searchSimilarityThreshold,
                searchMultiqueryEnabled, searchMultiqueryMinLength, searchHybridEnabled, searchRetryEscalate,
                searchRerankEnabled, searchCandidateMultiplier, sseTimeoutSeconds, llm, indexing, chroma,
                imageDescription, embedding, rateLimit, audit, auth, vectorstore, memory, summary,
                searchTagCandidateMultiplier, sseIdleTimeoutSeconds, searchRrfKeywordWeight, searchRrfK,
                searchQueryEmbedCacheEnabled, searchQueryEmbedCacheMaxSize, searchQueryEmbedCacheTtlSeconds, pptxImage,
                mdCorrectionDefaultCodeLanguage, docxImage, pptxRemoveDuplicateSlides, pptxDropDividerSlides,
                searchCuratedQaEnabled, searchCuratedQaWeight, pptxDropRedundantTitleSlides, pptxDropEndingSlide,
                chunkSplitGranular, upload, searchCuratedQaMinSimilarity, null, null, null);
    }

    /** Back-compat form without {@code searchRerankMinScore} / {@code searchMaxAttempts} (their shipped defaults
     *  apply). Test convenience; never used for property binding (see {@code @ConstructorBinding} above). */
    public AppProperties(String dataDir,
                         int maxRetryCount,
                         int chunkSize,
                         int chunkOverlap,
                         int minChunkSize,
                         int searchTopK,
                         double searchSimilarityThreshold,
                         boolean searchMultiqueryEnabled,
                         int searchMultiqueryMinLength,
                         boolean searchHybridEnabled,
                         boolean searchRetryEscalate,
                         boolean searchRerankEnabled,
                         int searchCandidateMultiplier,
                         Integer sseTimeoutSeconds,
                         LlmConfig llm,
                         IndexingConfig indexing,
                         ChromaHttpConfig chroma,
                         ImageDescriptionProperties imageDescription,
                         EmbeddingConfig embedding,
                         RateLimitConfig rateLimit,
                         AuditConfig audit,
                         AuthConfig auth,
                         VectorStoreConfig vectorstore,
                         MemoryConfig memory,
                         SummaryConfig summary,
                         Integer searchTagCandidateMultiplier,
                         Integer sseIdleTimeoutSeconds,
                         Double searchRrfKeywordWeight,
                         Integer searchRrfK,
                         Boolean searchQueryEmbedCacheEnabled,
                         Integer searchQueryEmbedCacheMaxSize,
                         Integer searchQueryEmbedCacheTtlSeconds,
                         PptxShapeExtractionConfig pptxImage,
                         String mdCorrectionDefaultCodeLanguage,
                         DocxShapeExtractionConfig docxImage,
                         Boolean pptxRemoveDuplicateSlides,
                         Boolean pptxDropDividerSlides,
                         Boolean searchCuratedQaEnabled,
                         Double searchCuratedQaWeight,
                         Boolean pptxDropRedundantTitleSlides,
                         Boolean pptxDropEndingSlide,
                         Boolean chunkSplitGranular,
                         UploadConfig upload,
                         Double searchCuratedQaMinSimilarity,
                         RerankerConfig reranker) {
        this(dataDir, maxRetryCount, chunkSize, chunkOverlap, minChunkSize, searchTopK, searchSimilarityThreshold,
                searchMultiqueryEnabled, searchMultiqueryMinLength, searchHybridEnabled, searchRetryEscalate,
                searchRerankEnabled, searchCandidateMultiplier, sseTimeoutSeconds, llm, indexing, chroma,
                imageDescription, embedding, rateLimit, audit, auth, vectorstore, memory, summary,
                searchTagCandidateMultiplier, sseIdleTimeoutSeconds, searchRrfKeywordWeight, searchRrfK,
                searchQueryEmbedCacheEnabled, searchQueryEmbedCacheMaxSize, searchQueryEmbedCacheTtlSeconds, pptxImage,
                mdCorrectionDefaultCodeLanguage, docxImage, pptxRemoveDuplicateSlides, pptxDropDividerSlides,
                searchCuratedQaEnabled, searchCuratedQaWeight, pptxDropRedundantTitleSlides, pptxDropEndingSlide,
                chunkSplitGranular, upload, searchCuratedQaMinSimilarity, reranker, null, null);
    }

    public record LlmConfig(
            List<ProviderConfig> providers,
            int circuitBreakerMinutes,
            int connectTimeoutSeconds,
            int readTimeoutSeconds,
            String defaultRoutingMode,
            int defaultProviderConcurrency,  // per-provider concurrency gate default (matches the server's --parallel), fallback when a provider omits its own `concurrency`
            int permitWaitTimeoutSeconds,    // max wait for a concurrency slot on the query path before failing fast with 429 (default 60s, well under the 600s read-timeout)
            Double temperature,              // general/RAG temperature (app.llm.temperature / LLM_TEMPERATURE), default 0.2, clamp [0,0.3] — HOT-editable, attached per call by every interactive gated caller (ClassifierService, AnswerService, RerankerService, QuestionCondenser); still baked into each provider's defaultOptions at bean creation too, as the fallback for framework-internal callers that build their own ChatClient around the injected model (e.g. RetrievalService's MultiQueryExpander) and so can't take a per-call override
            Double directTemperature,        // Direct(meta) answer temperature (app.llm.direct-temperature / DIRECT_LLM_TEMPERATURE), default 0.5, clamp [0,1.0] — HOT-editable (DirectAnswerService reads it per call, §6.18)
            Double indexingTemperature,      // indexing/background temperature (app.llm.indexing-temperature / LLM_INDEXING_TEMPERATURE), default 0.0, clamp [0,0.1] — HOT-editable, attached per call by every ungated executeWithTracking() caller (KeywordExtractor, MarkdownCorrectionService, TextToMarkdownService, VisionDescriptionService, ThreadMetaService, ConversationSummarizerService, CuratedQuestionSuggester) so a higher general/RAG temperature can never leak into extraction-style calls that need to stay deterministic
            Double creativeTemperature,      // C(응용) 모드 answer temperature (app.llm.creative-temperature / CREATIVE_LLM_TEMPERATURE), default 0.7, clamp [0,1.0] — HOT-editable (§6.24). Separate from `temperature` because that one is clamped to [0,0.3]: a document-faithful answer must not wobble under sampling, which also makes creative generation impossible on it. Read fresh per call by AnswerService on BOTH the blocking and the streaming path — miss the streaming branch (the temperature it hands AnswerStreamer) and only the chat UI stays cold
            Boolean creativeModeEnabled,     // C(응용) 모드를 채팅에서 고를 수 있는가 (app.llm.creative-mode-enabled / CREATIVE_MODE_ENABLED), default true — HOT-editable. 온도(creativeTemperature)가 "C를 어떻게 답하게 할까"라면 이쪽은 "C를 열어 둘까"다: 문서 밖 내용을 생성하는 유일한 모드라 배포처에 따라 아예 닫아 두는 것이 운영 정책일 수 있다. 끄면 채팅 입력창에서 C 버튼이 사라지고, 그래도 도착한 요청(REST·손으로 만든 폼)은 SettingsService.effectiveResponseMode() 가 N 으로 강등한다 — 과거 C 턴의 기록/배지는 그대로 남는다
            Integer maxTokens,               // LLM response cap (app.llm.max-tokens / LLM_MAX_TOKENS), default 12000, clamp [8,000, 64,000] — HOT-editable since §6.26 A6 (/settings, same range): the blocking-call cap, the conversation-history budget (×0.5), the MD-correction section size and the indexing output reservation all derive from it, so it is the loudest single knob for context pressure. Streaming chat answers stay uncapped by design (bounded by SSE timeouts). Each provider bean also bakes it in at creation as the fallback for framework-internal callers that cannot take a per-call override — those pick up a change only on restart
            Integer shrinkStep,              // 컨텍스트 초과 후 재시도할 때 한 번에 덜어낼 문서 수 (app.llm.shrink-step / LLM_SHRINK_STEP), 기본 1, clamp [1,10] — HOT-editable, AnswerService.withShrinkRetry() 가 매 호출 재조회. 절반씩 줄이던 것을 대체한다: 초과는 대개 아슬아슬하게 나므로 한두 개만 덜어내면 들어가는데, 반으로 자르면 그때마다 근거의 절반이 사라진다. 다만 문서 걸음 수의 상한(PromptLadder.MAX_DOC_MOVES, 검증은 AnswerService.MAX_EVAL_SHRINK_ATTEMPTS — 둘 다 5)은 그대로라, 이 값이 작을수록 도달 가능한 최대 축소폭도 작다
            Map<String, String> thinking     // PLAN §6.29 — 호출 지점별 생각 수준 (app.llm.thinking.<site-id> = off|low|medium|high). 키는 ThinkingSite.id(). 읽기는 thinkingLevel(site) 로만 — 줄이 없거나 값이 틀리면 그 사이트의 출하 기본값이다. 환경변수는 두지 않는다(사이트 수만큼 늘어나고, /settings 핫 편집이 같은 일을 한다)
    ) {
        /**
         * MANDATORY once this record has more than one constructor — see {@link AuthConfig}: without it Spring Boot
         * cannot tell which one to bind with, and the convenience form below would leave {@code thinking} empty no
         * matter what {@code app.llm.thinking.*} says.
         */
        @ConstructorBinding
        public LlmConfig {
        }

        /** Back-compat form without {@code thinking} (every site at its shipped default). Test convenience; never used
         *  for property binding (see {@code @ConstructorBinding} above). */
        public LlmConfig(List<ProviderConfig> providers, int circuitBreakerMinutes, int connectTimeoutSeconds,
                         int readTimeoutSeconds, String defaultRoutingMode, int defaultProviderConcurrency,
                         int permitWaitTimeoutSeconds, Double temperature, Double directTemperature,
                         Double indexingTemperature, Double creativeTemperature, Boolean creativeModeEnabled,
                         Integer maxTokens, Integer shrinkStep) {
            this(providers, circuitBreakerMinutes, connectTimeoutSeconds, readTimeoutSeconds, defaultRoutingMode,
                    defaultProviderConcurrency, permitWaitTimeoutSeconds, temperature, directTemperature,
                    indexingTemperature, creativeTemperature, creativeModeEnabled, maxTokens, shrinkStep,
                    Map.of());
        }

        /**
         * 배포의 기본 라우팅 모드({@code app.llm.default-routing-mode}). 비었거나 모르는 값이면 {@code COST_FIRST} — 모르는 값의
         * 경고는 기동 때 {@code LlmConfig} 가 한 번 남긴다. 이 설정은 여기서만 읽는다(대소문자·{@code -} 를 자리마다 다르게 받으면
         * 화면은 로컬 전용이라 하고 라우터는 아니라고 하게 된다).
         */
        public RoutingMode routingModeOrDefault() {
            return parseRoutingMode(defaultRoutingMode).orElse(RoutingMode.COST_FIRST);
        }

        /** 로컬 전용 배포인가 — 참이면 LOCAL 아닌 프로바이더는 등록되지 않고 라우터도 고르지 않는다. */
        public boolean localOnly() {
            return routingModeOrDefault() == RoutingMode.LOCAL_ONLY;
        }

        static Optional<RoutingMode> parseRoutingMode(String raw) {
            String v = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT).replace('-', '_');
            return Arrays.stream(RoutingMode.values()).filter(m -> m.name().equals(v)).findFirst();
        }

        /**
         * 이 호출 지점의 생각 수준 — 매 호출 다시 읽는다(핫). 출처 순서는 다른 핫 값과 같다: {@code /settings} 오버라이드
         * ({@link ThinkingSite#settingsKey()}, 5단계부터 쓰인다) → {@code app.llm.thinking.<id>} → 출하 기본값.
         *
         * <p>값이 넷 중 하나가 아니면 <b>출하 기본값으로 조용히 떨어진다</b> — 오타가 엉뚱한 동작이 아니라 출하 동작이
         * 되게 하는 것이다({@code app.auth.guest-identity} 선례). 경고는 기동 시 {@code ThinkingStartupReport} 가 한 번
         * 남긴다; 여기서 남기면 LLM 호출마다 찍힌다.
         */
        public ThinkingLevel thinkingLevel(ThinkingSite site) {
            Optional<ThinkingLevel> override = ThinkingLevel.parse(rawOverride(site.settingsKey()));
            if (override.isPresent()) return override.get();
            String configured = thinking == null ? null : thinking.get(site.id());
            return ThinkingLevel.parse(configured).orElse(site.shippedDefault());
        }
    }

    public record ProviderConfig(
            String name,
            String baseUrl,
            String apiKey,
            String model,
            String type,
            String role,
            int priority,
            Boolean stream,
            Integer concurrency, // this provider's own concurrency slots; null/<=0 falls back to LlmConfig.defaultProviderConcurrency
            Integer contextSize, // this provider's total context window in tokens (input + output). Unset = probed from the server at startup (ContextWindowProbe), and left unknown if that fails — never guessed. Operator-declared always wins, because a probe reads the server as it is *right now* and a model reloaded at a different size makes it stale
            Integer maxTokens,   // this provider's own blocking-call output cap; null/<=0 falls back to LlmConfig.maxTokens. Exists because context windows differ per model — a 8k local model and a 128k cloud model cannot share one ceiling. Enforced by MaxTokensCappingChatModel (baking it into the provider bean's defaultOptions is not enough: every blocking call site attaches its own maxTokens, which would override it)
            String thinkingDialect // PLAN §6.29 — 생각 수준을 이 서버에 어떤 필드로 말하는가 (auto|none|template-kwargs|template-kwargs-effort|openai-effort). 비었거나 모르는 값 = auto = 현행 규칙(LOCAL 이면 chat_template_kwargs, 아니면 아무것도 싣지 않음). 재기동 대상
    ) {
        /** MANDATORY once this record has more than one constructor — see {@link AuthConfig}. */
        @ConstructorBinding
        public ProviderConfig {
        }

        /** Back-compat form without {@code thinkingDialect} (= auto). Test convenience; never used for binding. */
        public ProviderConfig(String name, String baseUrl, String apiKey, String model, String type, String role,
                              int priority, Boolean stream, Integer concurrency, Integer contextSize, Integer maxTokens) {
            this(name, baseUrl, apiKey, model, type, role, priority, stream, concurrency, contextSize, maxTokens, null);
        }

        /**
         * 설정된 생각 제어 방식. 비었거나 모르는 값이면 {@code AUTO} — 모르는 값의 경고는 {@code LlmConfig} 가 기동 시
         * 프로바이더를 등록하면서 한 번 남긴다.
         */
        public ThinkingDialect thinkingDialectOrAuto() {
            return ThinkingDialect.parse(thinkingDialect).orElse(ThinkingDialect.AUTO);
        }

        /**
         * True when this provider will actually be registered as a live {@code LlmProvider} by
         * {@code LlmConfig.llmRouter()} (its G1+G2 gates) — a LOCAL-role provider is exempt from
         * needing an api-key (it defaults to the "no-key" placeholder), but every role, LOCAL
         * included, still needs a non-blank base-url. The single source of truth for "is this
         * provider usable", shared by the bean-registration filter and the /llm-usage status
         * badge — before this existed, /llm-usage only checked api-key and showed a LOCAL slot
         * (e.g. local-fast/local-2) as "정상" even with no base-url configured, since its api-key
         * always defaults to a non-blank "no-key" placeholder regardless of base-url.
         */
        public boolean isEnabled() {
            boolean hasKey     = apiKey != null && !apiKey.isBlank();
            boolean hasBaseUrl = baseUrl != null && !baseUrl.isBlank();
            return (hasKey || isLocal()) && hasBaseUrl;
        }

        /** 키만 바꾼 사본. */
        public ProviderConfig withApiKey(String key) {
            return new ProviderConfig(name, baseUrl, key, model, type, role, priority, stream, concurrency, contextSize, maxTokens, thinkingDialect);
        }

        /** LOCAL 역할인가 — 키 면제({@link #isEnabled()})와 컨텍스트 탐지 대상 판정에 함께 쓰인다. */
        public boolean isLocal() {
            return role != null && "LOCAL".equalsIgnoreCase(role.trim());
        }

        /**
         * 이 프로바이더가 요청할 출력 상한 — 자기 값이 있으면 그것, 없으면 전역값({@code concurrency} 와 같은 폴백 규약).
         * 프로바이더 빈의 상한({@code LlmConfig})과 생각 여유의 상한({@code ThinkingBudget})이 같은 규칙을 써야 해서
         * 설정 레코드 위에 둔다 — 양쪽이 따로 고르면 예산이 실제 상한과 갈라진다.
         */
        public int requestedMaxTokens(int globalMaxTokens) {
            return (maxTokens != null && maxTokens > 0) ? maxTokens : globalMaxTokens;
        }

        /**
         * {@code ContextWindowProbe} 와 G3 검증({@code /v1/models})에 넘길 루트 URL — 선언된
         * base-url 에서 뒤쪽 {@code /v1} 을 걷어낸 것이다(빌더가 내부에서 다시 붙이므로 두면
         * {@code /v1/v1} 이 된다). {@code baseUrl()} 자체는 {@code LlmProvider.baseUrl()} 과 curl
         * 로그가 그대로 쓰므로 건드리지 않는다.
         *
         * <p><b>기동 시 프로바이더 빈을 만드는 곳과 나중에 창을 다시 탐지하는 곳이 같은 규칙을
         * 써야 한다</b> — 양쪽에 문자열 자르기를 각각 두면 한쪽만 고쳐졌을 때 탐지가 조용히
         * 404 를 받고 "모름"으로 떨어진다. 그래서 파생 규칙을 설정 레코드 위에 둔다.
         */
        public String apiBase() {
            if (baseUrl == null) return null;
            if (baseUrl.endsWith("/v1/")) return baseUrl.substring(0, baseUrl.length() - 4);
            if (baseUrl.endsWith("/v1"))  return baseUrl.substring(0, baseUrl.length() - 3);
            return baseUrl;
        }

        /**
         * 운영자가 못 박은 창(토큰). 없으면 {@code null} = "탐지에 맡긴다".
         * 선언은 <b>항상</b> 탐지를 이긴다 — 탐지는 그 순간의 관측이고 선언은 의도다.
         */
        public Integer declaredContextSize() {
            return (contextSize != null && contextSize > 0) ? contextSize : null;
        }
    }

    public record IndexingConfig(
            int maxConcurrentFiles,
            int maxConcurrentLlmCalls,
            int keywordTimeoutSeconds,
            int keywordBatchSize   // §10.8.2 — chunks bundled into one keyword-extraction LLM call (1 = no batching)
    ) {}

    public record EmbeddingConfig(
            String baseUrl,
            String apiKey,
            String model,
            Integer dimensions,
            Integer connectTimeoutSeconds,
            Integer readTimeoutSeconds,
            Boolean usageFallbackEnabled,
            Integer maxChunkChars,          // hard ceiling per chunk to fit the embedding server batch; 0/null = disabled
            List<String> additionalBaseUrls, // §6.21 E1 — extra endpoints (same model), load-balanced with base-url
            Integer maxConcurrentBatches    // §6.21 E2 — parallel sub-batch embeds during indexing; 1/null = serial
    ) {}

    /**
     * 교차 인코더 리랭커 서버({@code llama-server --reranking}) 접속 설정 — AGENT_MCP_DESIGN §4.3. {@code baseUrl} 이 비면
     * 리랭커는 꺼진 것이고 검색은 지금과 똑같이 동작한다. 후보 수와 최종 컷은 여기 없다: {@code search-top-k} 하나에서 파생한다
     * ({@link AppProperties#effectiveRerankCandidates()} · {@link AppProperties#effectiveRerankTopK()}).
     */
    public record RerankerConfig(
            String baseUrl,                // app.reranker.base-url / RERANK_BASE_URLS — 비면 꺼짐. `,` 로 여럿(A,B,C — 권장, `;` 도 받는다). 뒤의 /v1 은 있어도 없어도 된다
            String model,                  // app.reranker.model / RERANK_MODEL — 요청 본문의 model, 기본 bge-reranker-v2-m3
            Integer connectTimeoutSeconds, // app.reranker.connect-timeout-seconds, 기본 5
            Integer timeoutSeconds,        // app.reranker.timeout-seconds — 읽기 타임아웃(= 한 호출의 상한), 기본 15
            Integer maxConcurrent,         // app.reranker.max-concurrent — 동시에 서버로 나가는 호출 수, 기본 2
            String apiKey                  // app.reranker.api-key / RERANK_API_KEY — 선택. 있으면 Authorization: Bearer 로 싣는다(llama-server --api-key 등). 임베딩의 app.embedding.api-key 와 같은 역할
    ) {
        public static final String DEFAULT_MODEL = "bge-reranker-v2-m3";

        /** 바인딩에 쓰는 정식 생성자 — 생성자가 둘이라 스프링이 고르지 못한다. */
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public RerankerConfig {
        }

        /** API 키를 모르는 호출부(테스트)를 위한 축약 — 키 없이 부른다. */
        public RerankerConfig(String baseUrl, String model, Integer connectTimeoutSeconds, Integer timeoutSeconds,
                              Integer maxConcurrent) {
            this(baseUrl, model, connectTimeoutSeconds, timeoutSeconds, maxConcurrent, null);
        }
    }

    public record ChromaHttpConfig(
            int connectTimeoutSeconds,
            int readTimeoutSeconds
    ) {}

    public record RateLimitConfig(
            boolean enabled,
            int chatPerMinute,
            int uploadPerMinute,
            int syncPerMinute,
            int imagePerMinute,
            int defaultPerMinute,
            Integer mcpPerMinute        // MCP 엔드포인트(/api/v1/mcp) 전용 버킷. 미설정/0 이하면 60 — chat 한도를 우회하지 않게 default 버킷에 넣지 않는다
    ) {
        /** 바인딩에 쓰는 정식 생성자 — 생성자가 둘이라 스프링이 고르지 못한다. */
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public RateLimitConfig {
        }

        /** MCP 한도를 모르는 호출부(테스트)를 위한 축약 — 기본값이 적용된다. */
        public RateLimitConfig(boolean enabled, int chatPerMinute, int uploadPerMinute, int syncPerMinute,
                               int imagePerMinute, int defaultPerMinute) {
            this(enabled, chatPerMinute, uploadPerMinute, syncPerMinute, imagePerMinute, defaultPerMinute, null);
        }

        public static final int DEFAULT_MCP_PER_MINUTE = 60;

        public int mcpLimit() {
            return (mcpPerMinute == null || mcpPerMinute <= 0) ? DEFAULT_MCP_PER_MINUTE : mcpPerMinute;
        }
    }

    public record AuditConfig(
            boolean enabled,
            String maxFileSize,      // e.g. "10MB"  — Logback SizeAndTimeBasedRollingPolicy
            int maxHistoryDays,      // 보관 일수, 이 일수가 지난 파일 자동 삭제
            String totalSizeCap      // audit 디렉터리 전체 상한, e.g. "100MB"
    ) {}

    /**
     * §6.15 — 전역 저장 상한. 저장소가 사용자별로 갈라져 있지 않으므로({@code DocRegistry.SHARED})
     * 쿼터 축도 "사용자별 누적"이 아니라 배포 전체의 디스크 총량이다.
     *
     * <p>{@code DataSize} 로 받는 이유는 상한이 GB 단위여서다 — {@code 20GB} 로 쓸 수 있고, 단위
     * 없는 숫자는 바이트로 읽힌다({@code 0} = 무제한, 기본값). {@code int} 바이트 수로는 2GB 를
     * 넘길 수도 없다.
     */
    public record UploadConfig(
            DataSize maxTotalSize,       // 문서 저장 사용량 총 상한 (app.upload.max-total-size / UPLOAD_MAX_TOTAL_SIZE). 0/미설정 = 무제한
            Integer backupRetentionDays, // documents/backup/ 보관 일수 (app.upload.backup-retention-days / BACKUP_RETENTION_DAYS). 0/음수 = 기간 제한 없음
            DataSize backupMaxSize       // documents/backup/ 총 용량 상한 (app.upload.backup-max-size / BACKUP_MAX_SIZE). 초과 시 오래된 것부터 삭제. 0 = 무제한
    ) {
        /** 미설정 시 보관 일수. 삭제 취소를 뒤늦게 알아차리는 데 걸릴 만한 시간을 넉넉히 잡은 값. */
        public static final int DEFAULT_BACKUP_RETENTION_DAYS = 30;

        /** 미설정 시 백업 총 용량 상한. */
        public static final long DEFAULT_BACKUP_MAX_BYTES = 2L * 1024 * 1024 * 1024;

        /** 상한(바이트). {@code <= 0} 이면 무제한이라는 뜻이고, 호출부는 그때 아무것도 검사하지 않는다. */
        public long maxTotalBytes() {
            return maxTotalSize == null ? 0L : maxTotalSize.toBytes();
        }

        /** 상한이 실제로 걸려 있는지 — {@code maxTotalBytes() > 0}. 기본 배포는 false 라 회귀가 0이다. */
        public boolean hasLimit() {
            return maxTotalBytes() > 0L;
        }

        /** 백업 보관 일수. {@code <= 0} = 기간으로는 지우지 않음(다른 두 규칙은 그대로 적용된다). */
        public int backupRetentionDaysOrZero() {
            return backupRetentionDays == null ? 0 : Math.max(0, backupRetentionDays);
        }

        /** 백업 총 용량 상한(바이트). {@code <= 0} = 용량으로는 지우지 않음. */
        public long backupMaxBytes() {
            return backupMaxSize == null ? 0L : Math.max(0L, backupMaxSize.toBytes());
        }
    }

    public record AuthConfig(
            boolean enabled,         // false → no-auth mode (guest/admin auto-login)
            boolean managementOnly,  // §6.17 B안 — only meaningful when enabled=false; authSafe() normalizes
                                     // this to false whenever enabled=true, so it's the only place that rule
                                     // needs to be known. true → /admin/** + document-write UI require a real
                                     // login (NoAuthAutoLoginFilter/SecurityConfig), everything else stays
                                     // guest-auto-authenticated exactly like plain no-auth mode.
            String guestIdentity     // How no-auth mode separates visitors from each other — see GuestIdentity.
                                     // Only meaningful when enabled=false (GuestIdentityResolver, which reads
                                     // it, is @ConditionalOnProperty on the same flag). authSafe() normalizes
                                     // null/blank/unknown to GuestIdentity.SHARED (= the pre-existing single
                                     // shared guest), so a config typo degrades to old behavior, never to a
                                     // half-applied split.
    ) {
        /**
         * MANDATORY once this record has more than one constructor: without it Spring Boot cannot tell
         * which one to bind with and silently picks the 2-arg convenience form below, leaving
         * {@code guestIdentity} at its default no matter what {@code app.auth.guest-identity} says —
         * a failure that looks exactly like a valid {@code shared} configuration.
         */
        @ConstructorBinding
        public AuthConfig {
        }

        /** Back-compat 2-arg form — defaults to the single shared guest identity. Test convenience;
         *  never used for property binding (see {@code @ConstructorBinding} above). */
        public AuthConfig(boolean enabled, boolean managementOnly) {
            this(enabled, managementOnly, GuestIdentity.SHARED);
        }
    }

    /**
     * Valid {@code app.auth.guest-identity} values — how no-auth mode decides which visitor a request
     * belongs to. The resulting id lands in {@code ThreadContext.userId()}, which every repository is
     * already keyed by ({@code thread_meta}, {@code conversation_turns}, {@code curated_qa}), so chat
     * personalization needs no storage change. Document storage stays shared ({@code DocRegistry.SHARED}).
     */
    public static final class GuestIdentity {
        /** One fixed guest for everyone — also what an unknown or blank value falls back to. */
        public static final String SHARED = "shared";
        /** Derive from the client IP alone. No cookie needed, but NAT collapses visitors and a DHCP
         *  lease change orphans history. Requires {@code app.trust-forwarded-for} to be set correctly. */
        public static final String IP = "ip";
        /** Derive from a long-lived signed cookie alone. Accurate regardless of IP, but a visitor who
         *  blocks or clears cookies gets a brand-new identity every time. */
        public static final String COOKIE = "cookie";
        /** Cookie when present, otherwise derive from IP and persist that as the cookie. Survives both
         *  an IP change (cookie wins) and a cookie wipe (same IP re-derives the same id). The shipped default. */
        public static final String HYBRID = "hybrid";

        static final java.util.Set<String> ALL = java.util.Set.of(SHARED, IP, COOKIE, HYBRID);

        private GuestIdentity() {}
    }

    /** 벡터 스토어 백엔드 선택. {@code type}: chroma (기본값) | sqlite-vec. */
    public record VectorStoreConfig(String type) {}

    /** 대화 기록 조회(폴백 경로) 튜닝. {@code fetchLimitTurns}: 문자 예산 적용 전 조회할 최근 turn 상한. */
    public record MemoryConfig(Integer fetchLimitTurns) {}

    /**
     * 대화 요약 캐시(§6.9/§6.10 {@code ConversationSummarizerService}) 튜닝.
     * 모두 미설정 시 아래 {@link #summarySafe()} 기본값(기존 하드코딩과 동일)으로 동작한다.
     */
    public record SummaryConfig(
            Integer maxCachedThreads,     // LRU 캐시가 유지하는 최대 thread 수
            Integer maxSummaryChars,      // 요약 문자열 상한 (초과 시 잘림)
            Integer recentRawTurns,       // 요약 뒤에 원문 그대로 덧붙일 최근 turn 수
            Integer precomputeTtlSeconds  // 동일 thread 재-precompute 억제 창(초)
    ) {}

    /**
     * PPTX 그리기 도구 도형(그룹/커넥터/텍스트 없는 자유형 도형) 래스터라이즈 튜닝 —
     * {@link com.example.ragagent.service.PptxImageExtractor} 참고.
     */
    public record PptxShapeExtractionConfig(
            Double minShapeDimensionPt,       // 가로/세로 중 큰 쪽이 이 값 미만이면 아이콘/구분선으로 보고 제외 (기본 30)
            Double clusterProximityPaddingPt, // 클러스터링 근접 판정 시 바운딩박스에 적용할 바깥쪽 패딩 (기본 2)
            Boolean mergeAnnotatedPictures,   // true(기본): 사진 위/근처에 겹친 시드 도형을 사진과 하나로 합성(앵커 기반, rasterizeShapes와 독립) / false: 사진은 항상 원본 그대로 추출
            Boolean rasterizeShapes           // 느슨한(아무 앵커에도 안 겹친) 도형끼리의 근접 클러스터링 — true: 겹친 도형을 다이어그램 한 장으로 병합(구 기본 동작) / false(기본): 클러스터링 안 함(느슨한 단일 도형은 이미지로 안 뽑음). 그룹/SmartArt/표+도형 합성은 이 값과 무관하게 항상 유지
    ) {}

    /**
     * DOCX 레거시 VML 도형(v:rect/v:oval/v:roundrect/v:line) + 사진 합성 튜닝 —
     * {@link com.example.ragagent.service.DocxAnnotationShapeMerger} 참고. PPTX와 달리 POI의
     * WordprocessingML 모델에는 도형 좌표·렌더러가 없어 진짜 기하학적 겹침 판정이 불가능하므로,
     * "같은 문단에 사진과 도형이 함께 있으면 합성" 근사 방식만 지원한다.
     */
    public record DocxShapeExtractionConfig(
            Boolean mergeAnnotatedShapes // [실험적] true: 같은 문단의 VML 도형을 사진과 합성(합성 위치가 실제 문서와 어긋날 수 있음) / false(기본): 항상 원본 사진만 추출
    ) {}

    public record ImageDescriptionProperties(
            boolean enabled,
            boolean ocrEnabled,
            String tessdataPath,
            boolean docxEmfConvert,
            boolean docxWmfConvert
    ) {}

    public ImageDescriptionProperties imageDescriptionSafe() {
        if (imageDescription == null)
            return new ImageDescriptionProperties(false, false, null, false, false);
        return imageDescription;
    }

    // ── Runtime settings-override layer ───────────────────────────────────────
    //
    // A hot-editable value's xxxSafe() accessor consults this source FIRST (override → else the
    // bound property default), so a change saved on the /settings page reaches the next search
    // without a restart. AppProperties is an immutable @ConfigurationProperties record — it cannot
    // take the store as a constructor arg (Spring binds it) nor hold a non-component instance field,
    // so the source is a process-wide static bound by SettingsService at startup. When unbound
    // (null — unit tests, or before SettingsService initializes) every accessor behaves exactly as
    // before: the override lookup is a no-op. Only the keys in SettingsKeys are ever looked up here.

    /** Supplies a raw override string for a settings key (see {@link SettingsKeys}), or null when unset. */
    public interface OverrideSource {
        String get(String key);
    }

    private static volatile OverrideSource overrideSource;

    /** Bound once by {@code SettingsService} at startup; replaces any previously bound source. */
    public static void bindOverrides(OverrideSource source) {
        overrideSource = source;
    }

    /** Clears the bound source (used on shutdown and to isolate tests). */
    public static void unbindOverrides() {
        overrideSource = null;
    }

    // ── Provider overlay (ProviderCatalog) ────────────────────────────────────
    //
    // /settings 의 LLM 라우팅 표에서 고친 프로바이더(주소·모델·type·role·우선순위·추가·삭제)는 위의 OverrideSource 와 따로
    // 얹힌다. 그쪽은 값 하나를 매 호출 다시 읽어 핫으로 바뀌지만, 프로바이더 목록은 기동 때 라우터가 한 번 만들어 쥐므로
    // 실행 중에 바뀌면 라우터와 나머지 소비자(설정 화면·ThinkingBudget·미리보기·사용량 화면)가 서로 다른 목록을 보게 된다.
    // 그래서 ProviderCatalog 가 기동 때 한 번 계산한 목록을 여기 묶고, llmSafe().providers() 가 그 굳은 목록을 돌려준다 —
    // 모두가 "지금 돌고 있는 목록"을 본다. 묶이지 않았으면(단위 테스트) properties 목록 그대로다.

    private static volatile UnaryOperator<List<ProviderConfig>> providerOverlay;

    /** {@code ProviderCatalog} 가 기동 때 한 번 묶는다 — {@code LlmConfig} 가 라우터를 만들기 전이다(그 빈이 catalog 에 의존한다). */
    public static void bindProviderOverlay(UnaryOperator<List<ProviderConfig>> overlay) {
        providerOverlay = overlay;
    }

    /** 종료 시와 테스트 격리용. */
    public static void unbindProviderOverlay() {
        providerOverlay = null;
    }

    private static List<ProviderConfig> overlaid(List<ProviderConfig> fromProperties) {
        UnaryOperator<List<ProviderConfig>> o = providerOverlay;
        return o == null ? fromProperties : o.apply(fromProperties);
    }

    private static String rawOverride(String key) {
        OverrideSource s = overrideSource;
        if (s == null) return null;
        String v = s.get(key);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static Double overrideDouble(String key) {
        String v = rawOverride(key);
        if (v == null) return null;
        try { return Double.parseDouble(v); } catch (NumberFormatException e) { return null; }
    }

    private static Integer overrideInt(String key) {
        String v = rawOverride(key);
        if (v == null) return null;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
    }

    /**
     * {@code AppProperties} 밖에서 {@code @Value} 로 받는 값의 핫 오버라이드 — {@code DatabaseBackupService} 의
     * {@code app.backup.enabled}·{@code keep} 처럼 이 레코드에 필드가 없는 값이 쓴다. 오버라이드가 없거나 읽을 수 없으면 {@code fallback}.
     */
    public static boolean hotBool(String key, boolean fallback) {
        Boolean o = overrideBool(key);
        return o != null ? o : fallback;
    }

    /** 크기 오버라이드({@code 20GB}) — 없거나 읽을 수 없으면 {@code null}. */
    private static DataSize overrideSize(String key) {
        String v = rawOverride(key);
        if (v == null) return null;
        try { return DataSize.parse(v); } catch (IllegalArgumentException | ArithmeticException e) { return null; }
    }

    /** @see #hotBool(String, boolean) */
    public static int hotInt(String key, int fallback) {
        Integer o = overrideInt(key);
        return o != null ? o : fallback;
    }

    /** @see #hotBool(String, boolean) — 선택형({@code CHOICE}) 값. 오버라이드가 없으면 {@code fallback}. */
    public static String hotString(String key, String fallback) {
        String o = rawOverride(key);
        return o != null ? o : fallback;
    }

    private static Boolean overrideBool(String key) {
        String v = rawOverride(key);
        if (v == null) return null;
        if (v.equalsIgnoreCase("true"))  return Boolean.TRUE;
        if (v.equalsIgnoreCase("false")) return Boolean.FALSE;
        return null;
    }

    /**
     * Similarity threshold for vector search, clamped to [0,1]. Defaults to <b>0.3</b> — a floor
     * low enough that a genuinely relevant chunk never trips it, high enough to drop the tail the
     * vector store returns simply because {@code topK} asked for that many rows.
     *
     * <p>It applies inside the {@code VectorStoreProvider}, so it prunes the <b>vector axis only</b>
     * — the BM25 axis is unfiltered. Raising this therefore also raises the keyword axis's relative
     * share of the fused ranking, which is why it and {@code search-rrf-keyword-weight} should not
     * be raised in the same step. The curated axes are vector searches too, so they are pruned by
     * the same floor.
     *
     * <p>{@code 0.0} = accept all (the previous default, and Spring AI's).
     */
    public double searchSimilarityThresholdSafe() {
        Double o = overrideDouble(SettingsKeys.SEARCH_SIMILARITY_THRESHOLD);
        double base = (o != null) ? o : searchSimilarityThreshold;
        if (base <= 0.0) return 0.0;
        return Math.min(base, 1.0);
    }

    /** Query length (chars) at/above which multi-query expansion runs. Clamped to >= 0 (0 = no length gate). */
    public int searchMultiqueryMinLengthSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_MULTIQUERY_MIN_LENGTH);
        return Math.max(0, o != null ? o : searchMultiqueryMinLength);
    }

    /**
     * Retry-escalation toggle for candidate expansion on retry (hot-editable via /settings). Plain boolean
     * with an override hook — no clamping, so the accessor exists purely to route through the
     * override layer. {@code searchRetryEscalate()} raw getter must not be called elsewhere
     * (AppPropertiesSafeAccessorTest enforces this).
     */
    public boolean searchRetryEscalateSafe() {
        Boolean o = overrideBool(SettingsKeys.SEARCH_RETRY_ESCALATE);
        return o != null ? o : searchRetryEscalate;
    }

    /** Chunk size (chars) used at indexing time. Hot-editable — {@code DocumentIndexer} re-reads it
     *  per index, so an override applies on the next indexing / ↺ re-index. Clamped to a sane floor. */
    public int chunkSizeSafe() {
        Integer o = overrideInt(SettingsKeys.CHUNK_SIZE);
        int v = (o != null) ? o : chunkSize;
        return v > 0 ? v : 800;
    }

    /**
     * Chunk overlap (chars). Hot-editable at indexing time, same lifecycle as {@link #chunkSizeSafe()}.
     * 청크 크기의 절반을 넘지 못한다 — 크기에 가까워지면 창이 한 글자씩만 나아가 문서 하나가 수천 청크가 된다.
     */
    public int chunkOverlapSafe() {
        Integer o = overrideInt(SettingsKeys.CHUNK_OVERLAP);
        int v = (o != null) ? o : chunkOverlap;
        return Math.clamp(v, 0, chunkSizeSafe() / 2);
    }

    /**
     * Chunk-splitting strategy. {@code false} (default, and the value used when unset) keeps the
     * size-driven merge that bundles short chapters together; {@code true} selects 최대 분할 —
     * split at every heading, ignore {@code min-chunk-size}, fold only heading+≤2-sentence lead-ins
     * into the chapters below them (see {@code ChunkSplitter#splitChapterGranular}).
     *
     * <p>Hot-editable: read per index call, so flipping it in {@code /settings} and running ↺
     * re-index re-chunks that document under the other strategy without a restart. Documents indexed
     * before the flip keep their existing chunks until they are re-indexed — the two strategies can
     * coexist in one collection.
     */
    public boolean chunkSplitGranularSafe() {
        Boolean o = overrideBool(SettingsKeys.CHUNK_SPLIT_GRANULAR);
        if (o != null) return o;
        return chunkSplitGranular != null && chunkSplitGranular;
    }

    /** Minimum chunk size (chars); {@code <= 0} falls back to the (override-aware) overlap. Hot-editable. */
    public int minChunkSizeSafe() {
        Integer o = overrideInt(SettingsKeys.MIN_CHUNK_SIZE);
        int v = (o != null) ? o : minChunkSize;
        if (v > 0) return v;
        return Math.max(1, chunkOverlapSafe());
    }

    /** Search top-K (final result count / candidate base). Hot-editable — {@code RetrievalService}
     *  re-reads it per search. Clamped to {@code >= 1}. */
    public int searchTopKSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_TOP_K);
        int v = (o != null) ? o : searchTopK;
        // 프로퍼티가 비었을 때의 폴백 — application.properties 의 기본값과 같은 수여야 한다.
        return v > 0 ? v : 10;
    }

    /** Multi-query expansion on/off. Hot-editable — {@code RetrievalService.shouldExpand()} re-reads it per search. */
    public boolean searchMultiqueryEnabledSafe() {
        Boolean o = overrideBool(SettingsKeys.SEARCH_MULTIQUERY_ENABLED);
        return o != null ? o : searchMultiqueryEnabled;
    }

    /** Hybrid (BM25 keyword axis) search on/off. Hot-editable — {@code RetrievalService} re-reads it per search. */
    public boolean searchHybridEnabledSafe() {
        Boolean o = overrideBool(SettingsKeys.SEARCH_HYBRID_ENABLED);
        return o != null ? o : searchHybridEnabled;
    }

    /** Candidate pool multiplier for reranking. Clamped to >= 1 to avoid empty pools. */
    public int searchCandidateMultiplierSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_CANDIDATE_MULTIPLIER);
        return Math.max(1, o != null ? o : searchCandidateMultiplier);
    }

    /** Candidate-expansion multiplier applied when tags are selected. Defaults to 2. */
    public int searchTagCandidateMultiplierSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_TAG_CANDIDATE_MULTIPLIER);
        Integer effective = (o != null) ? o : searchTagCandidateMultiplier;
        return (effective == null || effective < 1) ? 2 : effective;
    }

    /** Weighted RRF — keyword (BM25) axis weight ({@code app.search-rrf-keyword-weight}, shipped at
     *  0.5). The 1.0 below is only the fallback for a missing/non-positive value — at that weight the
     *  axis would be at parity with the group-normalized vector axes. */
    public double searchRrfKeywordWeightSafe() {
        Double o = overrideDouble(SettingsKeys.SEARCH_RRF_KEYWORD_WEIGHT);
        Double effective = (o != null) ? o : searchRrfKeywordWeight;
        return (effective != null && effective > 0) ? effective : 1.0;
    }

    /** Weighted RRF — rank-fusion constant k. Defaults to 60 (the original RRF paper's value). */
    public int searchRrfKSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_RRF_K);
        Integer effective = (o != null) ? o : searchRrfK;
        return (effective != null && effective > 0) ? effective : 60;
    }

    /** §10.10 — curated-Q&A RRF axis on/off. Hot-editable. Defaults to enabled. */
    public boolean searchCuratedQaEnabledSafe() {
        Boolean o = overrideBool(SettingsKeys.SEARCH_CURATED_QA_ENABLED);
        Boolean effective = (o != null) ? o : searchCuratedQaEnabled;
        return effective == null || effective;
    }

    /** §10.10 — curated-Q&A RRF axis weight. Defaults to <b>1.0</b>: parity with the
     *  group-normalized vector axes, so this axis competes on rank rather than on a bonus.
     *  It used to sit above 1.0, which surfaced loosely-related curated entries — the axis holds
     *  few candidates, so almost anything in it ranks high on its own axis, and a bonus on top of
     *  that reads as "boost whatever exists here". Hot-editable. */
    public double searchCuratedQaWeightSafe() {
        Double o = overrideDouble(SettingsKeys.SEARCH_CURATED_QA_WEIGHT);
        Double effective = (o != null) ? o : searchCuratedQaWeight;
        return (effective != null && effective > 0) ? effective : 1.0;
    }

    /** 출하 기본값 — application.properties 의 {@code app.search-curated-qa-min-similarity} 와 같아야 한다. */
    public static final double DEFAULT_CURATED_QA_MIN_SIMILARITY = 0.5;

    /**
     * 큐레이션 축 벡터 절반의 최소 유사도(코사인). 문서 축의 {@link #searchSimilarityThresholdSafe()} 는 벡터 저장소 안에서
     * 이미 걸리고, 이 값은 그 위에 한 번 더 건다 — 큐레이션 풀은 작아서(실제 배포 1건) 문턱만 넘으면 그 축의 1위가 되고, RRF 는
     * 순위만 보므로 1위는 상위 문서와 비슷한 점수를 받는다. bge-m3 에서는 무관한 한국어 질문도 0.35~0.44 를 낸다
     * (SEARCH_EVALUATION §3.7). 0 이면 문서 임계값만 걸린다. [0, 1] 로 자른다. 핫에디터블.
     */
    public double searchCuratedQaMinSimilaritySafe() {
        Double o = overrideDouble(SettingsKeys.SEARCH_CURATED_QA_MIN_SIMILARITY);
        Double v = (o != null) ? o : searchCuratedQaMinSimilarity;
        if (v == null) return DEFAULT_CURATED_QA_MIN_SIMILARITY;
        return Math.max(0.0, Math.min(1.0, v));
    }

    /** Query embedding cache on/off. Defaults to enabled. */
    public boolean searchQueryEmbedCacheEnabledSafe() {
        return searchQueryEmbedCacheEnabled == null || searchQueryEmbedCacheEnabled;
    }

    /** PPTX duplicate/table-of-contents slide removal on/off. Defaults to enabled. */
    public boolean pptxRemoveDuplicateSlidesSafe() {
        Boolean o = overrideBool(SettingsKeys.PPTX_REMOVE_DUPLICATE_SLIDES);
        if (o != null) return o;
        return pptxRemoveDuplicateSlides == null || pptxRemoveDuplicateSlides;
    }

    /** PPTX section-divider (title-only, no body/image) slide removal on/off. Defaults to enabled. */
    public boolean pptxDropDividerSlidesSafe() {
        Boolean o = overrideBool(SettingsKeys.PPTX_DROP_DIVIDER_SLIDES);
        if (o != null) return o;
        return pptxDropDividerSlides == null || pptxDropDividerSlides;
    }

    /** PPTX redundant "preview title" slide removal (title-only slide whose text also appears on
     *  the immediately following slide) on/off. Defaults to enabled. */
    public boolean pptxDropRedundantTitleSlidesSafe() {
        Boolean o = overrideBool(SettingsKeys.PPTX_DROP_REDUNDANT_TITLE_SLIDES);
        if (o != null) return o;
        return pptxDropRedundantTitleSlides == null || pptxDropRedundantTitleSlides;
    }

    /** PPTX last-slide "ending marker" (끝/END/The End) removal on/off. Defaults to enabled. */
    public boolean pptxDropEndingSlideSafe() {
        Boolean o = overrideBool(SettingsKeys.PPTX_DROP_ENDING_SLIDE);
        if (o != null) return o;
        return pptxDropEndingSlide == null || pptxDropEndingSlide;
    }

    /** Query embedding cache max entries. Defaults to 500. */
    public int searchQueryEmbedCacheMaxSizeSafe() {
        return (searchQueryEmbedCacheMaxSize != null && searchQueryEmbedCacheMaxSize > 0)
                ? searchQueryEmbedCacheMaxSize : 500;
    }

    /** Query embedding cache TTL (seconds, write-based expiry). Defaults to 600 (10 min). */
    public int searchQueryEmbedCacheTtlSecondsSafe() {
        return (searchQueryEmbedCacheTtlSeconds != null && searchQueryEmbedCacheTtlSeconds > 0)
                ? searchQueryEmbedCacheTtlSeconds : 600;
    }

    /**
     * Absolute hard ceiling for an SSE connection, regardless of activity — a backstop against
     * a pathological case (e.g. a generation that never stops producing tokens). The idle
     * timeout ({@link #sseIdleTimeoutMs()}) is what actually bounds a stuck-but-otherwise-healthy
     * long response, so this can stay generous. Hot-editable: read when a stream opens, so an
     * override applies to the next stream.
     */
    public long sseTimeoutMs() {
        Integer o = overrideInt(SettingsKeys.SSE_TIMEOUT);
        if (o != null && o > 0) return o * 1000L;
        return (sseTimeoutSeconds != null && sseTimeoutSeconds > 0)
                ? sseTimeoutSeconds * 1000L : 3_600_000L;
    }

    /**
     * Max time with no forward-progress signal (node transition, token, or sources-ready event)
     * from the agent graph before the SSE stream is considered stuck and aborted. Resets on
     * every signal, so a slow-but-actively-generating local LLM response is never cut off.
     * Hot-editable: read once per turn, so an override applies to the next question.
     */
    public long sseIdleTimeoutMs() {
        Integer o = overrideInt(SettingsKeys.SSE_IDLE_TIMEOUT);
        if (o != null && o > 0) return o * 1000L;
        return (sseIdleTimeoutSeconds != null && sseIdleTimeoutSeconds > 0)
                ? sseIdleTimeoutSeconds * 1000L : 120_000L;
    }

    public IndexingConfig indexingSafe() {
        // max-concurrent-files and max-concurrent-llm-calls are hot-editable (fold the overrides in
        // here — every consumer reads them fresh per operation: DocumentIndexer's keyword gate,
        // MarkdownCorrectionService.correct(), TextToMarkdownService.convert() and
        // LazyVisionService — so the next indexing sees a /settings change without a restart). None
        // of them may cache these in a field.
        // keyword timeout/batch are hot too — KeywordExtractor reads props.indexingSafe() per call.
        // Fallbacks mirror the application.properties defaults (FILES=1, LLM=3) so a missing/zero
        // config lands on the same conservative peak (FILES × LLM) the shipped config does — they
        // used to drift (4/8), silently tripling the peak whenever the config block was absent.
        Integer filesOverride = overrideInt(SettingsKeys.INDEXING_MAX_CONCURRENT_FILES);
        Integer llmOverride   = overrideInt(SettingsKeys.INDEXING_MAX_CONCURRENT_LLM);
        Integer timeoutOverride = overrideInt(SettingsKeys.INDEXING_KEYWORD_TIMEOUT);
        Integer batchOverride   = overrideInt(SettingsKeys.INDEXING_KEYWORD_BATCH_SIZE);
        if (indexing == null) {
            int f = (filesOverride != null && filesOverride > 0) ? filesOverride : 1;
            int l = (llmOverride != null && llmOverride > 0) ? llmOverride : 3;
            int t = (timeoutOverride != null && timeoutOverride > 0) ? timeoutOverride : 30;
            int b = (batchOverride != null && batchOverride > 0) ? batchOverride : 2;
            return new IndexingConfig(f, l, t, b);
        }
        int files   = (filesOverride != null && filesOverride > 0) ? filesOverride
                    : (indexing.maxConcurrentFiles() > 0 ? indexing.maxConcurrentFiles() : 1);
        int llm     = (llmOverride != null && llmOverride > 0) ? llmOverride
                    : (indexing.maxConcurrentLlmCalls() > 0 ? indexing.maxConcurrentLlmCalls() : 3);
        int timeout = (timeoutOverride != null && timeoutOverride > 0) ? timeoutOverride
                    : (indexing.keywordTimeoutSeconds() > 0 ? indexing.keywordTimeoutSeconds() : 30);
        int batch   = (batchOverride != null && batchOverride > 0) ? batchOverride
                    : (indexing.keywordBatchSize() > 0 ? indexing.keywordBatchSize() : 2);
        return new IndexingConfig(files, llm, timeout, batch);
    }

    public ChromaHttpConfig chromaSafe() {
        if (chroma == null) return new ChromaHttpConfig(5, 60);
        int connect = chroma.connectTimeoutSeconds() > 0 ? chroma.connectTimeoutSeconds() : 5;
        int read = chroma.readTimeoutSeconds() > 0 ? chroma.readTimeoutSeconds() : 60;
        return new ChromaHttpConfig(connect, read);
    }

    public EmbeddingConfig embeddingSafe() {
        // max-chunk-chars / max-concurrent-batches are hot (/settings 인덱싱 그룹) — DocumentIndexer and both
        // VectorStoreProviders read embeddingSafe() per indexing call. The connection fields are not.
        Integer maxCharsOverride = overrideInt(SettingsKeys.EMBEDDING_MAX_CHUNK_CHARS);
        Integer batchesOverride  = overrideInt(SettingsKeys.EMBEDDING_MAX_CONCURRENT_BATCHES);
        if (embedding == null) return new EmbeddingConfig(null, null, null, null, 10, 120, true,
                maxCharsOverride != null && maxCharsOverride > 0 ? maxCharsOverride : 0, List.of(),
                batchesOverride != null && batchesOverride > 1 ? batchesOverride : 1);
        int connect = (embedding.connectTimeoutSeconds() != null && embedding.connectTimeoutSeconds() > 0)
                ? embedding.connectTimeoutSeconds() : 10;
        int read = (embedding.readTimeoutSeconds() != null && embedding.readTimeoutSeconds() > 0)
                ? embedding.readTimeoutSeconds() : 120;
        boolean usageFallback = embedding.usageFallbackEnabled() == null || embedding.usageFallbackEnabled();
        // 0 = disabled (no hard cap); negative values are clamped to 0.
        Integer maxCharsRaw = maxCharsOverride != null ? maxCharsOverride : embedding.maxChunkChars();
        int maxChunkChars = (maxCharsRaw != null && maxCharsRaw > 0) ? maxCharsRaw : 0;
        // §6.21 E1/E2 — null-safe defaults: no extra endpoints, serial sub-batch embedding.
        // 주소는 EMBED_BASE_URLS 하나에 {@code ,} 로 여럿 적는다({@code ;} 도 받는다) — 첫 주소가 baseUrl, 나머지가 추가 엔드포인트다.
        List<String> urls = parseUrls(embedding.baseUrl());
        List<String> additionalBaseUrls = urls.size() > 1 ? List.copyOf(urls.subList(1, urls.size())) : List.of();
        Integer batchesRaw = batchesOverride != null ? batchesOverride : embedding.maxConcurrentBatches();
        int maxConcurrentBatches = (batchesRaw != null && batchesRaw > 1) ? batchesRaw : 1;
        return new EmbeddingConfig(
                urls.isEmpty() ? embedding.baseUrl() : urls.get(0),
                embedding.apiKey(),
                embedding.model(),
                embedding.dimensions(),
                connect,
                read,
                usageFallback,
                maxChunkChars,
                additionalBaseUrls,
                maxConcurrentBatches
        );
    }

    /**
     * 교차 인코더 리랭커 접속 설정 — 미설정·0 이하는 기본값으로 채워진다. {@code baseUrl} 은 없으면 빈 문자열(= 꺼짐)이다.
     * 이 값은 빈이 만들어질 때 한 번 굳는다({@code CrossEncoderReranker}): 주소 유무가 곧 빈의 유무라 핫 편집 대상이 아니다.
     */
    public RerankerConfig rerankerSafe() {
        List<String> urls = rerankerBaseUrls();
        String url = urls.isEmpty() ? "" : urls.get(0);
        String model = (reranker == null || reranker.model() == null || reranker.model().isBlank())
                ? RerankerConfig.DEFAULT_MODEL : reranker.model().strip();
        int connect = (reranker != null && reranker.connectTimeoutSeconds() != null && reranker.connectTimeoutSeconds() > 0)
                ? reranker.connectTimeoutSeconds() : 5;
        int timeout = (reranker != null && reranker.timeoutSeconds() != null && reranker.timeoutSeconds() > 0)
                ? reranker.timeoutSeconds() : 15;
        int concurrent = (reranker != null && reranker.maxConcurrent() != null && reranker.maxConcurrent() > 0)
                ? reranker.maxConcurrent() : 2;
        String apiKey = (reranker == null || reranker.apiKey() == null) ? "" : reranker.apiKey().strip();
        return new RerankerConfig(url, model, connect, timeout, concurrent, apiKey);
    }

    /** 리랭커 1위 점수가 이 값 미만이면 다시 찾는다(§6.33). 모델의 원점수라 음수도 유효하다 — 값이 없을 때만 0.0. Hot-editable. */
    public double searchRerankMinScoreSafe() {
        Double o = overrideDouble(SettingsKeys.SEARCH_RERANK_MIN_SCORE);
        Double v = (o != null) ? o : searchRerankMinScore;
        return (v == null || v.isNaN() || v.isInfinite()) ? DEFAULT_RERANK_MIN_SCORE : v;
    }

    /** 한 턴의 검색 횟수 상한(첫 검색 포함, §6.33). 1 이면 재검색이 꺼진다. {@code [1, 5]} 로 누른다. Hot-editable. */
    public int searchMaxAttemptsSafe() {
        Integer o = overrideInt(SettingsKeys.SEARCH_MAX_ATTEMPTS);
        Integer v = (o != null) ? o : searchMaxAttempts;
        int n = (v == null || v < 1) ? DEFAULT_SEARCH_MAX_ATTEMPTS : v;
        return Math.min(n, MAX_SEARCH_MAX_ATTEMPTS);
    }

    /** 리랭커 서버 주소 전부 — {@code app.reranker.base-urls}(RERANK_BASE_URLS)의 {@code ,} 구분 목록({@code ;} 도 받는다). 없으면 빈 목록(= 꺼짐). */
    public List<String> rerankerBaseUrls() {
        return parseUrls(reranker == null ? null : reranker.baseUrl());
    }

    /**
     * {@code A,B,C} 형태의 주소 목록을 나눈다 — 공백·빈 항목은 버리고 같은 주소(끝의 {@code /} 무시)는 한 번만 센다. 권장 구분자는
     * 쉼표이고 {@code ;} 도 받는다 — 예전 기본이 {@code ;} 였는데 Linux·macOS 실행 스크립트가 {@code .env} 를 셸로 읽어
     * {@code ;} 에서 명령이 끊겼다. 기존 설정이 깨지지 않게 둘 다 받는다. 순서는 입력 그대로다(첫 주소가 먼저 쓰인다).
     */
    public static List<String> parseUrls(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String part : raw.split("[;,]")) {
            String u = part.strip();
            if (u.isEmpty()) continue;
            if (seen.add(u.replaceAll("/+$", "").toLowerCase(java.util.Locale.ROOT))) out.add(u);
        }
        return List.copyOf(out);
    }

    /** 교차 인코더 리랭커를 쓰는가 — {@code app.reranker.base-url} 이 있는가. 켜면 검색이 후보 풀을 리랭크한다. */
    public boolean rerankerEnabled() {
        return !rerankerSafe().baseUrl().isBlank();
    }

    /** 리랭크 최종 컷이 후보 수보다 작아도 이 아래로는 내려가지 않는다(후보가 이보다 적으면 후보 수). */
    public static final int RERANK_MIN_TOP_K = 5;
    /** 재검색 문턱의 폴백 — 설정값이 없을 때(§6.33). */
    public static final double DEFAULT_RERANK_MIN_SCORE = 0.0;
    /** 한 턴의 검색 횟수 기본값·상한(§6.33, 첫 검색 포함). 상한은 설정이 잘못 커져도 LLM 호출이 곱해지지 않게 하는 안전판이다. */
    public static final int DEFAULT_SEARCH_MAX_ATTEMPTS = 3;
    public static final int MAX_SEARCH_MAX_ATTEMPTS = 5;

    /**
     * 리랭커에 넣을 후보 수 = {@code search-top-k × 2} (AGENT_MCP_DESIGN §4.3). 설정이 아니라 파생값이다 — 고치는 값은
     * {@code search-top-k} 하나이고, 이 값은 {@code /settings} 에 조회 전용으로 보인다. 매 호출 다시 계산한다(핫).
     */
    public int effectiveRerankCandidates() {
        return rerankCandidates(searchTopKSafe());
    }

    /**
     * 리랭크 뒤의 최종 컷 = {@code max(5, ⌈search-top-k × 2/3⌉)}, 후보 수를 넘지 않는다. 리랭커가 동작할 때 답변·검증 프롬프트에
     * 들어가는 문서 수의 기준이다. 리랭커가 없거나 죽었을 때는 쓰이지 않고 {@code search-top-k} 가 최종 컷이다.
     */
    public int effectiveRerankTopK() {
        return rerankTopK(searchTopKSafe());
    }

    static int rerankCandidates(int topK) {
        return Math.max(1, topK) * 2;
    }

    static int rerankTopK(int topK) {
        int twoThirds = (Math.max(1, topK) * 2 + 2) / 3;   // ⌈top-k × 2/3⌉
        return Math.min(rerankCandidates(topK), Math.max(RERANK_MIN_TOP_K, twoThirds));
    }

    /** 요청 제한 — 일곱 값 모두 핫이다. {@code RateLimitFilter} 가 요청마다 부르므로 저장하면 다음 요청부터 적용된다. */
    public RateLimitConfig rateLimitSafe() {
        RateLimitConfig base = rateLimit != null ? rateLimit : new RateLimitConfig(false, 60, 10, 2, 300, 120);
        return new RateLimitConfig(
                hotBool(SettingsKeys.RATE_LIMIT_ENABLED, base.enabled()),
                hotInt(SettingsKeys.RATE_LIMIT_CHAT, base.chatPerMinute()),
                hotInt(SettingsKeys.RATE_LIMIT_UPLOAD, base.uploadPerMinute()),
                hotInt(SettingsKeys.RATE_LIMIT_SYNC, base.syncPerMinute()),
                hotInt(SettingsKeys.RATE_LIMIT_IMAGE, base.imagePerMinute()),
                hotInt(SettingsKeys.RATE_LIMIT_DEFAULT, base.defaultPerMinute()),
                hotInt(SettingsKeys.RATE_LIMIT_MCP, base.mcpLimit()));
    }

    /** 감사 로그 — {@code enabled} 만 핫이다({@code AuditLogger} 가 기록할 때마다 읽는다). 파일 크기·보관은 Logback 이 기동 때 굳힌다. */
    public AuditConfig auditSafe() {
        if (audit == null) return new AuditConfig(hotBool(SettingsKeys.AUDIT_ENABLED, true), "10MB", 7, "100MB");
        String size = (audit.maxFileSize() != null && !audit.maxFileSize().isBlank()) ? audit.maxFileSize() : "10MB";
        int days = audit.maxHistoryDays() > 0 ? audit.maxHistoryDays() : 7;
        String cap = (audit.totalSizeCap() != null && !audit.totalSizeCap().isBlank()) ? audit.totalSizeCap() : "100MB";
        return new AuditConfig(hotBool(SettingsKeys.AUDIT_ENABLED, audit.enabled()), size, days, cap);
    }

    /**
     * §6.15 저장 상한 + 백업 보존 정책.
     *
     * <p><b>상한은</b> 미설정·음수가 전부 <b>0(무제한)</b> 으로 정규화된다 — 상한이 없는 상태가
     * 기본이고, 설정 실수가 "예상보다 빡빡한 상한"으로 굳어져 업로드를 막는 쪽보다 낫다.
     *
     * <p><b>백업 보존은 반대로</b> 미설정이 <b>기본값</b>(30일 / 2GB)으로 채워진다. 이쪽의 "무제한"은
     * 안전한 기본이 아니라 디스크가 조용히 차는 상태이고, 백업은 사용자가 화면에서 볼 수도 지울 수도
     * 없는 파일이라 아무도 알아차리지 못한다. 명시적으로 {@code 0} 을 적은 운영자만 무제한이 된다.
     *
     * <p>셋 다 핫이다 — 쓰는 쪽({@code StorageQuotaService}·{@code DocumentBackupCleaner})이 매번 이 메서드를 다시 부른다.
     */
    public UploadConfig uploadSafe() {
        Integer retentionOverride = overrideInt(SettingsKeys.BACKUP_RETENTION_DAYS);
        DataSize totalOverride = overrideSize(SettingsKeys.UPLOAD_MAX_TOTAL_SIZE);
        DataSize backupOverride = overrideSize(SettingsKeys.BACKUP_MAX_SIZE);
        if (upload == null) {
            return new UploadConfig(totalOverride != null ? totalOverride : DataSize.ofBytes(0),
                    retentionOverride != null ? Math.max(0, retentionOverride) : UploadConfig.DEFAULT_BACKUP_RETENTION_DAYS,
                    backupOverride != null ? backupOverride : DataSize.ofBytes(UploadConfig.DEFAULT_BACKUP_MAX_BYTES));
        }
        return new UploadConfig(
                totalOverride != null ? totalOverride : DataSize.ofBytes(Math.max(0L, upload.maxTotalBytes())),
                retentionOverride != null
                        ? Math.max(0, retentionOverride)
                        : upload.backupRetentionDays() == null
                        ? UploadConfig.DEFAULT_BACKUP_RETENTION_DAYS
                        : Math.max(0, upload.backupRetentionDays()),
                backupOverride != null ? backupOverride : DataSize.ofBytes(upload.backupMaxSize() == null
                        ? UploadConfig.DEFAULT_BACKUP_MAX_BYTES
                        : upload.backupMaxBytes()));
    }

    public AuthConfig authSafe() {
        if (auth == null) return new AuthConfig(true, false);
        // managementOnly is only meaningful when auth is disabled — normalize here so every
        // downstream consumer (SecurityConfig, NoAuthAutoLoginFilter, GlobalModelAdvice, ...)
        // can trust authSafe().managementOnly() directly without re-deriving this rule.
        return new AuthConfig(auth.enabled(),
                !auth.enabled() && auth.managementOnly(),
                normalizeGuestIdentity(auth.guestIdentity()));
    }

    /** Unknown/blank → SHARED: a typo must fall back to the pre-existing single-guest behavior rather
     *  than to some partially-applied split. GuestIdentityResolver logs the raw value when it differs. */
    private static String normalizeGuestIdentity(String raw) {
        if (raw == null || raw.isBlank()) return GuestIdentity.SHARED;
        String v = raw.strip().toLowerCase(Locale.ROOT);
        return GuestIdentity.ALL.contains(v) ? v : GuestIdentity.SHARED;
    }

    /** Vector store backend, defaulting to {@code chroma}. (Bean wiring uses raw @ConditionalOnProperty.) */
    public VectorStoreConfig vectorStoreSafe() {
        if (vectorstore == null || vectorstore.type() == null || vectorstore.type().isBlank())
            return new VectorStoreConfig("chroma");
        return new VectorStoreConfig(vectorstore.type().trim());
    }

    /**
     * 검증 실패 뒤의 재시도 상한 — 핫. {@code AgentGraph} 와 {@code AnswerService}(PROGRESSIVE 업그레이드 판정)가 <b>판정할 때마다</b>
     * 읽는다: 둘 중 한쪽만 값을 쥐고 있으면 턴 도중의 변경에서 "소진"의 뜻이 갈려 업그레이드가 빠진다.
     */
    public int maxRetryCountSafe() {
        return Math.max(0, hotInt(SettingsKeys.MAX_RETRY_COUNT, maxRetryCount));
    }

    /**
     * Conversation-history fetch limit (fallback path), defaulting to 10 turns. Clamped to >= 1. Hot-editable — both history paths
     * ({@code SqliteMemoryRepository}, {@code ConversationSummarizerService}) re-read it per call, so they never disagree on the window.
     */
    public MemoryConfig memorySafe() {
        Integer o = overrideInt(SettingsKeys.MEMORY_FETCH_LIMIT_TURNS);
        if (o != null && o > 0) return new MemoryConfig(o);
        int limit = (memory != null && memory.fetchLimitTurns() != null && memory.fetchLimitTurns() > 0)
                ? memory.fetchLimitTurns() : 10;
        return new MemoryConfig(limit);
    }

    /**
     * Summary-cache tuning with the same defaults previously hardcoded in
     * {@code ConversationSummarizerService} (3 / 2000 / 2 / 15). Each field is clamped to >= 1. The first three are
     * hot-editable (read per summary); the precompute TTL sizes a cache at startup and is not.
     */
    public SummaryConfig summarySafe() {
        int cached  = pos(overrideInt(SettingsKeys.SUMMARY_MAX_CACHED_THREADS), pos(summary == null ? null : summary.maxCachedThreads(), 3));
        int chars   = pos(overrideInt(SettingsKeys.SUMMARY_MAX_SUMMARY_CHARS), pos(summary == null ? null : summary.maxSummaryChars(), 2_000));
        int recent  = pos(overrideInt(SettingsKeys.SUMMARY_RECENT_RAW_TURNS), pos(summary == null ? null : summary.recentRawTurns(), 2));
        int ttlSecs = pos(summary == null ? null : summary.precomputeTtlSeconds(), 15);
        return new SummaryConfig(cached, chars, recent, ttlSecs);
    }

    private static int pos(Integer value, int fallback) {
        return (value != null && value > 0) ? value : fallback;
    }

    /**
     * PPTX shape-rasterization tuning, defaulting to 30pt (min shape dimension) / 2pt (cluster
     * proximity padding) / true (merge annotated pictures). Only falls back on an unset (null)
     * field — an explicit 0 (padding) or false (mergeAnnotatedPictures) is honored (e.g. padding=0
     * to only bundle shapes that literally touch/overlap).
     */
    public PptxShapeExtractionConfig pptxImageSafe() {
        // Hot-editable (/settings 문서 변환 그룹): PptxImageExtractor reads this per extraction.
        Double minDimO = overrideDouble(SettingsKeys.PPTX_IMAGE_MIN_SHAPE_DIMENSION);
        Double paddingO = overrideDouble(SettingsKeys.PPTX_IMAGE_CLUSTER_PADDING);
        Boolean mergeO = overrideBool(SettingsKeys.PPTX_IMAGE_MERGE_ANNOTATED);
        Boolean rasterO = overrideBool(SettingsKeys.PPTX_IMAGE_RASTERIZE_SHAPES);
        double minDim = (minDimO != null && minDimO >= 0) ? minDimO
                : (pptxImage != null && pptxImage.minShapeDimensionPt() != null && pptxImage.minShapeDimensionPt() >= 0)
                ? pptxImage.minShapeDimensionPt() : 30.0;
        double padding = (paddingO != null && paddingO >= 0) ? paddingO
                : (pptxImage != null && pptxImage.clusterProximityPaddingPt() != null && pptxImage.clusterProximityPaddingPt() >= 0)
                ? pptxImage.clusterProximityPaddingPt() : 2.0;
        boolean mergeAnnotatedPictures = mergeO != null ? mergeO
                : (pptxImage != null && pptxImage.mergeAnnotatedPictures() != null)
                ? pptxImage.mergeAnnotatedPictures() : true;
        // rasterizeShapes defaults to false — loose overlapping shapes no longer auto-merge into
        // one blob; only groups/SmartArt/table+shape/picture+annotation composites survive.
        boolean rasterizeShapes = rasterO != null ? rasterO
                : (pptxImage != null && pptxImage.rasterizeShapes() != null) && pptxImage.rasterizeShapes();
        return new PptxShapeExtractionConfig(minDim, padding, mergeAnnotatedPictures, rasterizeShapes);
    }

    /**
     * DOCX VML-shape + picture merge tuning. [Experimental] Defaults to false (no merge) — the
     * merged shape's position can drift from the actual document layout, so verbatim extraction is
     * currently the safer default. Only falls back on an unset (null) field — an explicit true is
     * honored.
     */
    public DocxShapeExtractionConfig docxImageSafe() {
        Boolean o = overrideBool(SettingsKeys.DOCX_IMAGE_MERGE_ANNOTATED);   // hot — read per paragraph
        boolean mergeAnnotatedShapes = o != null ? o
                : (docxImage != null && docxImage.mergeAnnotatedShapes() != null) && docxImage.mergeAnnotatedShapes();
        return new DocxShapeExtractionConfig(mergeAnnotatedShapes);
    }

    /**
     * Default language tag the correction LLM is told to use when it wraps unfenced code/logs into a
     * code block and can't determine the language ({@link com.example.ragagent.service.MarkdownCorrectionService}).
     * Restricted to java/bash/sql (this project's own stack) — any other configured value (including
     * unset/blank) falls back to {@code "java"}.
     */
    public String mdCorrectionDefaultCodeLanguageSafe() {
        String raw = hotString(SettingsKeys.MD_DEFAULT_CODE_LANGUAGE, mdCorrectionDefaultCodeLanguage);   // 핫 — 교정 호출마다 읽는다
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "java", "bash", "sql" -> v;
            default -> "java";
        };
    }

    /**
     * {@code app.llm.max-tokens} 의 코드 쪽 폴백 — {@code application.properties} 의 기본값과
     * <b>같은 수여야 한다</b>. 두 곳에 흩어진 리터럴이라 한쪽만 바꾸면 프로퍼티가 비었을 때만
     * 다른 값이 나오는, 재현이 까다로운 불일치가 된다.
     */
    private static final int DEFAULT_MAX_TOKENS = 12_000;

    /**
     * {@code app.llm.temperature}(일반/RAG)·{@code app.llm.direct-temperature}(Direct)의 코드 쪽 폴백 — 위 max-tokens
     * 와 같은 이유로 {@code application.properties} 의 기본값(0.2 · 0.5)과 <b>같은 수여야 한다</b>.
     */
    private static final double DEFAULT_TEMPERATURE = 0.2;
    private static final double DEFAULT_DIRECT_TEMPERATURE = 0.5;

    /** Null-safe accessor — returns an empty LlmConfig when app.llm is not configured. */
    public LlmConfig llmSafe() {
        // temperature / direct-temperature / indexing-temperature are all hot-editable — fold their
        // /settings overrides in here. Every interactive gated caller (ClassifierService, AnswerService,
        // RerankerService) reads temperature() per call; DirectAnswerService reads directTemperature()
        // per call; every ungated executeWithTracking() background caller reads indexingTemperature()
        // per call; AnswerService reads creativeTemperature() per call for the C (creative) mode, on
        // the blocking AND the streaming path; creative-mode-enabled gates whether the C mode can be
        // picked at all (read per chat request by SettingsService.effectiveResponseMode()).
        // maxTokens is hot too since §6.26 A6 — every consumer re-reads it per call and
        // MaxTokensCappingChatModel recomputes the per-provider ceiling per call. Only the provider
        // bean's defaultOptions still needs a restart (the fallback for framework-internal callers
        // that attach no options of their own), exactly like temperature.
        Double tempOverride = overrideDouble(SettingsKeys.LLM_TEMPERATURE);
        Double directOverride = overrideDouble(SettingsKeys.LLM_DIRECT_TEMPERATURE);
        Double indexingOverride = overrideDouble(SettingsKeys.LLM_INDEXING_TEMPERATURE);
        Double creativeOverride = overrideDouble(SettingsKeys.LLM_CREATIVE_TEMPERATURE);
        Boolean creativeModeOverride = overrideBool(SettingsKeys.LLM_CREATIVE_MODE_ENABLED);
        Integer shrinkStepOverride = overrideInt(SettingsKeys.LLM_SHRINK_STEP);
        Integer maxTokensOverride = overrideInt(SettingsKeys.LLM_MAX_TOKENS);
        if (llm == null) {
            double t = clamp(tempOverride != null ? tempOverride : DEFAULT_TEMPERATURE, 0.0, 0.3);
            double dt = clamp(directOverride != null ? directOverride : DEFAULT_DIRECT_TEMPERATURE, 0.0, 1.0);
            double it = clamp(indexingOverride != null ? indexingOverride : 0.0, 0.0, 0.1);
            double ct = clamp(creativeOverride != null ? creativeOverride : 0.7, 0.0, 1.0);
            boolean cm = creativeModeOverride == null || creativeModeOverride;
            int ss = clampInt(shrinkStepOverride != null ? shrinkStepOverride : DEFAULT_SHRINK_STEP, 1, 10);
            int mt = clampInt(maxTokensOverride != null ? maxTokensOverride : DEFAULT_MAX_TOKENS,
                    MIN_MAX_TOKENS, MAX_MAX_TOKENS);
            return new LlmConfig(overlaid(List.of()), 2, 10, 180, "COST_FIRST", 3,
                    pos(overrideInt(SettingsKeys.LLM_PERMIT_WAIT_TIMEOUT), 20), t, dt, it, ct, cm,
                    mt, ss, Map.of());
        }
        List<ProviderConfig> providers = overlaid(llm.providers() != null ? llm.providers() : List.of());
        int minutes = llm.circuitBreakerMinutes() > 0 ? llm.circuitBreakerMinutes() : 2;
                int connectTimeout = llm.connectTimeoutSeconds() > 0 ? llm.connectTimeoutSeconds() : 10;
                int readTimeout = llm.readTimeoutSeconds() > 0 ? llm.readTimeoutSeconds() : 180;
        String mode = llm.defaultRoutingMode() != null ? llm.defaultRoutingMode() : "COST_FIRST";
        int defaultProviderConcurrency = llm.defaultProviderConcurrency() > 0 ? llm.defaultProviderConcurrency() : 3;
        int permitWaitTimeoutSeconds = pos(overrideInt(SettingsKeys.LLM_PERMIT_WAIT_TIMEOUT), pos(llm.permitWaitTimeoutSeconds(), 20));
        double temperatureBase = tempOverride != null ? tempOverride
                : (llm.temperature() != null ? llm.temperature() : DEFAULT_TEMPERATURE);
        double temperature = clamp(temperatureBase, 0.0, 0.3);
        double directBase = directOverride != null ? directOverride
                : (llm.directTemperature() != null ? llm.directTemperature() : DEFAULT_DIRECT_TEMPERATURE);
        double directTemperature = clamp(directBase, 0.0, 1.0);
        double indexingBase = indexingOverride != null ? indexingOverride
                : (llm.indexingTemperature() != null ? llm.indexingTemperature() : 0.0);
        double indexingTemperature = clamp(indexingBase, 0.0, 0.1);
        double creativeBase = creativeOverride != null ? creativeOverride
                : (llm.creativeTemperature() != null ? llm.creativeTemperature() : 0.7);
        double creativeTemperature = clamp(creativeBase, 0.0, 1.0);
        // 기본 ON — 이 스위치가 생기기 전에는 C 가 늘 열려 있었으므로, 미설정 시 동작이 바뀌면 안 된다.
        boolean creativeModeEnabled = creativeModeOverride != null ? creativeModeOverride
                : (llm.creativeModeEnabled() == null || llm.creativeModeEnabled());
        // §6.26 A6 — 핫 편집 대상이 됐다. 모든 소비처가 매 호출 여기를 다시 읽으므로 재기동이
        // 필요한 것은 프로바이더 빈의 defaultOptions 뿐이다(옵션을 안 싣는 프레임워크 내부
        // 호출자용 폴백 — temperature 와 같은 예외).
        int maxTokensBase = maxTokensOverride != null ? maxTokensOverride
                : ((llm.maxTokens() != null && llm.maxTokens() > 0) ? llm.maxTokens() : DEFAULT_MAX_TOKENS);
        int maxTokens = clampInt(maxTokensBase, MIN_MAX_TOKENS, MAX_MAX_TOKENS);
        // 0 이나 음수는 "줄이지 않는다" 가 되어 재시도가 같은 프롬프트를 반복하게 되므로 1 이 바닥이다.
        int shrinkStepBase = shrinkStepOverride != null ? shrinkStepOverride
                : (llm.shrinkStep() != null ? llm.shrinkStep() : DEFAULT_SHRINK_STEP);
        int shrinkStep = clampInt(shrinkStepBase, 1, 10);
        // §6.29 — 원본 맵을 그대로 넘긴다. 값 검증·기본값은 thinkingLevel(site) 이 읽을 때 한다(오버라이드가 그
        // 위에 얹히므로 여기서 미리 풀어 두면 /settings 변경이 반영되지 않는다).
        Map<String, String> thinking = llm.thinking() != null ? llm.thinking() : Map.of();
                return new LlmConfig(providers, minutes, connectTimeout, readTimeout, mode,
                        defaultProviderConcurrency, permitWaitTimeoutSeconds, temperature, directTemperature,
                        indexingTemperature, creativeTemperature, creativeModeEnabled, maxTokens,
                        shrinkStep, thinking);
    }

    /**
     * {@code app.llm.max-tokens} 의 허용 범위 — 8,000~64,000 (2026-10-23 운영 결정, 이전 1,000~32,000).
     * 이 값은 단순한 출력 상한이 아니다 — 대화 이력 예산(×0.5)·MD 교정 섹션 크기·인덱싱 출력 예약이
     * 전부 여기서 파생되므로, 바닥이 그 셋의 바닥이다(이력 4,000자 · 섹션 3,750자).
     *
     * <p><b>바닥 8,000 의 대가</b>: 창 8k~10k 배포는 지원 밖이 된다. 그 창에서는 이 값이 창보다 작아
     * {@code cappedMaxTokens}(창 이상일 때만 창의 절반으로 누른다)가 걸리지 않으므로, 옵션을 싣지 않는
     * 질의 확장이 8,000 을 예약해 넘치고 스트리밍 답변의 입력 예산도 절반 아래로 준다. 프로바이더별
     * {@code max-tokens} 는 그 프로바이더의 상한만 바꾸고 이력 예산·답변 예약은 이 전역값을 읽으므로
     * 우회로가 되지 못한다. 천장 64,000 은 넓은 창의 원격 모델용이며, 창을 아는 프로바이더에는
     * {@code cappedMaxTokens} 가 그 위에 한 번 더 걸린다.
     */
    public static final int MIN_MAX_TOKENS = 8_000;
    public static final int MAX_MAX_TOKENS = 64_000;

    /** 컨텍스트 초과 재시도에서 한 번에 덜어낼 문서 수의 기본값 — 1개씩(가장 보수적). */
    public static final int DEFAULT_SHRINK_STEP = 1;

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
