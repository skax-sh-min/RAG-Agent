package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.ingestion.CuratedTextUtils;
import com.example.ragagent.llm.BackgroundUsage;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ThinkingSite;
import com.example.ragagent.llm.ThinkingControl;
import com.example.ragagent.repository.MemoryRepository;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Precomputes a deduped conversation summary, so AgentService/StreamingAgentService can use
 * "summary + last few raw turns" instead of the full raw history once it's ready. The primary
 * trigger is {@link #precomputeAfterTurn} — fired right after a turn's answer is persisted, so
 * the summary has the whole "user reads the answer" window to finish. {@link #precompute}
 * (originally §6.10 in PLAN.md, fired while the user is still typing) remains as a cold-start
 * safety net for threads whose cache hasn't been warmed yet. Best-effort only — every public
 * method fails open (returns null / no-ops) so a slow or unavailable LOCAL provider never blocks
 * or degrades chat.
 *
 * <p>The summary itself is built without an LLM whenever the turns' answers already carry their
 * own "## 요약" section — a RAG answer always does ({@code prompt.answer.system.s}/{@code .n}/{@code .c}
 * all mandate it, and a Direct N answer is asked for one when the answer is long), so
 * in practice the LLM path only ever exists to compress the answers that came back without one. And even then it runs only when the dedicated MICRO_TEXT offload model is
 * configured; without it the text is still assembled from the 요약 sections, with un-summarized
 * answers capped instead. See {@link #summarize}.
 */
@Service
public class ConversationSummarizerService {

    private static final Logger log = LoggerFactory.getLogger(ConversationSummarizerService.class);

    /**
     * Per-answer cap for an answer that has no "## 요약" section, used only when assembling the
     * summary without an LLM (see {@link #summarize}). A real RAG 요약 is 2-4 sentences, so a
     * Direct-mode answer standing in for one has to be held to roughly that size — otherwise a
     * single long answer would dominate a summary that is supposed to be a per-turn digest.
     */
    private static final int UNSUMMARIZED_ANSWER_CAP = 300;

    /**
     * 출력 예약의 생각 몫 — 요약 자체는 {@code app.summary.max-summary-chars} 를 넘으면 잘려 버려지므로 그만큼만
     * 받으면 되고, 그 위에 이만큼을 더 둔다. 생각은 끄고 부르지만(출하값) 그 스위치를 받지 않는 서버에서는 모델이
     * 여전히 생각한다(낮게 실측 p95 420~970) — {@code ClassifierService.MAX_OUTPUT_TOKENS} 와 같은 이유다.
     */
    static final int THINKING_SLACK_TOKENS = 1_024;

    private final MemoryService memoryService;
    private final LlmRouter llmRouter;
    private final MessageSource messageSource;
    private final AppProperties props;

    // §6.11: 분량·원문 턴 수·캐시 크기(app.summary.*)와 이력 조회 턴 수(app.memory.*)는 핫 설정이라 쓸 때마다 props 에서 읽는다.
    // 기동 때 굳는 것은 아래 TTL 캐시의 시간 하나다.
    private final long precomputeTtlMillis;

    /**
     * 만들어 둔 요약과 <b>그 요약이 뺀 원문 턴 수</b>. 요약은 뒤쪽 {@code rawTurns} 개를 뺀 나머지로 만들고 {@link #buildContext} 가 그
     * 개수를 원문으로 싣는다 — 둘이 한 값이어야 맞물린다. 설정({@code summary.recent-raw-turns}·{@code memory.fetch-limit-turns})이
     * 그 사이에 바뀌어도 요약이 자기 값을 들고 있으므로 어느 턴도 빠지거나 두 번 실리지 않는다.
     */
    private record CachedSummary(String text, int rawTurns) {}

    // Bounded to the most recently used threads — access-order LinkedHashMap; cacheSummary() evicts the
    // least-recently-used entries beyond the current max-cached-threads.
    // 키에 사용자가 든다 — 대화 id 만으로는 유일하지 않다: thread_id 를 보내지 않은 REST 요청은 전부 "default" 라, 사용자를 빼면
    // 한 사람의 요약이 다른 사람의 프롬프트에 실린다. 문서 버전도 든다 — 한 대화 id 에 버전을 섞어 보내는 REST 요청에서 앞 버전의 요약이
    // 다른 버전의 답변에 실리지 않게.
    private record Key(String userId, String threadId, String version) {}
    private final Map<Key, CachedSummary> summaryCache;
    // 같은 스레드의 precompute 를 TTL 동안 한 번으로 줄이는 표시. 항목은 TTL 이 지나면 쓸모가 없으므로 그때 사라진다 —
    // 예전의 ConcurrentHashMap 은 대화마다 마지막 항목이 영원히 남았고, 그 키는 게스트에게 열린
    // /ui/chat/summary/precompute 가 받는 아무 threadId 라 호출하는 쪽이 크기를 정했다.
    private final Cache<Key, Long> lastPrecomputeAt;

    public ConversationSummarizerService(MemoryService memoryService, LlmRouter llmRouter,
                                         MessageSource messageSource, AppProperties props) {
        this.memoryService = memoryService;
        this.llmRouter = llmRouter;
        this.messageSource = messageSource;
        this.props = props;

        this.precomputeTtlMillis = props.summarySafe().precomputeTtlSeconds() * 1_000L;
        this.lastPrecomputeAt = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMillis(precomputeTtlMillis))
                .build();
        this.summaryCache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true));
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    /** 요약을 넣고 상한을 넘는 만큼 오래 안 쓴 것부터 지운다 — 상한이 줄면 하나가 아니라 넘치는 수만큼 지워야 해서 {@code removeEldestEntry} 로는 안 된다. */
    private void cacheSummary(Key key, CachedSummary summary) {
        int max = props.summarySafe().maxCachedThreads();
        synchronized (summaryCache) {
            summaryCache.put(key, summary);
            var oldestFirst = summaryCache.keySet().iterator();
            while (summaryCache.size() > max) {
                oldestFirst.next();
                oldestFirst.remove();
            }
        }
    }

    /** 프롬프트에 싣는 턴 수 상한 — 원본 폴백({@code SqliteMemoryRepository.getHistory})과 같은 값을 같은 때에 읽는다. */
    private int promptTurnCap() {
        return HistoryPolicy.promptTurnCap(props.memorySafe().fetchLimitTurns());
    }

    /**
     * Dedupes thread history and summarizes it via a LOCAL-only LLM call, caching the result
     * for {@link #buildContext}. No-ops (without calling the LLM) if this thread was already
     * precomputed within the last {@code app.summary.precompute-ttl-seconds} (§6.11) — the
     * frontend already debounces the trigger, this is just a safety net against duplicate
     * tabs/requests.
     *
     * <p>Kept as the entry point for the frontend's "user starts typing" trigger, which acts as a
     * cold-start safety net (e.g. reopening an old thread whose cache was never warmed) now that
     * {@link #precomputeAfterTurn} is the primary trigger — see there.
     */
    public void precompute(String userId, String threadId, String version, Locale locale) {
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.AFTER_ANSWER)) {
            precompute(userId, threadId, version, null, locale);
        }
    }

    /**
     * Triggers precompute right after a turn's answer is persisted, instead of waiting for the
     * user to start typing the next question — the summary has the whole "reading the answer"
     * window to finish instead of racing the next keystroke. Runs on its own virtual thread
     * (fire-and-forget, best-effort, never blocks the caller).
     *
     * <p>Invalidates first so the TTL debounce in {@link #precompute} — meant to suppress
     * duplicate calls from the same trigger, not to block this new one — never suppresses this
     * post-turn run just because the frontend's keystroke trigger already fired for the same
     * thread moments earlier (while the user was composing the question that just got answered).
     *
     * <p>{@code turnId} lets {@link #precompute} discard the result instead of caching it if the
     * user marks this exact turn DISLIKE while the LLM summarization call is still in flight —
     * see the dislike check there.
     */
    public void precomputeAfterTurn(String userId, String threadId, String version, Long turnId, Locale locale) {
        invalidate(userId, threadId, version);
        Thread.ofVirtual().start(MdcPropagation.wrap(
                runningWork.tracked(RunningWork.Kind.AFTER_ANSWER, () -> precompute(userId, threadId, version, turnId, locale))));
    }

    /** Package-private for unit testing (bypasses the {@link #precomputeAfterTurn} background thread). */
    void precompute(String userId, String threadId, String version, Long turnId, Locale locale) {
        Key key = new Key(userId, threadId, version);
        // 확인과 기록을 한 번에 — 두 요청이 동시에 와도 하나만 지나간다(TTL 이 지난 항목은 캐시가 없는 것으로 본다).
        if (lastPrecomputeAt.asMap().putIfAbsent(key, System.currentTimeMillis()) != null) return;

        List<MemoryRepository.Turn> turns = dedupeTurns(memoryService.getRecentTurns(userId, threadId, version));
        if (turns.isEmpty()) return;

        // 요약과 [Recent] 는 서로 겹치지 않게 나눈다: 뒤쪽 recentRawTurns 개는 buildContext() 가
        // 직접 담당하므로 요약 대상에서 뺀다. 안 빼면 같은 턴이 양쪽에 들어가는데, RAG 턴은 이제
        // [Recent] 도 '## 요약' 을 쓰므로 문자 그대로 동일한 중복이 된다(3턴 대화 기준 문맥의 약 40%).
        // 원문으로 실리는 수는 promptTurnCap() 도 누르므로 뺄 때도 같은 값이어야 한다 — 아니면 그 차이만큼의 턴이 어디에도 없다.
        int rawTurns = Math.min(props.summarySafe().recentRawTurns(), promptTurnCap());
        List<MemoryRepository.Turn> older =
                turns.subList(0, Math.max(0, turns.size() - rawTurns));

        try {
            String summary;
            if (older.isEmpty()) {
                // 요약할 이전 턴이 없다 — 실패가 아니라 "최근 창이 곧 대화 전체"인 상태다.
                // 빈 문자열을 캐시해 buildContext() 가 [Recent] 만으로 문맥을 만들게 한다.
                //
                // 캐시를 비워 두면 buildContext() 가 null 을 돌려 원본 폴백(getHistory())으로
                // 떨어지는데, 그쪽은 **더 많은 턴**을 싣는다(HistoryPolicy.promptTurnCap(), 기본 5턴
                // vs 여기 recentRawTurns 기본 2턴). 답변을 렌더하는 규칙 자체는 §10.13 이후 양쪽이
                // 같으므로(둘 다 HistoryPolicy.renderAnswer) 답변 전문이 되살아나지는 않지만,
                // 같은 스레드가 요약 캐시 유무에 따라 다른 분량의 맥락을 보게 된다 — 그 흔들림을
                // 없애려고 "요약할 것이 없음"도 값으로 캐시한다.
                summary = "";
            } else {
                summary = summarize(older, threadId, locale);
                if (summary == null || summary.isBlank()) return;
            }

            // Summarizing can take a few seconds (when it goes to the LLM at all); if the user
            // disliked this exact turn meanwhile, the summary may have been built from (and may
            // reference) the now-disliked answer. Discard it rather than cache it — the next
            // precompute will naturally exclude the disliked turn via dedupeTurns()' own filter.
            if (turnId != null && isDisliked(userId, threadId, turnId)) {
                log.debug("[SUMMARY] discarded for thread={} — turnId={} disliked during precompute",
                        threadId, turnId);
                return;
            }

            cacheSummary(key, new CachedSummary(truncate(summary), rawTurns));
            log.debug("[SUMMARY] precomputed thread={} summaryChars={}", threadId, summary.length());
        } catch (Exception e) {
            // LOCAL provider missing/unavailable/timed out — leave no cache entry, caller falls back.
            log.debug("[SUMMARY] precompute skipped for thread={}: {}", threadId, e.getMessage());
        }
    }

    /**
     * Produces the thread summary, preferring the answers' own "## 요약" sections over an LLM call.
     *
     * <p>A RAG answer already opens with an LLM-written recap of itself (the fixed
     * 요약 → 상세 설명 → … format every {@code prompt.answer.system.*} mandates), so re-summarizing it is
     * paying a second time for text the first call already produced. {@link #buildSummaryInput}
     * therefore substitutes each answer with its own 요약 section where one exists:
     * <ul>
     *   <li>every turn has one → return the assembled text as the summary, no LLM call at all;</li>
     *   <li>some turn has none (Direct-mode/meta answers, older turns) → one LLM call as before,
     *       but over the already-shrunk input, so the model is effectively only summarizing the
     *       answers that lacked a 요약 section;</li>
     *   <li>…unless the dedicated MICRO_TEXT offload model is not configured
     *       ({@code LOCAL_FAST_LLM_URL} unset → {@link LlmRouter#hasMicroTextOffloadProvider()}
     *       false) — summarization is an optional nicety and must never borrow the answer-serving
     *       tier (MICRO_TEXT would otherwise fall through to it) to compute itself. In that case
     *       the text is still assembled <em>without</em> an LLM, with each un-summarized answer
     *       capped at {@link #UNSUMMARIZED_ANSWER_CAP} chars. Returning null here instead would
     *       throw away every {@code ## 요약} already extracted just because one Direct-mode turn
     *       couldn't be compressed — and since {@code LOCAL_FAST_LLM_URL} has no default, that is
     *       the common deployment, not an edge case.</li>
     * </ul>
     */
    private String summarize(List<MemoryRepository.Turn> turns, String threadId, Locale locale) {
        SummaryInput input = buildSummaryInput(turns, 0);
        if (input.text().isBlank()) return null;

        if (input.fullyPreSummarized()) {
            log.debug("[SUMMARY] thread={} — all {} turn(s) carry a '## 요약' section, LLM call skipped",
                    threadId, turns.size());
            return input.text();
        }
        if (!llmRouter.hasMicroTextOffloadProvider()) {
            String assembled = buildSummaryInput(turns, UNSUMMARIZED_ANSWER_CAP).text();
            log.debug("[SUMMARY] thread={} — no MICRO_TEXT offload provider; assembled from the "
                            + "'## 요약' sections without an LLM ({}자 초과 답변은 절단)",
                    threadId, UNSUMMARIZED_ANSWER_CAP);
            return assembled.isBlank() ? null : assembled;
        }

        String systemPrompt = messageSource.getMessage("prompt.summary.system", null, locale);
        ThinkingSite site = ThinkingSite.SUMMARY;   // §6.29 — 생각 수준과 라우팅(LOCAL_ONLY)이 여기서 나온다
        OpenAiChatOptions.Builder builder = ThinkingControl.mark(OpenAiChatOptions.builder()
                .temperature(props.llmSafe().indexingTemperature()), site);
        int base = baseReservation(props.llmSafe().maxTokens(), props.summarySafe().maxSummaryChars()); // 0 = 프로바이더 기본값 유지
        if (base > 0) builder.maxTokens(base);
        OpenAiChatOptions options = builder.build();
        return llmRouter.executeWithTracking(site.taskType(), site.fixedRoutingMode(),
                BackgroundUsage.SUMMARY_PREFIX,
                model -> model.call(new Prompt(List.of(
                        new SystemMessage(systemPrompt),
                        new UserMessage(input.text())), options)));
    }

    /**
     * 이 호출의 <b>기본</b> 출력 예약 — 남길 요약 분량({@code maxSummaryChars}, 토큰 추정은 한글 1자 = 1토큰)에
     * {@link #THINKING_SLACK_TOKENS} 를 더하고 설정 상한으로 누른 것. 0 = 싣지 않는다(프로바이더 기본값).
     *
     * <p>상한을 싣지 않던 동안은 프로바이더에 기동 때 구워진 {@code max-tokens}(기본 12,000) 전체가 예약됐다 — 이 호출의
     * 입력은 대화 이력이라 그 예약이 이력이 들어갈 자리를 먹고, {@code /settings} 의 {@code max-tokens} 도 따라가지 않았다
     * (PLAN §6.29 열린 항목 (d)). 요청 옵션과 {@code /settings} 의 생각 수준 미리보기가 같은 함수를 지난다(§6.29 ⑦-바).
     */
    static int baseReservation(int configuredMaxTokens, int maxSummaryChars) {
        if (configuredMaxTokens <= 0) return 0;
        return Math.min(configuredMaxTokens, Math.max(0, maxSummaryChars) + THINKING_SLACK_TOKENS);
    }

    /**
     * Rendered Q/A history for {@link #summarize}, plus whether EVERY turn's answer carried its own
     * "## 요약" section (i.e. nothing is left that still needs an LLM to be summarized).
     */
    private record SummaryInput(String text, boolean fullyPreSummarized) {}

    /**
     * <b>질문은 모든 경로에서 {@link HistoryPolicy#PAST_QUESTION_CAP}자로 자른다</b>(§6.30 칸 1 과 같은 상한). 채팅 질문 한도가
     * 10,000자라 앞쪽 턴의 긴 질문(붙여 넣은 로그 등) 하나가 입력을 다 차지했고, {@link #truncate} 는 완성된 요약을 <b>앞에서부터</b>
     * {@code maxSummaryChars} 만큼만 남기므로 그 질문 하나가 요약 예산을 다 먹어 가장 최근 턴을 밀어냈다(LLM 이 없는 조립
     * 경로·모든 턴이 {@code ## 요약} 을 가진 경로는 이 입력이 곧 요약이다). LLM 경로도 같은 입력을 받아 입력이 작아진다.
     * 직전 턴들은 요약이 아니라 {@code [Recent]} 에 원문으로 실리므로 질문 전문은 거기서 보인다.
     *
     * @param rawAnswerCap when &gt; 0, an answer with no "## 요약" section is cut to this many
     *        chars. Used only by the no-LLM assembly path — {@link #truncate} caps the finished
     *        summary from the <em>front</em>, so one long Direct-mode answer early in the thread
     *        would otherwise consume the whole {@code app.summary.max-summary-chars} budget and
     *        push the newest (most relevant) turns out of it entirely. The LLM path passes 0 and
     *        keeps seeing the full text — compressing it is exactly that call's job.
     */
    private static SummaryInput buildSummaryInput(List<MemoryRepository.Turn> turns, int rawAnswerCap) {
        StringBuilder sb = new StringBuilder();
        boolean fullyPreSummarized = true;
        for (MemoryRepository.Turn t : turns) {
            String ownSummary = CuratedTextUtils.extractSummarySection(t.answer());
            String rendered;
            if (ownSummary.isBlank()) {
                fullyPreSummarized = false;
                rendered = capAnswer(t.answer(), rawAnswerCap);
            } else {
                rendered = ownSummary;
            }
            sb.append("Q: ").append(HistoryPolicy.capQuestion(t.question(), HistoryPolicy.PAST_QUESTION_CAP))
              .append("\nA: ").append(rendered)
              .append("\n\n");
        }
        return new SummaryInput(sb.toString().strip(), fullyPreSummarized);
    }

    private static String capAnswer(String answer, int cap) {
        if (answer == null) return "";
        if (cap <= 0 || answer.length() <= cap) return answer;
        return answer.substring(0, cap).strip() + "…";
    }

    private boolean isDisliked(String userId, String threadId, long turnId) {
        return memoryService.getFeedback(userId, threadId, turnId)
                .map(f -> "DISLIKE".equals(f.feedback()))
                .orElse(false);
    }

    /**
     * Combines the cached summary (if any) with the last few raw turns, so the model sees
     * both the compacted history and full-fidelity detail on the most recent exchange.
     * Returns null when nothing is cached — caller must fall back to MemoryService.getHistory().
     *
     * <p>§6.11: honors the exact same char budget as the fallback path
     * ({@link MemoryService#maxConversationChars()}). The summary is preserved first; recent raw
     * turns are then filled newest-first within the remaining budget (the same latest-first fill
     * strategy {@code MemoryRepository.getHistory()} uses), so the summary path can never send a
     * larger context to the LLM than the fallback path.
     */
    public String buildContext(String userId, String threadId, String version) {
        return buildContext(userId, threadId, version, memoryService.maxConversationChars(), false);
    }

    /**
     * §10.13 — 예산과 "지금 묻는 턴이 Direct 인가"를 호출부가 정해 주는 형태.
     *
     * <p>Direct 턴에는 {@code [검색된 문서]} 블록이 통째로 없으므로 그 자리를 이력에 돌려준다
     * ({@code budgetChars}), 그리고 이전 턴의 답변도 다르게 렌더된다 —
     * {@link HistoryPolicy#renderAnswer} 참고. 폴백 경로({@code MemoryRepository.getHistory})가
     * 같은 두 값을 같은 규칙으로 쓴다.
     */
    public String buildContext(String userId, String threadId, String version, int budgetChars, boolean askingDirect) {
        CachedSummary cached = summaryCache.get(new Key(userId, threadId, version));
        if (cached == null) return null;
        String summary = cached.text();

        // dedupeTurns() 필수 — getRecentTurns()의 SQL 에는 feedback 조건이 없다. 이걸 빠뜨리면
        // 싫어요를 누른 턴이 요약(dedupeTurns 경유)에서는 빠지면서 아래 [Recent] 에는 **원문 그대로**
        // 들어간다. UI 가 "다음 대화 컨텍스트에서 제외"라고 약속한 것의 정반대이고, 원본 폴백
        // 경로(getHistory() 의 WHERE feedback <> 'DISLIKE')와도 어긋난다. 게다가 RAG 답변은
        // 2~3천 자라 그 한 건이 아래 문자 예산을 통째로 먹고 정상 턴을 밀어낸다.
        List<MemoryRepository.Turn> turns = dedupeTurns(memoryService.getRecentTurns(userId, threadId, version));
        if (turns.isEmpty()) return null;

        int budget = budgetChars;
        // 빈 요약 = 요약할 이전 턴이 없음(precompute 참고). 헤더만 남기면 LLM 에게 빈 섹션을
        // 보여주는 꼴이라 통째로 생략한다.
        String summaryBlock = summary.isEmpty() ? "" : "[Conversation Summary]\n" + summary;

        // §10.13 — Direct 턴에서 [Recent] 의 상한은 `recent-raw-turns` 가 아니라 **예산**이다.
        //
        // 그 값(기본 2)은 문서와 이력이 같은 창을 다툴 때 "원문으로 남길 최근 창"을 정하는 값인데,
        // Direct 에는 다툴 문서가 없다. 턴당 캡만 없애고 이 개수를 그대로 두면 예산을 30,000자로
        // 넓혀도 실제로 들어가는 것은 요약 2,000 + 최근 2턴 ≈ 5,500자에 머문다 — 넓힌 자리를
        // 아무도 쓰지 않는다. 들어갈 수 있으면 압축본보다 원문이 낫고, 예산이 그 경계를 정한다.
        //
        // 다만 예산만으로 두지는 않는다 — HistoryPolicy.promptTurnCap() 이 양쪽 모드에 같은 턴 수
        // 상한을 건다(창이 넉넉해도 열 턴 전 이야기가 원문으로 들어오면 지금 질문의 맥락이 흐려진다).
        // RAG 는 요약이 뺀 만큼(recent-raw-turns, 기본 2 — 만들 때 이미 그 상한으로 눌렸다)을 싣는다.
        int recentCount = askingDirect ? Math.max(cached.rawTurns(), promptTurnCap()) : cached.rawTurns();
        List<MemoryRepository.Turn> recent =
                turns.subList(Math.max(0, turns.size() - recentCount), turns.size());

        // Reserve the "[Recent]" header up front so the budget check stays honest even before we
        // know whether any recent turn fits; unused reservation is harmless (conservative).
        String recentHeader = "\n\n[Recent]\n";
        int used = summaryBlock.length() + recentHeader.length();
        StringBuilder recentSb = new StringBuilder();
        int rawTurns = 0;
        for (int i = recent.size() - 1; i >= 0; i--) {
            MemoryRepository.Turn t = recent.get(i);
            String entry = "Q: " + t.question() + "\nA: "
                    + HistoryPolicy.renderAnswer(t.answer(), t.responseMode(), askingDirect,
                                                 t.directMode()) + "\n\n";
            if (used + entry.length() > budget) break;
            recentSb.insert(0, entry);
            used += entry.length();
            rawTurns++;
        }

        // 원문이 가져온 턴 전부를 담았으면 요약은 순수한 중복이다 — 같은 대화를 압축본과 원문으로
        // 두 번 싣게 된다. 빼면 예산이 남을 뿐이라 위 계산을 다시 할 필요도 없다.
        // (일부만 담긴 경우의 겹침은 요약 상한 `SUMMARY_MAX_SUMMARY_CHARS` 만큼으로 묶여 있어,
        //  넓어진 예산 안에서는 무시할 만한 크기다.)
        if (rawTurns == turns.size()) summaryBlock = "";

        StringBuilder sb = new StringBuilder(summaryBlock);
        if (recentSb.length() > 0) sb.append(recentHeader).append(recentSb);
        String result = sb.toString().strip();

        // 요약도 비고 예산에 들어간 최근 턴도 없으면 줄 게 없다 — null 을 돌려 호출자가 원본
        // 폴백을 쓰게 한다(빈 문자열을 주면 "이력 없음"으로 확정돼 폴백 기회가 사라진다).
        if (result.isBlank()) return null;

        // Hard-cap guard: only reachable when the summary alone already exceeds the budget
        // (e.g. a very small LLM_MAX_TOKENS). Truncate so the invariant "never exceeds budget" holds.
        return result.length() > budget ? result.substring(0, budget).strip() : result;
    }

    /** Call after a new turn is persisted so the next precompute regenerates a fresh summary. */
    public void invalidate(String userId, String threadId, String version) {
        Key key = new Key(userId, threadId, version);
        summaryCache.remove(key);
        lastPrecomputeAt.invalidate(key);
    }

    // Normalizes + keeps only the latest occurrence of each distinct question (drops repeated/
    // resent questions), and honors the same DISLIKE hard-exclusion getHistory() applies (§6.9).
    // Returns turns (not rendered text) so buildSummaryInput() can decide per answer whether it
    // already carries its own "## 요약" section. Package-private for unit testing.
    //
    // **Every consumer of getRecentTurns() in this class must go through here.** That method's SQL
    // deliberately has no feedback filter (other callers want the raw rows), so this is the only
    // place the DISLIKE exclusion is applied on the summary path — both for the summary itself and
    // for buildContext()'s verbatim [Recent] block.
    List<MemoryRepository.Turn> dedupeTurns(List<MemoryRepository.Turn> turns) {
        Map<String, MemoryRepository.Turn> byNormalizedQuestion = new LinkedHashMap<>();
        for (MemoryRepository.Turn t : turns) {
            if ("DISLIKE".equals(t.feedback())) continue;
            byNormalizedQuestion.put(normalize(t.question()), t);
        }
        return List.copyOf(byNormalizedQuestion.values());
    }

    private static String normalize(String s) {
        return s == null ? "" : s.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private String truncate(String s) {
        int max = props.summarySafe().maxSummaryChars();
        return s.length() > max ? s.substring(0, max) : s;
    }
}
