package com.example.ragagent.llm;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SettingsKeys;
import com.example.ragagent.exception.LlmBackpressureException;
import com.example.ragagent.exception.LlmContextOverflowException;
import com.example.ragagent.exception.LlmNotConfiguredException;
import com.example.ragagent.exception.LlmProviderExhaustedException;
import com.example.ragagent.repository.LlmUsageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import com.openai.errors.OpenAIServiceException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.example.ragagent.llm.ProviderRole.*;

public class LlmRouter {

    private static final Logger log = LoggerFactory.getLogger(LlmRouter.class);

    /**
     * Short fallback block for transient/overload-type failures — see {@link #blockForOverload}.
     *
     * <p><b>{@code String} 인 것은 실수가 아니다.</b> 이 값은 {@code CircuitBreaker.block()} 의 두 번째
     * 인자로 가는데, 그 자리는 HTTP {@code Retry-After} <b>헤더 값</b>이다 — 프로바이더가 헤더를 줬으면
     * 그 문자열이 그대로 오고, 안 줬을 때 이 상수가 대신 들어간다. {@code parseRetryAfter()} 가 초 단위
     * 숫자와 RFC 1123 날짜를 모두 받으므로 타입은 문자열이어야 한다. {@code int} 로 바꾸려면
     * {@code block()} 의 시그니처부터 갈라야 하고, 그러면 "헤더가 있으면 그것, 없으면 이 값"이라는
     * 한 줄짜리 규칙이 두 갈래로 늘어난다.
     *
     * <p>프로퍼티로 외부화되어 있지 않다 — 바꾸려면 코드를 고쳐야 한다. 세 갈래(폴백 없는 과부하 차단·
     * 기타 4xx/5xx·일반 예외)가 이 하나를 공유하므로, 그중 하나만 다르게 하려면 상수를 분리해야 한다.
     */
    private static final String SHORT_BLOCK_SECONDS = "30";

    /**
     * 폴백이 없는 프로바이더가 <b>연결 계열</b>로 실패했을 때의 차단 — 30초가 아니라 이만큼이다.
     *
     * <p><b>왜 그래도 차단은 하는가.</b> 서버가 정말 죽어 있으면 차단이 없을 때 모든 요청이 연결
     * 타임아웃을 각자 물게 된다. 빠르게 실패시키는 것이 차단의 값이고 그건 프로바이더가 하나뿐일
     * 때도 유효하다.
     *
     * <p><b>왜 30초는 긴가.</b> 프로바이더가 하나면 차단은 그 시간만큼 <b>전면 중단</b>이다. 로컬 LLM
     * 재시작은 보통 몇 초로 끝나므로, 30초는 서버가 이미 올라온 뒤까지 남아 운영자에게
     * "재시작했는데도 계속 안 된다"로 보인다 — 실측 사고가 정확히 그 모양이었다(차단 1회, 그 창 안의
     * 재시도 3번이 전부 {@code "All providers exhausted"}). 5초면 스탬피드는 막으면서 회복은
     * 사실상 즉시다.
     *
     * <p>폴백이 있으면 이 값을 쓰지 않는다 — 그때는 차단이 "다른 곳으로 보낸다"는 뜻이라 길어도
     * 손해가 없고, 아픈 프로바이더를 성급히 다시 부르지 않는 편이 낫다.
     */
    private static final String NO_FALLBACK_BLOCK_SECONDS = "5";

    private final List<LlmProvider> providers; // priority 오름차순
    private final LlmUsageRepository usageRepo;
    private final CircuitBreaker circuitBreaker;
    private final RoutingMode defaultMode;
    private final int readTimeoutSeconds;

    /**
     * Per-provider concurrency gate for the interactive query/chat path (CLASSIFIER,
     * ANSWER, CRITIC-feeding evaluation, DirectAnswer, reranking, multi-query expansion).
     * Sized from {@code AppProperties.ProviderConfig.concurrency()} (falls back to
     * {@code defaultProviderConcurrency}) so the app never sends more concurrent requests to a
     * single physical LLM server than it can actually serve (e.g. llama-server --parallel).
     * Deliberately NOT applied to indexing/background LLM calls ({@code executeWithTracking}),
     * which already have their own semaphore ({@code app.indexing.max-concurrent-llm-calls}) and
     * no synchronous HTTP caller waiting on a deadline — see {@link #executeGated}.
     */
    private final Map<String, Semaphore> providerGates = new ConcurrentHashMap<>();
    /** Each provider's total configured permits — {@code Semaphore} itself only exposes the free
     *  count ({@link Semaphore#availablePermits()}), so in-use has to be derived as capacity minus
     *  that (see {@link #localTier1Concurrency()}). Fixed at construction time (concurrency is a
     *  restart-required, non-hot-editable setting), so a plain map is enough — no need to keep it
     *  in sync with anything at runtime. */
    private final Map<String, Integer> providerCapacity = new ConcurrentHashMap<>();
    private final int defaultProviderConcurrency;
    /** 기동 때의 자리 대기 상한 — {@code /settings} 에서 고친 값이 있으면 그것이 이긴다({@link #permitWaitSeconds()}). */
    private final int permitWaitTimeoutSeconds;

    /**
     * Runtime operator enable/disable state (§A). Consulted as an extra eligibility filter in
     * {@link #findFirst} and {@link #hasLocalProvider} — a disabled provider is invisible to routing
     * until re-enabled or the app restarts (the toggle is in-memory, see {@link ProviderToggle}).
     */
    private final ProviderToggle providerToggle;

    /** A held concurrency slot from {@link #acquirePermit}; release via try-with-resources. */
    public interface Permit extends AutoCloseable {
        @Override void close();
    }

    /**
     * Providers known (for the life of this process) to lack image-input support
     * (missing mmproj, text-only model, ...). Populated on first such failure so
     * later VISION/LIGHT_BOTH calls skip the doomed HTTP round-trip instead of
     * repeatedly failing — this is deliberately NOT routed through CircuitBreaker,
     * since a provider name is shared across task types and blocking it there would
     * also stall unrelated TEXT/LIGHT_TEXT calls (e.g. ANSWER/CLASSIFIER) that the
     * same provider can still serve fine.
     */
    private final Set<String> visionUnsupportedProviders = ConcurrentHashMap.newKeySet();

    /** In-flight counter for ungated (indexing/background) calls — see {@link
     *  BackgroundLlmConcurrencyTracker} for why the header concurrency indicator needs this. */
    private final BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker;

    /** 컨텍스트 초과를 본 순간 그 프로바이더의 창을 다시 재게 하는 자리 — 기본은 no-op. */
    private final ContextWindowRefresher contextWindowRefresher;

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode) {
        this(providers, usageRepo, circuitBreaker, defaultMode, 180);
    }

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode,
                     int readTimeoutSeconds) {
        this(providers, usageRepo, circuitBreaker, defaultMode, readTimeoutSeconds,
                Map.of(), 3, 20);
    }

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode,
                     int readTimeoutSeconds,
                     Map<String, Integer> providerConcurrency,
                     int defaultProviderConcurrency, int permitWaitTimeoutSeconds) {
        // Existing callers (incl. tests) get a fresh empty toggle → nothing disabled, zero behavior
        // change. Only LlmConfig injects the shared @Component so /settings toggles affect this router.
        this(providers, usageRepo, circuitBreaker, defaultMode, readTimeoutSeconds,
                providerConcurrency, defaultProviderConcurrency, permitWaitTimeoutSeconds, new ProviderToggle());
    }

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode,
                     int readTimeoutSeconds,
                     Map<String, Integer> providerConcurrency,
                     int defaultProviderConcurrency, int permitWaitTimeoutSeconds,
                     ProviderToggle providerToggle) {
        // Existing callers (incl. tests) get a fresh, un-shared tracker — harmless, since nothing
        // else reads it unless the same instance is also wired into OperationsController (only
        // LlmConfig does that, via the overload below).
        this(providers, usageRepo, circuitBreaker, defaultMode, readTimeoutSeconds,
                providerConcurrency, defaultProviderConcurrency, permitWaitTimeoutSeconds, providerToggle,
                new BackgroundLlmConcurrencyTracker());
    }

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode,
                     int readTimeoutSeconds,
                     Map<String, Integer> providerConcurrency,
                     int defaultProviderConcurrency, int permitWaitTimeoutSeconds,
                     ProviderToggle providerToggle, BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker) {
        // 기존 호출부(테스트 포함)는 아무 일도 하지 않는 재탐지기를 받는다 — ProviderToggle/
        // BackgroundLlmConcurrencyTracker 와 같은 규약. LlmConfig 만 진짜 구현을 넘긴다.
        this(providers, usageRepo, circuitBreaker, defaultMode, readTimeoutSeconds,
                providerConcurrency, defaultProviderConcurrency, permitWaitTimeoutSeconds, providerToggle,
                backgroundConcurrencyTracker, ContextWindowRefresher.NOOP);
    }

    public LlmRouter(List<LlmProvider> providers, LlmUsageRepository usageRepo,
                     CircuitBreaker circuitBreaker, RoutingMode defaultMode,
                     int readTimeoutSeconds,
                     Map<String, Integer> providerConcurrency,
                     int defaultProviderConcurrency, int permitWaitTimeoutSeconds,
                     ProviderToggle providerToggle, BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker,
                     ContextWindowRefresher contextWindowRefresher) {
        this.contextWindowRefresher = contextWindowRefresher;
        this.providers = providers;
        this.usageRepo = usageRepo;
        this.circuitBreaker = circuitBreaker;
        this.defaultMode = defaultMode;
        this.readTimeoutSeconds = readTimeoutSeconds;
        this.defaultProviderConcurrency = defaultProviderConcurrency > 0 ? defaultProviderConcurrency : 3;
        this.permitWaitTimeoutSeconds = permitWaitTimeoutSeconds > 0 ? permitWaitTimeoutSeconds : 20;
        this.providerToggle = providerToggle;
        this.backgroundConcurrencyTracker = backgroundConcurrencyTracker;
        for (LlmProvider p : providers) {
            int concurrency = (providerConcurrency != null && providerConcurrency.containsKey(p.name()))
                    ? providerConcurrency.get(p.name()) : this.defaultProviderConcurrency;
            int capacity = Math.max(1, concurrency);
            providerGates.put(p.name(), new Semaphore(capacity));
            providerCapacity.put(p.name(), capacity);
        }
    }

    /** 자리를 기다리는 상한(초) — 핫이라 기다리기 시작할 때마다 다시 읽는다. */
    private int permitWaitSeconds() {
        return Math.max(1, AppProperties.hotInt(SettingsKeys.LLM_PERMIT_WAIT_TIMEOUT, permitWaitTimeoutSeconds));
    }

    /**
     * Blocks (up to {@code app.llm.permit-wait-timeout-seconds}) for a concurrency slot on
     * {@code provider}'s per-server gate. Throws {@link LlmBackpressureException} (HTTP 429,
     * NOT a provider failure — no circuit-breaker block) when the wait times out.
     */
    public Permit acquirePermit(LlmProvider provider) {
        Semaphore gate = providerGates.computeIfAbsent(provider.name(),
                n -> new Semaphore(defaultProviderConcurrency));
        int waitSeconds = permitWaitSeconds();
        boolean acquired;
        try {
            acquired = gate.tryAcquire(waitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmBackpressureException(
                    "Interrupted while waiting for provider [" + provider.name() + "] capacity", 1);
        }
        if (!acquired) {
            log.warn("[BACKPRESSURE] provider={} concurrency slot wait exceeded {}s, rejecting with 429",
                    provider.name(), waitSeconds);
            throw new LlmBackpressureException(
                    "Provider [" + provider.name() + "] is at capacity. Please retry shortly.",
                    waitSeconds);
        }
        return gate::release;
    }

    /** 라우팅 모드에 맞는 첫 번째 사용 가능 LlmProvider 반환 (stream 플래그 포함). */
    public LlmProvider routeProvider(TaskType taskType, RoutingMode mode) {
        // 스트리밍 답변이 지나는 자리다 — 여기서 나온 메시지도 채팅 버블에 그대로 찍히므로
        // executeWithTracking 과 같은 문구·같은 남은 시간을 쓴다.
        LlmProvider p = findFirst(taskType, roleOrder(mode), Set.of())
                .orElseThrow(() -> exhausted(taskType, roleOrder(mode)));
        log.debug("[LLM route] provider={} task={} mode={} endpoint={}/chat/completions model={} stream={}",
                p.name(), taskType, mode, p.baseUrl(), p.model(), p.stream());
        return p;
    }

    /** 라우팅 모드에 맞는 첫 번째 사용 가능 ChatModel 반환. */
    public ChatModel route(TaskType taskType, RoutingMode mode) {
        return routeProvider(taskType, mode).chatModel();
    }

    /**
     * 채팅 답변 스트리밍이 <b>첫 토큰이 나가기 전에</b> 실패했을 때 — 그 실패가 "이 프로바이더가 지금 응답하지 못한다"는 뜻이면
     * 프로바이더를 차단하고 {@code true} 를 돌려준다. 호출부는 {@link #routeProvider} 를 다시 불러(차단된 쪽은 건너뛴다)
     * 다음 프로바이더로 스트림을 다시 연다 — 그 순회는 {@link StreamFailover} 가 한다.
     *
     * <p><b>왜 필요한가.</b> 스트리밍은 {@code LlmProvider.rawModel().stream()} 을 직접 불러 {@link #executeWithTracking} 의
     * try/catch 를 통째로 우회한다. 그래서 {@code routeProvider} 가 고른 프로바이더가 죽어 있어도 다른 곳으로 넘어가지 못했고,
     * 실패를 차단기에 알리지도 않아 매 요청이 같은 죽은 서버를 먼저 불렀다(같은 priority 의 둘이 한가하면 먼저 등록된 쪽이
     * 이긴다). 같은 로컬 서버 두 대를 두는 이유가 한 대가 죽었을 때를 위한 것인데 채팅 화면은 그 보호를 못 받았다.
     *
     * <p><b>블로킹 경로와 같은 분류, 더 좁은 범위.</b> 스트리밍은 채팅의 유일한 전송 경로라 오탐이 가장 비싸다 — 사용자가
     * 중지를 누른 것을 실패로 세어 차단하면 자기 대화를 막는다. 그래서 <b>서버 쪽 장애라고 확실한 것만</b> 다룬다:
     * <ul>
     *   <li>연결 계열 — 연결 거부·DNS·경로 없음·연결 타임아웃·응답 전 연결 끊김({@link #isConnectionFailure})</li>
     *   <li>HTTP 5xx, 그리고 429·402·503 은 {@code Retry-After} 를 존중해 차단({@link #blockForOverload})</li>
     * </ul>
     * 그 밖의 것은 건드리지 않고 {@code false} 다 — 사용자 중단·인터럽트, 읽기 타임아웃(서버는 멀쩡한데 클라이언트가
     * 끊었다), 컨텍스트 초과(요청 크기 문제 — 호출부의 축소 재시도 몫. 차단은 안 하지만 창 재탐지는 건다 —
     * {@link #contextOverflowObserved}), 4xx(요청 문제), 알 수 없는 오류.
     *
     * @param failure 스트림에서 올라온 예외 그대로(원인 사슬을 탄다)
     * @return 차단했고 다른 프로바이더로 다시 시도해도 되면 {@code true}. {@code false} 면 호출부가 예외를 그대로 올린다
     */
    /**
     * 이 프로바이더에서 <b>컨텍스트 초과를 관측했다</b> — 기록된 창이 틀렸다는 증거이므로 창을 다시 잰다({@link ContextWindowRefresher},
     * 디바운스·비동기는 재탐지기가 한다). 초과를 보는 자리가 셋이라 한 곳으로 모은다: 블로킹 순회({@code executeWithTracking}),
     * 스트리밍의 장애 판정({@link #failOver}), 그리고 스트리밍 답변의 축소 재시도({@code AnswerService.streamAnswer}) — 마지막 것은
     * 초과를 삼키고 더 작게 다시 보내 성공하면 {@code failOver} 까지 오지 않으므로 따로 알려야 한다. 스트리밍은 채팅 화면의 유일한
     * 전송 경로인데, 이것이 블로킹 순회 안에만 있던 동안 화면에서 난 초과는 창을 한 번도 다시 재지 않았다.
     */
    public void contextOverflowObserved(LlmProvider provider) {
        contextWindowRefresher.refreshAfterOverflow(provider);
    }

    public boolean failOver(LlmProvider provider, TaskType taskType, RoutingMode mode, Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return false;              // 사용자 중단·유휴 타임아웃
        boolean connectTimedOut = isConnectTimeout(failure);
        if (isTimeoutLike(failure) && !connectTimedOut) return false;          // 읽기 타임아웃 포함 — 서버 탓이 아니다
        if (isContextOverflow(failure)) {                                       // 요청 크기 — 축소 재시도가 맡는다
            contextOverflowObserved(provider);                                 // 차단은 안 해도 창은 다시 잰다 — 블로킹 경로와 같다
            return false;
        }
        List<ProviderRole> roleOrder = roleOrder(mode);
        Set<String> tried = Set.of(provider.name());
        int status = httpStatusOf(failure);
        if (status == 429 || status == 402 || status == 503) {
            blockForOverload(provider, taskType, roleOrder, tried, retryAfterOf(failure));
        } else if (status >= 500 || connectTimedOut || isConnectionFailure(failure)) {
            blockForFailure(provider, taskType, roleOrder, tried);
        } else {
            return false;                                                      // 4xx·알 수 없는 오류 — 건드리지 않는다
        }
        log.warn("[STREAM-FAILOVER] provider={} failed before the first token ({}: {}) — blocked, trying the next provider",
                provider.name(), failure.getClass().getSimpleName(), failure.getMessage());
        return true;
    }

    /**
     * Tries each {@link TaskType} in order and returns the first provider found — for a caller that
     * must pick ONE provider up front and a plain {@link #routeProvider} would fail on a LIGHT_BOTH-only
     * (local, no cloud key) setup that doesn't register a TEXT/BOTH provider.
     *
     * <p>No production caller today: query expansion used to pin its model at startup through this and
     * now routes on every call ({@link RoutedChatModel}), where {@link LlmProvider#supports} already
     * makes the single {@code taskType()} cover the smaller task types.
     */
    public LlmProvider routeProviderWithFallback(List<TaskType> taskTypeOrder, RoutingMode mode) {
        for (TaskType t : taskTypeOrder) {
            try {
                return routeProvider(t, mode);
            } catch (LlmProviderExhaustedException ignored) {
                // try next
            }
        }
        throw new LlmProviderExhaustedException("No provider available for any of: " + taskTypeOrder);
    }

    /** 실행 + 토큰 기록 + Circuit Breaker 자동 전환. 인덱싱/백그라운드 경로용 — 동시성 게이트 미적용. */
    public String executeWithTracking(TaskType taskType, RoutingMode mode,
                                      Function<ChatModel, ChatResponse> call) {
        return executeWithTracking(taskType, mode, null, call);
    }

    /**
     * Same as {@link #executeWithTracking(TaskType, RoutingMode, Function)}, but records usage
     * under {@code usageLabelPrefix + provider.name()} instead of the bare provider name — see
     * {@link BackgroundUsage} for the reserved prefixes that separate background/non-chat LLM
     * calls (summarization, keyword extraction, etc.) from regular chat usage on /llm-usage.
     * Pass {@code null} for ordinary chat-serving calls (same behavior as the 3-arg overload).
     *
     * <p>Indexing/background callers (KeywordExtractor, MarkdownCorrectionService,
     * VisionDescriptionService, ...) use this — no per-provider wait-cap, since they already
     * throttle via their own semaphore and have no synchronous HTTP caller waiting on a deadline.
     */
    public String executeWithTracking(TaskType taskType, RoutingMode mode, String usageLabelPrefix,
                                      Function<ChatModel, ChatResponse> call) {
        return tracked(taskType, mode, usageLabelPrefix, call, false).text();
    }

    /**
     * Same as {@link #executeWithTracking(TaskType, RoutingMode, Function)}, but bounded
     * by the target provider's per-server concurrency gate ({@link #acquirePermit}): waits up to
     * {@code app.llm.permit-wait-timeout-seconds} for a slot, then fails fast with
     * {@link LlmBackpressureException} (HTTP 429 + Retry-After) instead of piling up behind the
     * server. Use this for the interactive chat/query path (CLASSIFIER, ANSWER, evaluation,
     * DirectAnswer, reranking) — never for indexing/background calls.
     */
    public String executeGated(TaskType taskType, RoutingMode mode,
                               Function<ChatModel, ChatResponse> call) {
        return executeGated(taskType, mode, null, call);
    }

    public String executeGated(TaskType taskType, RoutingMode mode, String usageLabelPrefix,
                               Function<ChatModel, ChatResponse> call) {
        return tracked(taskType, mode, usageLabelPrefix, call, true).text();
    }

    /**
     * 블로킹 호출 세 진입점의 공통 몸통 — 응답을 기다리는 동안을 {@link InFlightBlockingCalls} 에 알린다. SSE 유휴 워치독이
     * 이벤트 없이 도는 블로킹 호출(분류·확장·검증)을 "멈춤"으로 오인해 워커를 끊지 않게 하려는 것이다(§6.29 열린 항목 e).
     * 게이트 대기도 포함한다 — 그 대기는 {@code permit-wait-timeout} 이 따로 끊는다.
     */
    private LlmResult tracked(TaskType taskType, RoutingMode mode, String usageLabelPrefix,
                              Function<ChatModel, ChatResponse> call, boolean gated) {
        try (InFlightBlockingCalls.Token ignored = InFlightBlockingCalls.enter()) {
            return executeWithTracking(taskType, roleOrder(mode), usageLabelPrefix, call, new HashSet<>(), gated);
        }
    }

    /** Answer text plus the real input/output token usage read from the LLM response's metadata. */
    public record LlmResult(String text, int inputTokens, int outputTokens) {}

    /**
     * Same as {@link #executeGated(TaskType, RoutingMode, Function)}, but also returns the real
     * input/output token usage from the response — for callers that need to surface per-turn
     * totals to the user (as opposed to only the aggregate {@code /llm-usage} dashboard, which
     * every {@code executeGated}/{@code executeWithTracking} call already records regardless).
     */
    public LlmResult executeGatedWithUsage(TaskType taskType, RoutingMode mode,
                                           Function<ChatModel, ChatResponse> call) {
        return tracked(taskType, mode, null, call, true);
    }

    /**
     * Records approximate usage ({@link TokenEstimator}, the same assumption
     * {@code TrackingEmbeddingModel}'s embedding fallback uses) for calls whose real token count
     * isn't available — real-time SSE token streaming
     * reads only content deltas, never a {@link ChatResponse} with usage metadata, and reading
     * one would mean buffering the full response first and breaking the token-by-token UX.
     * No-op when {@code answerText} is blank (failed/empty call — nothing was actually served).
     */
    public void recordApproxUsage(String providerName, String promptText, String answerText) {
        if (answerText == null || answerText.isBlank()) return;
        // 스트리밍 경로는 이 라우터의 호출 메서드를 거치지 않으므로, 비어 있지 않은 답변이 여기 온
        // 것이 그 경로의 유일한 "성공" 신호다 — 연속 실패 횟수를 여기서 되돌린다.
        //
        // ── 결정: 스트리밍은 건강의 증인이다 — 판정자는 '연결 계열 실패'에 한해서만 (2026-09-28, 개정) ──
        // 이 메서드는 성공만 보고한다. 실패는 failOver()/StreamFailover 가 따로 보고하되, 첫 토큰이 나가기 전의
        // 서버 장애(연결 거부·연결 타임아웃·5xx·429/503)만이다 — 아래 (1)~(2)의 이유는 그 밖의 실패에 그대로 유효하다.
        // (개정 전에는 실패를 전혀 보고하지 않아, 같은 로컬 서버 두 대 중 먼저 등록된 쪽이 죽어도 채팅 화면은
        //  다른 서버로 넘어가지 못하고 매 요청이 죽은 서버를 먼저 불렀다. 분류를 새로 구현하지 않고 블로킹 경로와
        //  같은 판정 함수를 쓰므로 아래 우려 — 중단을 실패로 세는 오탐 — 는 failOver 의 앞 세 줄이 막는다.)
        // 성공만 보고하는 비대칭은 그대로이고, 의도한 것이다.
        // 스트리밍 경로(AnswerService / DirectAnswerService → AnswerStreamer)는
        // rawModel().stream() 을 직접 불러 ChatModel 과 executeWithTracking() 의
        // try/catch 를 통째로 우회하므로, 실패를 브레이커에 넣으려면 분류를 그쪽에 다시 구현해야
        // 한다. 그러지 않기로 했다:
        //
        //  1) 차단하지 않는다. 이 경로의 실패는 대부분 이미 "차단하면 안 되는 넷"이거나
        //     (읽기 타임아웃·서버가 요청을 끊음·컨텍스트 초과) 사용자가 직접 중단한 것이다.
        //     중단은 채팅의 정상 동작인데, 그걸 실패로 세어 차단하면 사용자가 멈춤을 누를 때마다
        //     자기 대화를 막는다. 게다가 이 경로가 채팅의 유일한 전송 경로라, 여기서의 오탐은
        //     다른 어디서보다 비싸다.
        //  2) 차단 없이 '세기만' 하지도 않는다. consecutiveFailures 는 LlmOutageMessages.repeated()
        //     를 먹여 "서버(모델) 상태를 확인하라"를 띄운다 — 사용자의 중단을 세면 멀쩡한 서버에
        //     그 문구가 뜬다. 안전하게 세려면 결국 분류가 필요하고, 그건 (1)에서 피한 그것이다.
        //  3) 성공 보고는 유지한다. 끝까지 흘러나온 답변은 오탐이 없는 건강 증거이고, 분류·검증
        //     호출이 남긴 연속 실패를 그사이 회복한 서버에서 지워 주는 유일한 신호다.
        //
        // 대가는 안다: 서버가 죽었을 때 이 경로만으로는 브레이커가 배우지 못해 빠른 실패가 없다.
        // 다만 RAG 턴은 분류·검증이 블로킹 호출이라 그쪽이 먼저 차단을 세우고, 그 둘이 없는
        // Direct 턴에서만 요청마다 연결 타임아웃을 무는 것이 남는다 — 한계는 그만큼이다.
        //
        // 임베딩이 브레이커 밖인 것은 이것과 성격이 다르다: EmbeddingBeanConfig 는 LlmProvider 를
        // 만들지 않아 라우터에 그 프로바이더 항목 자체가 없다(차단할 대상이 없다). 그쪽 복원력은
        // 자체 재시도·축소 사다리(MAX_EMBED_RETRY / EMBED_SHRINK_RATIO)와
        // LoadBalancingEmbeddingModel 이 맡는다.
        circuitBreaker.recordSuccess(providerName);
        try {
            usageRepo.record(providerName, approxTokens(promptText), approxTokens(answerText));
        } catch (Exception e) {
            // Best-effort analytics — the answer was already served to the user, so a usage-table
            // write failure (e.g. SQLITE_FULL) must never surface as if the call itself failed.
            log.warn("[USAGE] Failed to record approx usage for provider={}: {}", providerName, e.getMessage());
        }
    }

    /**
     * Rough token estimate for text whose real usage isn't available (streaming answers, whose
     * caller reads only content deltas, never a {@link ChatResponse}) — the same heuristic
     * {@link #recordApproxUsage} records to the aggregate usage table, exposed so streaming callers
     * can also reflect it in their own per-turn {@code AgentState} totals.
     *
     * <p>Delegates to {@link TokenEstimator}, this app's single estimation assumption. It used to be
     * a bare {@code chars/4} here, which is the English rule of thumb and undercounted Korean
     * streaming usage by roughly 4x in {@code /llm-usage} — while {@code ResponseMode}'s budgets a
     * few classes away assumed 1 token per Korean character. English-only text estimates exactly as
     * before.
     */
    public static long approxTokens(String text) {
        return TokenEstimator.estimate(text);
    }

    public boolean hasLocalProvider() {
        return providers.stream()
                .anyMatch(p -> p.role() == LOCAL
                        && !circuitBreaker.isBlocked(p.name())
                        && !providerToggle.isDisabled(p.name()));
    }

    /**
     * Whether at least one runtime-enabled provider can serve {@code task}.
     *
     * <p>Capability is asked of {@link LlmProvider#supports(TaskType)} rather than compared against
     * a hand-maintained list of provider types. The previous form took the types as varargs and its
     * one caller passed {@code (BOTH, VISION)} for "can we describe images?", silently omitting
     * {@code LIGHT_BOTH} — a type that does serve {@code VISION}. The document upload page then
     * disabled its "이미지 설명 추가" checkbox on a deployment where image description worked. Such a
     * list has to be revisited every time {@code supports()} changes; deriving it removes that
     * class of drift rather than fixing one instance of it.
     *
     * <p>Deliberately ignores the circuit breaker: a temporary block does not mean the capability
     * is absent, and a UI control should not flicker with provider health. Operator enable/disable
     * via {@code /settings} does count — that is a standing decision, not a transient state.
     */
    public boolean hasEnabledProviderFor(TaskType task) {
        if (task == null) return false;
        return providers.stream()
                .anyMatch(p -> p.supports(task) && !providerToggle.isDisabled(p.name()));
    }

    /**
     * Whether the dedicated MICRO_TEXT offload model ({@code role=LOCAL, priority=0}, i.e. the
     * {@code local-fast} provider behind {@code LOCAL_FAST_LLM_URL} — LLM_ROUTING.md §9) is
     * currently available: registered (a blank base-url disables it outright at startup, LlmConfig
     * G2), not circuit-broken, not runtime-disabled via {@code /settings}.
     *
     * <p>Callers use this to skip an optional background chore entirely rather than let it fall
     * through to the answer-serving {@code priority=1} tier — {@code MICRO_TEXT} routing does fall
     * back to that tier by design ({@code BOTH} absorbs {@code MICRO_TEXT}), which is right for
     * chores the app can't do any other way, but wrong for ones with a free non-LLM alternative
     * (see {@code ConversationSummarizerService}, which reuses the answer's own "## 요약" section).
     *
     * <p><b>{@code supports(MICRO_TEXT)} is part of the test, not just role+priority.</b>
     * {@code role=LOCAL, priority=0} is not by itself proof that a MICRO_TEXT chore has somewhere
     * to go: the commented-out {@code local-vision} example in {@code application.properties} —
     * which LLM_ROUTING.md §8 actively recommends registering for image-heavy corpora — is
     * {@code type=VISION} at exactly that role+priority, and {@code VISION} serves only
     * {@code VISION}. Without this check, enabling a Vision model made this method report an
     * offload tier that {@code findFirst} would then skip, sending the chore straight to the
     * {@code priority=1} answer model — the precise outcome the gate exists to prevent, and one
     * that shows up as an unexplained {@code summary:} LLM call on a deployment with no small
     * model. ({@code type=LIGHT_TEXT} — LLM_ROUTING.md §9's more aggressive "A안" — still passes,
     * correctly: it does serve MICRO_TEXT and is still a dedicated priority-0 tier.)
     */
    public boolean hasMicroTextOffloadProvider() {
        return providers.stream()
                .anyMatch(p -> p.role() == LOCAL
                        && p.priority() == 0
                        && p.supports(TaskType.MICRO_TEXT)
                        && !circuitBreaker.isBlocked(p.name())
                        && !providerToggle.isDisabled(p.name()));
    }

    /**
     * {@code inUse}/{@code capacity} snapshot for {@link #localTier1Concurrency()}.
     *
     * @param blockedSeconds the longest remaining circuit-breaker block among the tier's providers,
     *                       {@code 0} when none is blocked. The header indicator shows this instead of
     *                       {@code inUse/capacity} — a blocked lone LOCAL provider already counts as
     *                       fully in use (see {@link #localTier1Concurrency()}), but "3/3" reads as
     *                       "busy", not "the server just failed and we are waiting 4s", and those
     *                       call for different operator reactions.
     */
    public record ConcurrencySnapshot(int inUse, int capacity, int blockedSeconds) {
        public ConcurrencySnapshot(int inUse, int capacity) {
            this(inUse, capacity, 0);
        }
    }

    /**
     * The "main" LOCAL tier — {@code role=LOCAL, priority=1}, minus runtime-disabled providers.
     * Shared by {@link #localTier1Concurrency()} (header indicator) and the ping endpoint
     * ({@code LlmPing}) so both agree on which providers "the local LLM" means.
     */
    /**
     * 등록된 프로바이더 전부(우선순위 순, {@code /settings} 토글로 꺼진 것 포함) — 모델 성능 측정 화면이 측정 대상을 고를 때 쓴다.
     * 라우팅에는 쓰지 않는다.
     */
    public List<LlmProvider> allProviders() {
        return List.copyOf(providers);
    }

    /** {@code /settings} 토글로 꺼져 있는가 — 측정 화면이 표시만 한다. */
    public boolean isDisabled(String providerName) {
        return providerToggle.isDisabled(providerName);
    }

    public List<LlmProvider> localTier1Providers() {
        return providers.stream()
                .filter(p -> p.role() == LOCAL && p.priority() == 1)
                .filter(p -> !providerToggle.isDisabled(p.name()))
                .toList();
    }

    /**
     * In-flight vs. capacity for the "main" LOCAL tier — {@code role=LOCAL, priority=1}, the
     * answer-serving local model(s) (LLM_ROUTING.md §9's {@code priority=0} MICRO_TEXT offload
     * model, e.g. {@code local-fast}, is deliberately excluded — it's not the tier users' chat
     * requests actually wait on). Summed across every provider at that role+priority that isn't
     * runtime-disabled via {@code /settings} — a horizontally load-balanced pair (e.g. {@code
     * local} + {@code local-2}) reports combined capacity. Empty only when no such provider is
     * registered/enabled at all, so the header's LLM indicator can hide itself entirely instead of
     * showing a meaningless {@code 0/0}.
     *
     * <p>A circuit-broken provider still contributes its full {@code concurrency} to {@code
     * capacity} — but that whole amount counts as {@code inUse} rather than being excluded: it
     * isn't accepting any request right now, so from the indicator's point of view its slots are
     * just as "unavailable" as ones genuinely occupied by an in-flight call. (Excluding it
     * entirely was the old behavior — for a lone LOCAL provider that's blocked, this used to make
     * the whole indicator vanish instead of showing e.g. a fully-saturated {@code 3/3}.)
     */
    public Optional<ConcurrencySnapshot> localTier1Concurrency() {
        return localTier1Concurrency(name -> false);
    }

    /**
     * 위와 같되 {@code down} 인 프로바이더는 용량에서도 뺀다 — 꺼진 서버의 자리는 쓸 수 있는 자리가 아니다. 서킷 브레이커의 차단과 다르다:
     * 차단은 잠깐 뒤 다시 쓰일 자리라 "사용 중"으로 남긴다. 전부 닿지 않으면 용량 0 이다(계층은 있으므로 빈 값이 아니다).
     */
    public Optional<ConcurrencySnapshot> localTier1Concurrency(java.util.function.Predicate<String> down) {
        List<LlmProvider> matches = localTier1Providers();
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        int capacity = 0;
        int inUse = 0;
        int blockedSeconds = 0;
        for (LlmProvider p : matches) {
            if (down.test(p.name())) continue;
            int cap = providerCapacity.getOrDefault(p.name(), defaultProviderConcurrency);
            capacity += cap;
            int blocked = circuitBreaker.secondsUntilUnblocked(p.name());
            if (blocked > 0) {
                inUse += cap;
                blockedSeconds = Math.max(blockedSeconds, blocked);
            } else {
                Semaphore gate = providerGates.get(p.name());
                int free = gate != null ? gate.availablePermits() : cap;
                inUse += Math.max(0, cap - free);
            }
        }
        return Optional.of(new ConcurrencySnapshot(inUse, capacity, blockedSeconds));
    }

    /** Returns the name of the first available provider for the given routing, or "unknown". */
    public String findProviderName(TaskType taskType, RoutingMode mode) {
        return findFirst(taskType, roleOrder(mode), Set.of())
                .map(LlmProvider::name)
                .orElse("unknown");
    }

    /**
     * 서킷 브레이커의 <b>차단을 무시했을 때</b> 이 라우팅이 받을 프로바이더 — 운영자가 끈 것·키가 없는 것은 그대로 거른다.
     * {@code /settings} 미리보기가 "local-main 차단 중 → 지금은 remote-x" 를 말하려면 지금의 답({@link #findProviderName})과
     * 차단이 없었다면의 답이 둘 다 필요하다. 차단은 곧 풀리는 일시 상태라, 미리보기의 기준은 이쪽이고 지금의 답은 주석이다.
     */
    public Optional<String> findNominalProviderName(TaskType taskType, RoutingMode mode) {
        boolean imageTask = isImageTask(taskType);
        for (ProviderRole role : roleOrder(mode)) {
            Optional<String> hit = providers.stream()
                    .filter(x -> x.role() == role
                            && x.supports(taskType)
                            && x.hasValidApiKey()
                            && !providerToggle.isDisabled(x.name())
                            && !(imageTask && visionUnsupportedProviders.contains(x.name())))
                    .map(LlmProvider::name)
                    .findFirst();
            if (hit.isPresent()) return hit;
        }
        return Optional.empty();
    }

    public RoutingMode getDefaultMode() { return defaultMode; }

    // ── Private ────────────────────────────────────────────────────────────

    /** 배포가 로컬 전용이면 부르는 쪽이 어떤 모드를 말하든 LOCAL 만이다 — 대화의 모드도, 호출 지점에 고정된 모드도 그것을 넓히지 못한다. */
    private List<ProviderRole> roleOrder(RoutingMode mode) {
        return switch (defaultMode == RoutingMode.LOCAL_ONLY ? RoutingMode.LOCAL_ONLY : mode) {
            case COST_FIRST, PROGRESSIVE -> List.of(LOCAL, NORMAL, PREMIUM);
            case QUALITY_FIRST           -> List.of(PREMIUM, NORMAL, LOCAL);
            case LOCAL_ONLY              -> List.of(LOCAL);
        };
    }

    Optional<LlmProvider> findFirst(TaskType taskType,
                                    List<ProviderRole> roleOrder,
                                    Set<String> excluded) {
        boolean imageTask = isImageTask(taskType);
        for (ProviderRole role : roleOrder) {
            List<LlmProvider> eligible = providers.stream()
                    .filter(x -> x.role() == role
                            && x.supports(taskType)
                            && x.hasValidApiKey()
                            && !circuitBreaker.isBlocked(x.name())
                            && !providerToggle.isDisabled(x.name())
                            && !excluded.contains(x.name())
                            && !(imageTask && visionUnsupportedProviders.contains(x.name())))
                    .toList();
            if (!eligible.isEmpty()) {
                return Optional.of(selectWithinTopPriority(eligible));
            }
        }
        return Optional.empty();
    }

    /**
     * {@code providers} (and therefore {@code eligible}, a filtered view of it)
     * is priority-ascending, so the lowest priority present is always the preferred tier —
     * unchanged tie-break/failover semantics for the common case of one provider per priority.
     * When more than one provider shares that lowest priority (e.g. two LOCAL providers
     * registered for horizontal throughput), distribute across them by least-in-flight — the one
     * with the most free permits on its concurrency gate — instead of always
     * picking the first-registered one. This reuses the existing per-provider {@link Semaphore},
     * so it's a "least-connections" load balancer with no new bookkeeping. Ties (e.g. both fully
     * idle) deterministically keep the first-registered provider at that priority.
     */
    private LlmProvider selectWithinTopPriority(List<LlmProvider> eligible) {
        int topPriority = eligible.get(0).priority();
        LlmProvider best = eligible.get(0);
        int bestFreePermits = availablePermits(best);
        for (int i = 1; i < eligible.size(); i++) {
            LlmProvider candidate = eligible.get(i);
            if (candidate.priority() != topPriority) break; // priority-ascending: no more ties possible
            int freePermits = availablePermits(candidate);
            if (freePermits > bestFreePermits) {
                best = candidate;
                bestFreePermits = freePermits;
            }
        }
        return best;
    }

    /**
     * 소진 예외를 <b>사용자가 읽을 수 있게</b> 만든다 — 언제 다시 되는지까지.
     *
     * <p>이 메시지는 SSE {@code error} 이벤트로 채팅 버블에 <b>그대로</b> 찍힌다
     * ({@code chat-stream.js} 의 {@code onError}). 예전 문구 {@code "All providers exhausted for
     * task=TEXT"} 는 두 가지를 틀리게 말했다 — 프로바이더가 하나뿐인 배포에서는 <b>하나가 한 번</b>
     * 실패한 것이지 전부가 소진된 것이 아니고, 사용자가 할 수 있는 일이 무엇인지 아무 말도 하지
     * 않았다. 실측 로그에서 30초 차단 하나에 재시도 3번이 전부 같은 문구로 죽은 것이 그 결과다.
     *
     * <p>남은 초는 <b>차단 때문일 때만</b> 붙는다. 이번 요청에서 시도했다가 실패해서 후보가 없는
     * 경우({@code tried})는 기다린다고 풀리는 것이 아니므로 시간을 말하면 거짓이 된다.
     * {@code Retry-After} 헤더도 {@code RagException.retryAfterSeconds()} 를 통해 같은 값에서 나간다.
     */
    private LlmProviderExhaustedException exhausted(TaskType taskType, List<ProviderRole> roleOrder) {
        if (!anyCandidateConfigured(taskType, roleOrder)) {
            // 차단·실패가 아니라 처음부터 받을 프로바이더가 없다 — "잠시 후 다시"는 거짓이다(FIRST_RUN_SETUP_DESIGN §5.1).
            return new LlmNotConfiguredException("이 작업을 맡을 LLM 프로바이더가 설정되지 않았습니다 (task=" + taskType + ")");
        }
        int wait = secondsUntilAnyUnblocks(taskType, roleOrder);
        int streak = maxConsecutiveFailures(taskType, roleOrder);
        String detail = " (task=" + taskType + ")";
        if (streak >= LlmProviderExhaustedException.REPEATED_FAILURE_THRESHOLD) {
            // 유일 프로바이더의 5초 차단은 "4초 후 다시"를 매번 참으로 만들지만, 서버 프로세스는 살았는데
            // 엔진이 죽은 경우(GPU 소실)에는 기다려도 같은 실패다. 세 번째부터는 기다리라 하지 않는다.
            log.warn("[REPEATED-FAILURE] task={} consecutive failures={} — the server keeps failing; "
                    + "check GET /api/v1/llm/ping?deep=true (model reload / server restart usually needed)",
                    taskType, streak);
            String message = "AI 서버가 연속 " + streak + "회 응답하지 않습니다. 서버(모델) 상태를 확인해 주세요."
                    + (wait >= 0 ? " (" + wait + "초 후 재시도 가능)" : "") + detail;
            return new LlmProviderExhaustedException(message, wait, streak);
        }
        if (wait < 0) {
            return new LlmProviderExhaustedException(
                    "AI 서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요." + detail, -1, streak);
        }
        return new LlmProviderExhaustedException(
                "AI 서버가 일시적으로 응답하지 않아 " + wait + "초 후 다시 시도할 수 있습니다." + detail, wait, streak);
    }

    /**
     * 이 작업을 받을 프로바이더가 <b>등록돼 있기는 한가</b> — 차단·화면 토글은 보지 않는다(그것은 장애·운영 판단이지 "설정 안 됨"이
     * 아니다). 로컬 전용 배포의 원격 프로바이더는 {@code roleOrder} 가 빼므로 후보가 아니다.
     */
    boolean anyCandidateConfigured(TaskType taskType, List<ProviderRole> roleOrder) {
        return providers.stream().anyMatch(p -> roleOrder.contains(p.role()) && p.supports(taskType) && p.hasValidApiKey());
    }

    /** 이 작업을 받을 수 있었을 프로바이더들 중 가장 긴 연속 실패 횟수 — 후보가 없으면 0. */
    private int maxConsecutiveFailures(TaskType taskType, List<ProviderRole> roleOrder) {
        boolean imageTask = isImageTask(taskType);
        return providers.stream()
                .filter(p -> roleOrder.contains(p.role())
                        && p.supports(taskType)
                        && p.hasValidApiKey()
                        && !providerToggle.isDisabled(p.name())
                        && !(imageTask && visionUnsupportedProviders.contains(p.name())))
                .mapToInt(p -> circuitBreaker.consecutiveFailures(p.name()))
                .max()
                .orElse(0);
    }

    /**
     * 차단만 아니면 이 작업을 받을 수 있었을 프로바이더들 중 <b>가장 먼저</b> 풀리는 시각까지의 초.
     * 차단된 후보가 하나도 없으면 {@code -1}.
     *
     * <p>{@code excluded}(이번 요청에서 이미 시도한 프로바이더)를 <b>빼지 않는다</b> — 방금 실패해서
     * 차단된 그 프로바이더가 바로 사용자가 기다려야 할 대상이기 때문이다.
     */
    private int secondsUntilAnyUnblocks(TaskType taskType, List<ProviderRole> roleOrder) {
        boolean imageTask = isImageTask(taskType);
        return providers.stream()
                .filter(p -> roleOrder.contains(p.role())
                        && p.supports(taskType)
                        && p.hasValidApiKey()
                        && !providerToggle.isDisabled(p.name())
                        && !(imageTask && visionUnsupportedProviders.contains(p.name())))
                .mapToInt(p -> circuitBreaker.secondsUntilUnblocked(p.name()))
                .filter(secs -> secs >= 0)
                .min()
                .orElse(-1);
    }

    private int availablePermits(LlmProvider provider) {
        Semaphore gate = providerGates.get(provider.name());
        return gate != null ? gate.availablePermits() : defaultProviderConcurrency;
    }

    private static boolean isImageTask(TaskType taskType) {
        return taskType == TaskType.VISION || taskType == TaskType.LIGHT_BOTH;
    }

    private LlmResult executeWithTracking(TaskType taskType, List<ProviderRole> roleOrder, String usageLabelPrefix,
                                       Function<ChatModel, ChatResponse> call,
                                       Set<String> tried, boolean gated) {
        LlmProvider provider = findFirst(taskType, roleOrder, tried)
                .orElseThrow(() -> exhausted(taskType, roleOrder));
        tried.add(provider.name());
        try {
            return executeSingleTracked(provider, taskType, usageLabelPrefix, call, gated);
        } catch (LlmBackpressureException e) {
            // Capacity pressure, not a provider failure — do not block the circuit breaker or
            // silently retry against another provider; let the 429 propagate to the caller.
            throw e;
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            if (status == 429 || status == 402 || status == 503) {
                String retryAfter = e.getResponseHeaders() != null
                        ? e.getResponseHeaders().getFirst("Retry-After") : null;
                blockForOverload(provider, taskType, roleOrder, tried, retryAfter);
            } else {
                // 5xx·4xx 도 같은 판단을 받는다 — 프로바이더가 하나뿐이면 차단은 우회가 아니라
                // 전면 중단이고, 재시작 중 서버가 잠깐 5xx 를 뱉는 경우가 흔하다.
                blockForFailure(provider, taskType, roleOrder, tried);
            }
            log.warn("Provider [{}] returned HTTP {}, trying next", provider.name(), status);
            return executeWithTracking(taskType, roleOrder, usageLabelPrefix, call, tried, gated);
        } catch (Exception e) {
            // 연결 타임아웃은 isTimeoutLike 의 한 갈래이지만 결론이 반대다 — 서버가 떠 있지 않다는 뜻이라 차단하고 넘긴다.
            boolean connectTimedOut = isConnectTimeout(e) && !Thread.currentThread().isInterrupted();
            if (isTimeoutLike(e) && !connectTimedOut) {
                // Client-side interrupt / read timeout — provider is healthy; block would cascade into "All providers exhausted"
                log.warn("[TIMEOUT:LLM_HTTP] provider={} client-timeout (app.llm.read-timeout-seconds={}s), "
                        + "NOT blocking circuit breaker", provider.name(), readTimeoutSeconds);
                throw e;
            }
            boolean contextOverflow = isContextOverflow(e);
            if (contextOverflow) {
                // 이 요청의 프롬프트가 서버 컨텍스트를 넘은 것이지 프로바이더가 아픈 게 아니다.
                // 30초를 기다려도 같은 요청은 똑같이 실패하고(결정적 오류), 그동안 들어온 -- 작아서
                // 통과했을 -- 요청까지 "All providers exhausted" 로 함께 죽는다. mmproj 와 달리
                // 기억해 두지도 않는다: 저건 모델의 영구적 성질이지만 이건 요청 하나의 크기 문제라,
                // 다음 짧은 질문은 같은 프로바이더에서 멀쩡히 처리된다.
                log.warn("Provider [{}] rejected the prompt: context window exceeded — NOT blocking "
                        + "circuit breaker (waiting changes nothing; a smaller prompt fits). Lower "
                        + "app.search-top-k (hot, via /settings) first, then app.llm.max-tokens "
                        + "(restart required), or raise the LLM server's context size. "
                        + "See OPERATOR_MANUAL §8.", provider.name());
                // 이 실패는 "기록된 창이 틀렸다"는 관측이기도 하다 — 서버를 다른 -c 로 재시작했거나
                // LM Studio 가 JIT 로 다른 설정으로 올렸다면 예산이 매 요청 과대해지고 스스로 낫지
                // 않는다. 여기가 그 사실을 아는 유일한 지점이라 재탐지를 건다(디바운스·비동기라
                // 이 요청을 더 늦추지 않는다). 폴백이 받아 준 경우에도 걸어야 한다 — 그때는 아무도
                // 창이 낡았다는 것을 눈치채지 못한 채 초과가 계속 반복된다.
                contextOverflowObserved(provider);
            } else if (isRequestTerminatedByServer(e)) {
                // 서버가 내려가면서 이 요청을 끊었다. 차단하면 서버가 올라온 뒤까지 그 차단이 남아
                // "재시작했는데도 계속 안 된다"가 된다 — isTimeoutLike 와 같은 이유로 통과시킨다.
                log.warn("Provider [{}] terminated the in-flight request (restart/model reload?) — "
                        + "NOT blocking circuit breaker; the server is usually back within seconds.",
                        provider.name());
            } else if (isVisionUnsupported(e)) {
                // Model lacks mmproj / image-input support — a request-shape limitation, not a
                // provider outage. Blocking here (like any other failure) would also stall
                // unrelated TEXT/LIGHT_TEXT tasks sharing this provider name until the block
                // expires. Remember it instead so future VISION/LIGHT_BOTH calls skip this
                // provider without even attempting the doomed call.
                visionUnsupportedProviders.add(provider.name());
                log.warn("Provider [{}] does not support image input (mmproj missing) — "
                        + "skipping image tasks for this provider, NOT blocking circuit breaker", provider.name());
            } else {
                int status = httpStatusOf(e);
                if (status == 429 || status == 402 || status == 503) {
                    // Spring AI 2.0 의 SDK 는 상태 코드와 헤더를 가진 예외를 그대로 올린다 — 스트리밍의 failOver 와 같은
                    // 오버로드 규칙(Retry-After 존중, 넘길 상대가 없으면 짧게만 차단)을 블로킹에도 적용한다.
                    blockForOverload(provider, taskType, roleOrder, tried, retryAfterOf(e));
                } else {
                    if (connectTimedOut) {
                        log.warn("[CONNECT-TIMEOUT] provider={} accepted no connection within app.llm.connect-timeout-seconds "
                                + "— the server is down or unreachable; blocking it and trying the next provider",
                                provider.name());
                    }
                    blockForFailure(provider, taskType, roleOrder, tried);
                }
            }
            log.warn("Provider [{}] threw {}: {}, trying next",
                    provider.name(), e.getClass().getSimpleName(), e.getMessage());
            try {
                return executeWithTracking(taskType, roleOrder, usageLabelPrefix, call, tried, gated);
            } catch (LlmProviderExhaustedException exhausted) {
                // 여기까지 왔다는 건 남은 프로바이더가 없다는 뜻이다. 그런데 이 체인에서 컨텍스트
                // 초과가 한 번이라도 있었다면 진짜 이유는 "프로바이더가 없다"가 아니라 "프롬프트가
                // 컨텍스트를 넘었다"이고, 그것이 사용자·운영자가 실제로 고칠 수 있는 유일한 것이다.
                // 안쪽 프레임이 이미 바꿔 던졌으면 그대로 흘려보낸다(가장 처음 넘친 프로바이더
                // 이름을 잃지 않기 위해).
                if (contextOverflow && !(exhausted instanceof LlmContextOverflowException)) {
                    throw new LlmContextOverflowException(provider.name(), e);
                }
                throw exhausted;
            }
        }
    }

    /**
     * 오버로드가 아닌 일반 실패(연결 거부·리셋·5xx 등)의 차단.
     *
     * <p>{@link #blockForOverload} 와 <b>같은 판단</b>을 한다 — 넘겨줄 상대가 있으면 차단이 곧
     * 우회이고, 없으면 차단은 전면 중단이다. 다른 점은 여기엔 존중해야 할 {@code Retry-After} 가
     * 없다는 것뿐이라 분기가 폴백 유무 하나로 단순해진다.
     *
     * <p>이 분기가 없던 동안 로컬 LLM 하나짜리 배포는 재시작 한 번에 30초를 통째로 잃었다.
     */
    private void blockForFailure(LlmProvider provider, TaskType taskType,
                                 List<ProviderRole> roleOrder, Set<String> tried) {
        if (findFirst(taskType, roleOrder, tried).isPresent()) {
            circuitBreaker.block(provider.name(), SHORT_BLOCK_SECONDS);
            return;
        }
        log.warn("[NO-FALLBACK] provider={} is the only viable provider for task={} — "
                + "blocking briefly ({}s) so a restart recovers immediately instead of after {}s",
                provider.name(), taskType, NO_FALLBACK_BLOCK_SECONDS, SHORT_BLOCK_SECONDS);
        circuitBreaker.block(provider.name(), NO_FALLBACK_BLOCK_SECONDS);
    }

    /**
     * For overload-type errors (429/402/503), a full circuit-breaker block is
     * only useful if there's a fallback provider to degrade to. When {@code provider} is the
     * only one currently viable for {@code taskType} (e.g. a lone LOCAL provider with no
     * NORMAL/PREMIUM configured — the common air-gapped/no-auth deployment), blocking it for
     * the full {@code circuit-breaker-minutes} just turns a transient capacity blip into a
     * multi-minute total outage for every subsequent request — worse than leaving it open, since
     * the concurrency gate already throttles how hard the app hammers it. An explicit
     * {@code Retry-After} header is still honored even with no fallback (authoritative operator
     * guidance from the provider itself, not a default we're second-guessing).
     */
    private void blockForOverload(LlmProvider provider, TaskType taskType, List<ProviderRole> roleOrder,
                                  Set<String> tried, String retryAfterHeader) {
        boolean hasFallback = findFirst(taskType, roleOrder, tried).isPresent();
        if (hasFallback || (retryAfterHeader != null && !retryAfterHeader.isBlank())) {
            circuitBreaker.block(provider.name(), retryAfterHeader);
        } else {
            log.warn("[NO-FALLBACK] provider={} is the only viable provider for task={} — "
                    + "blocking briefly ({}s) instead of the full circuit-breaker duration to avoid a total outage",
                    provider.name(), taskType, SHORT_BLOCK_SECONDS);
            circuitBreaker.block(provider.name(), SHORT_BLOCK_SECONDS);
        }
    }

    private static boolean isTimeoutLike(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof InterruptedException
                    || cur instanceof java.io.InterruptedIOException
                    || cur instanceof java.net.SocketTimeoutException
                    || cur instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * TCP 연결을 맺지 못한 채 연결 타임아웃({@code app.llm.connect-timeout-seconds}, 기본 10초)이 지났다 — 호스트가 꺼졌거나
     * 네트워크가 끊겼거나 방화벽이 패킷을 버리는 것이다. 즉 서버가 <b>떠 있지 않다</b>.
     *
     * <p>{@link #isTimeoutLike} 의 한 갈래이지만 <b>결론이 반대</b>다. 읽기 타임아웃은 "연결은 됐고 서버는 일하는 중인데
     * 클라이언트가 먼저 끊었다"라 차단하면 멀쩡한 서버를 막는다. 연결 타임아웃은 응답을 기다리다 끊은 것이 아니라 서버에 닿지도
     * 못한 것이라, 이것까지 "서버는 멀쩡하다"로 읽으면 {@code LOCAL_LLM_URL_2} 가 살아 있어도 죽은 {@code LOCAL_LLM_URL}
     * 로 매 요청이 가서 같은 오류로 끝난다(차단되지 않으니 다음 요청도 그쪽이다).
     *
     * <p>둘 다 {@code SocketTimeoutException} 이라 클래스로는 못 가르고 <b>메시지</b>로 가른다(JDK: {@code "Connect timed out"}
     * ↔ {@code "Read timed out"}). 다른 HTTP 클라이언트는 전용 타입이 있다 — JDK HttpClient 의
     * {@code HttpConnectTimeoutException}, Netty·Apache 의 {@code ConnectTimeoutException}(클래스 이름 끝으로 알아본다).
     * 판정은 {@code LlmFailureClassificationTest} 가 고정한다.
     */
    static boolean isConnectTimeout(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur.getClass().getName().endsWith("ConnectTimeoutException")) return true;
            if (cur instanceof java.net.SocketTimeoutException) {
                String msg = cur.getMessage();
                if (msg != null && msg.toLowerCase(Locale.ROOT).contains("connect")) return true;
            }
        }
        return false;
    }

    /**
     * 서버에 <b>닿지 못했다</b>(또는 응답을 시작하기 전에 연결이 끊겼다) — 연결 거부·DNS 실패·경로 없음·연결 타임아웃, OkHttp 의
     * 응답 전 연결 끊김({@code isPrematureClose}). WebClient/Reactor Netty 의 같은 실패({@code WebClientRequestException},
     * {@code PrematureCloseException})도 알아보는데, OpenAI 경로는 더는 만들지 않는 잔재다. 스트리밍의 {@link #failOver} 가
     * "이 서버는 지금 안 된다"의 근거로 쓴다.
     *
     * <p>블로킹 경로는 이 판정이 필요 없다 — 거기서는 읽기 타임아웃과 중단만 빼고 모든 실패가 차단 대상이라 연결 계열이 그 안에
     * 이미 들어 있다. 스트리밍은 알 수 없는 예외까지 차단하면 안 돼서 근거가 되는 모양을 하나씩 세어야 한다.
     *
     * <p>라우터 밖의 두 자리도 같은 정의를 쓴다 — 임베딩 엔드포인트 전환({@code LoadBalancingEmbeddingModel})과 기동 검증의
     * 복제본 예외({@code LlmConfig.isOutage}). "닿지 못했다"의 정의가 자리마다 갈리면 한쪽에서만 전환되는 장애가 생긴다.
     */
    public static boolean isConnectionFailure(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof java.net.ConnectException
                    || cur instanceof java.net.UnknownHostException
                    || cur instanceof java.net.NoRouteToHostException
                    || cur instanceof java.net.PortUnreachableException
                    || cur instanceof WebClientRequestException
                    || cur.getClass().getName().endsWith("PrematureCloseException")
                    || isPrematureClose(cur)) {
                return true;
            }
        }
        return isConnectTimeout(t);
    }

    /**
     * OkHttp(Spring AI 2.0 의 SDK 가 쓰는 HTTP 클라이언트)가 응답이 시작되기 전에 연결이 끊겼을 때 던지는 모양.
     * 서버가 요청을 받다가 죽었거나 keep-alive 연결이 이미 닫혀 있던 경우다.
     * 첫 토큰이 나간 뒤의 끊김은 스트리밍 쪽 {@link #failOver} 가 따로 걸러 건드리지 않는다.
     */
    private static boolean isPrematureClose(Throwable cur) {
        if (!(cur instanceof java.io.IOException)) return false;
        String msg = cur.getMessage();
        if (msg == null) return false;
        String lowered = msg.toLowerCase(Locale.ROOT);
        return lowered.contains("unexpected end of stream") || lowered.contains("connection reset")
                || lowered.contains("stream was reset") || lowered.contains("connection closed");
    }

    /** 원인 사슬에서 처음 만나는 HTTP 오류 응답의 상태 코드 — SDK 예외와 RestClient(·잔재인 WebClient) 예외. 없으면 0. */
    private static int httpStatusOf(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof OpenAIServiceException o) return o.statusCode();
            if (cur instanceof WebClientResponseException w) return w.getStatusCode().value();
            if (cur instanceof RestClientResponseException r) return r.getStatusCode().value();
        }
        return 0;
    }

    /** 오류 응답의 {@code Retry-After} 헤더 값 — 없으면 {@code null}. */
    private static String retryAfterOf(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String value = null;
            if (cur instanceof OpenAIServiceException o) {
                value = o.headers().values("Retry-After").stream().findFirst().orElse(null);
            } else if (cur instanceof WebClientResponseException w) {
                value = w.getHeaders().getFirst("Retry-After");
            } else if (cur instanceof RestClientResponseException r && r.getResponseHeaders() != null) {
                value = r.getResponseHeaders().getFirst("Retry-After");
            }
            if (value != null) return value;
        }
        return null;
    }

    /**
     * 프롬프트가 서버의 컨텍스트 윈도우를 넘어 거절된 것인가.
     *
     * <p>{@link #isTimeoutLike}(클라이언트 측 중단) · {@link #isVisionUnsupported}(모델 성질)와 같은
     * 갈래의 세 번째 판정이다 — <b>프로바이더 장애가 아니어서 차단하면 안 되는</b> 실패. 다만 앞의
     * 둘과 성격이 하나 다르다: mmproj 부재는 그 프로바이더의 영구적 한계라 기억해 두고 이후 이미지
     * 작업을 건너뛰지만, 컨텍스트 초과는 <b>이 요청 하나의 크기</b> 문제라 기억할 것이 없다. 다음
     * 짧은 질문은 같은 프로바이더에서 그대로 처리돼야 한다.
     *
     * <p><b>공개인 이유</b>: 채팅 스트리밍 경로({@code AnswerService} → {@code AnswerStreamer})는 이 라우터를
     * 거치지 않고 {@code LlmProvider.rawModel()} 을 직접 호출하므로, 거기서
     * 올라오는 예외는 {@code LlmContextOverflowException} 으로 바뀌지 않은 <b>날것</b>이다. 축소
     * 재시도(§6.26-9)가 그 경로에서도 초과를 알아보려면 같은 판정이 필요한데, 마커 목록을 복사하면
     * 서버 문구가 추가될 때 한쪽만 고쳐진다.
     *
     * <p>서버마다 문구가 달라 메시지로 판정한다. 실제로 관측된 것은 LM Studio 의
     * {@code {"code":500,"message":"Context size has been exceeded."}} 인데, 이것이 HTTP 400 본문에
     * 실려 오고 SDK 의 {@code OpenAIServiceException} 으로 올라오므로 위 {@code catch
     * (HttpStatusCodeException)} 가 아니라 일반 {@code catch} 로 떨어진다 — 그래서 여기서 걸러야 한다.
     *
     * <p><b>{@code "too many tokens"} 류는 일부러 넣지 않았다</b> — 레이트리밋 응답
     * ("Too many tokens per minute")과 문구가 겹쳐, 진짜 429 를 컨텍스트 초과로 잘못 읽으면
     * {@code blockForOverload()} 의 Retry-After 처리를 건너뛰게 된다.
     *
     * <p><b>메시지가 아니라 서버가 한 말({@link LlmErrorText})을 본다.</b> 마커는 메시지에 다 실리지 않고 응답 본문에만 있을 수
     * 있다 — llama.cpp 는 스트리밍 요청의 초과도 일반 HTTP 400 본문으로 돌려준다(2026-10-02, {@code LlmErrorText} 참고).
     */
    public static boolean isContextOverflow(Throwable t) {
        String text = LlmErrorText.of(t).toLowerCase(java.util.Locale.ROOT);
        for (String marker : CONTEXT_OVERFLOW_MARKERS) {
            if (text.contains(marker)) return true;
        }
        return false;
    }

    /** 소문자 부분 일치. 서버별 문구 — LM Studio · OpenAI · llama.cpp · Anthropic 순. */
    private static final List<String> CONTEXT_OVERFLOW_MARKERS = List.of(
            "context size has been exceeded",
            "context_length_exceeded",
            "maximum context length",
            "exceeds the available context",
            "exceed context size",
            "prompt is too long"
    );

    /**
     * 서버가 <b>처리 중이던 요청을 끊었다</b> — 재시작·모델 리로드·수동 취소. 차단하면 안 되는
     * 네 번째 실패 갈래다.
     *
     * <p><b>{@link #isTimeoutLike} 의 거울상</b>이라고 보면 된다. 그쪽은 클라이언트가 끊은 경우이고
     * 이쪽은 서버가 끊은 경우인데, "프로바이더가 아픈 것이 아니다"라는 결론은 같다. 실제로 관측된
     * 것은 로컬 LLM 을 재시작했을 때 진행 중이던 응답에 돌아온
     * {@code 400 - {"error":"terminated"}} 이고, 서버는 그 몇 초 뒤 멀쩡히 살아난다.
     *
     * <p><b>차단이 왜 해로운가.</b> 이 실패는 서버가 <b>내려가는 순간</b>에만 나오는데, 30초 차단은
     * 서버가 <b>이미 올라온 뒤</b>까지 이어진다. 그동안 들어온 요청은 프로바이더에 닿지도 못하고
     * {@code "All providers exhausted"} 로 죽어, 운영자에게는 "재시작했는데도 계속 안 된다"로 보인다
     * (실측: 차단 1회에 그 창 안의 재시도 3번이 전부 그렇게 실패했다). 게다가 그 메시지는 원인을
     * 가린다 — 프로바이더가 고갈된 것이 아니라 하나가 한 번 끊긴 것이다.
     *
     * <p>{@link #isContextOverflow} 와 마찬가지로 <b>기억하지 않는다</b>: 서버 수명주기의 한순간이지
     * 그 프로바이더의 성질이 아니다.
     *
     * <p>판정을 메시지로 하는 이유도 같다 — 이 응답 역시 HTTP 400 본문에 실려
     * SDK 의 {@code OpenAIServiceException} 으로 올라오므로 {@code catch (HttpStatusCodeException)} 에
     * 걸리지 않는다. 마커를 {@code "terminated"} 한 단어가 아니라 JSON 조각으로 둔 것은 그 단어가
     * 다른 오류 문구에도 흔히 들어가기 때문이다(예: "connection terminated by peer" — 그건 진짜
     * 네트워크 장애라 차단하는 편이 맞다).
     */
    static boolean isRequestTerminatedByServer(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lowered = msg.toLowerCase();
                for (String marker : REQUEST_TERMINATED_MARKERS) {
                    if (lowered.contains(marker)) return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 소문자 부분 일치. 서버가 진행 중인 요청을 끊었을 때의 응답 본문 조각. */
    private static final List<String> REQUEST_TERMINATED_MARKERS = List.of(
            "\"error\":\"terminated\"",
            "\"error\": \"terminated\"",
            // Spring AI 2.0 의 SDK 는 {"error":"terminated"} 의 error 값만 꺼내 메시지를 "400: \"terminated\"" 로 만든다.
            ": \"terminated\""
    );

    /** package-private — {@code isContextOverflow}/{@code isRequestTerminatedByServer} 와 같은 이유로
     *  테스트가 마커를 직접 고정한다({@code LlmFailureClassificationTest}). */
    static boolean isVisionUnsupported(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lowered = msg.toLowerCase();
                if (lowered.contains("image input is not supported") || lowered.contains("mmproj")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private LlmResult executeSingleTracked(LlmProvider provider, TaskType taskType, String usageLabelPrefix,
                                        Function<ChatModel, ChatResponse> call, boolean gated) {
        log.debug("[LLM →] provider={} task={} endpoint={}/chat/completions model={}", provider.name(), taskType, provider.baseUrl(), provider.model());
        long t0 = System.currentTimeMillis();
        ChatResponse response;
        if (gated) {
            try (Permit permit = acquirePermit(provider)) {
                response = call.apply(provider.chatModel());
            }
        } else {
            // Ungated (indexing/background) calls never touch the per-provider Semaphore above, so
            // they'd otherwise be invisible to the header's LLM concurrency indicator — see
            // BackgroundLlmConcurrencyTracker.
            backgroundConcurrencyTracker.increment();
            try {
                response = call.apply(provider.chatModel());
            } finally {
                backgroundConcurrencyTracker.decrement();
            }
        }
        long elapsed = System.currentTimeMillis() - t0;
        circuitBreaker.recordSuccess(provider.name());
        var usage = response.getMetadata().getUsage();
        int in  = (usage != null && usage.getPromptTokens()     != null) ? usage.getPromptTokens()     : 0;
        int out = (usage != null && usage.getCompletionTokens() != null) ? usage.getCompletionTokens() : 0;
        String usageKey = usageLabelPrefix != null ? usageLabelPrefix + provider.name() : provider.name();
        try {
            usageRepo.record(usageKey, in, out);
        } catch (Exception e) {
            // The LLM call above already succeeded — a usage-table write failure (e.g. SQLITE_FULL)
            // must not be mistaken by the caller's catch(Exception) for a provider failure, which
            // would discard this response, trip the circuit breaker, and cascade into
            // "all providers exhausted" for unrelated concurrent calls sharing this provider.
            log.warn("[USAGE] Failed to record usage for provider={}: {}", provider.name(), e.getMessage());
        }
        String text = response.getResult().getOutput().getText();
        if (log.isDebugEnabled()) {
            String preview = (text != null && text.length() > 80) ? text.substring(0, 80) + "…" : text;
            log.debug("[LLM ←] provider={} task={} in={} out={} {}ms | {}",
                    provider.name(), taskType, in, out, elapsed, preview);
        }
        return new LlmResult(text, in, out);
    }
}
