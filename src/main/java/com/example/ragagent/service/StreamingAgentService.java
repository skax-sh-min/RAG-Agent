package com.example.ragagent.service;

import com.example.ragagent.security.PromptInjectionGuard;
import com.example.ragagent.agent.AgentGraph;
import com.example.ragagent.agent.AgentState;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.LlmBackpressureException;
import com.example.ragagent.exception.LlmContextOverflowException;
import com.example.ragagent.exception.AsyncExceptions;
import com.example.ragagent.exception.LlmProviderExhaustedException;
import com.example.ragagent.llm.InFlightBlockingCalls;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.model.ResponseMode;
import com.example.ragagent.model.ChatForm;
import com.example.ragagent.model.TagUtils;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.tool.ToolPlanService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;

import java.util.Locale;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * SSE streaming pipeline orchestrator.
 * Mirrors AgentService.chat() setup but drives AgentGraph.runStreaming()
 * and forwards node/token/sources events to a SseEmitter.
 */
@Service
public class StreamingAgentService {

    private static final Logger log = LoggerFactory.getLogger(StreamingAgentService.class);

    // 단일 스레드로 충분하다 — 여기 얹히는 태스크는 둘 다 순수 계산이다. 하트비트는
    // SseHeartbeat 가 실제 쓰기를 가상 스레드로 넘기고(스케줄러 스레드는 깨우기만 한다),
    // 유휴 워치독은 나노시간 비교와 interrupt 뿐이라 I/O 가 없다. 이 성질이 깨지는 태스크를
    // 여기에 새로 얹으면 느린 클라이언트 하나가 이 배포의 모든 대화를 밀리게 만든다.
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    private final AgentGraph agentGraph;
    private final MemoryService memoryService;
    private final ClassifierService classifierService;
    private final ThreadMetaService threadMetaService;
    private final ObjectMapper objectMapper;
    private final MessageSource messageSource;
    private final ConversationSummarizerService summarizerService;
    private final AppProperties props;
    private final ChatImageAnalysisSkipRegistry imageSkipRegistry;
    private final QuestionReuseService questionReuseService;
    /** 턴 저장 절차 — 블로킹·스트리밍 두 진입점이 공유한다(TurnPersistence). */
    private final TurnPersistence turnPersistence;
    /** §10.12 — 짧은 후속 질문의 독립화. null 이면 이 단계 없이 원문으로 검색한다(테스트 편의). */
    private final QuestionCondenser questionCondenser;

    /**
     * Clock backing the idle watchdog (below). Production passes {@code System::nanoTime}; tests
     * substitute a hand-advanced source so the watchdog's verdict depends only on simulated
     * progress, not on how much wall-clock time the JVM actually spent — under a parallel test
     * suite a CPU stall would otherwise look exactly like an idle pipeline.
     */
    private final LongSupplier nanoTimeSource;

    // Required now that the class has two constructors — Spring's "single public constructor"
    // auto-detection only fires when exactly one is visible; with two, autowiring needs an
    // explicit @Autowired on the one Spring should call, or bean creation fails at startup
    // (NoSuchMethodException: <init>() — Spring falls back to looking for a no-arg constructor).
    @Autowired
    public StreamingAgentService(AgentGraph agentGraph,
                                 MemoryService memoryService,
                                 ClassifierService classifierService,
                                 ThreadMetaService threadMetaService,
                                 ObjectMapper objectMapper,
                                 MessageSource messageSource,
                                 ConversationSummarizerService summarizerService,
                                 AppProperties props,
                                 ChatImageAnalysisSkipRegistry imageSkipRegistry,
                                 QuestionReuseService questionReuseService,
                                 QuestionCondenser questionCondenser,
                                 PostAnswerService postAnswerService) {
        this(agentGraph, memoryService, classifierService, threadMetaService, objectMapper,
                messageSource, summarizerService, props, imageSkipRegistry, questionReuseService,
                questionCondenser, postAnswerService, System::nanoTime);
    }

    // Backward-compatible constructor for tests that care about neither question reuse nor
    // §10.12 condensing (both degrade to "not wired" — the turn simply searches the raw question).
    public StreamingAgentService(AgentGraph agentGraph,
                                 MemoryService memoryService,
                                 ClassifierService classifierService,
                                 ThreadMetaService threadMetaService,
                                 ObjectMapper objectMapper,
                                 MessageSource messageSource,
                                 ConversationSummarizerService summarizerService,
                                 AppProperties props,
                                 ChatImageAnalysisSkipRegistry imageSkipRegistry,
                                 LongSupplier nanoTimeSource) {
        this(agentGraph, memoryService, classifierService, threadMetaService, objectMapper,
                messageSource, summarizerService, props, imageSkipRegistry, null, null, null, nanoTimeSource);
    }

    /** Test seam — see {@link #nanoTimeSource}. */
    StreamingAgentService(AgentGraph agentGraph,
                          MemoryService memoryService,
                          ClassifierService classifierService,
                          ThreadMetaService threadMetaService,
                          ObjectMapper objectMapper,
                          MessageSource messageSource,
                          ConversationSummarizerService summarizerService,
                          AppProperties props,
                          ChatImageAnalysisSkipRegistry imageSkipRegistry,
                          QuestionReuseService questionReuseService,
                          QuestionCondenser questionCondenser,
                          PostAnswerService postAnswerService,
                          LongSupplier nanoTimeSource) {
        this.agentGraph = agentGraph;
        this.memoryService = memoryService;
        this.classifierService = classifierService;
        this.threadMetaService = threadMetaService;
        this.objectMapper = objectMapper;
        this.messageSource = messageSource;
        this.summarizerService = summarizerService;
        this.props = props;
        this.imageSkipRegistry = imageSkipRegistry;
        this.questionReuseService = questionReuseService;
        // 블로킹 경로(AgentService)와 공유하는 턴 저장 절차. 이미 가진 협력자들 위의 절차라
        // 빈으로 만들지 않는다 — 그러면 이 클래스의 하위호환 생성자 전부가 함께 흔들린다.
        this.turnPersistence = new TurnPersistence(memoryService, summarizerService,
                questionReuseService, postAnswerService);
        this.questionCondenser = questionCondenser;
        this.nanoTimeSource = nanoTimeSource;
    }

    /**
     * Runs the full agent pipeline in a Virtual Thread.
     * Caller should already have called threadMetaService.getOrCreate() before this.
     */
    private static final DateTimeFormatter DB_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    /**
     * 질문 길이 한도(설정 상한 + 이 모델의 창). 생성자가 아니라 세터로 받는다 — 이 클래스는 테스트용 생성자를 여럿 들고 있어 생성자에
     * 더하면 전부 흔들리고, 빈이 없는 자리(단위 테스트)는 {@link PromptInjectionGuard#validateChat} 의 기본 상한으로 떨어진다.
     */
    private QuestionLimit questionLimit;

    /** 문서 검색이 설정됐는가 — 없으면(단위 테스트) 검사하지 않는다. 생성자가 여럿이라 세터 주입. */
    private com.example.ragagent.readiness.FeatureReadinessService readiness;

    @Autowired(required = false)
    public void setReadiness(com.example.ragagent.readiness.FeatureReadinessService readiness) {
        this.readiness = readiness;
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    /** §6.33 3단계 — Tool 선택(블로킹 경로와 같다). null 이면 이 단계 없이 늘 하던 대로다. */
    private ToolPlanService toolPlanService;

    @Autowired(required = false)
    public void setToolPlanService(ToolPlanService toolPlanService) {
        this.toolPlanService = toolPlanService;
    }

    @Autowired(required = false)
    public void setQuestionLimit(QuestionLimit questionLimit) {
        this.questionLimit = questionLimit;
    }

    public void run(String userId, ChatForm form, SseEmitter emitter) {
        run(userId, false, Locale.KOREAN, form, emitter);
    }

    /**
     * @param admin 요청 스레드({@code ChatController})에서 구한 관리자 여부 — 이 메서드는 SSE 워커에서 돌아 {@code SecurityContext} 가 없으므로 인자로 받는다.
     *              Tool 선택의 선택지(유지보수)와 실행 권한이 이 값을 읽는다
     * @param locale 보는 사람의 언어 — 같은 까닭으로 요청 스레드의 것을 받는다. 워커에서 {@code LocaleContextHolder} 를 읽으면 화면의
     *              언어가 아니라 서버 컴퓨터의 언어가 나온다
     */
    public void run(String userId, boolean admin, Locale locale, ChatForm form, SseEmitter emitter) {
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.CHAT)) {
            runTurn(userId, admin, locale, form, emitter);
        }
    }

    private void runTurn(String userId, boolean admin, Locale locale, ChatForm form, SseEmitter emitter) {
        // 공개 채팅 진입점의 첫 호출(AgentService.chat() 과 같은 규칙). 이 경로에만 빠져 있던 동안 화면의 질문은
        // 길이 제한(2,000자) 없이 들어갔다 — 17,500자 질문이 답변·검증 프롬프트를 창에 맞추느라 문서를 덜어냈다.
        try {
            if (questionLimit != null) questionLimit.validate(form, true);
            else PromptInjectionGuard.validateChat(form.question());
        } catch (IllegalArgumentException e) {
            trySendError(emitter, e.getMessage());
            emitter.complete();
            return;
        }
        if (!Boolean.TRUE.equals(form.directMode()) && readiness != null) {
            // 문서 검색이 설정되지 않았으면 Direct 로 몰래 바꾸지 않고 거절한다(FIRST_RUN_SETUP_DESIGN §6.4).
            try {
                readiness.requireDocumentSearch();
            } catch (com.example.ragagent.exception.FeatureNotConfiguredException e) {
                log.info("RAG turn refused — {}", e.getMessage());
                trySendError(emitter, messageSource.getMessage(e.requirement().messageKey(), null, e.getMessage(), locale));
                emitter.complete();
                return;
            }
        }
        long startNs = System.nanoTime();
        String askedAt = DB_FMT.format(Instant.now());
        SseGraphListener listener = null;
        // run() executes as the body of the worker virtual thread (see ChatController),
        // so this IS the thread to interrupt when the pipeline goes idle too long.
        Thread worker = Thread.currentThread();
        AtomicLong lastActivityNanos = new AtomicLong(nanoTimeSource.getAsLong());
        String traceId = org.slf4j.MDC.get(InFlightBlockingCalls.TRACE_ID_KEY);   // 워치독(스케줄러 스레드)이 이 턴의 블로킹 호출을 묻는 키
        long idleTimeoutMs = props.sseIdleTimeoutMs();   // 핫 설정 — 턴 도중에 바뀌어도 이 턴은 시작할 때의 값으로 끝까지 간다
        long idleTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs);
        String imageSkipToken = java.util.UUID.randomUUID().toString();
        imageSkipRegistry.begin(userId, imageSkipToken);

        ScheduledFuture<?> heartbeat = heartbeatScheduler.scheduleAtFixedRate(
                new SseHeartbeat(() -> emitter.send(SseEmitter.event().comment("heartbeat"))),
                15, 15, TimeUnit.SECONDS);
        // Idle watchdog: aborts only when the graph makes NO forward progress (no node
        // transition, token, thinking delta, or sources-ready event) for sseIdleTimeoutMs — a slow-but-actively-
        // generating local LLM response is never cut off, including one that is still thinking before its first
        // token (§6.29 — onThinking). SseEmitter's own timeout
        // (props.sseTimeoutMs(), see ChatController) stays as a generous absolute backstop.
        // Check interval scales with the configured idle timeout (~6 checks per window) so a
        // shorter-than-default idle timeout is still detected promptly.
        long checkIntervalMs = Math.max(100, idleTimeoutMs / 6);
        ScheduledFuture<?> idleWatchdog = heartbeatScheduler.scheduleWithFixedDelay(() -> {
            // §6.29 열린 항목 e — 분류·확장·검증은 이벤트 없이 도는 블로킹 호출이다. 응답을 기다리는 중이면 활동으로 본다
            // (진짜 멈춘 호출은 HTTP 읽기 타임아웃이 끊어 호출이 끝나고, 그 순간부터 유휴 시계가 다시 흐른다).
            if (InFlightBlockingCalls.active(traceId)) {
                lastActivityNanos.set(nanoTimeSource.getAsLong());
                return;
            }
            long idleNanos = nanoTimeSource.getAsLong() - lastActivityNanos.get();
            if (idleNanos > idleTimeoutNanos) {
                log.warn("[TIMEOUT:SSE_IDLE] thread={} idleMs={} (app.sse-idle-timeout-seconds={}s)",
                        form.threadId(), TimeUnit.NANOSECONDS.toMillis(idleNanos), idleTimeoutMs / 1000);
                worker.interrupt();
            }
        }, checkIntervalMs, checkIntervalMs, TimeUnit.MILLISECONDS);
        try {
            AgentState initial;
            RoutingMode rm = parseRoutingMode(form.routingMode());

            if (form.isDirectMode()) {
                // directMode: classifier 생략, history만 로드
                String history = resolveHistory(userId, form.threadId(), form.version(), true,
                        form.responseModeOrDefault(), rm, form.question());
                initial = AgentState.of(form.question(), form.version(), form.threadId(),
                        userId, history, rm, true, locale);
            } else {
                // 일반 RAG 모드: history 로드 + (독립화 →) 분류 병렬 실행
                // 두 가지를 같이 건다: (1) MdcPropagation — future 들이 워커의 traceId 를 잇는다;
                // (2) CompletionException 풀기 — join() 이 감싼 소진 예외가 아래 전용 catch 에 잡히게.
                try {
                    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                        Executor exec = MdcPropagation.propagating(pool);
                        CompletableFuture<String> historyF = CompletableFuture.supplyAsync(
                                () -> resolveHistory(userId, form.threadId(), form.version(), false,
                                        form.responseModeOrDefault(), rm, form.question()), exec);
                        // §6.30 칸 4 — 블로킹 경로(AgentService.chat)와 같다.
                        CompletableFuture<String> digestF = CompletableFuture.supplyAsync(
                                () -> memoryService.lastDirectAnswerDigest(userId, form.threadId(), form.version()), exec);
                        // §10.12 — 블로킹 경로(AgentService.chat)와 같은 규칙이다. 게이트가 닫혀 있으면
                        // 이미 완료된 future 라 분류가 즉시 출발하고, 짧은 후속 질문에서만 분류가
                        // 독립화를 기다린다.
                        CompletableFuture<QuestionCondenser.Condensed> condensedF =
                                condenseAsync(userId, form.threadId(), form.version(), form.question(), locale, exec);
                        CompletableFuture<String> typeF = condensedF.thenApplyAsync(
                                c -> classifierService.classifyOnly(
                                        c == null ? form.question() : c.searchQuestion(), locale), exec);

                        // §6.33 3단계 — Tool 선택(블로킹 경로와 같다).
                        CompletableFuture<ToolPlanService.Planned> planF = condensedF.thenApplyAsync(
                                c -> toolPlanService == null ? ToolPlanService.Planned.none()
                                        : toolPlanService.planFor(false, form.responseModeOrDefault(),
                                                c == null ? form.question() : c.searchQuestion(), userId, admin,
                                                form.threadId(), locale), exec);

                        QuestionCondenser.Condensed condensed = condensedF.join();
                        AgentState.Builder builder =
                                AgentState.of(form.question(), form.version(), form.threadId(),
                                                userId, historyF.join(), rm, false, locale)
                                        .toBuilder().questionType(typeF.join()).lastAnswerDigest(digestF.join());
                        if (condensed != null) {
                            builder.searchQuestion(condensed.searchQuestion())
                                   .searchKeywords(condensed.searchKeywords())
                                   .accumulateTokens(condensed.inputTokens(), condensed.outputTokens());
                        }
                        ToolPlanService.Planned planned = planF.join();
                        builder.toolPlan(planned.plan());
                        if (planned.called()) builder.accumulateTokens(planned.inputTokens(), planned.outputTokens());
                        initial = builder.build();
                    }
                } catch (CompletionException e) {
                    throw AsyncExceptions.unwrap(e);
                }
            }
            // carry the selected search-scope tags + response mode into the graph state.
            // §6.31 이력 제외도 — 블로킹 경로(AgentService.chat)와 같다.
            initial = initial.toBuilder()
                    .selectedTags(form.selectedTags())
                    .responseMode(form.responseModeOrDefault())
                    .excludeHistory(form.excludesHistory())
                    .callerAdmin(admin)
                    .build();

            listener = new SseGraphListener(emitter, lastActivityNanos, imageSkipToken);
            AgentState result = agentGraph.runStreaming(initial, listener);

            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

            Long turnId = turnPersistence.save(new TurnPersistence.Turn(
                    userId, form.threadId(), form.question(), form.selectedTags(),
                    form.isDirectMode(), locale, askedAt, elapsedMs), result);

            sendEvent(emitter, "done",
                    buildDonePayload(result, elapsedMs, turnId, listener.getAccumulatedAnswer()));
            emitter.complete();

            threadMetaService.generateTitleAsync(userId, form.threadId(), form.version(), form.question());

        } catch (LlmContextOverflowException e) {
            // 하위 타입이라 반드시 소진 catch 보다 앞에 와야 한다(자바 규칙이자 이 구분의 전부다).
            log.warn("LLM context window exceeded: {}", e.getMessage());
            String msg = messageSource.getMessage("error.llm.context-overflow", null,
                    "질문에 필요한 문서가 LLM이 한 번에 처리할 수 있는 크기를 넘었습니다.",
                    locale);
            trySendError(emitter, msg);
            emitter.complete();
        } catch (LlmProviderExhaustedException e) {
            log.warn("LLM providers exhausted: {}", e.getMessage());
            trySendError(emitter, LlmOutageMessages.resolve(messageSource, e, locale));
            emitter.complete();
        } catch (LlmBackpressureException e) {
            // Provider is healthy but momentarily at capacity — not an error, just backpressure.
            log.warn("LLM backpressure: {}", e.getMessage());
            String msg = messageSource.getMessage("error.llm.backpressure", null,
                    "현재 요청이 몰려 있습니다. 잠시 후 다시 시도해 주세요.", locale);
            trySendError(emitter, msg);
            emitter.complete();
        } catch (Exception e) {
            // interrupt signals client disconnect / SSE timeout — not an error
            boolean interrupted = e instanceof InterruptedException
                    || e.getCause() instanceof InterruptedException
                    || Thread.currentThread().isInterrupted();
            if (interrupted) {
                log.debug("SSE worker cancelled (timeout/disconnect) thread={} causeType={} causeMsg={}",
                        form.threadId(), e.getClass().getSimpleName(), e.getMessage());
                Thread.currentThread().interrupt();
            } else {
                log.error("SSE streaming error", e);
            }
            // persist whatever answer was streamed so subsequent turns have context
            if (listener != null) {
                String partial = listener.partialAnswer();
                if (!partial.isBlank()) {
                    try {
                        long partialId = memoryService.addTurn(userId, form.threadId(), form.question(),
                                partial + "\n[오류로 중단됨]",
                                askedAt, 0, 0, 0, null, 0, form.responseModeOrDefault().name(),
                            TagUtils.toMetaValue(form.selectedTags()), form.isDirectMode());
                        memoryService.saveDocVersion(partialId, form.version());
                        if (form.excludesHistory()) memoryService.markHistoryExcluded(partialId);
                        log.debug("partial answer persisted ({} chars) thread={}",
                                partial.length(), form.threadId());
                    } catch (Exception persistEx) {
                        log.warn("Failed to persist partial answer on streaming error", persistEx);
                    }
                }
            }
            trySendError(emitter, e.getMessage());
            emitter.completeWithError(e);
        } finally {
            heartbeat.cancel(false);
            idleWatchdog.cancel(false);
            imageSkipRegistry.end(imageSkipToken);
        }
    }

    // ── SseGraphListener ─────────────────────────────────────────────────────

    /**
     * "생각 중" 표시를 다시 보내는 간격. 생각 델타는 토큰마다 오므로 그대로 보내면 생각 토큰 수만큼 SSE 이벤트가
     * 나간다 — 경과 초를 보여 주는 데는 초당 한 번이면 된다.
     */
    private static final long THINKING_STAGE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private class SseGraphListener implements GraphListener {

        private final SseEmitter emitter;
        private final AtomicLong lastActivityNanos;
        private final StringBuilder accumulated = new StringBuilder();
        /** 재시도·업그레이드에 밀려난 직전 답변 — 새 시도가 글자를 내기 전에 끊기면 이것이 남길 답변이다. */
        private String superseded = "";
        private boolean waitingFirstAnswerToken;
        /**
         * 지금 생각 중인가 — 답 토큰·단계 전환이 끝낸다. 시각에 음수 같은 표지값을 쓰지 않는 이유는
         * {@code System.nanoTime()} 이 음수일 수 있어서다(원점이 임의다).
         */
        private boolean thinking;
        private long thinkingSinceNanos;
        private long thinkingStageSentNanos;

        private final String imageSkipToken;

        SseGraphListener(SseEmitter emitter, AtomicLong lastActivityNanos, String imageSkipToken) {
            this.emitter = emitter;
            this.lastActivityNanos = lastActivityNanos;
            this.imageSkipToken = imageSkipToken;
        }

        @Override
        public String imageSkipToken() { return imageSkipToken; }

        /** 화면에 지금 보이는 답변 — 최종본과 다르면 {@code done} 이 최종본을 싣는다. */
        String getAccumulatedAnswer() { return accumulated.toString(); }

        /** 중간에 끊겼을 때 대화에 남길 답변. */
        String partialAnswer() { return accumulated.toString().isBlank() ? superseded : accumulated.toString(); }

        private void supersede() {
            if (!accumulated.toString().isBlank()) superseded = accumulated.toString();
            accumulated.setLength(0);
        }

        @Override
        public void onNodeEnter(String nodeName) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            thinking = false;
            waitingFirstAnswerToken = "answer".equals(nodeName);
            Map<String, String> payload = Map.of("id", nodeName, "text", stageText(nodeName));
            sendEvent(emitter, "stage", payload);
        }

        @Override
        public void onToken(String text) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            thinking = false;
            if (waitingFirstAnswerToken) {
                waitingFirstAnswerToken = false;
                sendEvent(emitter, "stage", Map.of("id", "answer", "text", "답변 생성 중..."));
            }
            accumulated.append(text);
            Map<String, Object> payload = new HashMap<>();
            payload.put("text", text);
            sendEvent(emitter, "token", payload);
        }

        /**
         * §6.29 ⑤ — 생각 델타는 진행이다. 워치독 시계는 델타마다 되돌리고, 화면의 단계 표시는 처음 한 번과 그 뒤
         * {@link #THINKING_STAGE_INTERVAL_NANOS} 마다 경과 초로 갱신한다. 생각이 끝나고 첫 답 토큰이 오면 "답변 생성
         * 중..." 으로 되돌린다 — Direct 답변은 answer 노드가 없어 그 전환을 여기서 걸어 둔다.
         */
        @Override
        public void onThinking() {
            long now = nanoTimeSource.getAsLong();
            lastActivityNanos.set(now);
            if (!thinking) {
                thinking = true;
                thinkingSinceNanos = now;
            } else if (now - thinkingStageSentNanos < THINKING_STAGE_INTERVAL_NANOS) {
                return;
            }
            thinkingStageSentNanos = now;
            waitingFirstAnswerToken = true;
            long seconds = TimeUnit.NANOSECONDS.toSeconds(now - thinkingSinceNanos);
            sendEvent(emitter, "stage", Map.of("id", "thinking",
                    "text", seconds == 0 ? "모델이 생각하는 중..." : "모델이 생각하는 중... (" + seconds + "초)"));
        }

        @Override
        public void onSourcesReady(List<SourceRef> sources) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            sendEvent(emitter, "sources", sources);
        }

        @Override
        public void onImagesReady(List<String> imageRefs) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            if (!imageRefs.isEmpty()) sendEvent(emitter, "images", imageRefs);
        }

        @Override
        public void onImageAnalysisProgress(int done, int total) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            // Reuses the "stage" event (id="image_analysis", distinct from "retrieval") rather than
            // a dedicated event type — chat-stream.js's onStage() already renders whatever text the
            // server sends into the same stage badge, so no new client handler is needed. A distinct
            // id (not "retrieval") matters: onStage() clears the images/sources panels on id="retrieval"
            // re-entry (retry semantics), and this fires several times per turn.
            Map<String, String> payload = Map.of(
                    "id", "image_analysis",
                    "skipToken", imageSkipToken,
                    "text", "이미지 분석 중 (" + done + "/" + total + ")");
            sendEvent(emitter, "stage", payload);
        }

        @Override
        public void onSearchRetry(int attempt, int max) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            // image_analysis 와 같은 이유로 id 가 "retrieval" 이면 안 된다 — onStage() 가 그 id 에서 출처·이미지 패널을 비운다(재시도 의미).
            sendEvent(emitter, "stage", Map.of(
                    "id", "search_retry",
                    "text", "다른 표현으로 다시 찾는 중 (" + attempt + "/" + max + ")"));
        }

        @Override
        public void onUpgrade(String provider) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            thinking = false;
            Map<String, String> payload = Map.of(
                    "id", "upgrade",
                    "text", "고추론 재분석 중: " + provider);
            sendEvent(emitter, "stage", payload);
            supersede();    // 화면도 이 이벤트에서 본문을 비운다 — 같이 비워야 최종본과의 비교가 맞는다
        }

        @Override
        public void onVerifying() {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            thinking = false;
            sendEvent(emitter, "verifying", Map.of());
        }

        @Override
        public void onRetry(String reason, int retryCount, String detail) {
            lastActivityNanos.set(nanoTimeSource.getAsLong());
            thinking = false;
            Map<String, Object> payload = new HashMap<>();
            payload.put("reason", reason);
            payload.put("retryCount", retryCount);
            payload.put("detail", detail);
            payload.put("text", "이 답변이 검증 조건을 통과하지 못해, 검색 범위를 넓혀 다시 시도하고 있습니다… (재시도 "
                    + retryCount + ")");
            sendEvent(emitter, "retry", payload);
            // Superseded attempts are never persisted (only the final answer is), so drop the
            // accumulated buffer here — an error mid-retry then persists only the latest attempt.
            supersede();
        }

        private String stageText(String nodeId) {
            return switch (nodeId) {
                case "classifier" -> "질문 분류 중...";
                case "retrieval"  -> "관련 문서 검색 중...";
                case "tool"       -> "도구로 조회 중...";
                case "answer"     -> "답변 생각 중...";
                case "critic"     -> "답변 검증 중...";
                default           -> nodeId;
            };
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            String json = objectMapper.writeValueAsString(data);
            emitter.send(SseEmitter.event().name(name).data(json));
        } catch (JacksonException e) {
            log.warn("JSON serialization failed for SSE event '{}': {}", name, e.getMessage());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void trySendError(SseEmitter emitter, String message) {
        try {
            String json = objectMapper.writeValueAsString(
                    Map.of("message", message != null ? message : "서버 오류가 발생했습니다."));
            emitter.send(SseEmitter.event().name("error").data(json));
        } catch (Exception ignored) {}
    }

    /**
     * @param streamedAnswer 클라이언트가 token 이벤트로 이미 받아 화면에 그린 텍스트. 서버가 그
     *                       뒤에 답변을 손봤다면(요약 전용 가드, 20,000자 절단, PROGRESSIVE 재생성)
     *                       화면과 저장본이 갈라지므로 최종본을 함께 실어 보낸다 — §6.24 Step 1-d.
     */
    private Map<String, Object> buildDonePayload(AgentState result, long elapsedMs, Long turnId,
                                                 String streamedAnswer) {
        Map<String, Object> m = new HashMap<>();
        // 서버 후처리로 답변이 바뀌었을 때만 최종본을 싣는다. 예전에는 이 신호가 없어서 화면엔 긴
        // 답변이 남고 DB엔 잘린 답변이 저장됐고, 새로고침해야 비로소 달라진 것이 드러났다(그 사이
        // 사용자는 화면의 긴 답변을 보고 좋아요를 눌렀다). 같은 값이면 키 자체를 넣지 않아
        // 20,000자짜리 답변을 두 번 실어 보내는 일이 없다.
        String finalAnswer = result.answer();
        if (finalAnswer != null && !finalAnswer.equals(streamedAnswer)) {
            m.put("finalAnswer", finalAnswer);
        }
        m.put("usedProvider",      result.usedProvider());
        m.put("inputTokens",       result.totalInputTokens());
        m.put("outputTokens",      result.totalOutputTokens());
        m.put("llmCalls",          result.llmCallCount());
        m.put("elapsedMs",         elapsedMs);
        m.put("premiumUpgraded",   result.premiumUpgraded());
        m.put("questionType",      result.questionType());
        m.put("grounded",          result.grounded());
        // 재시도를 다 쓰고도 검증을 통과하지 못한 채 전달되는 답변이 있다 — 그 경우 미검증 배지만
        // 띄우고 이유를 감추면 사용자가 할 수 있는 게 없다. 통과했으면 null 이라 UI가 그냥 생략한다.
        m.put("evalReason",        result.evalReason());
        // 경로·주소·포트·환경변수 값 안내 — 검증 통과 여부와 무관하게 실릴 수 있다(통과한 답변에도
        // "이 경로는 본인 환경 기준으로 바꿔야 한다"는 안내가 필요하다).
        m.put("envNote",           result.envNote());
        // 축소 안내도 통과한 답변에 실린다(envNote 와 같은 규칙) — 판정이 아니라 안내다.
        m.put("budgetNote",        result.budgetNote());
        // §10.12 — 검색에 실제로 쓰인 질의가 원문과 다르면 알린다. 잘못된 재작성은 화면에
        // "엉뚱한 답변"으로만 보이므로, 이 값이 없으면 사용자가 원인을 짚을 수 없다. 진단값이라
        // 클라이언트가 ui.retrieval-metrics-enabled 가 켜진 경우에만 그린다.
        if (result.wasCondensed()) m.put("condensedQuestion", result.searchQuestion());
        // 통과 배지를 '검증됨'(초록)이 아니라 '생성'(파랑)으로 바꿔야 하는가 — 서버가 성질로
        // 계산해 내려준다(ResponseMode.generative()). 클라이언트가 모드 문자열을 비교하게 두면
        // 모드를 하나 더 붙일 때 JS 쪽 분기를 사람이 기억해서 찾아야 한다.
        m.put("generative",        result.responseMode().generative());
        // 이 턴에서 좋아요가 실제로 무언가를 열어 주는가. 좋아요의 값은 지식 제안 폼을 여는 것뿐인데
        // (§10.11) S 에서는 그 폼 자체를 열 수 없다 — 그래도 버튼을 살려 두면 피드백 값만 저장되고
        // 사용자는 기여했다고 믿는다. generative 와 같은 이유로 모드 문자열이 아니라 성질을 내려보낸다.
        m.put("proposable",         result.responseMode().allowsSubmission());
        // 스트리밍 클라이언트에는 메시지 번들이 없으므로 사유 문구까지 서버가 해석해 보낸다
        // (서버 템플릿 두 곳은 키를 직접 읽는다). 사유는 모드마다 다르다 — ResponseMode 참조.
        String blockedKey = result.responseMode().submissionBlockedMessageKey();
        if (blockedKey != null) {
            m.put("likeDisabledReason", messageSource.getMessage(blockedKey, null, result.locale()));
        }
        // 창의 검증이 지목한 '문서에 있는 것처럼 쓰였지만 발췌에 없는' 이름들. 재시도를 걸지 않는
        // 경고 전용 값이라 통과한 답변에도 실린다(envNote 와 같은 규칙). 창의 모드가 아니면 비어 있다.
        m.put("inventedSymbols",   result.inventedSymbols());
        // 2단계 응답 참여도 — 출처 배지는 RETRIEVAL 직후의 `sources` 이벤트로 이미 그려졌고, 참여도는
        // 답변이 끝나야 나오므로 여기서 chunkId 기준으로 사후 갱신한다(값이 없으면 키 자체가 빠져
        // 클라이언트가 아무것도 하지 않는다).
        Map<String, Double> shares = new LinkedHashMap<>();
        for (SourceRef s : result.sources()) {
            if (s.chunkId() != null && s.answerShare() != null) shares.put(s.chunkId(), s.answerShare());
        }
        if (!shares.isEmpty()) m.put("attribution", shares);
        // 답변이 쓴 절도 답변이 끝나야 안다 — 이름의 장 번호가 바뀌고, 원문 보기가 그 절로 간다.
        Map<String, Map<String, String>> sections = new LinkedHashMap<>();
        for (SourceRef s : result.sources()) {
            if (s.chunkId() != null && s.sectionTitles() != null) sections.put(s.chunkId(), Map.of("label", s.label(), "titles", s.sectionTitles()));
        }
        if (!sections.isEmpty()) m.put("sections", sections);
        // 컨텍스트 예산으로 프롬프트에서 빠진 출처 — 참여도와 같은 이유로 사후 갱신이다. 출처 배지는
        // RETRIEVAL 직후에 그려지는데 축소는 ANSWER 에서 일어나므로, 그 시점에는 알 수 없는 값이다.
        List<String> excluded = result.sources().stream()
                .filter(SourceRef::promptExcluded)
                .map(SourceRef::chunkId)
                .filter(java.util.Objects::nonNull)
                .toList();
        if (!excluded.isEmpty()) m.put("promptExcluded", excluded);
        m.put("refreshThreadList", true);
        m.put("turnId",            turnId);
        return m;
    }

    /**
     * §10.12 — 게이트가 닫혀 있으면 <b>LLM 을 부르지 않고</b> 이미 완료된 future 를 돌려준다
     * ({@code AgentService.condenseAsync} 와 같은 규칙). 값이 {@code null} 이면 재작성 없음이다.
     */
    private CompletableFuture<QuestionCondenser.Condensed> condenseAsync(
            String userId, String threadId, String version, String question, Locale locale,
            java.util.concurrent.Executor exec) {
        if (questionCondenser == null || !questionCondenser.needsPreparation(question)) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(
                () -> questionCondenser.prepare(userId, threadId, version, question, locale).orElse(null), exec);
    }

    /**
     * §6.10: use the precomputed summary + recent turns when available, else full raw history.
     *
     * <p>§10.13 — {@code AgentService.resolveHistory} 와 같은 규칙이되 {@code streaming=true} 다:
     * 스트리밍은 {@code maxTokens} 를 보내지 않으므로 출력 예약이 작고, 그만큼 이력에 줄 자리가 넓다.
     */
    private String resolveHistory(String userId, String threadId, String version, boolean askingDirect,
                                  ResponseMode mode, RoutingMode routingMode, String question) {
        int budget = memoryService.maxConversationChars(askingDirect, mode, routingMode, true, question);
        String precomputed = summarizerService.buildContext(userId, threadId, version, budget, askingDirect);
        return precomputed != null ? precomputed
                : memoryService.getHistory(userId, threadId, version, budget, askingDirect);
    }

    /**
     * 비었거나 모르는 값이면 {@code COST_FIRST} — 블로킹 경로의 {@code ChatRequest} 와 같은 기본값이다.
     * {@code null} 을 돌려주던 동안은 {@code AgentState.of()} 가 뒤늦게 기본값을 채워 RAG 턴은 멀쩡했지만,
     * 그 전에 도는 Direct 턴의 이력 예산({@code MemoryService.maxConversationChars})이 그 {@code null} 로
     * 사이트의 라우팅을 물어 NPE 로 턴이 실패했다(라우팅 모드 없이 보낸 요청 · 저장된 모드 값이 틀린 대화).
     */
    private static RoutingMode parseRoutingMode(String value) {
        if (value == null || value.isBlank()) return RoutingMode.COST_FIRST;
        try {
            return RoutingMode.valueOf(value);
        } catch (IllegalArgumentException e) {
            return RoutingMode.COST_FIRST;
        }
    }
}
