package com.example.ragagent.service;

import com.example.ragagent.agent.AgentGraph;
import com.example.ragagent.agent.AgentState;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.MarkdownNoiseNormalizer;
import com.example.ragagent.model.DocName;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.ResponseMode;
import com.example.ragagent.model.SentPrompt;
import com.example.ragagent.model.SourcePage;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.exception.LlmContextOverflowException;
import com.example.ragagent.llm.LlmProvider;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.PromptBudget;
import com.example.ragagent.llm.PromptSizeLog;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.llm.TokenEstimator;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.StreamFailover;
import com.example.ragagent.llm.ThinkingControl;
import com.example.ragagent.llm.ThinkingBudget;
import com.example.ragagent.llm.ThinkingLevel;
import com.example.ragagent.llm.ThinkingSite;
import com.example.ragagent.security.PromptInjectionGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Generates a structured answer from retrieved documents (Call 1),
 * then evaluates evidence sufficiency via a separate LLM call (Call 2).
 *
 * execute()          — existing blocking path (used by non-streaming flow)
 * executeStreaming()  — streams Call 1 tokens via GraphListener, Call 2 stays blocking
 */
@Service
public class AnswerService {

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    private static final int MAX_ANSWER_LEN = 20_000;

    /** Cap for the evaluator's explanation — see {@link #normalizeOneLine}. */
    private static final int MAX_EVAL_REASON_LEN = 200;

    /** Cap for the environment-dependent-value note — shown to the user, so a little more room. */
    private static final int MAX_ENV_NOTE_LEN = 300;

    /**
     * Ceiling on the evidence block sent to the evaluator — see {@link #buildEvalExcerpts}.
     *
     * <p><b>This is a safety valve for a pathological configuration, not a working limit.</b> The
     * real bound on the evidence block is {@code topK × chunk-size} (default 10 × 1500 = 15,000),
     * which sits well under it; a normal turn never meets this cap, and a turn that does has
     * already lost documents from the verification window.
     *
     * <p>Sizing follows the <b>evaluation call</b>, not the answer call, because the eval call is
     * the largest single request this app makes — it carries the question, the full answer, the
     * same excerpts, and the response schema at once. Budgeting Korean at ~1 token/char, the
     * non-excerpt part is roughly 4,900 tokens (eval system prompt ~1,570 + schema ~250 + question
     * + a ~3,000-char answer), and the reply reserves {@link #MAX_EVAL_OUTPUT_TOKENS}. At 32,000
     * the whole call lands near ~39,000 tokens, which needs a 64k-class context window; on a
     * 32k model the effective ceiling is closer to 20,000 chars and must come from {@code topK} /
     * {@code chunk-size} rather than from this constant. See OPERATOR_MANUAL §8.
     */
    static final int MAX_EVAL_EXCERPT_CHARS = 32_000;   // §6.31 이력 제외 부스트의 상한도 이 값을 읽는다(RetrievalService)

    /**
     * Output cap for the evaluation call only.
     *
     * <p>Without it the call inherits the provider's baked-in default ({@code app.llm.max-tokens})
     * and reserves the operator's entire completion budget for a reply that is a handful of JSON
     * fields — on a narrow context window that reservation, not the evidence, is what pushes the
     * request over {@code n_ctx}. Strict servers reject it outright; llama-server clamps generation
     * and can return nothing, which surfaces as {@code [EVAL] 검증기가 빈 응답} with
     * {@code outputTokens=0}.
     *
     * <p>Deliberately generous for what the schema needs (~400 tokens: two short Korean sentences
     * plus a small array): a model that emits a brief reasoning preamble into content must still
     * reach the JSON, since a truncated reply parses as a failure and degrades to
     * {@link #withoutVerdict} — trading a verdict for tokens is the wrong side of that bargain.
     * Clamped by the configured ceiling so it can never exceed what the operator allows.
     *
     * <p>이 값은 <b>기본 예약</b>이다 — 생각이 켬으로 나가면 여유가 더해진다(§6.29 ④, {@code ThinkingBudget}).
     * 그래서 이 상수를 직접 읽는 자리는 {@link #evalBaseReservation} 하나뿐이고, 예약을 믿는 다른 자리(이 클래스의
     * 발췌 예산·크기 로그, {@code RetrievalService} 의 컨텍스트 여유 판단)는 {@link #evalReservation} 을 지난다 —
     * 한 곳이라도 이 숫자를 직접 빼면 예산이 실제 요청과 갈라진다({@code ThinkingSiteConventionTest}).
     */
    private static final int MAX_EVAL_OUTPUT_TOKENS = 2_048;

    /**
     * 답변 프롬프트의 <b>섹션 머리말과 구분선</b>({@code [이전 대화]}·{@code [검색된 문서]}·
     * {@code [질문]}·문서 사이 {@code ---}·{@code [파일명 | p.N]} 라벨)이 차지하는 몫.
     *
     * <p>시스템 프롬프트는 여기 포함되지 않는다 — 그쪽은 {@code fitToBudget()} 이 실제로 세기
     * 때문이다. 예전에는 둘을 합쳐 2,000 으로 뭉뚱그렸는데, 모드·로케일마다 시스템 프롬프트 길이가
     * 크게 다르고(S 는 N 보다 훨씬 짧다) 그 차이만큼 좁은 창에서 문서를 괜히 버렸다.
     *
     * <p>남은 이 값은 라벨·구분선처럼 문서 개수에 비례하는 잔돈이라 상수로 둔다. 실제로는 topK 10 ·
     * 라벨 30자 기준 100 토큰 안쪽이므로, 넉넉한 쪽(200)으로 잡아도 예산에 거의 영향이 없다.
     */
    private static final int ANSWER_PROMPT_SECTION_OVERHEAD_TOKENS = 200;

    /**
     * single evaluation call returns both gates, plus one sentence explaining a failure.
     * {@code reason} is advisory only — it never affects routing or retry decisions, so a model
     * that returns it empty (or omits it) degrades to today's behavior rather than breaking.
     *
     * <p>{@code envNote} carries the other half of that contract: paths, hosts/ports, URLs and
     * environment-variable values legitimately differ between the machine a document was written
     * on and the one the reader is using, so the eval prompt forbids failing {@code grounded} on
     * those alone and asks for this note instead. Unlike {@code reason} it is kept on a
     * <em>passing</em> turn too — it is an advisory for the reader ("substitute your own path"),
     * not a verdict about the answer.
     */
    private record EvalOutput(boolean sufficient, boolean grounded, String reason, String envNote,
                              List<Integer> usedDocs) {}

    /**
     * C(응용) 전용 검증 결과 (§6.24 Step 2-d) — {@link EvalOutput}과 <b>필드가 다르다</b>.
     *
     * <p>기존 {@code grounded}("답변의 핵심 주장이 발췌에 근거하는가")는 창의 답변에서 정의상 항상
     * false다. 그 판정을 그대로 태우면 CRITIC이 재시도를 걸어 ANSWER·EVAL·RETRIEVAL을 각각 3회
     * (기본 {@code max-retry-count}=2) 태우고 끝에 미검증 경고까지 붙인다 — 표준 턴 164초 기준
     * 8분짜리 턴이다. 그렇다고 S처럼 검증을 통째로 끄면 C 고유의 위험(문서에 없는 API 발명)이
     * 무방비가 된다. 그래서 <b>끄지 않고 기준만 바꿔 끼운다</b>: "문서를 조합해 새로 만들었다"는
     * 통과, "문서에 없는 함수를 발명했다"는 실패.
     *
     * <p>{@code apiGrounded}는 그대로 {@code AgentState.grounded}에 실린다 — CRITIC은 그 불린
     * 하나만 소비하므로 <b>{@code CriticService} 코드 변경이 0</b>이다.
     *
     * <p>{@code inventedSymbols}는 재시도를 걸지 <b>않는다</b>(UI 경고 전용). 별도 왕복이 아니라
     * 같은 호출이 이미 답변과 전 발췌를 나란히 들고 있어 따라오는 값이다.
     *
     * <p>{@code usedDocs}는 일부러 없다 — C 답변은 발췌를 인용하는 게 아니라 재료로 삼아 새로
     * 쓰는 것이라 "몇 번 조각을 근거로 썼는가"가 성립하지 않는다. 빈 리스트로 두면
     * {@code AnswerAttribution}이 신호 없이 순수 어휘 매칭으로 degrade한다(설계된 폴백).
     */
    private record CreativeEvalOutput(boolean sufficient, boolean apiGrounded,
                                      List<String> inventedSymbols, String envNote) {}

    private final LlmRouter llmRouter;
    private final MessageSource messageSource;
    private final AppProperties props;
    private final ProviderContextWindows contextWindows;
    /**
     * {@code "usedDocs": [ … ]} 한 덩어리. 중첩 대괄호를 허용하지 않아 배열 끝에서 반드시 멈춘다 —
     * 값이 정수 목록이라 중첩이 나올 자리가 없고, 그 덕에 뒤따르는 필드를 삼킬 수 없다.
     */
    private static final Pattern USED_DOCS_ARRAY =
            Pattern.compile("(\"usedDocs\"\\s*:\\s*)\\[[^\\[\\]]*\\]");

    private final BeanOutputConverter<EvalOutput> evalConverter =
            new BeanOutputConverter<>(EvalOutput.class, com.example.ragagent.llm.LenientJson.MAPPER);
    private final BeanOutputConverter<CreativeEvalOutput> creativeEvalConverter =
            new BeanOutputConverter<>(CreativeEvalOutput.class, com.example.ragagent.llm.LenientJson.MAPPER);

    /** 버전이 둘 이상인 배포에서만 이름에 버전을 붙인다 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    /** 문서가 하나도 없는 버전인지 묻는다 — 세터 주입, 없으면 묻지 않는다. */
    private com.example.ragagent.ingestion.DocRegistry docRegistry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocRegistry(com.example.ragagent.ingestion.DocRegistry docRegistry) {
        this.docRegistry = docRegistry;
    }

    /** 채팅 답변 스트리밍({@code stream=true})의 단일 경로 — 생각 수준·생각 델타·거부 재시도·관측(§6.29 3단계). */
    private final AnswerStreamer answerStreamer;
    /** 출력 예약의 생각 여유(§6.29 ④) — 답변·검증 예산이 이것을 지난다. */
    private final ThinkingBudget thinkingBudget;

    @org.springframework.beans.factory.annotation.Autowired
    public AnswerService(LlmRouter llmRouter, AppProperties appProperties, MessageSource messageSource,
                         ProviderContextWindows contextWindows, AnswerStreamer answerStreamer,
                         ThinkingBudget thinkingBudget) {
        this.llmRouter = llmRouter;
        this.messageSource = messageSource;
        this.props = appProperties;
        this.contextWindows = contextWindows;
        this.answerStreamer = answerStreamer;
        this.thinkingBudget = thinkingBudget;
    }

    /**
     * 생각 제어 없는 축약 — 사이트·수준을 보지 않는 테스트용(스트리밍 요청에 아무 필드도 싣지 않고, 예산에 생각 여유를
     * 더하지 않는다).
     */
    public AnswerService(LlmRouter llmRouter, AppProperties appProperties, MessageSource messageSource,
                         ProviderContextWindows contextWindows) {
        this(llmRouter, appProperties, messageSource, contextWindows, AnswerStreamer.withoutThinkingControl(),
                ThinkingBudget.none());
    }

    /**
     * 이 턴을 받을 프로바이더의 입력 예산 — 모르면 {@code null}(= 자르지 않는다).
     *
     * <p>어느 프로바이더가 받을지는 라우터가 정하므로 먼저 물어본다. 물어본 뒤 실제 호출 사이에
     * 답이 달라질 수 있지만(서킷 브레이커가 그 사이 열리거나 닫히는 경우), 그 경우 대체되는 것은
     * 보통 <b>다른 역할</b>의 프로바이더 — 즉 창이 더 큰 클라우드 — 라 결과는 "덜 잘랐어야 했는데
     * 더 잘랐다" 쪽이다. 같은 우선순위의 형제는 같은 모델을 돌리는 부하분산 쌍이라(§6.21) 창이
     * 같다. 어느 쪽이든 초과를 부르는 방향은 아니다.
     *
     * <p>출력 예약은 이 모드가 실제로 붙일 {@code maxTokens} 다. 스트리밍은 캡을 붙이지 않지만
     * 답변이 자라날 자리는 여전히 필요하므로 같은 값을 <b>예상 분량</b>으로 잡아 둔다 — 입력이 창을
     * 꽉 채우면 생성할 자리가 없어 결국 같은 초과가 난다.
     */
    private PromptBudget budgetFor(AgentState state, String providerName, boolean streaming) {
        int window = contextWindows.tokensOrZero(providerName);
        if (window <= 0) return null;   // 창을 모른다 — 추측으로 근거를 버리지 않는다
        return new PromptBudget(window, answerReservation(state, providerName, streaming).tokens());
    }

    /** 이 턴의 답변 호출이 출력에 잡아 둘 자리 — 기본 예약({@link #outputReservation}) + 생각 여유. */
    private ThinkingBudget.Reservation answerReservation(AgentState state, String providerName, boolean streaming) {
        return answerReservation(thinkingBudget, answerSite(state), providerName, state.responseMode(), streaming,
                props.llmSafe().maxTokens());
    }

    /**
     * 답변 호출의 출력 예약 — 모드의 기본 예약({@link #outputReservation})에 생각 여유를 더한 것(§6.29 ④). 답변 예약을
     * 믿는 세 자리(이 클래스의 입력 예산, {@code DirectAnswerService} 의 이력 안전망, {@code MemoryService} 의 Direct
     * 이력 예산)가 이 함수 하나를 지난다 — 기본 예약을 직접 빼는 자리가 있으면 예산이 실제 요청과 갈라진다.
     *
     * @param site     이 답변의 호출 지점(RAG·Direct 사이트) — 생각 수준을 정한다
     * @param provider 받을 것으로 라우터가 답한 프로바이더
     */
    static ThinkingBudget.Reservation answerReservation(ThinkingBudget budget, ThinkingSite site, String provider,
                                                        ResponseMode mode, boolean streaming, int configuredMaxTokens) {
        return answerReservation(budget, site, budget.level(site), provider, mode, streaming, configuredMaxTokens);
    }

    /**
     * 위 함수를 <b>가정한 수준</b>으로 — {@code /settings} 미리보기가 네 수준을 모두 재는 자리다. 설정값으로 부르는 위
     * 오버로드가 이 함수에 수준만 넘기므로 둘은 같은 식을 지난다(§6.29 ⑦-바).
     */
    static ThinkingBudget.Reservation answerReservation(ThinkingBudget budget, ThinkingSite site, ThinkingLevel level,
                                                        String provider, ResponseMode mode, boolean streaming,
                                                        int configuredMaxTokens) {
        return budget.reservation(site, level, provider, outputReservation(mode, streaming, configuredMaxTokens));
    }

    /**
     * 검증 호출의 기본 예약 — {@link #MAX_EVAL_OUTPUT_TOKENS} 를 설정 상한으로 누른 것. 요청 옵션({@link #evalOptions})이
     * 이 값을 싣고, 생각 여유는 받는 프로바이더가 정해진 뒤 {@code ThinkingControlChatModel} 이 더한다. 설정이 0 이하
     * (프로바이더 기본값)면 요청에는 싣지 않지만 예산은 이 상수를 기준으로 잡는다(예전 동작 그대로).
     */
    private static int evalBaseReservation(int configuredMaxTokens) {
        int cap = MAX_EVAL_OUTPUT_TOKENS;
        return configuredMaxTokens > 0 ? Math.min(configuredMaxTokens, cap) : cap;
    }

    /**
     * 검증 호출의 출력 예약 — 기본 예약 + 생각 여유(§6.29 ④). 검증 예약을 믿는 자리(발췌 예산 · 크기 로그 ·
     * {@code RetrievalService} 의 재시도 컨텍스트 여유)가 이 함수 하나를 지난다.
     */
    static ThinkingBudget.Reservation evalReservation(ThinkingBudget budget, ThinkingSite evalSite, String provider,
                                                      int configuredMaxTokens) {
        return evalReservation(budget, evalSite, budget.level(evalSite), provider, configuredMaxTokens);
    }

    /** 위 함수를 <b>가정한 수준</b>으로 — 미리보기용({@link #answerReservation(ThinkingBudget, ThinkingSite, ThinkingLevel, String, ResponseMode, boolean, int)} 와 같은 이유). */
    static ThinkingBudget.Reservation evalReservation(ThinkingBudget budget, ThinkingSite evalSite, ThinkingLevel level,
                                                      String provider, int configuredMaxTokens) {
        return budget.reservation(evalSite, level, provider, evalBaseReservation(configuredMaxTokens));
    }

    private ThinkingBudget.Reservation evalReservation(AgentState state, String provider) {
        return evalReservation(thinkingBudget, state.responseMode().evalThinkingSite(), provider,
                props.llmSafe().maxTokens());
    }

    /**
     * 이 호출이 출력에 잡아 둬야 할 <b>기본</b> 자리 — 생각 여유는 따로 더한다. 예산은 이 값을 직접 쓰지 말고
     * {@link #answerReservation(ThinkingBudget, ThinkingSite, String, ResponseMode, boolean, int)} 을 지날 것(§6.29 ④).
     * package-private 인 이유는 기본 예약의 식을 테스트가 따로 고정하기 때문이다.
     *
     * <p><b>블로킹은 우리가 보내는 값 그대로다.</b> {@code answerOptions()} 가
     * {@code maxTokens = ResponseMode.maxTokens(설정값)} 을 실어 보내고 서버는 그만큼을 실제로
     * 예약하므로, 예산에서도 같은 값을 빼야 계산이 맞는다.
     *
     * <p><b>스트리밍은 아무것도 보내지 않는다</b>(토큰 단위 UX 때문에 캡을 붙이지 않는다). 그래서
     * 서버가 예약하는 것이 아니라 <b>답변이 자랄 자리</b>가 필요할 뿐인데, 예전에는 여기에도 블로킹과
     * 같은 값을 뺐다 — N 기준 7,000 이다. 그건 <b>폭주 방지선</b>이지 예상 분량이 아니다: §6.24 의
     * 실측이 목표를 5,000자로 줘도 3,047자, 10,000자로 줘도 3,187자가 나온다고 기록하고 있다.
     * 쓰지도 않을 자리를 비워 두느라 근거 문서가 밀려났다.
     *
     * <p>그래서 스트리밍은 {@link ResponseMode#minChars()} 로 낮춘다 — 그 모드가 "이만큼은 쓰겠다"고
     * 정한 값이라 예상 분량의 근사로 맞고(N 5,000 은 실측 3,047 대비 60% 여유), 새 상수를 만들지
     * 않으며, 여전히 블로킹 예산을 넘지 않는다({@code min}). 설정 상한이 작으면 그쪽이 이긴다.
     */
    static int outputReservation(ResponseMode mode, boolean streaming, int configuredMaxTokens) {
        int blocking = mode.maxTokens(configuredMaxTokens);
        return streaming ? Math.min(blocking, mode.minChars()) : blocking;
    }

    /**
     * 답변 프롬프트에서 <b>줄일 수 없는</b> 몫 — 시스템 프롬프트 + 질문 + 검색 경고 + 섹션 머리말. {@link #fitToBudget} 이
     * 문서·이력에 남길 자리를 이 값으로 잰다. {@code /settings} 의 생각 수준 미리보기가 같은 함수로 "문서가 몇 개 들어가는가"를
     * 낸다(§6.29 ⑦-바). 첫 시도의 모양이다 — 재시도는 {@code [직전 시도 메모]} 를 더한다(아래 오버로드).
     */
    static long answerFixedCost(long systemTokens, long questionTokens, long warningTokens) {
        return answerFixedCost(systemTokens, questionTokens, warningTokens, 0);
    }

    /** 위 몫에 검증 실패 재시도의 {@code [직전 시도 메모]}({@link #retryFeedback})까지 — §6.30 고정비. */
    static long answerFixedCost(long systemTokens, long questionTokens, long warningTokens, long retryNoteTokens) {
        return systemTokens + questionTokens + warningTokens + retryNoteTokens + ANSWER_PROMPT_SECTION_OVERHEAD_TOKENS;
    }

    /** 검증 프롬프트에서 발췌를 뺀 고정 몫 — 시스템 프롬프트 + 답변 전문 + 질문 + 응답 스키마. */
    static long evalFixedCost(long systemTokens, long answerTokens, long questionTokens, long schemaTokens) {
        return systemTokens + answerTokens + questionTokens + schemaTokens;
    }

    /**
     * 검증 발췌에 쓸 수 있는 토큰 — 입력 예산에서 고정 몫을 뺀 것. 창을 모르면 0(= 토큰 예산 없음, 글자 상한만).
     *
     * @param reservation {@link #evalReservation} 의 결과 — 생각 여유까지 더한 예약. 숫자가 아니라 예약 자체를 받는 이유는
     *                    예산에 넘기는 출력 예약이 늘 {@code Reservation.tokens()} 여야 한다는 규칙({@code ThinkingSiteConventionTest})을
     *                    이 함수 안에서 지키게 하기 위해서다
     */
    static long evalExcerptBudget(int window, ThinkingBudget.Reservation reservation, long fixedCost) {
        if (window <= 0) return 0;
        return Math.max(0, new PromptBudget(window, reservation.tokens()).inputBudget() - fixedCost);
    }

    /** 검증 응답 스키마 — 두 검증 경로가 각자 실어 보내는 그 문자열이다(미리보기가 크기를 잰다). */
    static String evalSchema(boolean creative) {
        return creative ? new BeanOutputConverter<>(CreativeEvalOutput.class, com.example.ragagent.llm.LenientJson.MAPPER).getFormat()
                        : new BeanOutputConverter<>(EvalOutput.class, com.example.ragagent.llm.LenientJson.MAPPER).getFormat();
    }

    /**
     * 검증 발췌에 이 문서를 <b>더 실을 수 있는가</b> — {@link #buildEvalExcerpts} 가 문서마다 묻는 그 판정이다. 첫 문서는
     * 예산을 넘어도 늘 싣는다(전부 버리면 검증할 근거가 없다). 이 판정이 한 곳이어야 미리보기의 "발췌 k개"가 실제 요청과 갈라지지
     * 않는다.
     */
    static boolean excerptFits(int alreadyIncluded, int usedChars, int textChars,
                               long usedTokens, long tokens, long tokenBudget) {
        if (alreadyIncluded == 0) return true;
        boolean overChars = usedChars + textChars > MAX_EVAL_EXCERPT_CHARS;
        boolean overTokens = tokenBudget > 0 && usedTokens + tokens > tokenBudget;
        return !(overChars || overTokens);
    }

    /** 아직 프로바이더가 정해지지 않은 자리에서 쓰는 추정 — 라우터에게 "지금이라면 누구" 를 묻는다(답변 호출). */
    private String likelyProvider(AgentState state) {
        return likelyProvider(state, answerSite(state));
    }

    /** 같은 추정을 그 사이트의 라우팅으로 — 검증 호출의 예산은 검증 사이트가 받을 프로바이더 기준이어야 한다. */
    private String likelyProvider(AgentState state, ThinkingSite site) {
        return llmRouter.findProviderName(site.taskType(), site.routingMode(state.routingMode()));
    }

    /**
     * 이 턴의 답변 호출 지점(§6.29) — 응답 모드가 정한다. 생각 수준과 라우팅(작업 유형·모드)이 함께 여기서 나온다
     * ({@code ThinkingSite} 가 라우팅의 단일 출처).
     */
    private static ThinkingSite answerSite(AgentState state) {
        return state.responseMode().ragThinkingSite();
    }

    public AgentState execute(AgentState state) {
        AgentState noDocs = answerWithoutDocuments(state, GraphListener.NOOP);
        if (noDocs != null) return noDocs;
        return executeBlocking(state);
    }

    public AgentState executeStreaming(AgentState state, GraphListener listener) {
        AgentState noDocs = answerWithoutDocuments(state, listener);
        if (noDocs != null) return noDocs;
        return executeStreamingNormal(state, listener);
    }

    /**
     * 검색이 아무것도 돌려주지 않았을 때의 답변 — <b>LLM 을 부르지 않는다</b>.
     * 해당 없으면 {@code null} 을 돌려주고 평소 경로가 이어진다.
     *
     * <p><b>왜 부르지 않는가.</b> 문서가 없는 프롬프트로 답변을 받아 봐야 그 답변은 정의상
     * 근거가 없다. 그래서 검증이 {@code sufficient=false} 를 내고, 그래프는 재검색으로 되돌아가고,
     * 검색은 같은 이유로 다시 비어서 돌아온다 — 한 턴에 답변·검증 두 호출을
     * {@code 1 + maxRetryCount} 번 태우고 끝에 미검증 배지가 붙는다. 결과가 정해져 있는 왕복이다.
     * 게다가 그 사이 모델이 문서 없이 무언가를 지어낼 여지가 있는데, 이 앱에서 그것은 가장 비싼
     * 오답이다(사용자는 문서에 근거한 답으로 읽는다).
     *
     * <p><b>왜 {@code S} 로 남기는가.</b> 실제로 만들어진 것이 {@code ## 요약} 한 줄짜리 답변이라
     * 성격이 곧 S 다. 대화 버블의 두 글자 표기가 {@code RS} 가 되고(검색 축 R + 성격 S),
     * {@code S.skipsVerification()} 이 참이라 그래프가 CRITIC 도 건너뛴다 — 판정할 재료가
     * 애초에 없으므로 맞는 동작이다. 부수 효과로 {@code S.allowsSubmission()} 이 거짓이라
     * 좋아요로 지식 제안을 열 수 없는데, 이 문장이 공유 지식이 될 이유는 없으니 그대로 둔다.
     *
     * <p><b>왜 {@code grounded=false} 인가.</b> 이 앱의 규칙은 "판정을 읽지 못하면 통과가 아니라
     * 판정 없음"이고({@link #withoutVerdict}) 그때는 배지를 띄우지 않는다. 여기는 다르다 —
     * 검증을 <b>하지 못한</b> 것이 아니라 <b>할 근거 자체가 없는</b> 답변이고, 배지가 없으면
     * 화면에서 평범한 답변과 구분되지 않는다. 미검증 배지를 달고 사유를 툴팁으로 말한다
     * ({@code VerificationSnapshot.verdictTitle()} 이 {@code evalReason} 을 보여준다).
     */
    private AgentState answerWithoutDocuments(AgentState state, GraphListener listener) {
        if (!state.retrievedDocs().isEmpty()) return null;
        String answer = isEmptyVersion(state.version())
                ? messageSource.getMessage("chat.answer.no-documents.version", new Object[]{state.version()}, state.locale())
                : messageSource.getMessage("chat.answer.no-documents", null, state.locale());
        log.info("[ANSWER] 검색 결과 0건 — LLM 호출 없이 정형 응답 thread={} mode={}->S",
                state.threadId(), state.responseMode());
        // 스트리밍 클라이언트는 answer 노드 진입에서 단계 표시를 바꾸고 토큰으로 말풍선을 채운다.
        // 두 이벤트를 그대로 보내면 전송 경로가 평소와 같아져 클라이언트에 분기가 필요 없다.
        listener.onNodeEnter("answer");
        listener.onToken(answer);
        return state.toBuilder()
                .answer(answer)
                .responseMode(ResponseMode.S)
                .needsRetry(false)
                .grounded(false)
                .evalReason(messageSource.getMessage("chat.answer.no-documents.reason", null, state.locale()))
                .envNote(null)
                .usedDocIndices(List.of())
                .inventedSymbols(List.of())
                .build();
    }

    /**
     * 버전이 여럿인데 이 버전에는 문서가 하나도 없는가 — "관련 정보가 없다"고 답하면 문서에 그 내용이 없다는 뜻으로 읽힌다. 버전이 하나뿐인 배포의
     * 답은 예전 그대로다(문서가 없다는 안내는 준비 상태 알림이 따로 한다).
     */
    private boolean isEmptyVersion(String version) {
        if (docRegistry == null || !versions.multiple()) return false;
        try {
            return !docRegistry.hasDocuments(version);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 문서 하나의 머리표 — 쪽은 원본에 쪽이 있는 형식(pptx · pdf)에만 붙는다({@link SourcePage}). 없는 쪽을 적으면 모델이 답변에 옮긴다. */
    private String promptLabel(Document doc, String conversationVersion) {
        String page = SourcePage.of(doc.getMetadata());
        return "[" + promptName(doc, conversationVersion) + (page == null ? "" : " | p." + page) + "]";
    }

    /** 문서 이름 — 버전이 둘 이상이면 {@code 이름 (9.0)}. 모델이 다른 버전의 문서로 알고 답하지 않게 한다. */
    private String promptName(Document doc, String conversationVersion) {
        String name = DocName.of(doc.getMetadata(), "unknown");
        // Tool 결과처럼 문서가 아닌 것에는 버전이 없다
        String version = doc.getMetadata().get(MetaKey.DOC_ID) == null ? null
                : versions.labelOf(doc.getMetadata().getOrDefault(MetaKey.VERSION, conversationVersion));
        return version == null ? name : name + " (" + version + ")";
    }

    /**
     * 이 답변을 만든 프롬프트가 <b>실제로 실은 것</b>을 state 에 남긴다 — 사용자 안내, 출처의 {@code 미사용} 표시, 그리고
     * 재시도가 읽는 보낸 집합({@code lastSent}, §6.30).
     *
     * <p><b>안내가 필요한 이유는 출처 목록이 줄지 않기 때문이다.</b> 축소는 프롬프트에만 걸리고
     * {@code state.sources()} 는 검색된 전부를 그대로 들고 있어서, 안내가 없으면 사용자는 화면의
     * 출처 10개를 모델이 다 읽고 답한 것으로 믿는다. 실제로는 그중 몇 개만 프롬프트에 들어갔다.
     *
     * <p><b>실제로 보낸 시도의 {@link Fitted} 를 받는다.</b> 예전에는 호출이 끝난 뒤 예산 계산을 한 번 더 돌려 다시 만들었는데,
     * 그 재현은 늘 스트리밍 예약과 처음 고른 프로바이더 기준이라 블로킹 경로·PROGRESSIVE 업그레이드(창이 다른 프로바이더)에서
     * 보낸 것과 어긋날 수 있었다. 이제 재시도의 판단까지 이 값을 읽으므로 재현이 아니라 사실이어야 한다.
     *
     * <p>안내는 <b>덮어쓴다</b>(없으면 지운다) — 같은 턴의 앞 시도가 남긴 안내가 이번 답변의 프롬프트를 말하게 두지 않는다.
     */
    private static AgentState withSent(AgentState state, Fitted fitted) {
        SentPrompt sent = new SentPrompt(fitted.documents().stream().map(SentPrompt::keyOf).toList(),
                fitted.cut(), List.of());
        return state.toBuilder()
                .budgetNote(fitted.note())
                .sources(markExcludedSources(state.sources(), fitted.documents()))
                .lastSent(sent)
                .build();
    }

    /**
     * 프롬프트에 실리지 못한 출처에 표시를 남긴다 — 턴 단위 안내가 <b>몇 개</b>인지 말한다면 이쪽은
     * <b>어느 것</b>인지를 말한다.
     *
     * <p>위치가 아니라 {@code chunkId} 로 맞춘다. 출처 목록은 나중에 응답 참여도 기준으로 다시
     * 정렬되므로({@code SourceRef.DISPLAY_ORDER}) "뒤에서 N개"라는 위치 규칙은 화면에 닿기 전에
     * 무너진다. chunk id 를 모르는 출처(구 기록·폴백 경로)는 건드리지 않는다 — 확인할 수 없는 것을
     * 빠졌다고 표시하면 그 표시 자체를 믿을 수 없게 된다.
     *
     * <p>표시를 <b>켜기만 하지 않고 맞춘다</b> — 같은 턴의 앞 시도에서 빠졌던 출처가 이번 답변의 프롬프트에는 실렸을 수 있다.
     */
    private static List<SourceRef> markExcludedSources(List<SourceRef> sources, List<Document> keptDocs) {
        if (sources.isEmpty()) return sources;
        Set<String> keptIds = keptDocs.stream()
                .map(Document::getId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        return sources.stream()
                .map(s -> s.chunkId() == null ? s : s.withPromptExcluded(!keptIds.contains(s.chunkId())))
                .toList();
    }

    // ── Blocking paths ──────────────────────────────────────────────────────

    private AgentState executeBlocking(AgentState state) {
        final AgentState requested = state;   // 아래에서 state 를 다시 대입하므로 람다는 이쪽을 본다
        String systemPrompt = answerSystemPrompt(state.locale(), state.responseMode());
        ChatOptions options = answerOptions(state);
        Fitted[] sent = new Fitted[1];   // 성공한 시도가 실제로 실은 것 — withSent 가 읽는다
        Shrunk<LlmRouter.LlmResult> attempt = withShrinkRetry(requested, "ANSWER", () -> true,
                () -> answerShrinkLevels(requested, likelyProvider(requested), false, false), level -> {
            // 블로킹 — answerOptions() 가 maxTokens 를 실어 보내므로 그만큼 실제로 예약된다.
            Built built = buildAnswerPrompt(requested, likelyProvider(requested), false, level, false);
            sent[0] = built.fitted();
            ThinkingSite site = answerSite(requested);
            return llmRouter.executeGatedWithUsage(site.taskType(), site.routingMode(requested.routingMode()),
                    model -> model.call(buildPrompt(systemPrompt, built.text(), options)));
        });
        LlmRouter.LlmResult result = attempt.value();
        String answer = truncate(enforceSummaryOnly(result.text() == null ? "" : result.text(), state.responseMode()));
        state = withSent(state, sent[0]).toBuilder()
                     .accumulateTokens(result.inputTokens(), result.outputTokens())
                     .usedProvider(likelyProvider(state))
                     .answer(answer)
                     .build();
        return checkSufficiencyAndMaybeUpgrade(state, answer, null);
    }

    // ── Streaming paths ─────────────────────────────────────────────────────

    private AgentState executeStreamingNormal(AgentState state, GraphListener listener) {
        String systemPrompt = answerSystemPrompt(state.locale(), state.responseMode());
        final AgentState requested = state;   // 아래에서 state 를 다시 대입하므로 람다는 이쪽을 본다
        AtomicBoolean emitted = new AtomicBoolean();
        // 프로바이더 선택·퍼밋·장애 전환을 한 곳에서 한다 — 첫 토큰 전의 연결 거부·연결 타임아웃·5xx 는 그 프로바이더를
        // 차단하고 다음 프로바이더로 스트림을 다시 연다(StreamFailover). 블로킹 호출이 라우터에서 받던 보호를 채팅 화면도 받는다.
        StreamFailover.Served<Shrunk<Streamed>> served = StreamFailover.run(llmRouter,
                answerSite(requested).taskType(), answerSite(requested).routingMode(requested.routingMode()),
                emitted::get, p -> streamAnswer(p, requested, systemPrompt, listener, emitted, false));
        LlmProvider provider = served.provider();   // 전환이 있었다면 처음 고른 프로바이더가 아니다
        Shrunk<Streamed> attempt = served.value();
        state = withSent(state, attempt.value().fitted());
        String answer = truncate(enforceSummaryOnly(attempt.value().answer(), state.responseMode()));
        // streaming has no ChatResponse to read real usage from — record an approximate
        // (TokenEstimator) usage entry so /llm-usage isn't blind to the entire streaming chat path, and
        // reflect the same estimate in the per-turn total so the chat UI isn't stuck at 0/0.
        // 프롬프트는 **보낸 것을 그대로** 쓴다 — 다시 조립하면 fitToBudget 이 한 번 더 돌고, 그
        // 재현이 실제로 나간 값과 어긋날 여지도 남는다(Streamed 참고).
        String promptText = systemPrompt + attempt.value().userPrompt();
        llmRouter.recordApproxUsage(provider.name(), promptText, answer);
        int approxIn = (int) LlmRouter.approxTokens(promptText);
        int approxOut = (int) LlmRouter.approxTokens(answer);
        state = state.toBuilder().accumulateTokens(approxIn, approxOut).usedProvider(provider.name()).answer(answer).build();
        return checkSufficiencyAndMaybeUpgrade(state, answer, listener);
    }

    // ── Evaluation (sufficiency + grounding) + PROGRESSIVE ───────────────────

    private AgentState checkSufficiencyAndMaybeUpgrade(AgentState state, String answer, GraphListener listener) {
        // 검증을 건너뛰는 모드(현재 S): eval LLM 호출도, "응답 검증 중..." 인디케이터도, 재시도
        // 루프도 없다. AgentGraph가 같은 성질로 CRITIC을 건너뛰므로 두 게이트가 함께 꺼진다.
        // grounded는 null로 남는다(검증 미실행) — directMode와 같은 규약.
        if (state.responseMode().skipsVerification()) {
            return state;
        }
        // The blocking evaluate() call below can take several seconds to tens of seconds with no
        // token/stage event of its own — tell the streaming client to show a "verifying" indicator
        // instead of going silent between the last answer token and the next event.
        if (listener != null) listener.onVerifying();
        AgentState resultState = evaluate(state, answer, state.locale());
        // 재시도를 다 썼거나, 그래프가 곧 멈출 반려(같은 청크로 같은 이유 — AgentGraph 의 조기 종료)면 상위 모델로 올린다.
        // 두 번째 조건이 없으면 조기 종료가 PROGRESSIVE 의 업그레이드를 건너뛴다 — 업그레이드는 "소진" 뒤에만 오기 때문이다.
        if (state.routingMode() == RoutingMode.PROGRESSIVE
                && resultState.needsRetry()
                && (state.retryCount() >= props.maxRetryCountSafe()
                    || state.repeatsLastRejection(AgentState.RetryGate.INSUFFICIENT))) {
            try {
                return progressiveUpgrade(state, resultState, listener);
            } catch (RuntimeException e) {
                if (AgentGraph.cancelled(e)) throw e;
                // 1차 답변은 이미 완성돼 있다 — 상위 모델이 없거나 막혔다고 그것까지 버리지 않고, 그 답변의 판정과 함께 내보낸다.
                log.warn("[PROGRESSIVE] 업그레이드 실패 — 1차 답변을 그대로 쓴다 thread={}: {}", state.threadId(), e.getMessage());
            }
        }
        return resultState;
    }

    private AgentState progressiveUpgrade(AgentState state, AgentState resultState, GraphListener listener) {
        String systemPrompt = answerSystemPrompt(state.locale(), state.responseMode());
        // PROGRESSIVE 의 2차 — 대화의 모드가 아니라 품질 우선으로 간다(그래서 사이트의 모드를 쓰지 않는다).
        String premiumName;
        String premiumAnswer;
        int inputTokens, outputTokens;
        Fitted premiumFitted;
        // 2차는 재시도가 아니라 창이 다른 호출이므로 사다리를 처음부터 돈다(fresh — §6.30 C).
        if (listener != null) {
            AtomicBoolean emitted = new AtomicBoolean();
            // 일반 스트리밍과 같은 장애 전환 — 업그레이드 안내는 시도마다 그 프로바이더 이름으로 다시 나간다.
            StreamFailover.Served<Shrunk<Streamed>> served = StreamFailover.run(llmRouter,
                    answerSite(state).taskType(), RoutingMode.QUALITY_FIRST, emitted::get, p -> {
                        listener.onUpgrade(p.name());
                        return streamAnswer(p, state, systemPrompt, listener, emitted, true);
                    });
            premiumName = served.provider().name();
            Shrunk<Streamed> attempt = served.value();
            premiumAnswer = attempt.value().answer();
            premiumFitted = attempt.value().fitted();
            String promptText = systemPrompt + attempt.value().userPrompt();
            llmRouter.recordApproxUsage(premiumName, promptText, premiumAnswer);
            inputTokens = (int) LlmRouter.approxTokens(promptText);
            outputTokens = (int) LlmRouter.approxTokens(premiumAnswer);
        } else {
            LlmProvider premiumProvider = llmRouter.routeProvider(answerSite(state).taskType(), RoutingMode.QUALITY_FIRST);
            premiumName = premiumProvider.name();
            Fitted[] sent = new Fitted[1];
            Shrunk<LlmRouter.LlmResult> attempt = withShrinkRetry(state, "ANSWER-PREMIUM", () -> true,
                    () -> answerShrinkLevels(state, premiumProvider.name(), false, true), level -> {
                Built built = buildAnswerPrompt(state, premiumProvider.name(), false, level, true);
                sent[0] = built.fitted();
                return llmRouter.executeGatedWithUsage(
                        answerSite(state).taskType(), RoutingMode.QUALITY_FIRST,
                        model -> model.call(buildPrompt(systemPrompt, built.text(), answerOptions(state))));
            });
            premiumAnswer = attempt.value().text();
            premiumFitted = sent[0];
            inputTokens = attempt.value().inputTokens();
            outputTokens = attempt.value().outputTokens();
        }
        // 화면에 남는 것은 이 마지막 답변이다 — 안내·출처 표시·보낸 집합을 그 프롬프트 기준으로 다시 세운다. 업그레이드는
        // 창이 더 큰 프로바이더로 가는 일이 많아, 1차의 축소 안내가 그대로 남으면 화면이 실제보다 적게 봤다고 말한다.
        // 판정은 1차 답변의 것이라 함께 버린다 — 남기면 이 답변에 "미검증 — (1차의 사유)" 가 붙고, CRITIC 이 그 판정으로 재시도를 걸어
        // 상위 모델의 답변을 다시 1차 모델의 것으로 바꾼다.
        resultState = withoutVerdict(withSent(resultState, premiumFitted));
        return resultState.toBuilder()
                          .answer(truncate(premiumAnswer))
                          .usedProvider(premiumName)
                          .premiumUpgraded(premiumName)
                          .accumulateTokens(inputTokens, outputTokens)
                          .build();
    }

    // ── 컨텍스트 초과 후 축소 재시도 (§6.26-9) ───────────────────────────────

    /**
     * <b>검증 호출</b>의 축소 재시도 상한. 검증 발췌는 한 번에 {@code app.llm.shrink-step}(기본 1) 개씩 꼬리부터 덜어내므로 기본
     * 설정에서 topK=10 이면 10→9→8→7→6→5 까지 간다. 답변 호출의 상한은 사다리가 정한다({@code PromptLadder.Plan.maxLevel} —
     * 이력 칸 수 + 문서 걸음 같은 5개).
     *
     * <p><b>왜 절반씩이 아닌가.</b> 처음에는 이진 축소였다 — 왕복이 log(n) 이라는 이유였는데, 그
     * 계산은 <b>왕복만</b> 세고 버려지는 근거는 세지 않는다. 사전 예산({@code fitToBudget})이 이미 창에
     * 맞춰 줄여 놓은 뒤라 여기까지 오는 초과는 대개 <b>아슬아슬하다</b>({@code TokenEstimator} 추정
     * 오차의 정상 범위가 0.75~1.35 다). 그런 초과에 문서를 반으로 자르면 한 개만 덜어내면 됐을 자리에서
     * 다섯 개를 버린다 — 답변은 나가지만 근거의 절반이 없는 답변이다.
     *
     * <p>대신 왕복이 늘어나므로 상한이 필요하다. 이 값과 {@code shrink-step} 의 곱이 <b>도달 가능한
     * 최대 축소폭</b>이고(기본값 조합에서 5개), 거기서도 안 들어가면 추정 오차가 아니라 설정 문제라
     * {@code RAG-LLM-003} 이 무엇을 고쳐야 하는지 이름을 대 주는 편이 낫다. 초과는 생성 전에 거절되므로
     * 실패한 시도의 왕복은 빠르다 — 느린 것은 마지막 성공한 호출 하나뿐이다.
     */
    private static final int MAX_EVAL_SHRINK_ATTEMPTS = 5;

    /** 성공한 시도의 결과와 <b>그때의 축소 단계</b>. */
    private record Shrunk<T>(T value, int level) {}

    /**
     * 컨텍스트 초과로 실패하면 프롬프트를 한 걸음 더 줄여 다시 시도한다 — 답변은 사다리의 다음 걸음(§6.30), 검증은 발췌
     * {@code app.llm.shrink-step} 개.
     *
     * <p><b>사전 예산이 있는데도 이것이 필요한 이유.</b> {@code fitToBudget} 은 {@code TokenEstimator}
     * 의 <b>추정</b> 위에 서 있고(창을 아예 모르면 아무것도 자르지 않는다), 추정이 빗나가면 그대로
     * 초과가 난다. 그때 사용자가 받는 것은 답변이 아니라 오류다 — 문서 몇 개만 덜어내면 답할 수
     * 있었는데도.
     *
     * <p><b>줄이는 것은 프롬프트지 요청이 아니다.</b> 라우터는 호출을 불투명한 클로저로 받아 프롬프트
     * 안을 못 보므로 이 재시도는 라우터가 아니라 <b>프롬프트를 조립하는 여기</b>에만 있을 수 있다.
     * 라우터의 프로바이더 순회(다른 프로바이더로 넘어가며 재시도)와는 층이 다르고 서로 방해하지
     * 않는다 — 저쪽이 "다른 곳에 물어본다"면 이쪽은 "더 작게 물어본다"다.
     *
     * <p><b>축소는 사용자에게 보여야 한다.</b> 답변 경로는 성공한 시도가 실제로 실은 것({@link Fitted})을 들고 나와
     * {@link #withSent} 가 안내 문구와 출처의 {@code 미사용} 표시를 그것과 맞춘다.
     *
     * @param canRetry  재시도해도 되는 상황인지 — 스트리밍은 <b>토큰이 하나라도 나갔으면</b> 안 된다
     *                  (화면에 앞부분이 두 번 찍힌다). 초과는 생성 전에 거절되므로 실제로는 늘 참이지만,
     *                  그 가정이 깨졌을 때 사용자가 보는 것이 중복 텍스트라 조건으로 못 박아 둔다.
     * @param maxLevels 이 호출에서 의미 있게 줄일 수 있는 횟수 — <b>첫 초과에서야</b> 묻는다(대부분의 호출은 초과하지 않고,
     *                  답변 쪽은 사다리를 다시 세워야 답할 수 있다)
     */
    private <T> Shrunk<T> withShrinkRetry(AgentState state, String tag, BooleanSupplier canRetry,
                                          IntSupplier maxLevels, IntFunction<T> attempt) {
        int maxLevel = -1;
        for (int level = 0; ; level++) {
            try {
                return new Shrunk<>(attempt.apply(level), level);
            } catch (RuntimeException e) {
                if (!isContextOverflow(e) || !canRetry.getAsBoolean()) throw e;
                if (maxLevel < 0) maxLevel = maxLevels.getAsInt();
                if (level >= maxLevel) throw e;
                log.warn("[SHRINK] {} 컨텍스트 초과 — 한 걸음 더 줄여 다시 시도한다(답변은 축소 사다리의 다음 걸음, "
                         + "검증은 발췌). thread={} 시도 {}/{} (app.llm.shrink-step={}). 사전 예산은 토큰 추정 위에 "
                         + "서 있어 여기까지 오는 일 자체는 정상이지만, 잦다면 app.search-top-k 를 "
                         + "낮추거나(핫, /settings) 프로바이더의 컨텍스트를 키우십시오.",
                        tag, state.threadId(), level + 1, maxLevel, props.llmSafe().shrinkStep());
            }
        }
    }

    /**
     * 블로킹 경로는 라우터가 {@link LlmContextOverflowException} 으로 바꿔 던지고, 스트리밍 경로는
     * {@code rawModel} 을 직접 호출해 <b>날것</b>(SDK 의 {@code OpenAIServiceException}, 스트리밍에서는 {@code CompletionException} 에 싸인)이 올라온다 — 둘 다 알아봐야 한다. 날것은 메시지가 서버 문장을 다 싣지 않을 수 있어 서버의
     * 문장이 메시지가 아니라 응답 본문에만 있다 — {@code LlmRouter.isContextOverflow} 가 그 본문까지 읽는다
     * ({@code LlmErrorText}).
     */
    static boolean isContextOverflow(Throwable t) {
        return t instanceof LlmContextOverflowException || LlmRouter.isContextOverflow(t);
    }

    /**
     * 답변 호출에서 의미 있게 줄일 수 있는 시도 횟수 — 사다리가 사전 예산 다음에 남겨 둔 걸음 수
     * ({@code PromptLadder.Plan.maxLevel}). 아무것도 바꾸지 않는 칸은 사다리에 없으므로 같은 요청을 되풀이하지 않는다
     * (문서 1개 · 이력 없음이면 0).
     */
    private int answerShrinkLevels(AgentState state, String providerName, boolean streaming, boolean fresh) {
        return ladderFor(state, providerName, streaming, fresh).plan().maxLevel(props.llmSafe().shrinkStep());
    }

    /** 검증 호출에서 의미 있게 줄일 수 있는 시도 횟수 — 검증에는 이력이 없어 발췌 걸음뿐이다. */
    private int evalShrinkLevels(AgentState state) {
        return Math.min(MAX_EVAL_SHRINK_ATTEMPTS,
                docShrinkSteps(state.retrievedDocs().size(), props.llmSafe().shrinkStep()));
    }

    /** 문서가 1개만 남을 때까지 필요한 시도 횟수. {@code n <= 1} 이면 0 — 더 줄일 것이 없다. */
    private static int docShrinkSteps(int n, int step) {
        int s = Math.max(1, step);
        return n <= 1 ? 0 : (n - 1 + s - 1) / s;
    }

    /**
     * 검증 발췌의 축소 재시도 — 시도마다 문서를 {@code step} 개씩 뒤(최저 관련도)부터 버린다.
     *
     * <p><b>최상위 문서는 남는다</b>: 다 버리면 검증할 근거가 없다.
     */
    private static List<Document> dropTail(List<Document> docs, int level, int step) {
        if (level <= 0 || docs.size() <= 1) return docs;
        int keep = Math.max(1, docs.size() - level * Math.max(1, step));
        return docs.subList(0, keep);
    }

    /** Shared raw Prompt construction for the non-fluent LlmRouter call sites (evaluation, PROGRESSIVE). */
    private static Prompt buildPrompt(String systemPrompt, String userPrompt, ChatOptions options) {
        List<org.springframework.ai.chat.messages.Message> messages =
                List.of(new SystemMessage(systemPrompt), new UserMessage(userPrompt));
        return options == null ? new Prompt(messages) : new Prompt(messages, options);
    }

    // ── Stream helpers ──────────────────────────────────────────────────────

    /**
     * 스트리밍 한 번의 결과 — 답변과 <b>실제로 보낸</b> 사용자 프롬프트.
     *
     * <p>프롬프트를 함께 돌려주는 이유: 스트리밍에는 사용량을 읽을 {@code ChatResponse} 가 없어
     * 호출부가 프롬프트 길이로 입력 토큰을 추정해야 하는데, 예전에는 그러려고 <b>같은 프롬프트를
     * 한 번 더 조립했다</b>. 그 재조립은 {@code fitToBudget()} 까지 다시 돌리는 데다(문서 토큰
     * 추정이 청크 수만큼 반복된다) 재현이지 사실이 아니다 — 실제로 보낸 것과 어긋날 여지를 남기느니
     * 보낸 값을 그대로 들고 나오는 편이 싸고 정확하다. 같은 이유로 그 프롬프트가 실은 것({@link Fitted})도 함께 나온다
     * ({@link #withSent}).
     */
    private record Streamed(String answer, String userPrompt, Fitted fitted) {}

    /**
     * <b>토큰이 하나라도 나갔으면 재시도하지 않는다</b> — 화면에 앞부분이 두 번 찍히기 때문이다.
     * 컨텍스트 초과는 생성이 시작되기 전에 거절되므로 실제로 그런 일은 없지만, 그 가정이 깨졌을 때
     * 사용자가 보는 것이 중복 텍스트라 조건으로 못 박는다. 나간 것이 없으면 {@code full} 도 비어
     * 있어 되감을 것이 없다.
     *
     * <p>{@code emitted} 는 호출부({@link StreamFailover})와 <b>공유</b>한다 — 같은 규칙("토큰이 하나라도 나갔으면 다시 열지
     * 않는다")을 프로바이더 장애 전환에도 적용하기 위해서다. 첫 토큰을 리스너에 넘기기 <b>전에</b> 세운다: 넘기는 도중 연결이
     * 끊겨 예외가 나도 "이미 나갔다"로 읽혀야 한다.
     */
    private Shrunk<Streamed> streamAnswer(LlmProvider provider, AgentState state, String systemPrompt,
                                          GraphListener listener, AtomicBoolean emitted, boolean fresh) {
        StringBuilder full = new StringBuilder();
        Built[] sent = {null};
        Shrunk<Void> attempt = withShrinkRetry(state, "ANSWER-STREAM", () -> !emitted.get(),
                () -> answerShrinkLevels(state, provider.name(), provider.stream(), fresh), level -> {
            // 조립은 여기서 한 번만 한다. 축소 재시도가 돌면 마지막 시도의 프롬프트가 남고,
            // 그것이 실제로 나간 값이다. 호출 전에 담아 두므로 호출이 실패해도 값이 비지 않는다.
            Built built = buildAnswerPrompt(state, provider.name(), provider.stream(), level, fresh);
            sent[0] = built;
            String userPrompt = built.text();
            // 생각 델타는 "나간 토큰"이 아니다 — 화면에 아무것도 찍히지 않았으므로 축소 재시도를 막지 않는다.
            try {
                callOrStream(provider, state, systemPrompt, userPrompt,
                        t -> { emitted.set(true); listener.onToken(t); full.append(t); }, listener::onThinking);
            } catch (RuntimeException e) {
                // 초과는 창을 다시 잴 근거다. 블로킹 경로는 라우터가 시도마다 걸지만, 여기서 난 초과는 축소 재시도가 삼키고
                // 더 작게 성공하면 StreamFailover → LlmRouter.failOver 까지 가지 않는다 — 그래서 시도마다 직접 알린다.
                if (isContextOverflow(e)) llmRouter.contextOverflowObserved(provider);
                throw e;
            }
            return null;
        });
        return new Shrunk<>(new Streamed(full.toString(), sent[0].text(), sent[0].fitted()), attempt.level());
    }

    /**
     * @param userPrompt 이미 조립된 사용자 메시지 — {@link #streamAnswer} 가 만들어 넘긴다.
     *                   여기서 다시 만들지 않는 이유는 그 조립이 <b>보낸 값</b>이어야 하기 때문이다
     *                   ({@link Streamed} 참고). {@code provider.stream()} 갈래에 따라 예산 계산의
     *                   {@code streaming} 플래그가 갈리므로, 호출부도 같은 조건으로 조립한다.
     * @param onThinking 생각 델타마다 — {@code stream=true} 갈래만 부른다(다른 갈래는 응답을 한 덩어리로 받아 생각
     *                   델타를 볼 수 없다)
     */
    private void callOrStream(LlmProvider provider, AgentState state, String systemPrompt,
                              String userPrompt, Consumer<String> tokenSink, Runnable onThinking) {
        if (provider.stream()) {
            // Bypass OpenAiChatModel.internalStream() which buffers ALL chunks via buffer(int,int)
            // before emitting, defeating real-time token delivery to the browser. 체인을 지나지 않으므로
            // 생각 수준·거부 재시도·관측·curl 로그는 AnswerStreamer 가 같은 규칙으로 한다(§6.29 3단계).
            // §6.18/§6.24 — 온도는 응답 모드가 고른다(일반/RAG 또는 창의). 채팅 화면이 실제로 쓰는 경로가 여기라,
            // 모드별 온도가 이 갈래를 빠뜨리면 그것이 중요한 모든 곳에서 보이지 않는다.
            answerStreamer.stream(provider, answerSite(state), systemPrompt, userPrompt,
                    answerTemperature(state.responseMode()), tokenSink, onThinking,
                    new AnswerStreamer.Trace(log, "[Answer]", state.threadId(), state.routingMode()));
        } else {
            // stream=false: still use streaming HTTP to stay compatible with local LLM servers
            // that do not support stream:false. Buffer all tokens and deliver as one chunk.
            StringBuilder buf = new StringBuilder();
            ChatClient.ChatClientRequestSpec spec = ChatClient.builder(provider.chatModel()).build().prompt();
            // ChatClient 2.0 은 옵션이 아니라 옵션 빌더를 받는다 — mutate() 가 모든 값을 이어받은 빌더를 준다.
            spec = spec.options(answerOptions(state).mutate());
            spec
                    .system(systemPrompt)
                    // stream=false 경로는 answerOptions() 를 붙여 보내므로 예약이 실제로 걸린다
                    // (프롬프트도 그 전제로 조립돼 넘어온다 — streamAnswer 참고).
                    .user(userPrompt)
                    .stream()
                    .content()
                    .doOnNext(buf::append)
                    .blockLast();
            if (!buf.isEmpty()) tokenSink.accept(buf.toString());
        }
    }

    /**
     * single LLM call evaluating both gates at once.
     * needsRetry is driven by sufficiency (the ANSWER-node gate); grounded is stored for the
     * CRITIC node to consume without a second LLM round-trip. The {@code docsPresent} guard below
     * is defensive only — a turn that retrieved nothing never reaches this method, since
     * {@link #answerWithoutDocuments} answers it without an LLM call and skips verification.
     *
     * <p>The same call also returns {@code reason} — one sentence naming what was missing. Without
     * it a failed verification is only ever observable as a boolean, so neither the user (who sees
     * a retry, or a 미검증 badge on the final answer) nor an operator reading the log can tell
     * whether the corpus lacks the content, the question was ambiguous, or the model over-claimed.
     * Asking for it in the evaluation call that is already being made costs no extra round-trip.
     * Only stored when a gate actually failed — a passing turn keeps {@code evalReason} null so
     * downstream code can treat non-null as "this turn has something to explain".
     *
     * <p>{@code envNote} follows the opposite rule and is kept regardless of the verdict: it exists
     * because environment-dependent values (paths, hosts, ports, env-var values) are no longer a
     * legitimate reason to fail {@code grounded} — the prompt routes them here instead — and the
     * reader still needs to be told which values to substitute for their own machine.
     *
     * <p>{@code usedDocs} (2단계 응답 참여도) rides along for the same reason {@code reason} does:
     * this call already holds the answer and every excerpt side by side, so asking which excerpt
     * numbers the answer actually drew on costs no extra round-trip. It is <b>advisory only</b> —
     * it never gates anything, a model that omits it degrades to pure lexical attribution, and it
     * can only narrow the candidate set, never manufacture a share (see {@code AnswerAttribution}).
     */
    private AgentState evaluate(AgentState state, String answer, Locale locale) {
        if (state.responseMode().usesCreativeEval()) {
            return evaluateCreative(state, answer, locale);
        }
        boolean docsPresent = !state.retrievedDocs().isEmpty();
        // 호출이 끝난 뒤 판정을 못 읽어도 토큰은 이미 썼다 — catch 에서 집계하려면 try 밖에 있어야 한다.
        LlmRouter.LlmResult[] spent = new LlmRouter.LlmResult[1];
        try {
            String systemPrompt = messageSource.getMessage(state.responseMode().evalPromptKey(), null, locale);
            EvalExcerpts[] used = new EvalExcerpts[1];
            LlmRouter.LlmResult result = withShrinkRetry(state, "EVAL", () -> true, () -> evalShrinkLevels(state), level -> {
                EvalExcerpts excerpts = evalExcerptsFor(state, answer, systemPrompt,
                        evalConverter.getFormat(), level);
                used[0] = excerpts;
                String evalPrompt = buildEvalPrompt(state, answer, excerpts.text(), evalConverter.getFormat());
                if (log.isDebugEnabled()) {
                    logPromptSize(evalPromptSize(state, "검증", systemPrompt, answer, excerpts,
                            evalConverter.getFormat(), level));
                }
                ThinkingSite site = state.responseMode().evalThinkingSite();
                return llmRouter.executeGatedWithUsage(site.taskType(), site.routingMode(state.routingMode()),
                        model -> model.call(buildPrompt(systemPrompt, evalPrompt, evalOptions(site))));
            }).value();
            spent[0] = result;
            EvalExcerpts excerpts = used[0];
            if (isEmptyVerdict(result)) {
                logEmptyVerdict("EVAL", state, result);
                return withoutVerdict(withTokensOf(state, result));
            }
            EvalOutput out = convertEvalOutput(result.text());
            boolean grounded = !docsPresent || out.grounded();
            // 근거 판정만 비운다 — sufficient("요청에 답했는가")는 발췌 완전성에 거의 의존하지 않고,
            // 그것까지 버리면 정당한 재시도·PROGRESSIVE 업그레이드 신호가 함께 사라진다.
            boolean groundedUnreliable = unreliableNegative(grounded, excerpts, state);
            Boolean groundedVerdict = groundedUnreliable ? null : grounded;
            boolean passed = out.sufficient() && (groundedUnreliable || grounded);
            String reason = passed ? null : normalizeOneLine(out.reason(), MAX_EVAL_REASON_LEN);
            String envNote = normalizeOneLine(out.envNote(), MAX_ENV_NOTE_LEN);
            if (!passed) {
                log.info("[EVAL] 검증 미통과 thread={} sufficient={} grounded={} reason={}",
                        state.threadId(), out.sufficient(), grounded, reason);
            }
            if (envNote != null) {
                log.debug("[EVAL] 환경 의존 값 안내 thread={} envNote={}", state.threadId(), envNote);
            }
            return state.toBuilder()
                    .accumulateTokens(result.inputTokens(), result.outputTokens())
                    .needsRetry(!out.sufficient())
                    .grounded(groundedVerdict)
                    .evalReason(reason)
                    .envNote(envNote)
                    .usedDocIndices(out.usedDocs())
                    .excludedDocIds(evictionsFor(state, out.sufficient(), out.usedDocs(), excerpts))
                    .lastSent(withReportedUse(state, out.usedDocs(), excerpts))
                    .build();
        } catch (Exception e) {
            log.warn("[EVAL] 검증 응답을 읽지 못했다 — 판정 없음으로 기록한다(재시도 없음, 배지 없음): {}",
                    e.getMessage());
            return withoutVerdict(withTokensOf(state, spent[0]));
        }
    }

    /**
     * 검증 JSON 을 읽되, <b>advisory 필드 하나가 판정을 데려가지 못하게</b> 한 번 더 시도한다.
     *
     * <p>실제로 관찰된 사고: 모델이 {@code "usedDocs": [1, D1, 도형 그룹, D2, …]} 를 냈다. 따옴표
     * 없는 맨 토큰은 JSON 값이 아니라 파서가 <b>문서 전체</b>를 실패로 처리하고, 바로 위에 멀쩡히
     * 들어 있던 {@code sufficient}/{@code grounded} 까지 함께 사라졌다 — 아무것도 게이팅하지 않는
     * 필드가 게이팅하는 두 필드를 죽인 셈이다({@code usedDocs} 는 코드 주석도 프롬프트도 advisory
     * 라고 못 박은 값이다).
     *
     * <p><b>타입을 바꾸는 것으로는 못 고친다</b> — {@code List<String>} 이어도 맨 토큰은 JSON 문법
     * 자체가 아니라서 파서가 먼저 죽는다. 그래서 <b>텍스트에서 그 배열만 비우고</b> 다시 읽는다.
     * 중첩 대괄호를 허용하지 않으므로({@code [^\[\]]*}) 배열 끝을 넘어가 다른 필드를 삼킬 수 없고,
     * 모양이 안 맞으면 원래 예외를 그대로 다시 던져 예전처럼 "판정 없음"으로 간다.
     *
     * <p>C(응용) 경로의 {@code inventedSymbols} 도 같은 성격의 advisory 지만 {@code List<String>}
     * 이라 모델이 따옴표를 붙이는 것이 자연스럽고, 아직 같은 사고가 관찰되지 않았다 — 관찰되면 같은
     * 방식으로 필드 이름만 바꿔 붙이면 된다.
     */
    private EvalOutput convertEvalOutput(String text) {
        try {
            return evalConverter.convert(text);
        } catch (Exception malformed) {
            Matcher m = USED_DOCS_ARRAY.matcher(text);
            if (!m.find()) throw malformed;
            EvalOutput salvaged = evalConverter.convert(m.replaceFirst("$1[]"));
            log.warn("[EVAL] usedDocs 가 깨져 그 값만 버리고 판정을 살렸다 — 모델이 [Dn] 라벨을 "
                     + "정수 대신 넣었을 가능성이 높다(응답 참여도는 어휘 매칭으로 degrade): {}",
                    malformed.getMessage());
            return salvaged;
        }
    }

    /**
     * 판정을 못 읽었어도 <b>토큰은 이미 썼다</b>. 예전에는 빈 응답 경로만 집계하고 파싱 실패 경로는
     * 원본 state 를 그대로 돌려줘, 같은 사고인데 한쪽만 {@code llm_usage} 와 턴 기록이 어긋났다.
     */
    private static AgentState withTokensOf(AgentState state, LlmRouter.LlmResult result) {
        return result == null ? state : state.toBuilder()
                .accumulateTokens(result.inputTokens(), result.outputTokens())
                .build();
    }

    /**
     * C(응용) 전용 검증 (§6.24 Step 2-d) — {@link #evaluate}와 <b>같은 자리, 같은 왕복 수</b>다.
     * 검증을 끄는 것이 아니라 판정 기준만 창의 모드에 맞게 바꿔 끼운다
     * ({@link CreativeEvalOutput} 참조).
     *
     * <p>{@code apiGrounded}는 그대로 {@code grounded}에 실린다 — CRITIC은 그 불린 하나만 보므로
     * {@code CriticService}는 한 줄도 바뀌지 않는다. 재시도를 거는 것은 {@code sufficient}(요청한
     * 산출물을 실제로 만들었는가)뿐이고, {@code inventedSymbols}는 <b>재시도를 걸지 않는다</b> —
     * 창의 모드에서 이름을 지어내는 것 자체는 실패가 아니고 그것을 문서 근거인 양 제시하는 것이
     * 문제라서, 다시 생성시키는 대신 독자에게 경고로 보여주는 편이 맞다.
     *
     * <p>파싱 실패 시의 폴백은 {@link #evaluate}와 같다 — {@link #withoutVerdict}(판정 없음).
     * 검증기 자체의 고장이 완성된 답변의 전달을 막아서는 안 되지만, 그렇다고 검증한 적 없는
     * 답변에 통과 배지를 달아 줘서도 안 된다.
     */
    private AgentState evaluateCreative(AgentState state, String answer, Locale locale) {
        // evaluate() 와 같은 이유로 try 밖에 둔다 — 판정을 못 읽어도 토큰은 집계돼야 한다.
        LlmRouter.LlmResult[] spent = new LlmRouter.LlmResult[1];
        boolean docsPresent = !state.retrievedDocs().isEmpty();
        try {
            String systemPrompt = messageSource.getMessage(state.responseMode().evalPromptKey(), null, locale);
            EvalExcerpts[] used = new EvalExcerpts[1];
            LlmRouter.LlmResult result = withShrinkRetry(state, "EVAL-C", () -> true, () -> evalShrinkLevels(state), level -> {
                EvalExcerpts excerpts = evalExcerptsFor(state, answer, systemPrompt,
                        creativeEvalConverter.getFormat(), level);
                used[0] = excerpts;
                String evalPrompt = buildEvalPrompt(state, answer, excerpts.text(),
                        creativeEvalConverter.getFormat());
                if (log.isDebugEnabled()) {
                    logPromptSize(evalPromptSize(state, "검증(C)", systemPrompt, answer, excerpts,
                            creativeEvalConverter.getFormat(), level));
                }
                ThinkingSite site = state.responseMode().evalThinkingSite();
                return llmRouter.executeGatedWithUsage(site.taskType(), site.routingMode(state.routingMode()),
                        model -> model.call(buildPrompt(systemPrompt, evalPrompt, evalOptions(site))));
            }).value();
            spent[0] = result;
            EvalExcerpts excerpts = used[0];
            if (isEmptyVerdict(result)) {
                logEmptyVerdict("EVAL-C", state, result);
                return withoutVerdict(withTokensOf(state, result));
            }
            CreativeEvalOutput out = creativeEvalConverter.convert(result.text());
            boolean apiGrounded = !docsPresent || out.apiGrounded();
            // 표준 검증과 같은 가드 — C 의 apiGrounded 도 "발췌에서 못 찾았다"는 부정 판정이라,
            // 발췌가 빠진 상태에서 나온 것이면 믿을 수 없다. 여기서도 sufficient 는 살린다.
            boolean groundedUnreliable = unreliableNegative(apiGrounded, excerpts, state);
            Boolean groundedVerdict = groundedUnreliable ? null : apiGrounded;
            boolean passed = out.sufficient() && (groundedUnreliable || apiGrounded);
            List<String> invented = out.inventedSymbols() == null ? List.of() : out.inventedSymbols();
            // 실패 사유는 발명된 이름 그 자체다 — 별도 필드를 만들면 SSE 페이로드·로그·툴팁 세 곳을
            // 모두 늘려야 하는데, evalReason 이 이미 그 셋을 지나가는 "한 문장 설명" 자리다.
            String reason = passed ? null
                    : normalizeOneLine(invented.isEmpty()
                            ? "요청한 산출물을 만들지 못했거나 문서에 없는 이름을 문서 근거로 제시함"
                            : "문서 발췌에 없는 이름을 문서에 있는 것처럼 사용: " + String.join(", ", invented),
                            MAX_EVAL_REASON_LEN);
            String envNote = normalizeOneLine(out.envNote(), MAX_ENV_NOTE_LEN);
            if (!passed) {
                log.info("[EVAL-C] 검증 미통과 thread={} sufficient={} apiGrounded={} invented={}",
                        state.threadId(), out.sufficient(), apiGrounded, invented);
            } else if (!invented.isEmpty()) {
                log.info("[EVAL-C] 통과했으나 미확인 심볼 보고 thread={} invented={}", state.threadId(), invented);
            }
            return state.toBuilder()
                    .accumulateTokens(result.inputTokens(), result.outputTokens())
                    .needsRetry(!out.sufficient())
                    .grounded(groundedVerdict)
                    .evalReason(reason)
                    .envNote(envNote)
                    .usedDocIndices(List.of())
                    .inventedSymbols(invented)
                    .build();
        } catch (Exception e) {
            log.warn("[EVAL-C] 창의 검증 응답을 읽지 못했다 — 판정 없음으로 기록한다"
                     + "(재시도 없음, 배지 없음): {}", e.getMessage());
            return withoutVerdict(withTokensOf(state, spent[0]));
        }
    }

    /**
     * 다음 재검색에서 밀어낼 청크를 고른다 — {@code sufficient=false} 재시도 전용.
     *
     * <p><b>여기서 계산하는 이유는 세 입력이 전부 이 자리에만 모여 있기 때문이다</b>: 직전 문서
     * 목록({@code state.retrievedDocs()}), 평가가 보고한 사용 문서({@code usedDocs}), 그리고 발췌가
     * 잘렸는지({@code excerpts.trimmed()}). 마지막 것은 {@code EvalExcerpts} 안에만 있어서
     * {@code RetrievalService} 로 옮기려면 그 사실을 상태에 실어 날라야 한다 — 판단을 데이터가 있는
     * 곳으로 가져오는 편이 데이터를 판단이 있는 곳으로 옮기는 것보다 낫다.
     *
     * <p>{@code grounded=false} 에는 적용하지 않는다: 그건 답변이 문서 <b>밖으로</b> 나간 경우라
     * 근거를 빼는 것이 방향상 반대다. 이 메서드가 {@code sufficient} 만 보는 이유다.
     *
     * <p>누적한다 — 직전에 밀어낸 청크는 다음 검색에서 다시 올라오면 안 된다. 그러지 않으면 교체가
     * 앞으로 나아가지 못하고 같은 자리를 오간다.
     */
    private static List<String> evictionsFor(AgentState state, boolean sufficient,
                                             List<Integer> usedDocs, EvalExcerpts excerpts) {
        if (sufficient) return state.excludedDocIds();
        // §6.30 A — 답변 프롬프트에 실린 것 안에서만 고른다. 실리지 않은 문서는 보이지도 않았으니 "안 쓰임"이 아니라 "모름"이다.
        Set<String> fresh = RetrievalEviction.selectAmongSent(state.retrievedDocs(),
                state.lastSent() == null ? null : state.lastSent().docKeys(), usedDocs, excerpts.included());
        if (fresh.isEmpty()) return state.excludedDocIds();
        List<String> merged = new ArrayList<>(state.excludedDocIds());
        fresh.stream().filter(id -> !merged.contains(id)).forEach(merged::add);
        log.info("[EVAL] 재시도에서 밀어낼 청크 {}개 (근거 미사용 + 하위 순위) thread={}",
                fresh.size(), state.threadId());
        return merged;
    }

    /**
     * 검증이 근거로 썼다고 보고한 문서를 보낸 집합에 붙인다 — 다음 재시도가 문서를 뺄 순서(§6.30 D)를 정하는 재료다. {@code [Dn]}
     * 은 검증 발췌의 번호(검색 결과 순서의 접두사)라, 재검색으로 목록이 바뀌기 전에 여기서 문서 키로 바꿔 둔다. 발췌 밖의 번호는
     * 버린다(모델이 지어낸 번호).
     */
    private static SentPrompt withReportedUse(AgentState state, List<Integer> usedDocs, EvalExcerpts excerpts) {
        SentPrompt sent = state.lastSent();
        if (sent == null) return null;
        List<String> keys = new ArrayList<>();
        if (usedDocs != null) {
            for (Integer n : usedDocs) {
                if (n == null || n < 1 || n > excerpts.included() || n > state.retrievedDocs().size()) continue;
                String key = SentPrompt.keyOf(state.retrievedDocs().get(n - 1));
                if (!keys.contains(key)) keys.add(key);
            }
        }
        return sent.withUsedDocKeys(keys);
    }

    /**
     * 축소된 근거로 내려진 <b>부정 판정</b>을 판정으로 인정할지 — 인정하면 안 된다.
     *
     * <p><b>비대칭이 핵심이다.</b> 발췌 일부가 빠진 채 나온 결과라도
     * <ul>
     *   <li>{@code grounded=true} 는 <b>믿을 수 있다</b> — 본 것만으로 근거를 찾았다는 뜻이고,
     *       문서를 더 보여준다고 그 근거가 사라지지 않는다.</li>
     *   <li>{@code grounded=false} 는 <b>믿을 수 없다</b> — "못 찾았다"인데, 빠진 그 문서에 있었을
     *       수 있다. 이것이 {@code .limit(5)} 사고의 정확한 모양이었다(#6~8 문서에만 있는 포트·경로를
     *       올바로 인용한 답변이 근거 없음 판정을 받음).</li>
     * </ul>
     *
     * <p><b>검증 호출이 이 앱에서 가장 큰 요청</b>이라 이 상황이 실제로 생긴다. 답변 호출과 달리
     * 검색 문서 위에 <b>답변 전문</b>이 통째로 얹히므로, 답변이 길어질수록 발췌에 남는 자리가
     * 줄어든다 — 즉 <b>답변이 길수록 검증이 보는 근거가 좁아진다</b>. 답변 호출은 통과했는데 검증만
     * 좁아지는 구간이 존재한다.
     *
     * <p>그래서 부정 판정이면 판정 자체를 버린다({@code grounded=null} = 판정 없음). 이 앱이 이미
     * 가진 상태라 새 UI가 필요 없고, 그 의미도 정확하다 — 배지도 재시도도 없다. <b>재시도를 걸지
     * 않는 것이 중요하다</b>: 재시도해도 답변 길이와 창은 그대로라 같은 축소가 반복되고, 재시도
     * 예산만 태운 뒤 미검증 배지가 붙는다.
     *
     * <p>거짓 통과를 만들지도 않는다 — {@code grounded=true} 를 위조하는 것이 아니라 판정을
     * 비우는 것이다('판정 없음' 규약 참고).
     *
     * <p><b>비우는 것은 {@code grounded} 뿐이다.</b> 같은 호출이 낸 {@code sufficient}("요청한 것에
     * 답했는가")는 발췌 완전성에 거의 의존하지 않는다 — 답변과 질문을 견주는 판단이다. 그것까지
     * 버리면 정당한 재시도와 PROGRESSIVE 업그레이드 신호가 함께 사라지는데, 업그레이드는 오히려
     * <b>창이 더 큰 프로바이더</b>로 가므로 이 상황에서 도움이 되는 쪽이다.
     */
    private static boolean unreliableNegative(boolean grounded, EvalExcerpts excerpts, AgentState state) {
        if (grounded || !excerpts.trimmed()) return false;
        log.warn("[EVAL] 근거 없음 판정을 버린다(판정 없음으로 기록) — 검증이 답변보다 적은 문서를 봤다: "
                 + "{}개 중 {}개. thread={} 답변 {}자. 답변이 길수록 발췌 자리가 줄어드는 구조라, "
                 + "이 판정은 문서가 빠져서 나온 것일 수 있다.",
                excerpts.total(), excerpts.included(), state.threadId(),
                state.answer() == null ? 0 : state.answer().length());
        return true;
    }

    /**
     * 검증 결과를 <b>읽지 못했을 때</b>의 상태 — 판정을 위조하지 않는다.
     *
     * <p>예전에는 이 자리에서 {@code grounded=true} 를 써넣었다. 재시도를 막는 것까지는 옳다
     * (검증기 고장이 이미 완성된 답변의 전달을 막아서는 안 된다). 틀린 것은 그 다음이었다 —
     * 그 {@code true} 가 그대로 {@code VerificationSnapshot} 으로 흘러가 <b>검증한 적 없는 답변에
     * '검증됨'(N) / '생성'(C) 배지</b>가 붙었다. 실제로 관찰된 사고가 그것이다: 창의 검증이 빈
     * 응답을 반환 → 파싱 실패 → 통과 처리 → 재시도({@code sufficient=false} 로 걸렸어야 할)도
     * 돌지 않고 파란 '생성' 배지까지 붙은 답변이 나갔다.
     *
     * <p>{@code grounded=null} 은 이 앱에서 이미 <b>"검증 미실행"</b>을 뜻하고, 그 상태는 끝까지
     * 그렇게 흐른다: {@code CriticService} 가 덮어쓰지 않고, {@code VerificationSnapshot.isEmpty()}
     * 가 참이 되어 {@code MemoryService.saveVerification()} 이 저장을 건너뛰며(컬럼 NULL),
     * {@code verdictLabel()} 과 {@code chat-stream.js} 의 {@code === true}/{@code === false} 비교가
     * 둘 다 배지를 그리지 않는다. 즉 새 UI 상태를 만드는 것이 아니라 <b>이미 있는 상태로 정직하게
     * 되돌리는 것</b>이다 — S 모드와 meta/Direct 턴이 늘 그렇게 표시돼 왔다.
     */
    private static AgentState withoutVerdict(AgentState state) {
        return state.toBuilder()
                .needsRetry(false)
                .grounded(null)
                .evalReason(null)
                .envNote(null)
                .usedDocIndices(List.of())
                .inventedSymbols(List.of())
                .build();
    }

    /**
     * 검증 호출이 빈 응답을 돌려줬는지. 빈 응답은 <b>깨진 JSON과 다른 사고</b>다 — 모델이 판정을
     * 내렸는데 형식이 틀린 것이 아니라, 아무것도 내지 못한 것이다. 두 경우의 처리는 같지만
     * (판정 없음) 원인이 달라 로그를 나눈다: 이 경로가 잦다면 프롬프트가 아니라 <b>요청 크기나
     * 모델 쪽</b>을 봐야 한다. 검증 호출은 이 앱에서 가장 큰 단일 요청이다 — 질문 + 답변 전문 +
     * {@link #buildEvalExcerpts} 발췌(topK × chunk-size, 상한 {@link #MAX_EVAL_EXCERPT_CHARS}) +
     * 응답 스키마가 한 번에 들어간다.
     */
    private static boolean isEmptyVerdict(LlmRouter.LlmResult result) {
        return result.text() == null || result.text().isBlank();
    }

    /** 빈 응답 진단 로그 — {@code outputTokens} 가 이 사고의 원인을 가르는 유일한 단서다. */
    private void logEmptyVerdict(String tag, AgentState state, LlmRouter.LlmResult result) {
        log.warn("[{}] 검증기가 빈 응답을 반환했다 — 판정 없음으로 기록한다(재시도 없음, 배지 없음). "
                 + "thread={} inputTokens={} outputTokens={} | outputTokens=0 이면 모델이 아무것도 "
                 + "내지 못한 것(컨텍스트 초과 의심), 0보다 크면 content 가 아닌 곳으로 나온 것"
                 + "(reasoning 모델).",
                tag, state.threadId(), result.inputTokens(), result.outputTokens());
    }

    /**
     * 두 검증 경로가 공유하는 발췌 조립 — 축소 단계까지 포함해서.
     *
     * <p><b>{@code total} 은 언제나 원본 문서 수다.</b> 재시도가 목록을 미리 줄여도
     * {@link EvalExcerpts#trimmed()} 는 여전히 참이 되고, 그래서 그 판정을
     * {@link #unreliableNegative} 가 "줄어든 근거로 내려진 부정 판정"으로 걸러 낸다 — 재시도로 답을
     * 받아 내는 것과 그 답을 곧이곧대로 믿는 것은 다른 문제다.
     */
    private EvalExcerpts evalExcerptsFor(AgentState state, String answer, String systemPrompt,
                                         String schema, int shrinkLevel) {
        return buildEvalExcerpts(dropTail(state.retrievedDocs(), shrinkLevel, props.llmSafe().shrinkStep()),
                evalExcerptTokenBudget(state, systemPrompt, answer, schema),
                state.retrievedDocs().size(), keepsHeadingNumbers(state));
    }

    /** 번호로 물은 턴인가 — 그때만 답변과 검증이 제목의 번호를 본다({@link PromptDocText}). 후속 질문은 다시 쓴 질문도 본다. */
    private static boolean keepsHeadingNumbers(AgentState state) {
        return PromptDocText.asksByNumber(state.question()) || PromptDocText.asksByNumber(state.effectiveSearchQuestion());
    }

    /** 두 검증 경로가 공유하는 사용자 메시지 — 차이는 시스템 프롬프트와 {@code format}(응답 스키마)뿐이다. */
    private static String buildEvalPrompt(AgentState state, String answer, String excerpts, String format) {
        return "[질문]\n%s\n\n[답변]\n%s\n\n[문서 발췌]\n%s\n\n%s"
                .formatted(PromptInjectionGuard.wrap(state.question()), answer, excerpts, format);
    }

    /**
     * 검증 호출의 발췌에 쓸 수 있는 토큰 수 — 창을 모르면 {@code 0}(= 토큰 예산 없음, 글자 상한만).
     *
     * <p><b>답변 호출과 따로 계산해야 한다.</b> 이 호출은 프롬프트 모양이 다르다: 검색 문서는 같지만
     * 거기에 <b>답변 전문</b>과 응답 스키마가 더 얹히고, 대화 이력은 빠진다. 답변 프롬프트가 예산에
     * 들어갔다는 사실이 검증 프롬프트도 들어간다는 보장이 되지 못하는 이유이고, 실제로 이 앱에서
     * 가장 큰 단일 요청은 답변이 아니라 이쪽이다.
     *
     * <p>출력 예약은 {@link #evalReservation} 이다 — 이 호출은 스스로 {@link #MAX_EVAL_OUTPUT_TOKENS} 로 조이고 생각이
     * 켜지면 여유가 더해지므로, 프로바이더의 일반 예약이 아니라 실제로 예약되는 값을 빼야 맞다.
     */
    private long evalExcerptTokenBudget(AgentState state, String systemPrompt, String answer, String schema) {
        String provider = likelyProvider(state, state.responseMode().evalThinkingSite());
        int window = contextWindows.tokensOrZero(provider);
        if (window <= 0) return 0;   // 창 모름 → 글자 상한만 적용(예전 동작 그대로)
        long fixed = evalFixedCost(TokenEstimator.estimate(systemPrompt), TokenEstimator.estimate(answer),
                TokenEstimator.estimate(state.question()), TokenEstimator.estimate(schema));
        return evalExcerptBudget(window, evalReservation(state, provider), fixed);
    }

    /**
     * @param text     프롬프트에 실린 발췌 블록
     * @param included 실제로 실린 문서 수
     * @param total    답변이 봤던 문서 수. {@code included < total} 이면 <b>검증이 답변보다 적은
     *                 근거를 보고 판정했다</b>는 뜻이고, 그 사실이 판정의 신뢰도를 가른다
     *                 ({@link #evaluate} 의 축소 가드 참고)
     */
    private record EvalExcerpts(String text, int included, int total) {
        boolean trimmed() { return included < total; }
    }

    /**
     * The evidence block the evaluator judges the answer against.
     *
     * <p><b>It must be the same evidence the answer was written from.</b> This used to send only
     * the first 5 documents while {@link #buildAnswerPrompt} passes all of {@code retrievedDocs}
     * ({@code app.search-top-k}, default 10) — so an answer correctly citing a value found only in
     * document #6-8 was judged against excerpts that could not contain it. Paths, ports, addresses
     * and other constants are exactly the facts this hits hardest: they live in a single chunk,
     * unlike a prose claim that gets restated across several.
     *
     * <p>A retry does not repair that. {@code RetrievalService} escalates {@code candidateK} — the
     * pool it searches — but the final cut is always {@code defaultTopK}, so the answer node keeps
     * seeing exactly topK documents and the evaluator keeps seeing the same first five of them. A
     * grounded=false caused by the window, rather than by the answer, therefore tends to reproduce
     * on every attempt and burn the whole retry budget before delivering a 미검증 answer.
     *
     * <p><b>같은 이유로 "답변에 실제로 쓰인 문서만 검증에 넣기" 는 하면 안 된다.</b> 어느 문서가
     * 쓰였는지는 이 호출이 <i>끝나야</i> 알 수 있고({@code usedDocs} 는 이 호출의 출력이며
     * {@code AnswerAttribution} 은 FINALIZE 에서 돈다), 설령 미리 안다 해도 <b>답변을 닮은 문서만
     * 골라 보여주고 채점하는 것</b>이 된다. 무엇보다 근거는 답변이 인용한 문서에만 있는 것이 아니다 —
     * 위 사고가 정확히 그 모양이었다.
     *
     * <p>Text is normalized with the same {@link MarkdownNoiseNormalizer} the answer prompt uses,
     * so both calls also see the same <em>form</em> of a value — the evaluator comparing a raw
     * {@code **8080**} against an answer written from the stripped {@code 8080} was its own small
     * source of false mismatches.
     *
     * <p>{@link #MAX_EVAL_EXCERPT_CHARS} bounds the prompt for pathological configurations (a very
     * large topK or chunk size). Documents are dropped <em>whole</em>, lowest-ranked first, and
     * never truncated mid-document — half a chunk is precisely how the path or constant under
     * verification disappears. The top-ranked document is always kept.
     *
     * @param tokenBudget 창에서 파생된 발췌 토큰 예산. {@code 0} 이하면 적용하지 않는다(창 모름).
     *                    {@link #MAX_EVAL_EXCERPT_CHARS} 글자 상한은 <b>그와 무관하게 늘 걸린다</b> —
     *                    그쪽은 과대 설정을 막는 절대 안전판이고, 이쪽은 이 프로바이더에 실제로 들어가는
     *                    양이라 성격이 다르다. 둘 중 먼저 걸리는 쪽에서 멈춘다.
     * @param totalAvailable 답변이 봤던 <b>원본</b> 문서 수. 축소 재시도(§6.26-9)가 {@code docs} 를
     *                       미리 줄여 놓았다면 {@code docs.size()} 로는 그 사실이 보이지 않는다 —
     *                       {@link EvalExcerpts#trimmed()} 가 {@code false} 가 되어
     *                       {@link #unreliableNegative} 가 <b>줄어든 근거로 내려진 부정 판정을 그대로
     *                       믿게 된다</b>. 이 앱이 계속 되풀이해 온 실수({@code .limit(5)})의 정확한
     *                       모양이라 재시도가 그것을 되살리게 둘 수 없다.
     * @param keepNumbers    제목의 번호를 떼지 않는다 — 답변이 본 글과 같아야 한다({@link #keepsHeadingNumbers})
     */
    private static EvalExcerpts buildEvalExcerpts(List<Document> docs, long tokenBudget,
                                                  int totalAvailable, boolean keepNumbers) {
        StringBuilder sb = new StringBuilder();
        int used = 0;
        long usedTokens = 0;
        int included = 0;
        for (Document d : docs) {
            String text = PromptDocText.of(d, keepNumbers);
            long tokens = TokenEstimator.estimate(text);
            if (!excerptFits(included, used, text.length(), usedTokens, tokens, tokenBudget)) break;
            if (included > 0) sb.append("\n---\n");
            // [D1], [D2], … — the numbering the eval prompt's usedDocs field refers to. 1-based and
            // in prompt order, so an index maps straight back to retrievedDocs.get(n-1). A document
            // dropped by the size cap simply never gets a number, which is why the cap truncates
            // from the tail: indices of the documents that ARE included never shift.
            sb.append("[D").append(included + 1).append("]\n").append(text);
            used += text.length();
            usedTokens += tokens;
            included++;
        }
        if (included < totalAvailable) {
            log.warn("[EVAL] 발췌 한도(글자 {} / 토큰 {})로 {}개 중 {}개만 검증에 사용 — 하위 순위 문서 제외. "
                     + "검증 창이 답변 창보다 좁아지면 6~8번째 문서에만 있는 값을 정확히 인용한 답변이 "
                     + "근거 없음으로 판정될 수 있으므로, app.search-top-k / app.chunk-size 를 낮추거나 "
                     + "프로바이더의 컨텍스트를 키우는 편이 낫다.",
                    MAX_EVAL_EXCERPT_CHARS, tokenBudget > 0 ? tokenBudget : "미적용",
                    totalAvailable, included);
        }
        return new EvalExcerpts(sb.toString(), included, totalAvailable);
    }

    /**
     * Keeps a model-written explanation to one short line. It lands in an SSE payload, a log line
     * and a tooltip, none of which want a paragraph — and a model that ignores the "one sentence"
     * ask would otherwise leak the whole chain of thought into all three. Blank → null, so callers
     * can test one thing ("is there a note?") instead of two.
     */
    private static String normalizeOneLine(String raw, int maxLen) {
        if (raw == null) return null;
        String oneLine = raw.replaceAll("\\s+", " ").strip();
        if (oneLine.isEmpty()) return null;
        return oneLine.length() > maxLen
                ? oneLine.substring(0, maxLen).strip() + "…"
                : oneLine;
    }

    /**
     * 이 턴의 모드 전용 시스템 프롬프트 (PLAN §6.24 Step 1-a).
     *
     * <p>예전에는 공용 프롬프트 하나를 쓰고 사용자 메시지 끝에 "[응답 스타일]" 지시문을 덧붙여
     * 형식을 뒤집으려 했다. 그 방식은 S에서 실패했다 — 시스템 프롬프트가 나열한 5섹션 헤더
     * 목록이 사용자 메시지의 한 줄 부정 지시보다 강하게 작용해 모델이 전부 생성했고, 서버가
     * 사후에 잘라내면서 화면과 DB가 달라졌다. 이제 모드마다 프롬프트를 통째로 바꾼다.
     */
    private String answerSystemPrompt(Locale locale, ResponseMode mode) {
        return messageSource.getMessage(mode.answerSystemPromptKey(), null, locale);
    }

    /**
     * Per-call options for a blocking answer call: general/RAG temperature (§6.18, hot — read fresh
     * per call) plus {@code maxTokens} derived from the response mode's share of the configured
     * {@code app.llm.max-tokens} (never above it — see {@link ResponseMode#maxTokens(int)}).
     *
     * <p>maxTokens is only attached on the <b>blocking</b> call paths; streaming has no per-call cap
     * (token-by-token UX). That asymmetry no longer matters for length control: the budget is a
     * safety valve, and what actually shapes the answer is the mode's own system prompt — S names a
     * 1,000-character ceiling there, N deliberately names no number at all (§6.24).
     */
    private OpenAiChatOptions answerOptions(AgentState state) {
        // §6.29 — 이 턴의 답변 사이트를 표시한다. 생각 수준(app.llm.thinking.answer-rag-<모드>)은 받는 프로바이더가
        // 정해진 뒤 ThinkingControlChatModel 이 싣는다. stream=false 프로바이더의 ChatClient 경로도 이 옵션을 그대로 쓴다.
        OpenAiChatOptions.Builder builder = ThinkingControl.mark(OpenAiChatOptions.builder()
                .temperature(answerTemperature(state.responseMode())), answerSite(state));
        int configured = props.llmSafe().maxTokens();
        int max = state.responseMode().maxTokens(configured);
        if (max > 0) builder.maxTokens(max);
        return builder.build();
    }

    /**
     * 이 턴의 답변 생성 온도 (§6.24 Step 2-b).
     *
     * <p>문서 충실 모드(S/N)는 일반/RAG 온도를 쓴다 — clamp가 [0.0, 0.3]이라 표본추출로 사실이
     * 흔들리지 않는다. C(응용)만 창의 온도({@code app.llm.creative-temperature}, clamp [0.0, 1.0])를
     * 쓰는데, 바로 그 0.3 상한 때문에 일반 온도로는 창의 생성이 원천 봉쇄되기 때문이다.
     *
     * <p>둘 다 hot이라 매 호출 새로 읽는다. 그리고 이 메서드는 <b>블로킹과 스트리밍 양쪽</b>에서
     * 불려야 한다 — 채팅 UI의 유일한 전송 경로가 스트리밍이므로, 스트리밍 갈래({@link AnswerStreamer} 로 넘기는
     * 온도)를 빠뜨리면 화면에서만 온도가 안 오르고 그 사실이 아무 로그에도 남지 않는다.
     */
    private double answerTemperature(ResponseMode mode) {
        AppProperties.LlmConfig llm = props.llmSafe();
        return mode.usesCreativeTemperature() ? llm.creativeTemperature() : llm.temperature();
    }

    /** Sufficiency-evaluation call options: general/RAG temperature, plus an output cap of
     *  {@link #MAX_EVAL_OUTPUT_TOKENS} (clamped by the configured ceiling) so a handful of JSON
     *  fields cannot reserve the operator's whole completion budget — see that constant.
     *  Deliberately NOT the creative temperature even for C: judging whether an identifier appears
     *  in an excerpt is a lookup, not a creative task. Hot — read fresh per call. */
    private ChatOptions evalOptions(ThinkingSite site) {
        OpenAiChatOptions.Builder builder = ThinkingControl.mark(OpenAiChatOptions.builder()
                .temperature(props.llmSafe().temperature()), site);
        int configured = props.llmSafe().maxTokens();
        // 0 이하 = "프로바이더 기본값 유지" (answerOptions 와 같은 규약). 싣는 값은 기본 예약이다 — 생각 여유는 받는
        // 프로바이더가 정해진 뒤 ThinkingControlChatModel 이 더한다(§6.29 ④).
        if (configured > 0) builder.maxTokens(evalBaseReservation(configured));
        return builder.build();
    }

    /**
     * @param providerName 이 프롬프트를 <b>실제로 받을</b> 프로바이더. 예산이 그 프로바이더의 창에서
     *                     나오므로 호출부마다 다르다 — 특히 PROGRESSIVE 업그레이드는 창이 더 큰
     *                     PREMIUM 으로 가는데, 예전에는 이 자리에서도 원래(로컬) 프로바이더 기준으로
     *                     예산을 잡아 <b>업그레이드 답변이 필요 없이 적은 문서로 만들어졌다</b>.
     *                     그래서 이 메서드는 호출마다 예산을 다시 계산한다 — 중복 계산이 아니라
     *                     호출부마다 답이 달라야 하는 값이다.
     * @param shrinkLevel  컨텍스트 초과 후 재시도 단계 — {@link #fitToBudget} 참조.
     * @param fresh        사다리를 처음부터 돈다(PROGRESSIVE 2차) — 검증 실패 재시도의 규칙(§6.30 C·D)을 쓰지 않는다
     */
    private Built buildAnswerPrompt(AgentState state, String providerName, boolean streaming,
                                    int shrinkLevel, boolean fresh) {
        StringBuilder sb = new StringBuilder();

        // 예산에 맞춰 미리 덜어낸다. 호출 후에 초과 오류를 받고 재시도하는 것보다 왕복이 0회 싸고,
        // 무엇을 버릴지도 여기서만 알 수 있다(라우터는 프롬프트 안을 못 본다). 창을 모르면
        // fitToBudget 이 원본을 그대로 돌려주므로 예전과 동작이 같다.
        Fitted fitted = fitToBudget(state, providerName, streaming, shrinkLevel, fresh);

        if (!fitted.history().isBlank()) {
            sb.append("[이전 대화]\n").append(fitted.history()).append("\n\n");
        }

        String docsContext = fitted.docs().stream()
                .map(sized -> {
                    Document doc = sized.doc();
                    // §10.10 — a curated Q&A hit has no real filename/page; label it distinctly
                    // instead of leaking the "curated_qa | p.1" placeholder metadata into the prompt.
                    String label = "curated_qa".equals(doc.getMetadata().get(MetaKey.DOC_TYPE))
                            ? "[큐레이션 Q&A]"
                            : promptLabel(doc, state.version());
                    // Normalized (no context header, §10.1) — decorative markdown is stripped so it
                    // doesn't consume prompt tokens; the stored/displayed text elsewhere stays raw.
                    // 정규화는 fitToBudget() 이 예산을 재면서 이미 해 두었다(SizedDoc).
                    return label + "\n" + sized.promptText();
                })
                .collect(Collectors.joining("\n\n---\n\n"));

        if (!docsContext.isBlank()) {
            sb.append("[검색된 문서]\n").append(docsContext).append("\n\n");
        } else {
            sb.append("[검색된 문서]\n문서를 찾을 수 없습니다.\n\n");
        }

        if (!state.retrievalWarnings().isEmpty()) {
            sb.append("[경고]\n").append(String.join("\n", state.retrievalWarnings())).append("\n\n");
        }

        sb.append(retryFeedback(state));

        String question = PromptInjectionGuard.wrap(state.question());
        sb.append("[질문]\n").append(question);

        if (log.isDebugEnabled()) {
            logPromptSize(answerPromptSize(state, providerName, streaming, fitted, docsContext, question));
        }
        return new Built(sb.toString(), fitted);
    }

    /** 조립한 사용자 메시지와 그것이 실은 것 — 보낸 시도의 {@link Fitted} 를 {@link #withSent} 까지 들고 간다. */
    private record Built(String text, Fitted fitted) {}

    /**
     * 답변 프롬프트가 무엇으로 얼마나 채워졌는지 — 구성 요소별 토큰·바이트.
     *
     * <p><b>합계 하나로는 아무것도 못 고친다.</b> 창을 넘겼을 때 실제로 필요한 질문은 "무엇이
     * 부풀렸는가"이고, 그 답에 따라 손댈 설정이 다르다(문서 → {@code app.search-top-k}/
     * {@code app.chunk-size}, 이력 → {@code app.summary.recent-raw-turns}/
     * {@code app.memory.fetch-limit-turns}, 시스템 프롬프트 → 응답 모드). `[BUDGET]` 경고는 이미
     * 줄인 뒤의 결과만 말하므로, 줄이지 않아도 되는 평상시에 무엇이 얼마를 차지하는지는 여기서만
     * 보인다.
     *
     * <p>시스템 프롬프트를 여기서 다시 읽는 이유: {@code buildAnswerPrompt()} 는 사용자 메시지만
     * 만들고 시스템 프롬프트는 호출부(블로킹·스트리밍·PROGRESSIVE 업그레이드)가 각자 붙인다.
     * 그 호출부들에 로그를 흩는 대신 조립이 한 번
     * 일어나는 이 자리에서 같은 값을 다시 조회한다(MessageSource 조회 1회, 디버그일 때만).
     */
    private String answerPromptSize(AgentState state, String providerName, boolean streaming,
                                    Fitted fitted, String docsContext, String question) {
        PromptBudget budget = budgetFor(state, providerName, streaming);
        PromptSizeLog size = PromptSizeLog.of("답변")
                .add("시스템", answerSystemPrompt(state.locale(), state.responseMode()))
                .add("이력", HistoryPolicy.countTurns(fitted.history()) + "턴", fitted.history())
                .add("문서", fitted.docs().size() + "청크", docsContext)
                .add("경고", String.join("\n", state.retrievalWarnings()))
                .add("질문", question);
        String tail = size.budgetTail(providerName,
                budget == null ? 0 : budget.contextWindow(),
                budget == null ? 0 : budget.inputBudget(),
                answerReservation(state, providerName, streaming).describe()
                        + (streaming ? " (스트리밍 — 예산에만, 요청에는 싣지 않음)" : ""));
        return size.render("%s | thread=%s mode=%s%s%s".formatted(tail, state.threadId(),
                state.responseMode().name() + (state.directMode() ? "(Direct)" : ""),
                state.retryCount() > 0 ? " retry=" + state.retryCount() : "",
                (state.excludeHistory() ? fitted.docs().size() < state.retrievedDocs().size() : fitted.note() != null)
                        ? " [축소됨]" : "")
                + (state.excludeHistory() ? " [이력 제외]" : ""));
    }

    /**
     * 검증 프롬프트의 구성 요소별 크기 — 답변 프롬프트와 <b>따로</b> 찍어야 한다.
     *
     * <p>모양이 다르기 때문이다: 검색 문서는 같지만 거기에 <b>답변 전문</b>과 응답 스키마가 더
     * 얹히고 대화 이력은 빠진다({@link #buildEvalPrompt}). 이 앱에서 가장 큰 단일 요청이 답변이
     * 아니라 이쪽인 이유가 그것이고(§6.26 산정표), 창을 넘겼을 때 어느 호출이 넘겼는지는 두 줄을
     * 나란히 봐야 알 수 있다.
     *
     * <p>발췌가 답변보다 <b>적은</b> 문서를 보고 있으면({@code trimmed()}) 그 사실도 함께 찍는다 —
     * 그 상태의 {@code grounded=false} 는 판정으로 삼지 않는다는 규칙(§ 검증 판정의 신뢰도)이
     * 로그만 보고도 확인되어야 한다.
     */
    private String evalPromptSize(AgentState state, String kind, String systemPrompt, String answer,
                                  EvalExcerpts excerpts, String schema, int level) {
        String provider = likelyProvider(state, state.responseMode().evalThinkingSite());
        int window = contextWindows.tokensOrZero(provider);
        ThinkingBudget.Reservation reservation = evalReservation(state, provider);
        long inputBudget = window <= 0 ? 0 : new PromptBudget(window, reservation.tokens()).inputBudget();
        PromptSizeLog size = PromptSizeLog.of(kind)
                .add("시스템", systemPrompt)
                .add("질문", PromptInjectionGuard.wrap(state.question()))
                .add("답변", answer)
                .add("발췌", excerpts.included() + "/" + excerpts.total() + "청크", excerpts.text())
                .add("스키마", schema);
        return size.render("%s | thread=%s mode=%s%s%s".formatted(
                size.budgetTail(provider, window, inputBudget, reservation.describe()), state.threadId(),
                state.responseMode().name(),
                level > 0 ? " 축소단계=" + level : "",
                excerpts.trimmed() ? " [발췌 축소 — grounded=false 를 판정으로 쓰지 않음]" : ""));
    }

    /** 프롬프트 크기 로그의 단일 출구 — 태그를 한 곳에서 붙인다(검증 경로도 같은 태그를 쓴다). */
    private void logPromptSize(String rendered) {
        log.debug("[PROMPT] {}", rendered);
    }

    /**
     * 직전 시도가 왜 반려됐는지를 재시도 프롬프트에 실어 준다.
     *
     * <p><b>이게 없으면 재시도가 거의 무의미하다.</b> 검색 escalation 은 최종 컷을 재시도당 1개
     * 늘릴 뿐이고, 질문·시스템 프롬프트·대화 이력은 그대로이며, 일반/RAG 온도는 {@code [0, 0.3]}
     * 로 조여 있고 기본값이 {@code 0.0} 이다 — 같은 입력을 결정적으로 다시 넣고 같은 평가자에게
     * 같은 질문을 하는 셈이라 같은 답과 같은 판정이 나오기 쉽다. 프롬프트가 실제로 달라지는 것이
     * 재시도가 다른 결과를 낼 수 있는 유일한 경로다.
     *
     * <p>사유는 이미 계산돼 있다 — {@code evalReason} 은 평가 LLM 이 낸 한 문장이고 로그·SSE·DB 로
     * 이미 나가며 재시도 state 까지 살아남는다. 정작 그걸 볼 필요가 있는 모델에게만 안 갔다.
     *
     * <p><b>지시가 아니라 관찰로 넣는다.</b> "이 지적을 만족시켜라"로 쓰면 모델이 지적을 채우려고
     * 문서에 없는 내용을 지어내고, 그러면 고치려던 지표(근거)가 더 나빠진다. 그래서 문구는 "다시
     * 확인하라 / 없으면 없다고 말하라"이고, 이 블록을 답변에 언급하지 말라는 제약이 같은 블록 안에
     * 붙는다(시스템 프롬프트 6개를 건드리는 대신 — 블록이 있을 때만 그 제약도 존재하면 된다).
     *
     * <p>문자열로 돌려주는 이유는 사다리가 이 블록을 <b>고정비</b>로 세야 하기 때문이다(§6.30) — 예전 고정비는 시스템
     * 프롬프트·질문·경고·머리말만 세어, 재시도마다 이 블록(고정 문구 약 110자 + 반려 사유)만큼 과소 추정했다.
     */
    private static String retryFeedback(AgentState state) {
        if (state.retryCount() <= 0) return "";
        String reason = state.evalReason();
        if (reason == null || reason.isBlank()) return "";
        return "[직전 시도 메모]\n"
             + "직전 답변은 다음 이유로 반려됐다: " + reason + '\n'
             + "이번에는 그 부분을 문서에서 다시 확인하고 답하라. "
             + "문서에 없으면 지어내지 말고 없다고 밝혀라. "
             + "이 메모 자체는 내부 기록이므로 답변에 언급하지 마라.\n\n";
    }

    /**
     * §6.30 칸 5 — 이력을 전부 뺀 자리에 넣는 한 줄. 후속 질문이면(§10.12 독립화가 질문을 다시 썼으면) 지시어 풀이를 그 문장이
     * 넘겨받는다 — 이미 계산된 값이라 추가 호출이 없다. 독립화가 빗나가도 {@code [질문]} 원문은 그대로라 모델이 비교할 수 있다.
     * 독립 질문이면 {@code null}(이력이 그냥 빠진다).
     */
    static String condensedHistoryLine(AgentState state) {
        if (!state.wasCondensed()) return null;
        return "(이전 대화는 길이 한도로 생략했다. 이 질문을 이전 대화에 비추어 다시 쓰면: "
                + state.searchQuestion().replaceAll("\\s+", " ").strip() + ")";
    }

    /**
     * §6.31 — 사용자가 이력 제외를 켠 턴의 {@code [이전 대화]} 자리. 칸 5 와 같은 한 줄이되 이유가 다르다(길이 한도가 아니라
     * 사용자의 선택). 독립 질문이면 {@code null} — 블록 자체가 빠진다.
     */
    static String excludedHistoryLine(AgentState state) {
        if (!state.wasCondensed()) return null;
        return "(이번 답변에서는 이전 대화를 제외했다. 이 질문을 이전 대화에 비추어 다시 쓰면: "
                + state.searchQuestion().replaceAll("\\s+", " ").strip() + ")";
    }

    /**
     * 예산에 맞춘 결과 — 무엇이 얼마나 남았는지.
     *
     * @param note 축소가 있었을 때만 채워지는 사용자 안내 문구. 없으면 {@code null}.
     * @param cut  이력을 어떻게 줄였는가 — 보낸 집합({@code SentPrompt})에 실려 다음 재시도가 읽는다(§6.30 C)
     */
    private record Fitted(List<SizedDoc> docs, String history, String note, SentPrompt.HistoryCut cut) {

        /** 원본 {@link Document} 만 필요한 자리({@link #markExcludedSources}) 를 위해. */
        List<Document> documents() {
            return docs.stream().map(SizedDoc::doc).toList();
        }
    }

    /**
     * 프롬프트에 실을 청크 하나와 <b>그 정규화 결과·토큰 수</b>.
     *
     * <p>{@link MarkdownNoiseNormalizer#normalize} 는 줄 단위 정규식이라 같은 텍스트에 두 번
     * 돌릴 이유가 없는데, 예전에는 {@code fitToBudget()} <b>한 번 안에서만</b> 문서당 두 번
     * (예산에 맞춰 자르기 + 그 결과 합산) 돌고, {@code buildAnswerPrompt()} 가 조립하면서 또
     * 한 번 돌았다. 예산을 재려면 어차피 정규화해야 하므로 그때 만든 값을 조립까지 들고 간다.
     *
     * <p>{@code normalized} 가 {@code null} 인 경우가 하나 있다 — <b>창을 몰라</b> 예산 계산
     * 자체를 건너뛴 경로다. 거기서까지 미리 정규화하면, 개수만 보면 되는 축소 재시도의 상한
     * 계산({@code answerShrinkLevels()})까지 문서 전량을 정규화하게 되어 없애려던 낭비가 그 경로에서
     * 되살아난다. 그래서 그 경로는 {@link #unmeasured} 로 남기고 정규화는 조립 시점으로 미룬다.
     */
    private record SizedDoc(Document doc, String normalized, long tokens, boolean keepNumbers) {

        /** 예산을 재면서 정규화까지 마친 청크. */
        static SizedDoc measured(Document d, boolean keepNumbers) {
            String normalized = PromptDocText.of(d, keepNumbers);
            return new SizedDoc(d, normalized, TokenEstimator.estimate(normalized), keepNumbers);
        }

        /** 창을 몰라 예산 계산을 건너뛴 경로 — 정규화는 프롬프트를 조립할 때 처음 일어난다. */
        static SizedDoc unmeasured(Document d, boolean keepNumbers) {
            return new SizedDoc(d, null, 0, keepNumbers);
        }

        /** 프롬프트에 실을 텍스트. {@link #unmeasured} 였다면 여기서 한 번 정규화한다. */
        String promptText() {
            return normalized != null ? normalized : PromptDocText.of(doc, keepNumbers);
        }
    }

    /**
     * 프롬프트가 프로바이더의 창에 들어가도록 줄인다 — §6.30 축소 사다리({@link PromptLadder}): 잃는 것이 작은 조각부터
     * (과거 질문 자르기 → 직전 1턴만 → 문서를 바닥까지 → 직전 답변을 요약으로 → 이력 전부 → 문서 1개), 멈춘 뒤 남는 자리는
     * 되돌려 채운다.
     *
     * <p><b>예전 순서(문서 → 이력)를 바꾼 이유.</b> 그 순서의 근거는 "하위 문서는 답변에 기여하지 않는 일이 흔하고, 이력이
     * 사라지면 사용자가 즉시 체감한다"였고 그 관찰은 여전히 맞다 — 그래서 사다리도 하위 문서를 이력의 <b>큰</b> 조각(직전 턴)보다
     * 먼저 뺀다. 바뀐 사정은 둘이다: 그 순서는 "문서 1개 + 이력 전부"를 언제나 골라 긴 독립 질문(로그·코드 붙여넣기)에서 근거가
     * 거의 다 사라졌고, 이력의 <b>작은</b> 조각(먼 턴·과거 질문 원문)까지 문서보다 귀하게 다뤘다. 그래서 문서에 바닥(top-k 의
     * 50%)을 두고, 그 아래로 내려가기 전에 이력을 먼저 줄인다.
     *
     * @param shrinkLevel 컨텍스트 초과 후 재시도 횟수(§6.26-9). {@code 0} 이면 사전 예산이고, 한 번마다 사다리의 다음 걸음
     *                    (이력 칸 하나, 또는 문서 {@code app.llm.shrink-step} 개)으로 내려간다. 창을 몰라 사전 예산이 no-op
     *                    인 배포에서도 걸음은 그대로 적용된다 — 자동 복구가 가장 필요한 배포가 거기다.
     * @param fresh       사다리를 처음부터 돈다(PROGRESSIVE 2차). 아니면 검증 실패 재시도에서 §6.30 C·D 를 쓴다
     */
    private Fitted fitToBudget(AgentState state, String providerName, boolean streaming, int shrinkLevel,
                               boolean fresh) {
        Ladder ladder = ladderFor(state, providerName, streaming, fresh);
        PromptLadder.Result r = ladder.plan().at(shrinkLevel, props.llmSafe().shrinkStep());
        List<SizedDoc> kept = r.keptDocs().stream().map(ladder.sized()::get).toList();
        int total = state.retrievedDocs().size();
        String note = noteFor(total, kept.size(), r, state.wasCondensed());
        boolean excluded = state.excludeHistory();
        if (note != null) {
            PromptBudget budget = ladder.budget();
            log.warn("[BUDGET] {} → 축소 사다리 칸 {}까지: 문서 {}→{}개(바닥 {}), 이력 {}→{}자{} (재시도 축소 단계 {}). "
                     + "app.search-top-k / app.chunk-size 를 낮추거나 프로바이더의 컨텍스트를 키우면 이 축소가 사라집니다.",
                    budget == null ? "창 모름"
                            : "컨텍스트 창 %d토큰(출력 예약 %d) → 입력 예산 %d토큰".formatted(budget.contextWindow(),
                                    budget.outputReservation(), budget.inputBudget()),
                    r.highestRung(), total, kept.size(), ladder.floor(), lengthOf(ladderHistory(state)),
                    lengthOf(r.history()), r.cut().allDropped() && r.history().length() > 0 ? "(다시 쓴 질문 한 줄)" : "",
                    shrinkLevel);
        }
        if (excluded) {
            // §6.31 — 이력은 사다리에 넣지 않았다(ladderFor). 자리에는 후속 질문의 다시 쓴 질문 한 줄만, 안내는 사용자가 고른
            // 것을 사실로 말한다 — 축소 안내와 문구를 가른다.
            String line = excludedHistoryLine(state);
            return new Fitted(kept, line == null ? "" : line,
                    exclusionNoteText(state.historyBoost(), total, kept.size()), r.cut());
        }
        return new Fitted(kept, r.history(), note, r.cut());
    }

    /** 세운 사다리 — 문서별 크기와 함께(조립이 그 정규화 결과를 그대로 쓴다, {@link SizedDoc}). */
    private record Ladder(List<SizedDoc> sized, PromptLadder.Plan plan, PromptBudget budget, int floor) {}

    /**
     * 이 턴의 사다리를 세운다 — 사전 예산({@link #fitToBudget})과 축소 재시도의 상한({@link #answerShrinkLevels})이 같은 것을
     * 본다.
     *
     * <p><b>재시도 모드</b>(검증 실패로 다시 답하는 시도, {@code fresh} 아님): 직전 시도가 이력에 한 절단을 먼저 다시 하고 넘치는
     * 몫은 문서로 흡수하며(§6.30 C — 근거가 모자라서 한 재시도가 맥락까지 깎지 않게), 문서를 빼는 순서는 순위가 아니라 "직전에
     * 봤지만 안 쓴 것 → 새로 들어온 것 → 쓴 것"이다(D — 재시도가 가져온 새 근거가 가장 먼저 잘리지 않게. 검증이 쓴 문서를 보고하지
     * 않았으면 직전에 실린 것은 전부 "쓴 것"으로 지킨다 — {@link PromptLadder#retryRemovalOrder}).
     */
    private Ladder ladderFor(AgentState state, String providerName, boolean streaming, boolean fresh) {
        List<Document> docs = state.retrievedDocs();
        PromptBudget budget = budgetFor(state, providerName, streaming);
        // 창을 모르면 정규화하지 않는다 — 잴 것이 없고, 정규화는 조립 시점으로 미룬다(SizedDoc 참고).
        // 창을 알면 문서당 정확히 한 번만 정규화·추정하고 조립까지 그 값을 쓴다.
        boolean numbers = keepsHeadingNumbers(state);
        List<SizedDoc> sized = docs.stream().map(d -> budget == null ? SizedDoc.unmeasured(d, numbers) : SizedDoc.measured(d, numbers)).toList();
        // 시스템 프롬프트는 실제로 센다 — 모드·로케일마다 길이가 다르고(S 는 N 보다 훨씬 짧다),
        // 넉넉히 잡은 상수로 대신하면 좁은 창에서 그 차이만큼 불필요하게 문서를 버린다.
        // §6.31 이력 제외 — "사다리를 칸 5 에서 시작"과 같다: 사다리에는 빈 이력을 넘기고(되돌려 채우기가 이력을 다시 싣지
        // 않게), 그 자리에 갈 다시 쓴 질문 한 줄은 고정비로 센다. 직전 Direct 답변의 요약(칸 4)도 싣지 않는다.
        boolean excluded = state.excludeHistory();
        long fixedCost = budget == null ? 0 : answerFixedCost(
                TokenEstimator.estimate(answerSystemPrompt(state.locale(), state.responseMode())),
                TokenEstimator.estimate(state.question()),
                TokenEstimator.estimate(String.join("\n", state.retrievalWarnings())),
                TokenEstimator.estimate(retryFeedback(state)))
                + (excluded ? TokenEstimator.estimate(excludedHistoryLine(state)) : 0);
        SentPrompt previous = state.lastSent();
        boolean retry = !fresh && state.retryCount() > 0 && previous != null;
        List<Integer> order = retry
                ? PromptLadder.retryRemovalOrder(docs.stream().map(SentPrompt::keyOf).toList(),
                        new java.util.HashSet<>(previous.docKeys()), new java.util.HashSet<>(previous.usedDocKeys()))
                : PromptLadder.rankRemovalOrder(docs.size());
        int floor = PromptLadder.floor(props.searchTopKSafe(), docs.size());
        PromptLadder.Input in = new PromptLadder.Input(sized.stream().map(SizedDoc::tokens).toList(), order, floor,
                HistoryPolicy.parse(ladderHistory(state)), excluded ? null : state.lastAnswerDigest(),
                excluded ? null : condensedHistoryLine(state), fixedCost, retry ? previous.historyCut() : null);
        return new Ladder(sized, PromptLadder.plan(in, budget == null ? -1 : budget.inputBudget()), budget, floor);
    }

    /**
     * 안내 문구 — <b>원본 대비</b> 무엇이 줄었는지. 예산 축소와 재시도 축소가 같은 문장을 쓰는 이유는
     * 사용자에게 그 둘이 같은 사실이기 때문이다: 화면의 출처 목록만큼을 모델이 다 보지는 못했다.
     *
     * <p>칸 1(과거 질문 자르기)만 쓴 축소는 말하지 않는다 — 그 턴은 답변이 대표하고, 사용자가 겪는 차이가 없다.
     */
    private static String noteFor(int totalDocs, int keptDocs, PromptLadder.Result r, boolean condensed) {
        HistoryNote history = r.historyRemoved()
                ? (r.cut().allDropped() && condensed ? HistoryNote.REPLACED : HistoryNote.REMOVED)
                : r.cut().partlyDropped() ? HistoryNote.PARTLY : HistoryNote.NONE;
        if (keptDocs >= totalDocs && history == HistoryNote.NONE) return null;
        return budgetNoteText(totalDocs, keptDocs, history);
    }

    /** 이력에 대해 사용자에게 할 말 — 사다리가 이력을 얼마나 줄였는가. */
    enum HistoryNote { NONE, PARTLY, REMOVED, REPLACED }

    /** 사다리가 받는 이력 — §6.31 이력 제외면 비어 있다(이력 자체는 불러 둔다: meta 로 판정되면 그 턴은 이력으로 답한다). */
    private static String ladderHistory(AgentState state) {
        return state.excludeHistory() ? "" : state.conversationHistory();
    }

    /**
     * §6.31 — 이력 제외를 켠 턴의 안내. 경고가 아니라 사용자가 고른 것의 결과를 말한다: 이전 대화를 빼고 문서를 몇 개 더
     * 실었는가({@code boost} — 검색이 실제로 더한 수, 검증 쪽 상한으로 0 일 수 있다). 그래도 창에 막혀 문서를 덜어냈으면 그 사실을
     * 축소 안내와 같은 문장으로 덧붙인다 — 출처 목록은 줄지 않으므로 그 문장이 없으면 모델이 다 본 것으로 읽힌다.
     */
    static String exclusionNoteText(int boost, int totalDocs, int keptDocs) {
        boolean trimmed = keptDocs < totalDocs;
        String head = boost <= 0 ? "이전 대화를 제외했습니다."
                : (trimmed ? "이전 대화를 제외하고 문서를 %d개 더 검색했습니다." : "이전 대화를 제외하고 문서를 %d개 더 사용했습니다.")
                        .formatted(boost);
        return trimmed ? head + " " + budgetNoteText(totalDocs, keptDocs, HistoryNote.NONE) : head;
    }

    private static int lengthOf(String s) {
        return s == null ? 0 : s.length();
    }

    /**
     * 사용자용 문구 — <b>무엇이 줄었는지</b>를 숫자로 말한다.
     *
     * <p>메시지 번들을 쓰지 않는다: 이 문자열은 {@code conversation_turns} 에 저장돼 나중에 다시
     * 렌더되는데, 그때의 로케일은 답변한 시점의 로케일과 다를 수 있다({@code evalReason}·
     * {@code envNote} 가 모델이 쓴 한국어 문장을 그대로 저장하는 것과 같은 자리다).
     */
    static String budgetNoteText(int totalDocs, int keptDocs, HistoryNote history) {
        StringBuilder sb = new StringBuilder();
        if (keptDocs < totalDocs) {
            sb.append("컨텍스트 한도로 검색된 문서 %d개 중 %d개만 사용했습니다".formatted(totalDocs, keptDocs));
        }
        String historyText = switch (history) {
            case NONE -> null;
            case PARTLY -> "이전 대화 일부를 제외했습니다";
            case REMOVED -> "이전 대화를 제외했습니다";
            case REPLACED -> "이전 대화 대신 다시 쓴 질문으로 답했습니다";
        };
        if (historyText != null) {
            sb.append(sb.isEmpty() ? "컨텍스트 한도로 " : ", ").append(historyText);
        }
        return sb.append(".").toString();
    }

    /** 절단 안내 — 코드 펜스 <b>바깥</b>의 평문이어야 한다({@link #truncate} 참조). */
    private static final String TRUNCATION_NOTICE = "…(응답이 너무 길어 잘렸습니다)";

    /**
     * Absolute ceiling protecting storage/rendering — independent of the response mode, whose
     * budget is expressed as the call's maxTokens instead of a character cap.
     *
     * <p><b>줄 경계에서 자르고 코드 펜스 짝을 맞춘다</b> (§6.24 Step 3-c). 예전에는 문자
     * 인덱스로 그냥 잘랐는데, 그 자리가 펜스 안이면 펜스 줄 수가 홀수인 답변이 만들어진다.
     * 그 답변이 문서 내보내기나 재색인을 타는 순간 {@code MarkdownCorrectionService} 의
     * <b>코드펜스 짝 맞춤 불변식</b>이 깨지고, {@code normalizeCodeBlocks()} 가 짝을 확정할 수
     * 없다며 <b>그 문서 전체</b>의 언어 태그·코드 정리를 건너뛴다 — 잘린 답변 하나가 문서
     * 단위 품질 저하로 번진다.
     *
     * <p>두 가지를 한다:
     * <ol>
     *   <li><b>펜스가 열린 채 끝나면 닫는다.</b> 이것이 불변식을 지키는 부분이다. 닫는 펜스는
     *       안내 문구 <b>앞</b>에 온다 — 안내는 코드가 아니므로 펜스 밖 평문이어야 하고, 이는
     *       {@code ChunkSplitter} 의 {@code CODE_CONTINUATION_*} 마커가 지키는 규칙과 같다.</li>
     *   <li><b>마지막 줄바꿈까지만 남긴다.</b> 이쪽은 불변식이 아니라 결과물의 문제다 —
     *       {@code "```java"} 한가운데서 자르면 {@code "```ja"} 라는 잘린 여는 펜스가 남고,
     *       위 1번이 거기에 닫는 펜스를 붙여 <b>언어 태그가 깨진 빈 코드 블록</b>을 만든다.
     *       표 행이 반쪽만 남는 것도 같은 종류의 문제다. 잃는 것은 이미 잘리는 중인 답변의
     *       마지막 한 줄뿐이다.</li>
     * </ol>
     *
     * <p><b>줄 중간 펜스는 여기서 만들어지지 않는다.</b> {@code fenceLineCount} 와
     * {@code fenceMarkCount} 가 어긋나는 그 조건은 한 줄 안에 앞선 내용과 {@code ```} 이 함께
     * 있어야 성립하는데, 절단은 뒤에서 문자를 <b>덜어낼</b> 뿐이라 없던 것을 만들 수 없다 —
     * 원문에 이미 있었다면 그것은 이 메서드가 고칠 대상이 아니다. 절단이 실제로 일으킬 수 있는
     * 결함은 <b>홀수 펜스</b> 하나뿐이고, 그것이 1번이 막는 것이다.
     *
     * <p>펜스 세기는 {@link MarkdownCorrectionService#fenceLineCount} 를 그대로 쓴다. 같은 것을
     * 여기서 다시 구현하면 두 관점이 갈라질 수 있고, 그러면 이 수리가 저쪽 가드를 통과시키지
     * 못한다.
     *
     * <p>줄바꿈이 하나도 없는 거대한 한 줄이면 자를 줄 경계가 없다. 그때는 잘린 끝에 남은 백틱
     * 연속만 걷어낸다 — 문장 중간에 매달린 {@code "``"} 는 원문에도 없던 것이라 남길 이유가 없고,
     * 그 자리에서 잘린 백틱이 {@code ```} 를 이루면 개수만 늘리기 때문이다.
     *
     * <p>결과 길이는 {@link #MAX_ANSWER_LEN} 을 안내 문구만큼 넘는다 — 예전부터 그랬고,
     * 이 상한은 저장·렌더링 보호용이지 정확한 바이트 예산이 아니다.
     */
    private static String truncate(String answer) {
        if (answer == null || answer.length() <= MAX_ANSWER_LEN) return answer;
        String cut = answer.substring(0, MAX_ANSWER_LEN);
        int lastLineBreak = cut.lastIndexOf('\n');
        if (lastLineBreak >= 0) {
            cut = cut.substring(0, lastLineBreak);
        } else {
            while (cut.endsWith("`")) cut = cut.substring(0, cut.length() - 1);
        }
        StringBuilder out = new StringBuilder(cut);
        if (MarkdownCorrectionService.fenceLineCount(cut) % 2 != 0) out.append("\n```");
        return out.append("\n\n").append(TRUNCATION_NOTICE).toString();
    }

    /** 요약 전용 모드의 안전망 — 구현·판단 근거는 {@link SummaryOnlyGuard}에 있다. */
    private static String enforceSummaryOnly(String answer, ResponseMode mode) {
        return SummaryOnlyGuard.apply(answer, mode);
    }
}
