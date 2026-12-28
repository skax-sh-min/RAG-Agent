package com.example.ragagent.agent;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.service.*;
import com.example.ragagent.tool.ToolDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Agent execution graph — a state machine over the nodes below.
 *
 * Flow:
 *   START → CLASSIFIER
 *     ├─ (meta)  → DIRECT_ANSWER → FINALIZE → END
 *     ├─ (Tool 계획이 검색 아닌 Tool, §6.33 3단계) → TOOL ─(실패)→ RETRIEVAL
 *     │                                                └─(성공)→ ANSWER
 *     └─ (other) → RETRIEVAL → ANSWER
 *                                ├─ (sufficient=false) → RETRIEVAL (재검색: escalation + 청크 교체)
 *                                └─ (ok)               → CRITIC
 *                                                        ├─ (grounded=false) → ANSWER (재검색 없이 재생성)
 *                                                        └─ (ok)             → FINALIZE → END
 *
 * 두 재시도 게이트는 <b>다른 실패</b>라 대응이 다르다. {@code sufficient=false} 는 "질문에 답하지
 * 못했다"이므로 재료를 바꿔야 하고, {@code grounded=false} 는 "문서 밖으로 나갔다"이므로 재료는
 * 그대로 두고 답변만 다시 써야 한다 — 후자에서 재검색은 임베딩·확장 호출을 쓰고 사실상 같은
 * 집합을 받아오는 낭비다. 예전에는 둘 다 RETRIEVAL 로 갔다.
 *
 * <p><b>조기 종료(§6.27).</b> 같은 게이트로, 같은 청크 집합을 보고 두 번 반려되면 {@code max-retry-count} 가 남아
 * 있어도 멈춘다({@link AgentState#repeatsLastRejection}) — 다음 시도도 같은 재료를 본다. 예전에는 끝까지 소진해 최악의
 * 턴이 답변·검증 호출을 {@code 1 + max-retry-count} 번씩 썼다. PROGRESSIVE 는 같은 판정을 {@code AnswerService} 가
 * "소진"으로 읽어 곧바로 상위 모델로 올린다(멈추면 업그레이드를 건너뛰게 되므로).
 */
@Component
public class AgentGraph {

    private static final Logger log = LoggerFactory.getLogger(AgentGraph.class);

    private enum Node { CLASSIFIER, DIRECT_ANSWER, TOOL, RETRIEVAL, ANSWER, CRITIC, FINALIZE, END }

    private final ClassifierService classifierService;
    private final DirectAnswerService directAnswerService;
    private final RetrievalService retrievalService;
    private final AnswerService answerService;
    private final CriticService criticService;
    private final FinalizeService finalizeService;
    /** null = TOOL 노드 없음(테스트·구 구성) — Tool 계획이 있어도 RETRIEVAL 로 간다. */
    private final ToolDispatchService toolDispatchService;
    /** 재시도 상한({@code maxRetryCountSafe()})을 판정할 때마다 다시 읽는다 — {@code /settings} 에서 바뀐다. */
    private final AppProperties props;

    public AgentGraph(
            ClassifierService classifierService,
            DirectAnswerService directAnswerService,
            RetrievalService retrievalService,
            AnswerService answerService,
            CriticService criticService,
            FinalizeService finalizeService,
            AppProperties appProperties) {
        this(classifierService, directAnswerService, retrievalService, answerService, criticService,
                finalizeService, null, appProperties);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentGraph(
            ClassifierService classifierService,
            DirectAnswerService directAnswerService,
            RetrievalService retrievalService,
            AnswerService answerService,
            CriticService criticService,
            FinalizeService finalizeService,
            ToolDispatchService toolDispatchService,
            AppProperties appProperties) {
        this.classifierService = classifierService;
        this.directAnswerService = directAnswerService;
        this.retrievalService = retrievalService;
        this.answerService = answerService;
        this.criticService = criticService;
        this.finalizeService = finalizeService;
        this.toolDispatchService = toolDispatchService;
        this.props = appProperties;
    }

    /** Existing blocking path — no listener overhead. */
    public AgentState run(AgentState initialState) {
        return runInternal(initialState, GraphListener.NOOP);
    }

    /** Streaming path — GraphListener receives node/token/sources events. */
    public AgentState runStreaming(AgentState initialState, GraphListener listener) {
        return runInternal(initialState, listener);
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * CLASSIFIER 이후의 갈림길. meta(인사/잡담)는 검색을 건너뛰지만, <b>검색 결과가 전제인
     * 모드는 예외다</b> (§6.24 Step 2-c) — "문서에 있는 날짜 함수로 예제 하나 만들어줘" 같은
     * 요청이 meta 로 분류되는 순간 검색을 통째로 건너뛰어 그 모드가 무력화되기 때문이다.
     * 분류기를 고치는 대신 여기서 막는 이유는, 분류기는 "이 질문이 잡담인가"만 알고 "이 턴이
     * 문서를 필요로 하는가"는 모드가 알기 때문이다.
     */
    private Node afterClassify(AgentState state) {
        // §6.33 4b — 사용자가 되묻기에 "네" 라고 답한 확정 계획은 분류보다 앞선다: "네" 한 마디는 잡담(meta)으로 분류되기 쉽고, 그러면 확정이
        // DIRECT_ANSWER 로 흘러 작업이 시작되지 않은 채 사라진다. 모델이 고른 계획(확정 아님)은 여전히 meta 가 이긴다.
        if (toolDispatchService != null && state.toolPlan() != null && state.toolPlan().confirmed()
                && state.retrievalRetries() == 0 && state.retrievedDocs().isEmpty()) {
            return Node.TOOL;
        }
        boolean meta = "meta".equals(state.questionType());
        if (meta && state.responseMode().allowsDirect()) return Node.DIRECT_ANSWER;
        // §6.33 3단계 — 검색 아닌 Tool 을 골랐을 때만 새 경로. 고르지 않았거나(null) 검색 Tool 이거나 TOOL 노드가 없으면 늘 하던 RETRIEVAL.
        // meta 가 우선이다(위) — 분류가 잡담이라 한 턴의 Tool 계획은 무시한다.
        if (toolDispatchService != null && state.toolPlan() != null && state.toolPlan().routesToToolNode()
                && state.retrievalRetries() == 0 && state.retrievedDocs().isEmpty()) {
            return Node.TOOL;
        }
        return Node.RETRIEVAL;
    }

    private AgentState runInternal(AgentState initialState, GraphListener listener) {
        // directMode: RAG 없이 LLM 직접 호출 → CLASSIFIER/RETRIEVAL/CRITIC 생략.
        // 단, 검색 결과가 전제인 모드(C)는 Direct 전용 시스템 프롬프트 자체가 없다 — 값이 아니라
        // 성질로 묻고(§6.24 Step 0-b), 해당하지 않으면 일반 RAG 경로로 되돌린다. 손으로 만든
        // responseMode=C&directMode=true 요청이 여기로 들어오면 프롬프트 키가 null 이라 그대로
        // 터진다(구 L은 서버 가드가 없어 그 요청이 통과했다). 사용자에게 보이는 강등은 별도로
        // ChatController 가 맡고, 이 가드는 그래프 자신의 정합성 보장이다.
        Node current = (initialState.directMode() && initialState.responseMode().allowsDirect())
                ? Node.DIRECT_ANSWER : Node.CLASSIFIER;
        log.debug("[AgentGraph] start node={} directMode={} routingMode={}",
                current, initialState.directMode(), initialState.routingMode());
        AgentState state = initialState;

        AgentState answered = null;     // 재시도에 들어가기 직전의, 완성은 됐지만 검증을 통과하지 못한 답변

        while (current != Node.END) {
            try {
                current = switch (current) {
                    case CLASSIFIER -> {
                        listener.onNodeEnter("classifier");
                        if (state.questionType() != null) {
                            yield afterClassify(state);
                        }
                        state = classifierService.execute(state);
                        yield afterClassify(state);
                    }
                    case DIRECT_ANSWER -> {
                        // §6.31 — RAG 로 물었는데 분류기가 meta 로 판정한 턴은 이력이 곧 답이라 이력 제외를 무시하고, 저장되는 값
                        // (TurnPersistence 가 결과에서 읽는다)도 실제로 한 것으로 맞춘다. 사용자가 Direct 로 고른 턴은 그대로 둔다 —
                        // DirectAnswerService 가 이력만 뺀다(문서 부스트는 없다).
                        state = state.directMode()
                                ? state.toBuilder().historyBoost(0).build()
                                : state.toBuilder().excludeHistory(false).historyBoost(0).build();
                        state = (listener == GraphListener.NOOP)
                                ? directAnswerService.execute(state)
                                : directAnswerService.executeStreaming(state, listener);
                        yield Node.FINALIZE;
                    }
                    case TOOL -> {
                        listener.onNodeEnter("tool");
                        state = toolDispatchService.execute(state);
                        // 실패하면 서비스가 계획을 지웠다 — 그 턴은 평소처럼 검색한다. 성공이면 Tool 결과가 근거 문서로 실렸고 출처는 비어 있다.
                        if (state.toolPlan() == null) yield Node.RETRIEVAL;
                        if (state.answer() != null) {
                            // 워크플로를 시작한 턴 — 서비스가 정형 답을 남겼다. 답변 노드를 거치지 않는다(검색 0건 경로와 같은 이벤트 모양).
                            listener.onNodeEnter("answer");
                            listener.onToken(state.answer());
                            yield Node.FINALIZE;
                        }
                        listener.onSourcesReady(state.sources());
                        yield Node.ANSWER;
                    }
                    case RETRIEVAL -> {
                        listener.onNodeEnter("retrieval");
                        state = retrievalService.execute(state, listener);
                        listener.onSourcesReady(state.sources());
                        listener.onImagesReady(state.imageRefs());
                        yield Node.ANSWER;
                    }
                    case ANSWER -> {
                        listener.onNodeEnter("answer");
                        state = (listener == GraphListener.NOOP)
                                ? answerService.execute(state)
                                : answerService.executeStreaming(state, listener);
                        // sufficient=false — "질문에 답하지 못했다". 근거가 모자라거나 잘못 검색된
                        // 것이므로 검색을 다시 한다. retrievalRetries 가 함께 오르고, 그 값이
                        // RetrievalService 의 escalation·교체 입력이 된다.
                        if (state.needsRetry() && state.retryCount() < props.maxRetryCountSafe()) {
                            if (state.repeatsLastRejection(AgentState.RetryGate.INSUFFICIENT)) {
                                // 재검색이 청크를 하나도 바꾸지 못한 채 같은 이유로 또 반려됐다 — 한 바퀴 더 돌아도 같은
                                // 재료다. 소진과 같이 다룬다(아래로 내려가 CRITIC — 그 게이트는 다른 실패라 따로 판단한다).
                                log.info("[AgentGraph] retry stopped early reason=ANSWER_INSUFFICIENT thread={} — rejected again "
                                        + "on the same {} chunk(s) after retry #{}; another search round would bring the same material (detail={})",
                                        state.threadId(), state.seenDocCount(), state.retryCount(), state.evalReason());
                            } else {
                                answered = state;
                                state = state.toBuilder().incrementRetry().incrementRetrievalRetry()
                                        .rememberRejection(AgentState.RetryGate.INSUFFICIENT).build();
                                log.info("[AgentGraph] retry #{} reason=ANSWER_INSUFFICIENT thread={} detail={}",
                                        state.retryCount(), state.threadId(), state.evalReason());
                                listener.onRetry("answer", state.retryCount(), state.evalReason());
                                yield Node.RETRIEVAL;
                            }
                        }
                        // CRITIC은 ANSWER의 eval이 남긴 grounded 플래그만 소비하므로, 검증을 건너뛴
                        // 모드에서는 판단할 재료가 없다 — 값이 아니라 성질로 묻는다(§6.24 Step 0-b).
                        if (state.responseMode().skipsVerification()) {
                            yield Node.FINALIZE;
                        }
                        yield Node.CRITIC;
                    }
                    case CRITIC -> {
                        listener.onNodeEnter("critic");
                        state = criticService.execute(state);
                        // grounded=false — "문서에 없는 것을 말했다". 근거는 이미 손에 있고 답변이
                        // 그 밖으로 나간 것이므로 RETRIEVAL 을 다시 도는 것은 임베딩 + MultiQuery 확장
                        // 호출을 쓰고 사실상 같은 집합(+1)을 받아오는 낭비다. 답변만 다시 쓴다.
                        //
                        // 이 분기가 성립하려면 AnswerService 의 [직전 시도 메모] 가 반드시 있어야
                        // 한다 — 프롬프트가 그대로면 온도 0에서 같은 답변이 그대로 다시 나온다.
                        // retrievalRetries 는 올리지 않는다: 검색을 다시 하지 않았으므로 escalation 이
                        // 한 칸 앞서 나가면 안 된다.
                        if (state.needsRetry() && state.retryCount() < props.maxRetryCountSafe()) {
                            if (state.repeatsLastRejection(AgentState.RetryGate.UNGROUNDED)) {
                                // 같은 근거로 다시 썼는데 또 문서 밖으로 나갔다 — 메모를 보고 한 번 고쳐 쓴 뒤의 반려라
                                // 같은 재료로 한 번 더 써 봐야 같은 쪽으로 기운다.
                                log.info("[AgentGraph] retry stopped early reason=CRITIC_UNGROUNDED thread={} — ungrounded again "
                                        + "on the same {} chunk(s) after retry #{} (detail={})",
                                        state.threadId(), state.seenDocCount(), state.retryCount(), state.evalReason());
                                yield Node.FINALIZE;
                            }
                            answered = state;
                            state = state.toBuilder().incrementRetry()
                                    .rememberRejection(AgentState.RetryGate.UNGROUNDED).build();
                            log.info("[AgentGraph] retry #{} reason=CRITIC_UNGROUNDED thread={} detail={} (재검색 없이 답변만 재생성)",
                                    state.retryCount(), state.threadId(), state.evalReason());
                            listener.onRetry("critic", state.retryCount(), state.evalReason());
                            yield Node.ANSWER;
                        }
                        yield Node.FINALIZE;
                    }
                    case FINALIZE -> {
                        state = finalizeService.execute(state);
                        yield Node.END;
                    }
                    case END -> Node.END;
                };
            } catch (RuntimeException e) {
                if (answered == null || current == Node.FINALIZE || cancelled(e)) throw e;
                // 재시도가 실패했다(서버가 막혔거나 창을 넘겼다). 앞 답변은 이미 손에 있다 — 오류 대신 그것을 미검증인 채로 내보낸다.
                log.warn("[AgentGraph] retry #{} failed at {} — keeping the previous answer thread={}: {}",
                        state.retryCount(), current, state.threadId(), e.getMessage());
                state = answered.toBuilder().needsRetry(false).build();
                listener.onSourcesReady(state.sources());
                listener.onImagesReady(state.imageRefs());
                current = Node.FINALIZE;
            }
        }

        return state;
    }

    /** 사용자가 멈췄거나 유휴 워치독이 끊은 것인가 — 그때는 어떤 답변도 대신 내보내지 않는다. */
    public static boolean cancelled(Throwable e) {
        if (Thread.currentThread().isInterrupted()) return true;
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof InterruptedException) return true;
        return false;
    }
}
