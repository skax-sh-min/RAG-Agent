package com.example.ragagent.controller;

import com.example.ragagent.service.QuestionLimit;
import com.example.ragagent.security.PromptInjectionGuard;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.service.LlmOutageMessages;
import com.example.ragagent.exception.DocumentsMovingException;
import com.example.ragagent.exception.LlmBackpressureException;
import com.example.ragagent.exception.LlmContextOverflowException;
import com.example.ragagent.exception.LlmProviderExhaustedException;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.model.*;
import com.example.ragagent.repository.DbTimestamp;
import com.example.ragagent.service.AgentService;
import com.example.ragagent.service.ChatImageAnalysisSkipRegistry;
import com.example.ragagent.service.ConversationSummarizerService;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.MemoryService;
import com.example.ragagent.service.PostAnswerService;
import com.example.ragagent.service.QuestionReuseService;
import com.example.ragagent.service.RetrievalMetricsService;
import com.example.ragagent.service.SettingsService;
import com.example.ragagent.service.StreamingAgentService;
import com.example.ragagent.service.ThreadMetaService;
import com.example.ragagent.config.AppProperties;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Chat pages (Thymeleaf), HTMX chat fragments, and REST /api/v1/chat.
 */
@Controller
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    /** 입력창 아래 뜨는 이전 질문 제안 목록의 최대 개수. */
    private static final int MAX_QUESTION_SUGGESTIONS = 20;

    private final AgentService agentService;
    private final StreamingAgentService streamingAgentService;
    private final ThreadMetaService threadMetaService;
    private final MemoryService memoryService;
    private final ConversationSummarizerService summarizerService;
    private final AppProperties props;
    private final LlmRouter llmRouter;
    private final MessageSource messageSource;
    private final ChatImageAnalysisSkipRegistry imageSkipRegistry;
    private final QuestionReuseService questionReuseService;
    private final SettingsService settingsService;
    private final RetrievalMetricsService retrievalMetricsService;

    @Autowired
    public ChatController(AgentService agentService,
                          StreamingAgentService streamingAgentService,
                          ThreadMetaService threadMetaService,
                          MemoryService memoryService,
                          ConversationSummarizerService summarizerService,
                          AppProperties props,
                          LlmRouter llmRouter,
                          MessageSource messageSource,
                          ChatImageAnalysisSkipRegistry imageSkipRegistry,
                          ObjectProvider<QuestionReuseService> questionReuseService,
                          SettingsService settingsService,
                          RetrievalMetricsService retrievalMetricsService) {
        this.agentService = agentService;
        this.streamingAgentService = streamingAgentService;
        this.threadMetaService = threadMetaService;
        this.memoryService = memoryService;
        this.summarizerService = summarizerService;
        this.props = props;
        this.llmRouter = llmRouter;
        this.messageSource = messageSource;
        this.imageSkipRegistry = imageSkipRegistry;
        this.questionReuseService = questionReuseService.getIfAvailable();
        this.settingsService = settingsService;
        this.retrievalMetricsService = retrievalMetricsService;
    }

    /** 버전 이름을 푸는 곳 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    // ── Page routes ───────────────────────────────────────────────────

    /** @param version 새 대화를 시작할 문서 버전 — "다른 버전으로 새 대화"가 붙인다. 없거나 모르는 이름이면 기본 버전 */
    @GetMapping("/")
    public String home(ThreadContext ctx, HttpSession session,
                       @RequestParam(required = false) String version, Model model) {
        String threadId = UUID.randomUUID().toString();
        session.setAttribute("threadId", threadId);
        String start = version != null && versions.names().contains(version) ? version : versions.defaultName();
        populateChatModel(model, ctx.userId(), threadId, start, null);
        return "chat";
    }

    @GetMapping("/chat/{threadId}")
    public String chat(@PathVariable String threadId, ThreadContext ctx, HttpSession session, Model model) {
        session.setAttribute("threadId", threadId);
        String userId = ctx.userId();
        ThreadMeta meta = threadMetaService.findById(userId, threadId).orElse(null);
        String version = conversationVersion(meta, null);
        populateChatModel(model, userId, threadId, version, meta);
        if (meta != null) {
            model.addAttribute("historyCount", threadMetaService.countTurns(userId, threadId));
            var turns = memoryService.getTurns(userId, threadId);
            model.addAttribute("turns", turns);
            model.addAttribute("turnImageRefsByTurnId", memoryService.getTurnImageRefs(userId, threadId));
            // 저장해 둔 검증 결과로 배지를 되살린다 (§6.24 Step 4-b) — 값이 없는 턴은 맵에
            // 아예 없고, 그게 곧 "배지 없음"이다(이 컬럼 이전의 모든 턴 + meta/Direct·S 턴).
            model.addAttribute("verificationByTurnId",
                    memoryService.getVerifications(turns.stream().map(t -> t.id()).toList()));
            // 답변 뒤에 다듬은 질문 — 원문과 다른 턴만 담는다. 버블과 "전체 질문 보기"가 원문 아래 괄호 줄로
            // 보여 주므로, 같은지 다른지의 판정은 여기(PostAnswerService.differs) 한 곳에서 한다.
            Map<Long, String> clarified = memoryService.getClarifiedQuestions(turns.stream().map(t -> t.id()).toList());
            Map<Long, String> shownClarified = new java.util.HashMap<>();
            turns.forEach(t -> {
                String c = clarified.get(t.id());
                if (PostAnswerService.differs(t.question(), c)) shownClarified.put(t.id(), c);
            });
            model.addAttribute("clarifiedQuestionByTurnId", shownClarified);
                if (questionReuseService != null) {
                // 저장해 둔 검색 진단 수치를 다시 붙인다 — 목록 자체는 현재 청크 기준으로
                // 재구성된 쪽이 권위이고(라벨·미리보기·삭제 placeholder), 수치만 chunkId로 병합된다.
                model.addAttribute("turnSourcesByTurnId",
                    retrievalMetricsService.enrich(
                        turns.stream().collect(Collectors.toMap(
                            t -> t.id(),
                            t -> questionReuseService.sourceRefsForTurn(t.id())))));
                }
        }
        return "chat";
    }

    // ── Chat actions ──────────────────────────────────────────────────

    @PostMapping("/ui/chat/new")
    public String newChat(HttpSession session) {
        String threadId = UUID.randomUUID().toString();
        session.setAttribute("threadId", threadId);
        return "redirect:/chat/" + threadId;
    }

    /**
     * §6.10 — fired when the user starts typing. Cold-start safety net for threads whose summary
     * cache hasn't been warmed yet (the primary trigger is now right after each answer — see
     * {@link ConversationSummarizerService#precomputeAfterTurn}). Runs in the background, never
     * blocks the caller.
     */
    @PostMapping("/ui/chat/summary/precompute")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void precomputeSummary(ThreadContext ctx, @RequestParam String threadId) {
        String userId = ctx.userId();
        Locale locale = ctx.locale();
        String version = conversationVersion(threadMetaService.findById(userId, threadId).orElse(null), null);
        Thread.ofVirtual().start(MdcPropagation.wrap(() -> summarizerService.precompute(userId, threadId, version, locale)));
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

    @PostMapping(value = "/ui/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(ThreadContext ctx,
                                 @ModelAttribute ChatForm form,
                                 @RequestParam(name = "response-mode-radio", required = false) String responseModeRadio) {
        final long sseTimeoutMs = props.sseTimeoutMs();   // 핫 설정 — 이 스트림에 실제로 건 값을 아래 로그도 말한다
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        final DocumentVersions.Stay stay;
        try {
            stay = versions.stay();
        } catch (DocumentsMovingException e) {
            refuse(emitter, e.getMessage());
            return emitter;
        }
        boolean handedOver = false;                       // 워커를 띄웠으면 워커가 닫는다
        try {
            handedOver = startStream(ctx, normalize(ctx.userId(), form, responseModeRadio), sseTimeoutMs, emitter, stay);
            return emitter;
        } finally {
            if (!handedOver) stay.close();
        }
    }

    /** 화면이 이미 그리는 SSE error 이벤트로 거절한다. */
    private static void refuse(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error").data(Map.of("message", message), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (java.io.IOException io) {
            emitter.completeWithError(io);
        }
    }

    /** @return 워커를 띄웠는가 — 아니면 거절을 이미 보냈다 */
    private boolean startStream(ThreadContext ctx, ChatForm normalizedForm, long sseTimeoutMs, SseEmitter emitter,
                                DocumentVersions.Stay stay) {
        // 스레드 행을 만들기 전에 거른다 — 거절된 질문이 사이드바에 빈 대화를 남기지 않게. 거절은 화면이 이미 그리는
        // SSE error 이벤트로 보낸다(completeWithError 는 비동기 재디스패치에서 ProblemDetail 을 text/event-stream 으로
        // 쓰려다 실패할 뿐 화면에 아무 말도 하지 않는다). StreamingAgentService.run() 도 같은 검사를 첫 줄에 둔다.
        try {
            if (questionLimit != null) questionLimit.validate(normalizedForm, true);
            else PromptInjectionGuard.validateChat(normalizedForm.question());
        } catch (IllegalArgumentException e) {
            refuse(emitter, e.getMessage());
            return false;
        }
        String userId = ctx.userId();
        final boolean admin = ctx.admin();   // 요청 스레드에서 구한 값 — 아래 워커에는 SecurityContext 도 언어도 없다
        final Locale locale = ctx.locale();
        rememberThread(userId, normalizedForm);
        // MdcPropagation — 워커(와 그 안의 future·검색·Vision)가 이 요청의 traceId 로 로그를 남긴다.
        Thread worker = Thread.ofVirtual().start(
                MdcPropagation.wrap(() -> {
                    try (stay) {
                        streamingAgentService.run(userId, admin, locale, normalizedForm, emitter);
                    }
                }));
        emitter.onTimeout(() -> {
            log.warn("[TIMEOUT:SSE] thread={} timeoutMs={} (app.sse-timeout-seconds={}s)",
                    normalizedForm.threadId(), sseTimeoutMs, sseTimeoutMs / 1000);
            worker.interrupt();
        });
        emitter.onError(t -> {
            log.warn("[SSE] emitter error thread={} type={} msg={}", normalizedForm.threadId(),
                    t == null ? "null" : t.getClass().getSimpleName(),
                    t == null ? "null" : t.getMessage());
            worker.interrupt();
        });
        emitter.onCompletion(() -> {
            log.debug("[SSE] completed thread={}", normalizedForm.threadId());
            worker.interrupt();
        });
        return true;
    }

    /**
     * User clicked "건너뛰기" on the "이미지 분석 중 (N/M)" indicator — stop waiting for the
     * remaining Lazy Vision calls and let the answer proceed with whatever's already described.
     * Distinct from the full "중지" button (which aborts the SSE connection outright, see
     * {@link #streamChat}): this keeps the turn running, so it's a plain 204, not a stream
     * teardown. A no-op (still 204) if the turn isn't currently in the image-analysis phase — the
     * click race (button clicked just as analysis finishes) is harmless either way.
     */
    @PostMapping("/ui/chat/stream/skip-images")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void skipImageAnalysis(ThreadContext ctx, @RequestParam String skipToken) {
        imageSkipRegistry.requestSkip(ctx.userId(), skipToken);
    }

    @PostMapping("/ui/chat")
    public String postChat(ThreadContext ctx,
                           @ModelAttribute ChatForm form,
                           @RequestParam(name = "response-mode-radio", required = false) String responseModeRadio,
                           Model model, HttpServletResponse response) {
        try (var stay = versions.stay()) {
            return answer(ctx, normalize(ctx.userId(), form, responseModeRadio), model, response);
        }
    }

    private String answer(ThreadContext ctx, ChatForm form, Model model, HttpServletResponse response) {
        String userId = ctx.userId();
        if (form.question() == null || form.question().isBlank()) {
            return "fragments/message-error :: message";
        }
        try {
            rememberThread(userId, form);
            RoutingMode rm = RoutingMode.valueOf(form.routingMode());   // normalize 가 이미 있는 값으로 맞췄다
            log.debug("[postChat] threadId={} directMode={} routingMode={} question={}",
                    form.threadId(), form.isDirectMode(), rm, form.question());
            ChatRequest req = new ChatRequest(form.question(), form.version(), form.threadId(), rm,
                    form.isDirectMode(), form.selectedTags(), form.responseModeOrDefault(), form.excludesHistory());
            ChatResponse resp = agentService.chat(ctx, req);
            log.debug("[postChat] done — provider={} tokens={}/{} directMode={}",
                    resp.usedProvider(), resp.totalInputTokens(), resp.totalOutputTokens(), form.isDirectMode());

            threadMetaService.generateTitleAsync(userId, form.threadId(), form.version(), form.question());

            // UTC 스탬프 — 보는 사람의 시간대로 바꾸는 것은 화면이다(applyMsgTimes, 기록에서 다시 연 답변 시각과 같은 함수).
            // 서버가 HH:mm 으로 찍던 동안은 JVM 기본 시간대였다: UTC 로 도는 컨테이너에서는 이 버블만 9시간 이른 시각을 달았다.
            model.addAttribute("receivedAt", DbTimestamp.now());
            model.addAttribute("threadId", form.threadId());
            model.addAttribute("turnId", resp.turnId());
            model.addAttribute("answer", resp.answer());
            model.addAttribute("questionType", resp.questionType());
            model.addAttribute("sources", resp.sources());
            model.addAttribute("imageRefs", resp.imageRefs());
            model.addAttribute("totalInputTokens", resp.totalInputTokens());
            model.addAttribute("totalOutputTokens", resp.totalOutputTokens());
            model.addAttribute("llmCallCount", resp.llmCallCount());
            model.addAttribute("elapsedSeconds", resp.elapsedSeconds());
            model.addAttribute("premiumUpgraded", resp.premiumUpgraded());
            model.addAttribute("grounded", resp.grounded());
            model.addAttribute("evalReason", resp.evalReason());
            model.addAttribute("envNote", resp.envNote());
            model.addAttribute("budgetNote", resp.budgetNote());
            // 배지 규칙은 VerificationSnapshot 한 곳에 있다 — 이 프래그먼트와 대화 기록
            // 루프가 같은 레코드를 읽는다(§6.24 Step 4-b). 조건을 템플릿에 풀어 쓰면
            // 두 렌더러가 갈라지고, 갈라진 것은 화면에서 보이지 않는다.
            model.addAttribute("verification", new VerificationSnapshot(
                    resp.grounded(), resp.generative(), resp.evalReason(), resp.envNote(),
                    resp.inventedSymbols(), resp.budgetNote(), resp.condensedQuestion()));
            model.addAttribute("usedProvider", resp.usedProvider());
            // 좋아요가 이 모드에서 실제로 동작하는가 — 서버가 성질로 계산한다
            // (SSE done 의 "proposable", 대화 기록의 Turn.proposable() 과 같은 값).
            // 요청이 아니라 실제로 답한 모드로 본다: 검색 결과가 없으면 S 로 답하고 S 로 저장된다.
            ResponseMode answeredAs = ResponseMode.parse(resp.responseMode());
            model.addAttribute("proposable", answeredAs.allowsSubmission());
            model.addAttribute("curationBlockedKey", answeredAs.submissionBlockedMessageKey());
        } catch (LlmContextOverflowException e) {
            // 하위 타입이라 반드시 소진 catch 보다 앞에 와야 한다(자바 규칙이자 이 구분의 전부다).
            log.warn("LLM context window exceeded: {}", e.getMessage());
            model.addAttribute("errorMessage", messageSource.getMessage(
                    "error.llm.context-overflow", null, LocaleContextHolder.getLocale()));
            return "fragments/message-error :: message";
        } catch (LlmProviderExhaustedException e) {
            log.warn("LLM providers exhausted: {}", e.getMessage());
            model.addAttribute("errorMessage",
                    LlmOutageMessages.resolve(messageSource, e, LocaleContextHolder.getLocale()));
            return "fragments/message-error :: message";
        } catch (com.example.ragagent.exception.FeatureNotConfiguredException e) {
            // 장애가 아니라 설정이 없다(FIRST_RUN_SETUP_DESIGN §6.4) — 소진 문구로 덮지 않는다.
            log.info("Feature not configured: {}", e.getMessage());
            model.addAttribute("errorMessage", messageSource.getMessage(
                    e.requirement().messageKey(), null, LocaleContextHolder.getLocale()));
            return "fragments/message-error :: message";
        } catch (LlmBackpressureException e) {
            log.warn("LLM backpressure: {}", e.getMessage());       // 고장이 아니라 잠시 꽉 찬 것 — 기다리면 된다고 말한다
            model.addAttribute("errorMessage", messageSource.getMessage(
                    "error.llm.backpressure", null, LocaleContextHolder.getLocale()));
            return "fragments/message-error :: message";
        } catch (Exception e) {
            log.error("Chat error", e);
            return "fragments/message-error :: message";
        }
        response.setHeader("HX-Trigger", "refreshThreadList");
        return "fragments/message-assistant :: message";
    }

    // ── REST API ──────────────────────────────────────────────────────

    @PostMapping("/api/v1/chat")
    @ResponseBody
    public ResponseEntity<ChatResponse> chatApi(ThreadContext ctx, @RequestBody ChatRequest request) {
        if (request.question() == null || request.question().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        try (var stay = versions.stay()) {
            return ResponseEntity.ok(agentService.chat(ctx, normalize(request)));
        }
    }

    /**
     * 응답 모드를 <b>저장될 값</b>으로 확정한다 — 라디오 파라미터(있으면 우선)와 hidden 필드 중
     * 하나를 고르고, 운영자가 꺼 둔 모드는 {@link SettingsService#effectiveResponseMode}로 강등한다.
     *
     * <p>라디오가 비었을 때 폼을 그대로 돌려주던 예전 구현은 <b>운영자 스위치를 통째로 비껴갔다</b> —
     * 그 경로(직접 만든 POST, 라디오 없는 클라이언트)에서는 hidden 필드의 값이 검사 없이 흘러갔다.
     * 이제 두 경우 모두 같은 판정을 지난다.
     *
     * <p>강등을 여기서 하는 이유는 {@code ChatForm} 이 레코드라 설정 계층에 닿을 수 없기 때문이다
     * (Direct 배타 가드는 요청 자체에서 파생되므로 레코드 안에 있다). HTMX·SSE 두 경로가 모두
     * 이 메서드를 지나므로 저장되는 {@code response_mode} 도 실제로 답한 모드와 일치한다.
     *
     * <p><b>문서 버전도 여기서 정해진다</b>({@link #conversationVersion}) — 이미 있는 대화면 폼의 값이 아니라 그 대화의 버전이다.
     */
    private ChatForm normalize(String userId, ChatForm form, String responseModeRadio) {
        String raw = (responseModeRadio == null || responseModeRadio.isBlank())
                ? form.responseMode()
                : responseModeRadio;
        ResponseMode selected = settingsService.effectiveResponseMode(ResponseMode.parse(raw));
        return new ChatForm(
                form.question(),
                form.threadId(),
                conversationVersion(threadMetaService.findById(userId, form.threadId()).orElse(null), form.version()),
                routingModeOf(form.routingMode()).name(),
                form.directMode(),
                form.tags(),
                selected.name(),
                form.excludeHistory());
    }

    /**
     * 화면의 대화가 쓰는 문서 버전 — <b>대화 하나에 버전 하나</b>다(DOCUMENT_VERSION_DESIGN §6.1). 첫 메시지가 정하고, 그 뒤로는 폼이 무엇을 보내든
     * 저장된 값이 이긴다: 도중에 바뀌면 앞 버전의 답변이 이력으로 실려 다음 답변에 섞인다. REST({@code /api/v1/chat})는 대화 행이 없어 요청의
     * 버전을 그대로 쓰고, 섞이는 것은 이력 조회가 막는다.
     *
     * @param requested 폼이 보낸 버전 — 대화가 아직 없을 때만 쓴다. 없으면 기본 버전
     */
    private String conversationVersion(ThreadMeta meta, String requested) {
        String stored = meta == null ? null : meta.version();
        return versions.resolve(stored == null || stored.isBlank() ? requested : stored);
    }

    /** 이름이 맞으면 그 전략, 비었거나 모르는 이름이면 배포의 기본값({@code LLM_ROUTING_MODE}). */
    private RoutingMode routingModeOf(String name) {
        for (RoutingMode m : RoutingMode.values()) if (m.name().equals(name)) return m;
        return defaultRoutingMode();
    }

    private RoutingMode defaultRoutingMode() {
        RoutingMode m = llmRouter.getDefaultMode();
        return m == null ? RoutingMode.COST_FIRST : m;
    }

    /** 대화 행을 만들고(있으면 그대로) 이번 전송의 태그와 전략을 남긴다 — 다시 열었을 때 마지막으로 쓴 그대로 보이게. */
    private void rememberThread(String userId, ChatForm form) {
        threadMetaService.getOrCreate(userId, form.threadId(), form.version());
        threadMetaService.updateTags(userId, form.threadId(), form.selectedTags());
        threadMetaService.rememberRoutingMode(userId, form.threadId(), RoutingMode.valueOf(form.routingMode()));
    }

    /**
     * REST 요청의 버전을 실제 이름으로 풀고({@code latest} = 기본 버전), 응답 모드에 같은 운영자 스위치를 적용한다 — 채팅 UI 를 거치지 않는 경로라
     * 버튼 감추기가 존재하지 않고, 서버 판정만이 유일한 관문이다({@code ChatRequest} 의 Direct 배타
     * 가드와 같은 자리, 다른 이유). 항상 새 레코드를 만들어 compact 생성자의 기존 가드도 다시 지난다.
     */
    private ChatRequest normalize(ChatRequest request) {
        return new ChatRequest(
                request.question(),
                versions.resolve(request.version()),
                request.threadId(),
                request.routingMode() == null ? defaultRoutingMode() : request.routingMode(),
                request.directMode(),
                request.selectedTags(),
                settingsService.effectiveResponseMode(request.responseMode()),
                request.excludeHistory());
    }

    /**
     * 입력 중 추천 목록. {@code threadId} 는 화면이 폼의 hidden 값을 그대로 보낸다 — 세션의
     * {@code ThreadContext.threadId()} 가 아니다(그 값은 어떤 컨트롤러도 읽지 않는다, CLAUDE.md).
     * 이 값으로 항목의 {@code origin} 이 갈리고(현재 대화 = 이동, 나머지 = 재사용), 비워 보내면
     * 전부 재사용 항목으로만 나온다.
     *
     * <p>범위는 언제나 공유(모든 사용자의 턴)이고 <b>HTTP 로 받지 않는다</b>. 예전에는 {@code scope} 파라미터를
     * 선언해 놓고 값을 읽지 않았고(받되 읽지 않는 손잡이는 {@code ?scope=me} 가 동작한다고 믿게 만든다), 그 뒤에도
     * 서비스·저장소에 남아 있던 "내 질문만" 축은 도달할 수 없어 2026-10-12 에 걷어냈다. 되살리려면 화면 토글과 함께
     * 기본 배포(no-auth {@code guest-identity=shared})의 공유 게스트 id 부터 풀어야 한다: 방문자 전원이 같은
     * {@code user_id} 라 그 필터가 아무것도 걸러내지 못하며, {@link QuestionReuseService#originOf} 가 같은 이유로
     * {@code elsewhere} 로 접는다. 출처 구분은 필터가 아니라 항목마다 붙는 {@code origin} 배지가 한다.
     */
    @GetMapping("/api/v1/questions/suggest")
    @ResponseBody
    public List<QuestionReuseService.Suggestion> suggestQuestions(
            ThreadContext ctx,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "threadId", required = false) String threadId,
            @RequestParam(name = "version", required = false) String version,
            @RequestParam(name = "limit", defaultValue = "12") int limit) {
        if (questionReuseService == null || q == null || q.strip().length() < 2) return List.of();
        // 이전 질문 제안은 최대 20개 (요청이 더 크게 와도 서버에서 자른다; 목록 상자는 220px 에서 스크롤)
        int bounded = Math.max(1, Math.min(limit, MAX_QUESTION_SUGGESTIONS));
        return questionReuseService.suggest(ctx.userId(), threadId, reuseVersion(ctx.userId(), threadId, version), q, bounded);
    }

    /** 추천·재사용이 보는 버전 — 이미 있는 대화면 그 대화의 버전, 아니면 화면이 고른 버전. */
    private String reuseVersion(String userId, String threadId, String requested) {
        ThreadMeta meta = threadId == null || threadId.isBlank() ? null
                : threadMetaService.findById(userId, threadId).orElse(null);
        return conversationVersion(meta, requested);
    }

    /**
     * 추천 항목을 실제로 재사용한다. 범위는 {@code suggest} 와 같은 이유로 언제나 공유이며 HTTP 로 받지 않는다.
     */
    @PostMapping("/api/v1/questions/reuse")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> reuseQuestionAnswer(
            ThreadContext ctx,
            @RequestParam("turnId") long turnId,
            @RequestParam("threadId") String threadId,
            @RequestParam(name = "version", required = false) String requestedVersion) {
        if (questionReuseService == null) {
            return ResponseEntity.ok(Map.of(
                "reused", false,
                "fallback", true,
                "message", "질문 재사용 기능을 사용할 수 없습니다."));
        }

        try (var stay = versions.stay()) {
            return reuse(ctx, turnId, threadId, reuseVersion(ctx.userId(), threadId, requestedVersion));
        }
    }

    private ResponseEntity<Map<String, Object>> reuse(ThreadContext ctx, long turnId, String threadId, String version) {
        QuestionReuseService.ReuseLookup lookup =
            questionReuseService.reuseLookup(turnId, version);
        if (!lookup.reusable()) {
            return ResponseEntity.ok(Map.of(
                "reused", false,
                "fallback", true,
                "question", lookup.question() == null ? "" : lookup.question(),
                "message", lookup.reason() == null ? "검증에 실패하여 일반 질의로 전환합니다." : lookup.reason()));
        }

        // 재사용 턴이 그 대화의 첫 메시지일 수 있다 — HTMX/SSE 경로처럼 thread_meta 행을 먼저 보장한다.
        // 없으면 사이드바 목록에 안 뜨고, /chat/{threadId} 를 다시 열면 meta 가 null 이라 턴을 싣지
        // 않아 대화가 사라진 것처럼 보인다(일반 메시지를 한 번 보내야 비로소 나타났다). 제목 생성도
        // 이 행이 있어야 돈다(generateTitleAsync 는 meta 가 없으면 그냥 돌아간다).
        threadMetaService.getOrCreate(ctx.userId(), threadId, version);
        String askedAt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC).format(Instant.now());
        // 재사용 턴은 원본 답변을 그대로 싣는 턴이라, 그 답변이 어떻게 만들어졌는지 — 응답 모드·
        // 검색 축(Direct 여부)·태그 스코프 — 도 원본에서 복사한다. 다른 채팅 경로가 요청 값이 아니라
        // result.responseMode() 를 저장하는 것과 같은 규칙이다: 저장된 값이 두 글자 표기·좋아요
        // 프리필·다음 턴의 이력 렌더를 정한다. 예전에는 자리표시자('M', direct 0, 태그 없음)를 썼고,
        // 그래서 좋아요한 Direct 답변을 재사용한 턴이 새로고침 뒤 [RN] 으로 찍혀 출처가 없는 이유가
        // 화면 어디에도 없었다. parse() 를 거치는 이유는 원본이 구 'M'/'L'·NULL 일 수 있어서다 —
        // 화면이 그 값들을 N 으로 읽으므로 저장도 같은 이름으로 한다.
        String responseMode = ResponseMode.parse(lookup.responseMode()).name();
        long savedTurnId = memoryService.addTurn(
            ctx.userId(), threadId,
            lookup.question(), "",
            askedAt, 0, 0, 0,
            "db-reuse", 0, responseMode, lookup.selectedTags(), lookup.directMode(), lookup.sourceTurnId());
        memoryService.saveDocVersion(savedTurnId, version);
        // 새 턴의 질문은 이미 다듬은 문장이다(QuestionReuseService.reuseLookup) — 다시 다듬을 것이 없다는 표시만 남긴다
        // (같은 문장을 한 번 더 저장하지 않는다 — 화면엔 한 줄로 보이고, 다시 다듬으려는 시도도 생기지 않는다).
        memoryService.markClarifiedQuestionTried(savedTurnId);
        // §6.31 — 원본 답변이 이력 없이 만들어졌으면 그 사실도 복사한다(모드·검색 축·태그와 같은 규칙 — 버블 표시가 원본과 같게).
        if (lookup.excludeHistory()) memoryService.markHistoryExcluded(savedTurnId);
        questionReuseService.cloneTurnSources(lookup.sourceTurnId(), savedTurnId, ctx.userId(), threadId);
        threadMetaService.generateTitleAsync(ctx.userId(), threadId, version, lookup.question());

        // responseMode/directMode(+ 이력 제외 표시)를 함께 내려 화면이 같은 표기를 달게 한다 — 폼에 선택된
        // 모드로 그리면 새로고침(서버 렌더)과 어긋난다.
        return ResponseEntity.ok(Map.ofEntries(
            Map.entry("reused", true),
            Map.entry("turnId", savedTurnId),
            Map.entry("question", lookup.question()),
            Map.entry("answer", lookup.answer()),
            Map.entry("sources", questionReuseService.sourceRefsForTurn(lookup.sourceTurnId())),
            Map.entry("sourceChunkIds", lookup.sourceChunkIds()),
            Map.entry("sourceTurnId", lookup.sourceTurnId()),
            Map.entry("provider", "db-reuse"),
            Map.entry("responseMode", responseMode),
            Map.entry("directMode", lookup.directMode()),
            Map.entry("excludeHistory", lookup.excludeHistory())));
    }

    /**
     * Full untruncated chunk text for the chat 출처 badge's click-to-expand "원문 보기" modal — the
     * badge itself only ever carries the truncated hover-preview text (§UI 출처 hover 미리보기 길이).
     * Not admin-gated: document/curated-Q&A storage is shared with no per-user isolation, and any
     * indexed content here is already reachable indirectly through chat retrieval, so a direct
     * lookup by (unguessable) chunk id exposes nothing new.
     */
    @GetMapping("/api/v1/chunks/{chunkId}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> chunkFullText(@PathVariable String chunkId) {
        String text = questionReuseService == null ? null : questionReuseService.chunkFullText(chunkId);
        if (text == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "청크를 찾을 수 없습니다."));
        }
        return ResponseEntity.ok(Map.of("content", text));
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private void populateChatModel(Model model, String userId, String threadId, String version, ThreadMeta meta) {
        model.addAttribute("threadId", threadId);
        model.addAttribute("version", version);
        // 첫 메시지를 보내면 대화의 버전이 정해진다 — 그 뒤로는 고르는 칸을 잠그고 "다른 버전으로 새 대화"를 보인다.
        model.addAttribute("versionLocked", meta != null);
        model.addAttribute("docVersions", versions.names());
        model.addAttribute("meta", meta);
        model.addAttribute("threads", threadMetaService.getAll(userId));
        model.addAttribute("activeThreadId", threadId);
        model.addAttribute("hasLocalProvider", llmRouter.hasLocalProvider());
        model.addAttribute("localOnlyDeployment", llmRouter.getDefaultMode() == RoutingMode.LOCAL_ONLY);
        model.addAttribute("routingMode", meta != null ? meta.routingMode() : defaultRoutingMode().name());
        model.addAttribute("creativeModeEnabled", settingsService.creativeModeEnabled());
        model.addAttribute("sourcePreviewEnabled", settingsService.sourcePreviewEnabled());
        model.addAttribute("retrievalMetricsEnabled", settingsService.retrievalMetricsEnabled());
        model.addAttribute("maxQuestionChars", questionLimit != null
                ? questionLimit.configuredMax() : PromptInjectionGuard.MAX_CHAT_QUESTION_LEN);
    }
}
