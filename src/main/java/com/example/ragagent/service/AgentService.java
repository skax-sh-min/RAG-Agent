package com.example.ragagent.service;

import com.example.ragagent.agent.AgentGraph;
import com.example.ragagent.exception.AsyncExceptions;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.agent.AgentState;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.model.ResponseMode;
import com.example.ragagent.model.ChatRequest;
import com.example.ragagent.model.ChatResponse;
import com.example.ragagent.security.PromptInjectionGuard;
import com.example.ragagent.tool.ToolPlanService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Entry point for the agent pipeline. Builds initial AgentState,
 * injects conversation history, runs the graph, and returns ChatResponse.
 *
 * <p>This is the blocking (REST) path; {@link StreamingAgentService} is the SSE twin.
 */
@Service
public class AgentService {

        private static final Logger log = LoggerFactory.getLogger(AgentService.class);

        private final AgentGraph agentGraph;
        private final MemoryService memoryService;
        private final ClassifierService classifierService;
        private final ConversationSummarizerService summarizerService;
        private final QuestionReuseService questionReuseService;
        /** 턴 저장 절차 — 블로킹·스트리밍 두 진입점이 공유한다(TurnPersistence). */
        private final TurnPersistence turnPersistence;
        /** §10.12 — 짧은 후속 질문의 독립화. null 이면 이 단계 없이 원문으로 검색한다(테스트 편의). */
        private final QuestionCondenser questionCondenser;

        @Autowired
        public AgentService(AgentGraph agentGraph, MemoryService memoryService,
                                                ClassifierService classifierService,
                                                ConversationSummarizerService summarizerService,
                                                QuestionReuseService questionReuseService,
                                                QuestionCondenser questionCondenser,
                                                PostAnswerService postAnswerService) {
                this.agentGraph = agentGraph;
                this.memoryService = memoryService;
                this.classifierService = classifierService;
                this.summarizerService = summarizerService;
                this.questionReuseService = questionReuseService;
                this.questionCondenser = questionCondenser;
                // 스트리밍 경로와 공유하는 턴 저장 절차. 이미 가진 협력자들 위의 절차라 빈으로
                // 만들지 않는다(TurnPersistence 클래스 주석 참고).
                this.turnPersistence = new TurnPersistence(memoryService, summarizerService,
                        questionReuseService, postAnswerService);
        }

        // Test/backward-compatible constructors — 답변 뒤 보강 없이(그 단계만 빠진다).
        public AgentService(AgentGraph agentGraph, MemoryService memoryService,
                                                ClassifierService classifierService,
                                                ConversationSummarizerService summarizerService,
                                                QuestionReuseService questionReuseService,
                                                QuestionCondenser questionCondenser) {
                this(agentGraph, memoryService, classifierService, summarizerService,
                        questionReuseService, questionCondenser, null);
        }

        public AgentService(AgentGraph agentGraph, MemoryService memoryService,
                                                ClassifierService classifierService,
                                                ConversationSummarizerService summarizerService,
                                                QuestionReuseService questionReuseService) {
                this(agentGraph, memoryService, classifierService, summarizerService,
                        questionReuseService, null);
        }

        public AgentService(AgentGraph agentGraph, MemoryService memoryService,
                                                ClassifierService classifierService,
                                                ConversationSummarizerService summarizerService) {
                this(agentGraph, memoryService, classifierService, summarizerService, null, null);
        }

    /**
     * 질문 길이 한도(설정 상한 + 이 모델의 창). 생성자가 아니라 세터로 받는다 — 이 클래스는 테스트용 생성자를 여럿 들고 있어 생성자에
     * 더하면 전부 흔들리고, 빈이 없는 자리(단위 테스트)는 {@link PromptInjectionGuard#validateChat} 의 기본 상한으로 떨어진다.
     */
    private QuestionLimit questionLimit;

    @Autowired(required = false)
    public void setQuestionLimit(QuestionLimit questionLimit) {
        this.questionLimit = questionLimit;
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    /** §6.33 3단계 — Tool 선택. 세터 주입인 이유는 {@link #setQuestionLimit} 와 같다. null 이면 이 단계 없이 늘 하던 대로다. */
    private ToolPlanService toolPlanService;

    private com.example.ragagent.readiness.FeatureReadinessService readiness;

    /** 문서 검색이 설정됐는가 — 없으면(단위 테스트) 검사하지 않는다. */
    @Autowired(required = false)
    public void setReadiness(com.example.ragagent.readiness.FeatureReadinessService readiness) {
        this.readiness = readiness;
    }

    @Autowired(required = false)
    public void setToolPlanService(ToolPlanService toolPlanService) {
        this.toolPlanService = toolPlanService;
    }

    public ChatResponse chat(ThreadContext ctx, ChatRequest raw) {
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.CHAT)) {
            return runTurn(ctx, raw);
        }
    }

    private ChatResponse runTurn(ThreadContext ctx, ChatRequest raw) {
        ChatRequest request = raw.withRoutingDefault(RoutingMode.COST_FIRST);   // 진입점(ChatController)은 이미 채워 온다
        if (questionLimit != null) {
            questionLimit.validate(request.question(), request.directMode(), request.routingMode(),
                    request.responseMode(), false);
        } else {
            PromptInjectionGuard.validateChat(request.question());
        }
        if (!request.directMode() && readiness != null) {
            readiness.requireDocumentSearch();   // 설정 없는 검색은 Direct 로 바꾸지 않고 거절(FIRST_RUN_SETUP_DESIGN §6.4)
        }
        String userId = ctx.userId();
        log.debug("[AgentService] chat start — directMode={} routingMode={} thread={} locale={}",
                request.directMode(), request.routingMode(), request.threadId(), ctx.locale().getLanguage());
        AgentState initial;
        if (request.directMode()) {
            String history = resolveHistory(userId, request.threadId(), request.version(), true,
                    request.responseMode(), request.routingMode(), request.question());
            initial = AgentState.of(request.question(), request.version(), request.threadId(),
                    userId, history, request.routingMode(), true, ctx.locale());
        } else {
            // StreamingAgentService.run() 과 같은 두 가지 — MDC 전파 + CompletionException 풀기.
            try {
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    Executor exec = MdcPropagation.propagating(pool);
                    CompletableFuture<String> historyF = CompletableFuture.supplyAsync(
                            () -> resolveHistory(userId, request.threadId(), request.version(), false,
                                    request.responseMode(), request.routingMode(), request.question()), exec);
                    // §6.30 칸 4 — 직전 Direct 답변의 요약. 이력 문자열에는 없어 따로 읽는다(RAG 턴만 — 사다리는 RAG 답변 전용).
                    CompletableFuture<String> digestF = CompletableFuture.supplyAsync(
                            () -> memoryService.lastDirectAnswerDigest(userId, request.threadId(), request.version()), exec);
                    // §10.12 — 짧은 후속 질문이면 먼저 독립화하고, 분류는 그 결과를 본다. 게이트가
                    // 순수해서(길이만 본다) 긴 질문에서는 이 future 가 이미 완료된 채로 만들어지므로
                    // 분류가 즉시 출발한다 — 오늘의 병렬성이 그대로다.
                    CompletableFuture<QuestionCondenser.Condensed> condensedF =
                            condenseAsync(userId, request.threadId(), request.version(), request.question(), ctx.locale(), exec);
                    CompletableFuture<String> typeF = condensedF.thenApplyAsync(
                            c -> classifierService.classifyOnly(
                                    c == null ? request.question() : c.searchQuestion(), ctx.locale()), exec);
                    // §6.33 3단계 — Tool 선택도 같은 사전 단계에서 분류와 병렬로(독립화된 질문을 본다). 꺼져 있거나 적용 대상이
                    // 아니면 LLM 을 부르지 않는다.
                    CompletableFuture<ToolPlanService.Planned> planF = condensedF.thenApplyAsync(
                            c -> toolPlanService == null ? ToolPlanService.Planned.none()
                                    : toolPlanService.planFor(false, request.responseMode(),
                                            c == null ? request.question() : c.searchQuestion(), userId, ctx.admin(),
                                            request.threadId(), ctx.locale()), exec);
                    QuestionCondenser.Condensed condensed = condensedF.join();
                    AgentState.Builder builder = AgentState.of(
                            request.question(),
                            request.version(),
                            request.threadId(),
                            userId,
                            historyF.join(),
                            request.routingMode(),
                            false, ctx.locale())
                        .toBuilder().questionType(typeF.join()).lastAnswerDigest(digestF.join());
                    if (condensed != null) {
                        // 그래프 바깥에서 일어난 호출이라 여기서 실어 준다 — 안 실으면 사용자가 보는
                        // LLM 호출 수·토큰이 실제보다 적게 나온다(classifyOnly 의 알려진 누락과 같은 함정).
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
        // §6.31 이력 제외도 — 이력은 그대로 불러 둔다: 분류기가 meta 로 판정하면 이 턴은 이력으로 답한다(AgentGraph 가 끈다).
        initial = initial.toBuilder()
                .selectedTags(request.selectedTags())
                .responseMode(request.responseMode())
                .excludeHistory(request.excludeHistory())
                .callerAdmin(ctx.admin())   // 요청 스레드에서 구한 관리자 여부 — Tool 선택의 선택지와 실행 권한이 읽는다
                .build();

        String askedAt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        long startNano = System.nanoTime();
        AgentState result = agentGraph.run(initial);
        long elapsedMs = (System.nanoTime() - startNano) / 1_000_000;
        double elapsedSeconds = elapsedMs / 1000.0;

        Long turnId = turnPersistence.save(new TurnPersistence.Turn(
                userId, request.threadId(), request.question(), request.selectedTags(),
                request.directMode(), ctx.locale(), askedAt, elapsedMs), result);

        return new ChatResponse(
                result.answer(),
                result.questionType(),
                result.sources(),
                result.imageRefs(),
                result.totalInputTokens(),
                result.totalOutputTokens(),
                result.llmCallCount(),
                elapsedSeconds,
                result.premiumUpgraded(),
                result.usedProvider(),
                turnId,
                result.grounded(),
                result.evalReason(),
                result.envNote(),
                result.budgetNote(),
                result.responseMode().generative(),
                result.inventedSymbols(),
                result.wasCondensed() ? result.searchQuestion() : null,
                result.responseMode().name()
        );
    }

    /**
     * §10.12 — 게이트가 닫혀 있으면 <b>LLM 을 부르지 않고</b> 이미 완료된 future 를 돌려준다.
     * 값이 {@code null} 이면 "재작성 없음"이고, 그 경우 검색·분류는 원문을 쓴다.
     */
    private CompletableFuture<QuestionCondenser.Condensed> condenseAsync(
            String userId, String threadId, String version, String question,
            java.util.Locale locale, java.util.concurrent.Executor exec) {
        if (questionCondenser == null || !questionCondenser.needsPreparation(question)) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(
                () -> questionCondenser.prepare(userId, threadId, version, question, locale).orElse(null), exec);
    }

    /**
     * §6.10: use the precomputed summary + recent turns when available, else full raw history.
     *
     * <p>§10.13 — 예산과 "지금 묻는 턴이 Direct 인가"를 <b>두 경로에 같이</b> 넘긴다. 한쪽만 받으면
     * 같은 스레드가 요약 캐시 유무에 따라 다른 맥락을 보고, 캐시 TTL 이 지나는 순간 이력이 갑자기
     * 달라진다. {@code streaming=false} — 이 경로는 블로킹 호출이라 출력 예약이 그만큼 크다.
     */
    private String resolveHistory(String userId, String threadId, String version, boolean askingDirect,
                                  ResponseMode mode, RoutingMode routingMode, String question) {
        int budget = memoryService.maxConversationChars(askingDirect, mode, routingMode, false, question);
        String precomputed = summarizerService.buildContext(userId, threadId, version, budget, askingDirect);
        return precomputed != null ? precomputed
                : memoryService.getHistory(userId, threadId, version, budget, askingDirect);
    }
}
