package com.example.ragagent.service;

import com.example.ragagent.agent.AgentGraph;
import com.example.ragagent.agent.AgentState;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.LlmProviderExhaustedException;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.model.ChatForm;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.MessageSource;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * QA — StreamingAgentService.run() SSE pipeline orchestration (EDIT.md #1)
 *
 * Focuses on observable side effects (memoryService.addTurn, emitter completion,
 * AgentState construction) rather than decoding SSE wire-format bytes — SseEmitter is
 * mocked so no real HTTP response plumbing is needed.
 */
class StreamingAgentServiceTest {

    private AgentGraph agentGraph;
    private MemoryService memoryService;
    private ClassifierService classifierService;
    private ThreadMetaService threadMetaService;
    private MessageSource messageSource;
    private ConversationSummarizerService summarizerService;
    private AppProperties props;
    private SseEmitter emitter;
    private StreamingAgentService service;
    /** Simulated nanosecond clock driving the idle watchdog — advanced explicitly by each test. */
    private AtomicLong fakeNanos;

    /** Moves the watchdog's clock forward by {@code ms} without sleeping. */
    private void advanceMs(long ms) {
        fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
    }

    /**
     * Gives the watchdog (a real scheduled task, ~{@code idleTimeout/6} ms period) time to sample
     * the simulated clock at least once. Only affects how many times it runs, never its verdict —
     * that comes solely from {@link #fakeNanos}, so extra delay under load can't flip the result.
     * Used by the "must NOT abort" tests, where a watchdog that never got scheduled is also a pass.
     */
    private static void letWatchdogTick() throws InterruptedException {
        Thread.sleep(250);
    }

    /**
     * Waits for the watchdog to interrupt this (worker) thread. The generous ceiling costs nothing
     * in practice — the interrupt aborts the sleep at the first watchdog tick — but means a
     * scheduler starved by the parallel suite delays the test instead of failing it.
     */
    private static void awaitWatchdogInterrupt() throws InterruptedException {
        Thread.sleep(5_000);
    }

    @BeforeEach
    void setUp() {
        agentGraph = mock(AgentGraph.class);
        memoryService = mock(MemoryService.class);
        classifierService = mock(ClassifierService.class);
        threadMetaService = mock(ThreadMetaService.class);
        messageSource = mock(MessageSource.class);
        summarizerService = mock(ConversationSummarizerService.class);
        props = mock(AppProperties.class);
        when(props.sseIdleTimeoutMs()).thenReturn(120_000L);
        emitter = mock(SseEmitter.class);
        fakeNanos = new AtomicLong(0);
        // Idle-watchdog clock is hand-advanced (see advanceMs) so these tests assert on simulated
        // progress instead of wall-clock time — the suite runs test classes in parallel, where a
        // CPU stall would otherwise be indistinguishable from a genuinely idle pipeline.
        service = new StreamingAgentService(agentGraph, memoryService, classifierService,
                threadMetaService, new ObjectMapper(), messageSource, summarizerService, props,
                new ChatImageAnalysisSkipRegistry(), fakeNanos::get);

        when(memoryService.getHistory(any(), any(), any())).thenReturn("");
        when(classifierService.classifyOnly(any(), any())).thenReturn("usage");
        when(memoryService.addTurn(any(), any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), any(), anyInt(), any(), any(), anyBoolean()))
                .thenReturn(42L);
    }

    private ChatForm form(boolean directMode, String tags) {
        return form(directMode, tags, null); // responseMode 미지정 → ResponseMode.DEFAULT(N)
    }

    private ChatForm form(boolean directMode, String tags, String responseMode) {
        return new ChatForm("질문", "t1", "v1", "COST_FIRST", directMode, tags, responseMode);
    }

    private AgentState resultState(String answer) {
        return AgentState.of("질문", "v1", "t1", "u1", "", RoutingMode.COST_FIRST, false, Locale.KOREAN)
                .toBuilder().answer(answer).usedProvider("local").build();
    }

    @Test
    @DisplayName("정상 흐름 — 답변 있으면 addTurn 저장 + emitter.complete + 제목 생성 트리거")
    void run_happyPath_persistsTurnAndCompletes() {
        when(agentGraph.runStreaming(any(), any())).thenReturn(resultState("최종 답변"));

        service.run("u1", form(false, null), emitter);

        verify(memoryService).addTurn(eq("u1"), eq("t1"), eq("질문"), eq("최종 답변"),
            anyString(), eq(0), eq(0), anyInt(), eq("local"), anyInt(), eq("N"), any(), eq(false));
        verify(summarizerService).precomputeAfterTurn(eq("u1"), eq("t1"), any(), eq(42L), any());
        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
        verify(threadMetaService).generateTitleAsync(eq("u1"), eq("t1"), eq("v1"), eq("질문"));
    }

    @Test
    @DisplayName("10,000자를 넘는 질문 — 그래프·저장 없이 error 이벤트를 보내고 닫는다(AgentService.chat() 과 같은 제한)")
    void run_overlongQuestion_rejectedBeforeAnything() throws Exception {
        ChatForm longForm = new ChatForm("a".repeat(com.example.ragagent.security.PromptInjectionGuard.MAX_CHAT_QUESTION_LEN + 1),
                "t1", "v1", "COST_FIRST", false, null, null);

        service.run("u1", longForm, emitter);

        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
        verify(agentGraph, never()).runStreaming(any(), any());
        verify(classifierService, never()).classifyOnly(any(), any());
        verify(memoryService, never()).addTurn(any(), any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), any(), anyInt(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("컨텍스트 초과 — 날것의 오류 문구가 아니라 error.llm.context-overflow 안내를 보내고 정상 종료한다")
    void run_contextOverflow_sendsTheOverflowMessageAndCompletes() throws Exception {
        when(agentGraph.runStreaming(any(), any())).thenThrow(new com.example.ragagent.exception.LlmContextOverflowException(
                "local", new IllegalStateException("400 Bad Request from POST http://local/v1/chat/completions")));

        service.run("u1", form(false, null), emitter);

        verify(messageSource).getMessage(eq("error.llm.context-overflow"), isNull(), anyString(), any(Locale.class));
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
    }

    @Test
    @DisplayName("directMode=true — classifier 스킵, AgentState.directMode=true 로 그래프 실행")
    void run_directMode_skipsClassifierAndSetsDirectMode() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

        service.run("u1", form(true, null), emitter);

        verify(classifierService, never()).classifyOnly(any(), any());
        assertThat(stateCaptor.getValue().directMode()).isTrue();
    }

    @Test
    @DisplayName("directMode=true + 라우팅 모드 없음·틀림 — 이력 예산과 상태가 COST_FIRST 를 받는다(null 이면 이력 예산이 NPE)")
    void run_directModeWithoutRoutingMode_defaultsToCostFirst() {
        for (String raw : new String[]{null, "", "BOGUS"}) {
            ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
            when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

            service.run("u1", new ChatForm("질문", "t1", "v1", raw, true, null, null), emitter);

            verify(memoryService).maxConversationChars(eq(true), any(), eq(RoutingMode.COST_FIRST), eq(true), eq("질문"));
            assertThat(stateCaptor.getValue().routingMode()).isEqualTo(RoutingMode.COST_FIRST);
            org.mockito.Mockito.clearInvocations(memoryService);
        }
    }

    @Test
    @DisplayName("§6.31 — 이력 제외를 켠 폼은 상태에 실리고, 결과가 켠 채로 끝나면 그 턴을 표시한다")
    void run_excludeHistory_reachesTheStateAndIsPersisted() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any()))
                .thenReturn(resultState("답변").toBuilder().excludeHistory(true).build());

        service.run("u1", new ChatForm("질문", "t1", "v1", "COST_FIRST", false, null, null, true), emitter);

        assertThat(stateCaptor.getValue().excludeHistory()).isTrue();
        verify(memoryService).markHistoryExcluded(42L);
    }

    @Test
    @DisplayName("§6.31 — 그래프가 끈 턴(meta 판정)은 요청이 켰어도 표시하지 않는다 — 저장값은 결과에서 읽는다")
    void run_excludeHistory_followsTheResultNotTheRequest() {
        when(agentGraph.runStreaming(any(), any())).thenReturn(resultState("답변"));   // excludeHistory=false

        service.run("u1", new ChatForm("질문", "t1", "v1", "COST_FIRST", false, null, null, true), emitter);

        verify(memoryService, never()).markHistoryExcluded(anyLong());
    }

    @Test
    @DisplayName("일반 RAG 모드 — classifier 호출 결과가 초기 AgentState.questionType 에 반영")
    void run_normalMode_setsQuestionTypeFromClassifier() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

        service.run("u1", form(false, null), emitter);

        verify(classifierService).classifyOnly(eq("질문"), any());
        assertThat(stateCaptor.getValue().questionType()).isEqualTo("usage");
        assertThat(stateCaptor.getValue().directMode()).isFalse();
    }

    @Test
    @DisplayName("선택된 태그가 AgentState.selectedTags 로 전달됨")
    void run_carriesSelectedTagsIntoState() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

        service.run("u1", form(false, "faq,guide"), emitter);

        assertThat(stateCaptor.getValue().selectedTags()).containsExactly("faq", "guide");
    }

    @Test
    @DisplayName("응답 모드(S/N)가 그래프 상태로 전달된다")
    void run_carriesResponseModeIntoState() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

        service.run("u1", form(false, null, "S"), emitter);

        assertThat(stateCaptor.getValue().responseMode())
                .isEqualTo(com.example.ragagent.model.ResponseMode.S);
    }

    @Test
    @DisplayName("응답 모드가 없거나 알 수 없는 값(옛 M/L 포함)이면 기본값 N으로 전달된다")
    void run_responseModeDefaultsToN() {
        ArgumentCaptor<AgentState> stateCaptor = ArgumentCaptor.forClass(AgentState.class);
        when(agentGraph.runStreaming(stateCaptor.capture(), any())).thenReturn(resultState("답변"));

        service.run("u1", form(false, null, "XL"), emitter);

        assertThat(stateCaptor.getValue().responseMode())
                .isEqualTo(com.example.ragagent.model.ResponseMode.N);
    }

    @Test
    @DisplayName("답변이 비어있으면 addTurn 호출 안 함 (요약 재생성 트리거도 스킵)")
    void run_blankAnswer_doesNotPersistTurn() {
        when(agentGraph.runStreaming(any(), any())).thenReturn(resultState(null));

        service.run("u1", form(false, null), emitter);

        verify(memoryService, never())
            .addTurn(any(), any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), any(), anyInt(), any(), any(), anyBoolean());
        verify(summarizerService, never()).precomputeAfterTurn(any(), any(), any(), any(), any());
        verify(emitter).complete();
    }

    @Test
    @DisplayName("LlmProviderExhaustedException — complete() 로 마무리(에러 완료 아님), 안내 메시지 전송")
    void run_llmExhausted_completesGracefullyWithFriendlyMessage() {
        when(agentGraph.runStreaming(any(), any()))
                .thenThrow(new LlmProviderExhaustedException("no providers"));
        when(messageSource.getMessage(eq("error.llm.exhausted"), any(), anyString(), any(Locale.class)))
                .thenReturn("LLM 서버에 연결할 수 없습니다.");

        service.run("u1", form(false, null), emitter);

        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
    }

    /**
     * 2026-09-21 의 GPU 소실 그대로 — 소진이 그래프가 아니라 사전 분류 future 안에서 났다. join() 이
     * CompletionException 으로 감싸므로 예전엔 전용 catch 를 지나쳐 completeWithError + ERROR 로그 +
     * 클래스 이름이 앞에 붙은 raw 메시지가 토스트로 나갔다.
     */
    @Test
    @DisplayName("사전 분류 future 안의 소진도 전용 catch 로 — complete() + 현지화 문구, 클래스 이름 노출 없음")
    void run_llmExhaustedInsidePreRunFuture_isUnwrappedAndLocalized() throws Exception {
        when(classifierService.classifyOnly(any(), any()))
                .thenThrow(new LlmProviderExhaustedException(
                        "AI 서버가 일시적으로 응답하지 않아 4초 후 다시 시도할 수 있습니다. (task=TEXT)", 4));
        when(messageSource.getMessage(eq("error.llm.exhausted.retry"), any(), anyString(), any(Locale.class)))
                .thenReturn("AI 서버가 일시적으로 응답하지 않습니다. 4초 후 다시 시도해 주세요.");

        service.run("u1", form(false, null), emitter);

        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
        verify(agentGraph, never()).runStreaming(any(), any());
        ArgumentCaptor<SseEmitter.SseEventBuilder> events = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter, org.mockito.Mockito.atLeastOnce()).send(events.capture());
        String wire = events.getAllValues().stream()
                .flatMap(b -> b.build().stream())
                .map(d -> String.valueOf(d.getData()))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(wire)
                .contains("4초 후 다시 시도해 주세요")
                .doesNotContain("LlmProviderExhaustedException")
                .doesNotContain("task=TEXT");
    }

    @Test
    @DisplayName("일반 예외 + 부분 답변 존재 — 부분 답변에 중단 문구 붙여 저장 후 completeWithError")
    void run_genericError_withPartialAnswer_persistsPartialAndCompletesWithError() {
        RuntimeException boom = new RuntimeException("boom");
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onToken("부분 답변");
            throw boom;
        });

        service.run("u1", form(false, null), emitter);

        verify(memoryService).addTurn(eq("u1"), eq("t1"), eq("질문"), eq("부분 답변\n[오류로 중단됨]"),
            anyString(), eq(0), eq(0), eq(0), isNull(), eq(0), eq("N"), any(), eq(false));
        verify(emitter).completeWithError(boom);
        verify(emitter, never()).complete();
    }

    @Test
    @DisplayName("일반 예외 + 부분 답변 없음 — addTurn 호출 안 하고 completeWithError")
    void run_genericError_withoutPartialAnswer_doesNotPersist() {
        RuntimeException boom = new RuntimeException("boom");
        when(agentGraph.runStreaming(any(), any())).thenThrow(boom);

        service.run("u1", form(false, null), emitter);

        verify(memoryService, never())
            .addTurn(any(), any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), any(), anyInt(), any(), any(), anyBoolean());
        verify(emitter).completeWithError(boom);
    }


    // ── §6.24 Step 1-d: 서버가 스트리밍 이후 답변을 손봤을 때의 화면/DB 동기화 ──────────

    /** emitter 로 나간 SSE 이벤트들의 JSON 본문을 순서대로 모은다. */
    private List<String> capturedEventJson() throws Exception {
        ArgumentCaptor<SseEmitter.SseEventBuilder> captor =
                ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        List<String> out = new java.util.ArrayList<>();
        for (SseEmitter.SseEventBuilder b : captor.getAllValues()) {
            StringBuilder sb = new StringBuilder();
            b.build().forEach(d -> sb.append(String.valueOf(d.getData())));
            out.add(sb.toString());
        }
        return out;
    }

    @Test
    @DisplayName("done — 서버 후처리로 답변이 바뀌면 finalAnswer 를 실어 화면을 최종본으로 맞춘다")
    void run_serverRewroteAnswer_sendsFinalAnswerForResync() throws Exception {
        // 스트리밍으로는 긴 답변이 나갔는데 서버가 요약 전용 가드로 잘라낸 상황.
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onToken("## 요약\n짧은 요약\n\n## 상세 설명\n버려질 내용");
            return resultState("## 요약\n짧은 요약");
        });

        service.run("u1", form(false, null, "S"), emitter);

        String done = capturedEventJson().stream().filter(j -> j.contains("usedProvider")).findFirst().orElseThrow();
        assertThat(done).contains("finalAnswer").contains("짧은 요약").doesNotContain("버려질 내용");
    }

    @Test
    @DisplayName("done — 답변이 스트리밍된 그대로면 finalAnswer 키를 아예 넣지 않는다(중복 전송 방지)")
    void run_answerUnchanged_omitsFinalAnswer() throws Exception {
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onToken("그대로인 답변");
            return resultState("그대로인 답변");
        });

        service.run("u1", form(false, null), emitter);

        String done = capturedEventJson().stream().filter(j -> j.contains("usedProvider")).findFirst().orElseThrow();
        assertThat(done).doesNotContain("finalAnswer");
    }

    @Test
    @DisplayName("클라이언트도 done.finalAnswer 를 반영한다 — 서버만 고치면 화면은 그대로 어긋난다")
    void streamingClientConsumesFinalAnswer() throws Exception {
        // 이 계약은 서버와 브라우저 양쪽에 걸쳐 있어 한쪽만 고쳐도 빌드가 통과한다. 그 경우 증상은
        // "새로고침해야 답변이 바뀐다"는 조용한 불일치뿐이라 사실상 발견되지 않는다.
        String js = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/resources/static/js/chat-stream.js"));

        assertThat(js)
                .as("chat-stream.js 의 onDone 이 data.finalAnswer 를 반영해야 한다 (§6.24 Step 1-d)")
                .contains("data.finalAnswer");
    }

    // ── images 이벤트 (RAG 관련 이미지 썸네일) ───────────────────────────────

    @Test
    @DisplayName("images 이벤트 — imageRefs가 비어있으면 emitter.send() 추가 호출 없음")
    void run_onImagesReady_emptyList_sendsNoExtraEvent() throws Exception {
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onImagesReady(List.of());
            return resultState("답변");
        });

        service.run("u1", form(false, null), emitter);

        // "done" 이벤트 1건만 — images 이벤트는 추가되지 않아야 한다.
        verify(emitter, org.mockito.Mockito.times(1)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    @DisplayName("images 이벤트 — imageRefs가 있으면 emitter.send()가 1회 더 호출됨")
    void run_onImagesReady_nonEmptyList_sendsExtraEvent() throws Exception {
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onImagesReady(List.of("images/doc1/p1_img1.png"));
            return resultState("답변");
        });

        service.run("u1", form(false, null), emitter);

        // "done" 이벤트 + "images" 이벤트 = 2건.
        verify(emitter, org.mockito.Mockito.times(2)).send(any(SseEmitter.SseEventBuilder.class));
    }

    // ── verifying 이벤트 (스트리밍 종료 ~ sufficiency evaluate() 사이 무음 구간 표시) ──────

    @Test
    @DisplayName("onVerifying() — done 이벤트 외에 verifying 이벤트가 추가로 1회 전송된다")
    void run_onVerifying_sendsExtraEvent() throws Exception {
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            listener.onVerifying();
            return resultState("답변");
        });

        service.run("u1", form(false, null), emitter);

        // "done" 이벤트 + "verifying" 이벤트 = 2건.
        verify(emitter, org.mockito.Mockito.times(2)).send(any(SseEmitter.SseEventBuilder.class));
    }

    // ── Idle watchdog ───────────────────────────────────────────────────────
    // props.sseIdleTimeoutMs() is deliberately small here so the watchdog's own background
    // scheduled thread genuinely fires (and interrupts the calling thread, since run() is
    // invoked synchronously in these tests) within the test's timeout — no mocking of the
    // interrupt mechanism itself.

    @Test
    @DisplayName("idle watchdog — 진행 신호 없이 idle timeout 경과 시 실행 스레드를 인터럽트")
    void run_idleTimeout_interruptsWorkerWhenNoProgress() {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            advanceMs(5_000);   // no listener activity — simulated clock alone puts us far past idle
            awaitWatchdogInterrupt();
            return resultState("답변");
        });

        service.run("u1", form(false, null), emitter);

        assertThat(Thread.currentThread().isInterrupted())
                .as("idle watchdog should have interrupted the worker thread").isTrue();
        Thread.interrupted(); // clear so the flag doesn't leak into later tests
        verify(emitter).completeWithError(any(InterruptedException.class));
        verify(emitter, never()).complete();
    }

    @Test
    @DisplayName("idle watchdog — 토큰이 계속 도착하면 누적 시간이 idle timeout을 넘겨도 인터럽트되지 않음")
    void run_activeProgress_doesNotTriggerIdleTimeout() throws Exception {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            // 10 × 200ms = 2,000ms total, far past the 600ms idle window, but no single gap
            // reaches it — each token resets the clock, which is exactly what must not abort.
            for (int i = 0; i < 10; i++) {
                advanceMs(200);
                listener.onToken("chunk" + i);
            }
            letWatchdogTick();   // watchdog must sample and still find the stream healthy
            return resultState("최종 답변");
        });

        service.run("u1", form(false, null), emitter);

        assertThat(Thread.currentThread().isInterrupted())
                .as("active token stream (total > idle timeout) must not be cut off").isFalse();
        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
    }

    @Test
    @DisplayName("idle watchdog — onVerifying() 호출도 진행 신호로 간주되어 idle timeout을 리셋한다")
    void run_onVerifying_resetsIdleTimeout() {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            advanceMs(400);          // under the 600ms idle window
            listener.onVerifying();  // resets the clock — the slow evaluate() call this represents
            advanceMs(400);          // 400+400 > 600 would trip the watchdog without that reset
            letWatchdogTick();
            return resultState("답변");
        });

        service.run("u1", form(false, null), emitter);

        assertThat(Thread.currentThread().isInterrupted())
                .as("onVerifying() should count as progress, not idle").isFalse();
        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
    }

    @org.junit.jupiter.api.parallel.ResourceLock("global-state")   // MDC(traceId)를 쓴다 — 다른 클래스의 Logback 재초기화가 지울 수 있다
    @Test
    @DisplayName("idle watchdog — 블로킹 LLM 호출(분류·확장·검증)이 응답을 기다리는 동안은 이벤트가 없어도 끊지 않는다 (§6.29 e)")
    void run_blockingCallInFlight_isNotIdle() {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        org.slf4j.MDC.put(com.example.ragagent.llm.InFlightBlockingCalls.TRACE_ID_KEY, "t-watch-blocking");
        try {
            when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
                try (var ignored = com.example.ragagent.llm.InFlightBlockingCalls.enter()) {
                    advanceMs(5_000);   // 유휴 창(600ms)의 8배 — 이벤트는 하나도 없다
                    letWatchdogTick();  // 워치독이 표본을 뽑아도 호출 중이라 끊지 않는다
                }
                return resultState("답변");
            });

            service.run("u1", form(false, null), emitter);

            assertThat(Thread.currentThread().isInterrupted())
                    .as("응답을 기다리는 블로킹 호출을 멈춤으로 오인하면 안 된다").isFalse();
            verify(emitter).complete();
            verify(emitter, never()).completeWithError(any());
        } finally {
            org.slf4j.MDC.clear();
        }
    }

    @org.junit.jupiter.api.parallel.ResourceLock("global-state")   // MDC(traceId)를 쓴다 — 다른 클래스의 Logback 재초기화가 지울 수 있다
    @Test
    @DisplayName("idle watchdog — 블로킹 호출이 끝난 뒤에는 유휴 시계가 다시 흘러 멈춘 턴을 여전히 끊는다 (§6.29 e)")
    void run_afterTheBlockingCallEnds_theIdleClockRunsAgain() {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        org.slf4j.MDC.put(com.example.ragagent.llm.InFlightBlockingCalls.TRACE_ID_KEY, "t-watch-after");
        try {
            when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
                try (var ignored = com.example.ragagent.llm.InFlightBlockingCalls.enter()) {
                    advanceMs(5_000);
                    letWatchdogTick();   // 호출 중 — 활동으로 갱신된다
                }
                advanceMs(5_000);        // 호출이 끝난 뒤 아무 신호 없이 또 유휴 창의 8배
                awaitWatchdogInterrupt();
                return resultState("답변");
            });

            service.run("u1", form(false, null), emitter);

            assertThat(Thread.currentThread().isInterrupted())
                    .as("호출이 끝난 뒤의 침묵은 여전히 유휴다").isTrue();
            Thread.interrupted();
            verify(emitter).completeWithError(any(InterruptedException.class));
        } finally {
            org.slf4j.MDC.clear();
        }
    }

    /** 보낸 SSE 이벤트를 와이어 텍스트로 — {@code event:stage\ndata:{...}} 꼴. */
    private List<String> sentEvents() throws java.io.IOException {
        ArgumentCaptor<SseEmitter.SseEventBuilder> captor = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter, org.mockito.Mockito.atLeast(0)).send(captor.capture());
        return captor.getAllValues().stream()
                .map(b -> b.build().stream().map(d -> String.valueOf(d.getData()))
                        .collect(java.util.stream.Collectors.joining()))
                .toList();
    }

    @Test
    @DisplayName("§6.29 — 생각 델타는 진행이다: 토큰 없이 생각만 이어져도 끊지 않고, '생각 중' 표시는 처음 + 1초마다만 보낸다")
    void run_onThinking_countsAsProgressAndThrottlesTheStage() throws Exception {
        assertThinkingIsProgressAndThrottled();
    }

    @Test
    @DisplayName("§6.29 — System.nanoTime() 은 음수일 수 있다: 시계 원점이 음수여도 '생각 중' 표시는 1초마다만 나간다")
    void run_onThinking_throttlesWithANegativeClockOrigin() throws Exception {
        fakeNanos.set(-TimeUnit.SECONDS.toNanos(30));
        assertThinkingIsProgressAndThrottled();
    }

    private void assertThinkingIsProgressAndThrottled() throws Exception {
        when(props.sseIdleTimeoutMs()).thenReturn(600L);
        when(agentGraph.runStreaming(any(), any())).thenAnswer(inv -> {
            GraphListener listener = inv.getArgument(1);
            // 생각만 2.5초 — 토큰은 하나도 없다. 델타 사이(250ms)는 유휴 창(600ms) 안이지만 합은 그 네 배다.
            for (int i = 0; i < 10; i++) {
                advanceMs(250);
                listener.onThinking();
            }
            letWatchdogTick();   // 생각이 진행으로 세어지지 않으면 여기서 인터럽트된다(마지막 활동 = 시작 시각)
            listener.onToken("답");
            return resultState("답");
        });

        service.run("u1", form(true, null), emitter);   // Direct — answer 노드 진입이 없는 경로

        assertThat(Thread.currentThread().isInterrupted()).as("생각 중인 답변을 끊으면 안 된다").isFalse();
        verify(emitter).complete();
        verify(emitter, never()).completeWithError(any());
        List<String> thinkingStages = sentEvents().stream().filter(e -> e.contains("\"id\":\"thinking\"")).toList();
        assertThat(thinkingStages).as("델타 10개마다가 아니라 처음(0초) + 1초 + 2초").hasSize(3);
        assertThat(thinkingStages.get(0)).contains("모델이 생각하는 중...").doesNotContain("초)");
        assertThat(thinkingStages.get(2)).contains("모델이 생각하는 중... (2초)");
        assertThat(sentEvents()).as("생각이 끝나고 첫 답 토큰에서 단계 표시를 되돌린다")
                .anySatisfy(e -> assertThat(e).contains("답변 생성 중..."));
    }

    @Test
    @DisplayName("§6.33 4b — run(userId, admin, …): 워커에는 SecurityContext 가 없으므로 인자로 받은 관리자 여부가 Tool 선택과 그래프 상태로 간다")
    void run_carriesTheAdminFlagFromTheRequestThread() {
        com.example.ragagent.tool.ToolPlanService planner = mock(com.example.ragagent.tool.ToolPlanService.class);
        com.example.ragagent.tool.ToolPlan plan = new com.example.ragagent.tool.ToolPlan("requestDocumentChange", "{}", true);
        when(planner.planFor(anyBoolean(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn(new com.example.ragagent.tool.ToolPlanService.Planned(plan, 0, 0, false));
        service.setToolPlanService(planner);
        when(agentGraph.runStreaming(any(), any())).thenReturn(resultState("답"));

        service.run("root", true, Locale.KOREAN, form(false, null), emitter);

        verify(planner).planFor(eq(false), any(), eq("질문"), eq("root"), eq(true), eq("t1"), any());
        org.mockito.ArgumentCaptor<AgentState> captor = org.mockito.ArgumentCaptor.forClass(AgentState.class);
        verify(agentGraph).runStreaming(captor.capture(), any());
        assertThat(captor.getValue().callerAdmin()).isTrue();
        assertThat(captor.getValue().toolPlan()).isEqualTo(plan);
    }

    @Test
    @DisplayName("§6.33 4b — 3인자 run 은 관리자가 아니다(기존 호출·테스트의 동작 그대로)")
    void run_threeArgIsNeverAdmin() {
        com.example.ragagent.tool.ToolPlanService planner = mock(com.example.ragagent.tool.ToolPlanService.class);
        when(planner.planFor(anyBoolean(), any(), anyString(), anyString(), anyBoolean(), any(), any()))
                .thenReturn(com.example.ragagent.tool.ToolPlanService.Planned.none());
        service.setToolPlanService(planner);
        when(agentGraph.runStreaming(any(), any())).thenReturn(resultState("답"));

        service.run("u1", form(false, null), emitter);

        verify(planner).planFor(eq(false), any(), eq("질문"), eq("u1"), eq(false), eq("t1"), any());
    }

    // ── 런처의 정지 확인 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("답변하는 동안만 '도는 작업'으로 적힌다 — 정상 종료 · 오류 · 중단 어느 쪽으로 끝나도 지워진다")
    void run_isMarkedAsRunningWorkOnlyWhileAnswering() {
        RunningWork work = new RunningWork();
        service.setRunningWork(work);
        java.util.List<String> seen = new java.util.ArrayList<>();
        when(agentGraph.runStreaming(any(), any()))
                .thenAnswer(inv -> { seen.add(work.describe().orElse("-")); return resultState("답변"); })
                .thenAnswer(inv -> { seen.add(work.describe().orElse("-")); throw new IllegalStateException("boom"); })
                .thenAnswer(inv -> { seen.add(work.describe().orElse("-")); throw new InterruptedException("client gone"); });

        for (int i = 0; i < 3; i++) {
            service.run("u1", form(false, null), emitter);
            Thread.interrupted();   // 세 번째는 이 스레드의 중단 표시를 다시 세운다
            assertThat(work.describe()).as("%d번째 턴이 끝난 뒤", i + 1).isEmpty();
        }
        assertThat(seen).hasSize(3).containsOnly("채팅 답변 생성 중 (1개)");
    }
}
