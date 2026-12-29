package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.model.ResponseMode;
import com.example.ragagent.llm.TokenEstimator;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ThinkingBudget;
import com.example.ragagent.llm.ThinkingSite;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.model.VerificationSnapshot;
import com.example.ragagent.repository.MemoryRepository;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Multi-turn conversation memory keyed by userId + thread_id.
 * Delegates storage to MemoryRepository (default: SQLite).
 */
@Service
public class MemoryService {

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);

    /**
     * Not injected: this class is constructed directly in several tests, and widening its
     * constructor for a diagnostic serializer would ripple through all of them. A default
     * ObjectMapper is enough here — {@link SourceRef} is a plain record with explicit
     * {@code @JsonProperty} names and needs no app-specific configuration — and it is thread-safe.
     */
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final AppProperties props;
    private final MemoryRepository repository;
    private final LlmRouter llmRouter;
    private final ProviderContextWindows contextWindows;
    /** Direct 이력 예산의 출력 예약에 생각 여유를 더한다(§6.29 ④). */
    private final ThinkingBudget thinkingBudget;

    // The history budget derives from the single "LLM max tokens" source (app.llm.max-tokens /
    // LLM_MAX_TOKENS, default 12000) — see maxConversationChars() below.
    @org.springframework.beans.factory.annotation.Autowired
    public MemoryService(MemoryRepository repository, AppProperties props,
                         LlmRouter llmRouter, ProviderContextWindows contextWindows, ThinkingBudget thinkingBudget) {
        this.props = props;
        this.repository = repository;
        this.llmRouter = llmRouter;
        this.contextWindows = contextWindows;
        this.thinkingBudget = thinkingBudget;
    }

    /** 이력 예산의 창 인지 부분을 쓰지 않는 호출부(테스트)를 위한 축약 — 예산은 고정값으로 떨어진다. */
    public MemoryService(MemoryRepository repository, AppProperties props) {
        this(repository, props, null, null, ThinkingBudget.none());
    }

    public String getHistory(String userId, String threadId, String version) {
        return repository.getHistory(userId, threadId, version, maxConversationChars());
    }

    /**
     * §10.13 — 예산과 "지금 묻는 턴이 Direct 인가"를 호출부가 정해 주는 형태. 요약 경로
     * ({@code ConversationSummarizerService.buildContext})와 <b>같은 두 값</b>을 받아야 두 경로가
     * 캐시 유무에 따라 다른 맥락을 만들지 않는다.
     */
    public String getHistory(String userId, String threadId, String version, int maxChars, boolean askingDirect) {
        return repository.getHistory(userId, threadId, version, maxChars, askingDirect);
    }

    /**
     * §6.30 칸 4 — 직전 턴이 <b>Direct</b> 였으면 그 답변의 요약({@code ## 요약}, 없으면 앞 1,200자 — {@link HistoryPolicy#digest}).
     * 아니면 {@code null}.
     *
     * <p>이력 문자열에서 얻을 수 없어 따로 읽는다: Direct 답변은 다음 RAG 턴의 이력에 {@code ## 요약}·{@code ## 참고} 를 뗀 본문으로
     * 실리기 때문이다(§10.13 — 그 턴에는 복제될 문서가 없었다). RAG 턴은 이미 그 요약으로 실려 있어 줄일 것이 없다.
     */
    public String lastDirectAnswerDigest(String userId, String threadId, String version) {
        return repository.getLastTurn(userId, threadId, version)
                .filter(MemoryRepository.Turn::directMode)
                .map(t -> HistoryPolicy.digest(t.answer()))
                .orElse(null);
    }

    /**
     * Char budget applied to conversation history (LLM_MAX_TOKENS × 0.5, floor 1,000).
     * Exposed so the summary path ({@code ConversationSummarizerService.buildContext()}) can
     * respect the exact same ceiling as this fallback path — single source of truth (§6.11).
     *
     * <p><b>매 호출 재계산한다 — 이제는 필수다.</b> {@code app.llm.max-tokens} 는 §6.26 A6 에서 핫
     * 편집 대상이 됐으므로({@code SettingsKeys.LLM_MAX_TOKENS}) 생성자에서 굳히면 {@code /settings}
     * 변경 뒤에도 이력 예산만 옛 값을 쓴다.
     *
     * <p>같은 {@code max-tokens} 에서 파생되는 자리가 여럿이라는 점이 그 이유를 더한다 — 컨텍스트
     * 입력 예산({@code AnswerService.fitToBudget()})과 인덱싱 출력 상한({@code IndexingOutputCap})이
     * 모두 여기서 나온다. 하나만 굳어 있으면 <b>둘이 서로 다른 상한을 믿는 상태</b>가 조용히
     * 만들어진다.
     */
    public int maxConversationChars() {
        return conversationChars(props.llmSafe().maxTokens());
    }

    /**
     * {@link #maxConversationChars()} 의 식 — {@code /settings} 의 생각 수준 미리보기가 "이력이 상한일 때 문서가 몇 개
     * 들어가는가"를 이 함수로 잰다(§6.29 ⑦-바: 미리보기 = 런타임).
     */
    static int conversationChars(int maxTokens) {
        return Math.max(1_000, maxTokens / 2);
    }

    /**
     * §10.13 — <b>이 턴의</b> 이력 예산. 규칙은 "Direct 라서"가 아니라 "문서 자리가 비어서"다:
     * <pre>{@code   이력 상한 = 입력 예산 − 문서가 차지할 자리}</pre>
     *
     * <p>Direct 답변의 프롬프트에는 {@code [검색된 문서]} 블록이 <b>통째로 없다</b>. 기본 설정에서
     * 그 자리는 {@code topK 10 × chunk-size 1,500} ≈ 15,000자인데, 이력 상한은 모드와 무관하게
     * 5,000자로 고정이었다 — 창의 큰 부분이 놀고, 정작 이력만으로 답해야 하는 모드가 이력을 가장
     * 적게 받았다.
     *
     * <p><b>RAG 턴에는 적용하지 않는다</b>(오늘의 고정값 그대로). 이력은 검색보다 <b>먼저</b>
     * 로딩되므로 그 시점에 문서가 몇 개 올지 모르고, Direct 만 검색이 아예 돌지 않아 0 이 확정이다.
     * RAG 쪽 불확실성은 검색이 끝난 뒤 도는 {@code AnswerService.fitToBudget()} 이 이미 담당한다.
     *
     * <p><b>{@code meta} 분류는 여기서 Direct 로 세지 않는다</b> — RAG 로 물어도 분류기가
     * {@code meta} 로 판정하면 검색을 건너뛰지만, 그 판정은 이력 로딩과 <b>병렬로</b> 돌아 아직
     * 나오지 않았다. 아는 것만 쓴다.
     *
     * @param streaming 이 턴이 스트리밍으로 답하는가 — 출력 예약이 달라진다
     *                  ({@code AnswerService.answerReservation} — 기본 예약 + 생각 여유, §6.29 ④)
     */
    public int maxConversationChars(boolean askingDirect, ResponseMode mode,
                                    RoutingMode routingMode, boolean streaming, String question) {
        int fallback = maxConversationChars();
        if (!askingDirect || llmRouter == null || contextWindows == null) return fallback;
        // Direct 답변을 받을 프로바이더 — 그 모드의 Direct 사이트(없는 모드는 요청 단계에서 N 으로 정규화된다).
        ThinkingSite site = mode.directThinkingSite() != null ? mode.directThinkingSite() : ThinkingSite.ANSWER_DIRECT_N;
        String provider = llmRouter.findProviderName(site.taskType(), site.routingMode(routingMode));
        int window = contextWindows.tokensOrZero(provider);
        return HistoryPolicy.budgetChars(window,
                AnswerService.answerReservation(thinkingBudget, site, provider, mode, streaming,
                        props.llmSafe().maxTokens()).tokens(),
                0,   // Direct — 검색이 돌지 않으므로 문서가 가져갈 자리가 없다
                TokenEstimator.estimate(question), fallback);
    }

    /** Returns the generated turn id (conversation_turns.id). {@code selectedTags} is the
     *  comma-joined search scope this question was asked under — see
     *  {@link MemoryRepository#addTurn}. */
    public long addTurn(String userId, String threadId, String question, String answer,
                        String askedAt, int inputTokens, int outputTokens,
                        int elapsedMs, String provider, int llmCalls, String responseMode,
                        String selectedTags) {
        return repository.addTurn(userId, threadId, question, answer,
                askedAt, inputTokens, outputTokens, elapsedMs, provider, llmCalls, responseMode,
                selectedTags);
    }

        public long addTurn(String userId, String threadId, String question, String answer,
                String askedAt, int inputTokens, int outputTokens,
                int elapsedMs, String provider, int llmCalls, String responseMode,
                String selectedTags, boolean directMode) {
        return repository.addTurn(userId, threadId, question, answer,
            askedAt, inputTokens, outputTokens, elapsedMs, provider, llmCalls, responseMode,
            selectedTags, directMode);
        }

    public long addTurn(String userId, String threadId, String question, String answer,
                        String askedAt, int inputTokens, int outputTokens,
                        int elapsedMs, String provider, int llmCalls, String responseMode,
                        String selectedTags, Long reusedFromTurnId) {
        return repository.addTurn(userId, threadId, question, answer,
                askedAt, inputTokens, outputTokens, elapsedMs, provider, llmCalls, responseMode,
                selectedTags, reusedFromTurnId);
    }

        public long addTurn(String userId, String threadId, String question, String answer,
                String askedAt, int inputTokens, int outputTokens,
                int elapsedMs, String provider, int llmCalls, String responseMode,
                String selectedTags, boolean directMode, Long reusedFromTurnId) {
        return repository.addTurn(userId, threadId, question, answer,
            askedAt, inputTokens, outputTokens, elapsedMs, provider, llmCalls, responseMode,
            selectedTags, directMode, reusedFromTurnId);
        }

    public void clearHistory(String userId, String threadId) {
        repository.clearHistory(userId, threadId);
    }


    /** Deletes one turn (question + answer) and its per-turn rows. See {@link MemoryRepository#deleteTurn}. */
    public boolean deleteTurn(String userId, String threadId, long turnId) {
        return repository.deleteTurn(userId, threadId, turnId);
    }

    public void saveTurnImageRefs(long turnId, String userId, String threadId, List<String> imageRefs) {
        repository.saveTurnImageRefs(turnId, userId, threadId, imageRefs);
    }

    /**
     * 3단계 — persists the turn's retrieval diagnostics (유사도·검색기여도·축별 순위·응답 참여도)
     * so tuning can be reviewed after the fact instead of only in the moment.
     *
     * <p>Sources with no numbers at all are skipped, and a turn left with nothing to say writes
     * nothing — the {@code /admin} panel lists only rows that actually carry data, so a DB-reuse
     * or meta turn never shows up as an empty row.
     *
     * <p><b>Never throws.</b> This runs after the answer has already been produced; a
     * serialization or write failure must cost the diagnostic, not the turn.
     */
    public void saveRetrievalMetrics(long turnId, List<SourceRef> sources) {
        if (sources == null || sources.isEmpty()) return;
        try {
            List<SourceRef> withMetrics = sources.stream()
                    .filter(s -> s.similarity() != null || s.retrievalShare() != null
                              || s.axisRanks() != null || s.answerShare() != null)
                    .toList();
            if (withMetrics.isEmpty()) return;
            repository.saveRetrievalMetrics(turnId, objectMapper.writeValueAsString(withMetrics));
        } catch (Exception e) {
            log.warn("[METRICS] 검색 진단 수치 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /**
     * 이 턴의 검증 결과를 저장한다 — 대화 기록의 배지가 새로고침 후에도 남으려면 저장돼 있어야 한다
     * (PLAN §6.24 Step 4-b). 담을 것이 하나도 없는 턴(검증 미실행 + 안내 없음)은 저장하지 않아
     * 컬럼이 {@code NULL} 로 남는다 — 그게 곧 "배지 없음"이다.
     *
     * <p>{@code saveRetrievalMetrics} 와 같이 <b>실패해도 삼킨다</b>. 검증 결과 표시는 진단·안내
     * 값이라, 직렬화 사고가 이미 완성된 답변의 저장을 되돌려서는 안 된다.
     */
    public void saveVerification(long turnId, VerificationSnapshot snapshot) {
        if (snapshot == null || snapshot.isEmpty()) return;
        try {
            repository.saveVerification(turnId, objectMapper.writeValueAsString(snapshot));
        } catch (Exception e) {
            log.warn("[VERIFY] 검증 결과 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /**
     * 대화 기록 화면이 배지를 되살리는 데 쓰는 조회.
     *
     * <p><b>파싱은 명시적으로 관대하다</b> — 이 행들은 자신을 쓴 코드보다 오래 살아남으므로,
     * {@code VerificationSnapshot} 에 필드가 하나 추가되면 과거 기록 전체가 안 읽히게 된다
     * ({@code RetrievalMetricsService} 와 같은 규약). 깨진 값은 그 턴만 건너뛴다 — 화면 전체를
     * 죽이지 않는다.
     */
    public Map<Long, VerificationSnapshot> getVerifications(List<Long> turnIds) {
        Map<Long, VerificationSnapshot> out = new LinkedHashMap<>();
        repository.findVerificationsByTurnIds(turnIds).forEach((turnId, json) -> {
            try {
                out.put(turnId, lenientMapper().readValue(json, VerificationSnapshot.class));
            } catch (Exception e) {
                log.debug("[VERIFY] 검증 결과 파싱 실패 turnId={} — 이 턴만 건너뜀: {}", turnId, e.toString());
            }
        });
        return out;
    }

    /**
     * 답변 뒤에 다듬은 질문을 저장한다(PostAnswerService). {@code saveVerification} 과 같이 <b>실패해도
     * 삼킨다</b> — 이미 저장된 턴에 덧붙이는 표시·재사용 보조 값이라, 쓰기 사고가 답변을 되돌릴 일이 아니다.
     */
    /**
     * §6.31 — 이력 제외로 답한 턴을 표시한다. 버블 표시·재사용 복사용 기록이라 실패가 답변 저장을 무르지 않는다
     * ({@link #saveClarifiedQuestion} 과 같은 처리).
     */
    public void markHistoryExcluded(long turnId) {
        try {
            repository.markHistoryExcluded(turnId);
        } catch (Exception e) {
            log.warn("[HISTORY-EXCLUDE] 이력 제외 표시 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /** 이 턴의 답변을 만든 문서 버전 — 없는 턴이면 {@code null}. */
    public String docVersionOf(long turnId) {
        return repository.findDocVersion(turnId).orElse(null);
    }

    /** 이 턴의 답변을 만든 문서 버전을 적는다. 실패해도 삼킨다 — 그 턴이 이후 이력·재사용에서 빠질 수 있을 뿐이다. */
    public void saveDocVersion(long turnId, String version) {
        try {
            repository.saveDocVersion(turnId, version);
        } catch (Exception e) {
            log.warn("[VERSION] 턴의 문서 버전 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    public void saveClarifiedQuestion(long turnId, String clarifiedQuestion) {
        try {
            repository.saveClarifiedQuestion(turnId, clarifiedQuestion);
        } catch (Exception e) {
            log.warn("[CLARIFY] 다듬은 질문 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /** 다듬기를 시도했고 원문으로 충분했다 — 사본을 저장하지 않고 빈 문자열로만 적는다(V15). 실패는 삼킨다. */
    public void markClarifiedQuestionTried(long turnId) {
        try {
            repository.markClarifiedQuestionTried(turnId);
        } catch (Exception e) {
            log.warn("[CLARIFY] 다듬기 시도 표시 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /** 긴 질문의 LLM 검색문(V15) — 이후 턴의 이력이 원문 대신 싣는다. 표시·이력 보조 값이라 실패는 삼킨다. */
    public void saveHistoryQuestion(long turnId, String historyQuestion) {
        try {
            repository.saveHistoryQuestion(turnId, historyQuestion);
        } catch (Exception e) {
            log.warn("[HISTORY-QUESTION] 긴 질문 요약 저장 실패 turnId={} — 이력은 원문을 싣는다: {}", turnId, e.toString());
        }
    }

    /**
     * 답변 아래 추가 질문을 저장한다(대화마다 마지막 답변의 것만 — {@link MemoryRepository#saveFollowUps}).
     * 다듬은 질문과 같이 실패해도 삼킨다 — 없어도 되는 제안이다.
     */
    public void saveFollowUps(String userId, String threadId, long turnId, List<String> questions) {
        try {
            repository.saveFollowUps(userId, threadId, turnId, questions);
        } catch (Exception e) {
            log.warn("[FOLLOW-UP] 추가 질문 저장 실패 turnId={} — 무시하고 진행: {}", turnId, e.toString());
        }
    }

    /** 그 턴의 추가 질문 — 없거나 이전 턴의 것이면 빈 목록. 읽기 실패도 빈 목록이다(제안이 안 보일 뿐). */
    public List<String> getFollowUps(String userId, String threadId, long turnId) {
        try {
            return repository.findFollowUps(userId, threadId, turnId);
        } catch (Exception e) {
            log.warn("[FOLLOW-UP] 추가 질문 조회 실패 turnId={}: {}", turnId, e.toString());
            return List.of();
        }
    }

    /** 대화 기록 화면이 질문 아래 줄을 되살리는 데 쓰는 조회 — 값이 있는 턴만 담긴다. */
    public Map<Long, String> getClarifiedQuestions(List<Long> turnIds) {
        return repository.findClarifiedQuestionsByTurnIds(turnIds);
    }

    /** 관대한 파서 — 위 javadoc 의 이유로 알 수 없는 필드를 무시한다. */
    private ObjectMapper lenientMapper() {
        // Jackson 3 의 매퍼는 불변이라 copy() 가 없다 — rebuild() 가 같은 설정의 빌더를 준다.
        return objectMapper.rebuild()
                .configure(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                // 과거에 저장된 스냅샷에 없는 기본형 필드는 기본값으로 읽는다(Jackson 2 의 동작).
                .configure(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
                .build();
    }

    public List<MemoryRepository.MetricsRow> findRecentRetrievalMetrics(
            String userId, String threadId, int offset, int limit) {
        return repository.findRecentRetrievalMetrics(userId, threadId, offset, limit);
    }

    /** §6.25 — owners that have diagnostics, for the panel's user filter. */
    public List<String> distinctRetrievalMetricsUserIds() {
        return repository.distinctRetrievalMetricsUserIds();
    }

    public int countRetrievalMetrics(String userId, String threadId) {
        return repository.countRetrievalMetrics(userId, threadId);
    }

    public List<MemoryRepository.MetricsRow> findRecentRetrievalMetrics(int offset, int limit) {
        return repository.findRecentRetrievalMetrics(offset, limit);
    }

    public int countRetrievalMetrics() {
        return repository.countRetrievalMetrics();
    }

    public Map<Long, String> findRetrievalMetricsByTurnIds(List<Long> turnIds) {
        return repository.findRetrievalMetricsByTurnIds(turnIds);
    }

    public Map<Long, List<String>> getTurnImageRefs(String userId, String threadId) {
        return repository.getTurnImageRefs(userId, threadId);
    }

    public void excludeTurnImageRef(String userId, String threadId, long turnId, String imageRef) {
        repository.excludeTurnImageRef(userId, threadId, turnId, imageRef);
    }

    public List<MemoryRepository.Turn> getTurns(String userId, String threadId) {
        return repository.getTurns(userId, threadId);
    }

    /**
     * Same as {@link #getTurns}, capped to the most recent {@code app.memory.fetch-limit-turns}
     * turns. Use this instead of {@link #getTurns} for anything that feeds the result into an LLM
     * call (e.g. {@code ConversationSummarizerService}) — {@link #getTurns} is unbounded and only
     * safe for UI-only uses (like restoring a thread's full message history on page load).
     */
    public List<MemoryRepository.Turn> getRecentTurns(String userId, String threadId, String version) {
        return repository.getRecentTurns(userId, threadId, version);
    }

    /** 이 턴 앞의 질문들(최근 {@code limit} 개, 오래된 것부터) — {@link MemoryRepository#findQuestionsBefore} 참고. */
    public List<String> getQuestionsBefore(String userId, String threadId, long turnId, int limit) {
        return repository.findQuestionsBefore(userId, threadId, turnId, limit);
    }

    /** Single turn lookup — used by {@code CuratedSubmissionService} to prefill a 지식 제안 from a
     *  좋아요한 답변, and by {@code ChunkReportService} to snapshot the question a report was filed on. */
    public Optional<MemoryRepository.Turn> getTurn(String userId, String threadId, long turnId) {
        return repository.getTurn(userId, threadId, turnId);
    }

    public Optional<MemoryRepository.FeedbackRow> getFeedback(String userId, String threadId, long turnId) {
        return repository.getFeedback(userId, threadId, turnId);
    }

    public void updateFeedback(String userId, String threadId, long turnId, String feedback) {
        repository.updateFeedback(userId, threadId, turnId, feedback);
    }
}
