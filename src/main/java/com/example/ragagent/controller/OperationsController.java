package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.llm.BackgroundLlmConcurrencyTracker;
import com.example.ragagent.llm.BackgroundUsage;
import com.example.ragagent.llm.CircuitBreaker;
import com.example.ragagent.llm.EmbeddingConcurrencyTracker;
import com.example.ragagent.llm.LlmPing;
import com.example.ragagent.llm.LlmProvider;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ModelServerWatch;
import com.example.ragagent.llm.TrackingEmbeddingModel;
import com.example.ragagent.model.LlmProviderReport;
import com.example.ragagent.repository.LlmUsageRepository;
import com.example.ragagent.repository.MemoryRepository;
import com.example.ragagent.service.CuratedQaService;
import com.example.ragagent.service.MemoryService;
import com.example.ragagent.service.PostAnswerService;
import com.example.ragagent.service.QuestionReuseService;
import com.example.ragagent.service.ThreadMetaService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Thread management, LLM usage stats: UI pages, HTMX fragments,
 * and REST /api/v1/health + /api/v1/llm/usage.
 */
@Controller
public class OperationsController {

    /** The embedding entry's usage key and displayed name on all three usage surfaces (card,
     *  table, chart). llm-usage.html's chart matches it literally to stack embedding separately. */
    private static final String EMBED = TrackingEmbeddingModel.PROVIDER_NAME;

    private final ThreadMetaService threadMetaService;
    private final MemoryService memoryService;
    private final LlmUsageRepository usageRepo;
    private final AppProperties props;
    private final CircuitBreaker circuitBreaker;
    private final AuditLogger auditLogger;
    private final CuratedQaService curatedQaService;
    private final LlmRouter llmRouter;
    private final EmbeddingConcurrencyTracker embeddingConcurrencyTracker;
    private final BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker;
    /** ObjectProvider로 받는다 — ChatController와 같은 이유(이 빈이 없는 슬라이스 테스트 컨텍스트). */
    private final QuestionReuseService questionReuseService;
    /** 같은 이유로 ObjectProvider — 없으면 추가 질문 엔드포인트는 늘 204 다. */
    private final PostAnswerService postAnswerService;

    public OperationsController(ThreadMetaService threadMetaService,
                                MemoryService memoryService,
                                LlmUsageRepository usageRepo,
                                AppProperties props,
                                CircuitBreaker circuitBreaker,
                                AuditLogger auditLogger,
                                CuratedQaService curatedQaService,
                                LlmRouter llmRouter,
                                EmbeddingConcurrencyTracker embeddingConcurrencyTracker,
                                BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker,
                                ObjectProvider<QuestionReuseService> questionReuseService,
                                ObjectProvider<PostAnswerService> postAnswerService) {
        this.threadMetaService = threadMetaService;
        this.memoryService = memoryService;
        this.usageRepo = usageRepo;
        this.props = props;
        this.circuitBreaker = circuitBreaker;
        this.auditLogger = auditLogger;
        this.curatedQaService = curatedQaService;
        this.llmRouter = llmRouter;
        this.embeddingConcurrencyTracker = embeddingConcurrencyTracker;
        this.backgroundConcurrencyTracker = backgroundConcurrencyTracker;
        this.questionReuseService = questionReuseService.getIfAvailable();
        this.postAnswerService = postAnswerService.getIfAvailable();
    }

    /** 서버에 닿는가 — 세터 주입(이 빈이 없는 슬라이스 테스트에서는 등록된 용량만 센다). */
    private ModelServerWatch serverWatch;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setServerWatch(ModelServerWatch serverWatch) {
        this.serverWatch = serverWatch;
    }

    // ── Page ──────────────────────────────────────────────────────────

    // ── Thread management ─────────────────────────────────────────────

    @PatchMapping("/ui/threads/{threadId}/routing-mode")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateRoutingMode(ThreadContext ctx, @PathVariable String threadId,
                                   @RequestParam String routingMode) {
        threadMetaService.updateRoutingMode(ctx.userId(), threadId, routingMode);
        auditLogger.log("thread.routing-mode", threadId, Map.of("mode", routingMode));
    }

    @PatchMapping("/ui/threads/{threadId}/title")
    public String updateTitle(ThreadContext ctx, @PathVariable String threadId,
                              @RequestParam String title, Model model) {
        String userId = ctx.userId();
        threadMetaService.updateTitle(userId, threadId, title);
        model.addAttribute("thread", threadMetaService.findById(userId, threadId).orElse(null));
        model.addAttribute("activeThreadId", threadId);
        return "fragments/thread-item :: item";
    }

    /**
     * Deletes a whole conversation. Retracts the curated-Q&A entries this thread's turns produced
     * <b>first</b>, for the same reason {@link #deleteTurn} does it for a single turn: a curated
     * row is linked to its turn by a copy of the id, not a foreign key, so without this the row
     * and its vectors outlive the conversation and keep contributing to search (§6.25).
     *
     * <p>Order matters only in one direction — the retraction reads {@code curated_qa} by
     * (userId, threadId) and never touches {@code conversation_turns}, but running it first keeps
     * this path identical in shape to {@code deleteTurn}, where the ownership read genuinely must
     * precede the delete.
     */
    @DeleteMapping("/ui/threads/{threadId}")
    @ResponseBody
    public ResponseEntity<Void> deleteThread(ThreadContext ctx, @PathVariable String threadId) {
        String userId = ctx.userId();
        int curatedRetracted = curatedQaService.onThreadDeleted(userId, threadId);
        memoryService.clearHistory(userId, threadId);
        threadMetaService.delete(userId, threadId);
        auditLogger.log("thread.delete", threadId, Map.of("curatedRetracted", curatedRetracted));
        return ResponseEntity.ok().build();
    }

    @GetMapping("/ui/threads")
    public String threadList(ThreadContext ctx,
                             @RequestParam(required = false) String activeThreadId, Model model) {
        model.addAttribute("threads", threadMetaService.getAll(ctx.userId()));
        model.addAttribute("activeThreadId", activeThreadId);
        return "fragments/thread-list :: list";
    }

    // ── Turn feedback (like/dislike) ─────────────────────────────────────

    private static final Set<String> VALID_FEEDBACK = Set.of("LIKE", "DISLIKE", "NONE");

    /**
     * DISLIKE is a hard-exclusion signal consumed by MemoryRepository.getHistory() — disliked
     * turns drop out of future prompt context.
     *
     * <p>LIKE writes nothing but the feedback value (§10.11). It used to promote the turn straight
     * into the curated-Q&A search axis, which made this endpoint an unreviewed door into the search
     * corpus; the chat UI now offers to open a 지식 제안 instead, and an admin's approval is what
     * creates the curated entry. What still reads the stored LIKE is the chat UI's own button state
     * (and the 지식 제안 prefill it opens). Reuse does not: {@code QuestionReuseRepository} excludes
     * a Direct turn regardless of feedback, and only DISLIKE filters a turn out there.
     */
    @PatchMapping("/ui/threads/{threadId}/turns/{turnId}/feedback")
    @ResponseBody
    public ResponseEntity<Void> updateTurnFeedback(ThreadContext ctx, @PathVariable String threadId,
                                                    @PathVariable long turnId, @RequestParam String feedback) {
        String normalized = feedback == null ? "" : feedback.strip().toUpperCase();
        if (!VALID_FEEDBACK.contains(normalized)) {
            throw new IllegalArgumentException("feedback must be one of " + VALID_FEEDBACK);
        }
        String userId = ctx.userId();
        var existing = memoryService.getFeedback(userId, threadId, turnId);
        if (existing.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        String dbValue = "NONE".equals(normalized) ? null : normalized;
        memoryService.updateFeedback(userId, threadId, turnId, dbValue);

        String previous = existing.get().feedback() == null ? "NONE" : existing.get().feedback();
        auditLogger.log("turn.feedback", threadId, Map.of(
                "turnId", turnId,
                "from", previous,
                "to", normalized));
        return ResponseEntity.noContent().build();
    }

    /**
     * Deletes one turn (question + answer) from a conversation — offered by the chat UI when 싫어요
     * is clicked, which is the only place that asks for it.
     *
     * <p>The UI asks <em>before</em> recording the feedback, so deleting and disliking are exclusive:
     * a plain DISLIKE hard-excludes the turn from future prompt context but keeps it in the
     * transcript ({@code MemoryRepository.getHistory()}), while this endpoint removes the exchange
     * outright and leaves no feedback to record. Ownership is enforced the same way as the feedback
     * endpoint above — {@code getFeedback(userId, threadId, turnId)} returns empty for any turn that
     * is not this user's, so a 404 covers both "missing" and "not yours".
     *
     * <p>A curated entry created from this turn (via an approved 지식 제안) is retracted here — it
     * is linked to the turn by a copy of the id rather than a foreign key, so it would otherwise
     * keep feeding search from an exchange that no longer exists. The retraction is unconditional
     * now: §10.11 decoupled the entry's existence from the turn's feedback value, so checking for
     * LIKE first would miss every entry whose author later changed their mind about the message.
     */
    @DeleteMapping("/ui/threads/{threadId}/turns/{turnId}")
    @ResponseBody
    public ResponseEntity<Void> deleteTurn(ThreadContext ctx, @PathVariable String threadId,
                                           @PathVariable long turnId) {
        String userId = ctx.userId();
        var existing = memoryService.getFeedback(userId, threadId, turnId);
        if (existing.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        curatedQaService.onTurnDeleted(userId, threadId, turnId);
        if (!memoryService.deleteTurn(userId, threadId, turnId)) {
            return ResponseEntity.notFound().build();
        }
        auditLogger.log("turn.delete", threadId, Map.of("turnId", turnId));
        return ResponseEntity.noContent().build();
    }

    /** Hides one image from a chat turn (owner-scoped to userId + threadId). */
    @PatchMapping("/ui/threads/{threadId}/turns/{turnId}/images/exclude")
    @ResponseBody
    public ResponseEntity<Void> excludeTurnImage(ThreadContext ctx, @PathVariable String threadId,
                                                  @PathVariable long turnId, @RequestParam String imageRef) {
        String userId = ctx.userId();
        if (imageRef == null || imageRef.isBlank()) {
            throw new IllegalArgumentException("imageRef is required");
        }
        if (memoryService.getFeedback(userId, threadId, turnId).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        memoryService.excludeTurnImageRef(userId, threadId, turnId, imageRef);
        auditLogger.log("turn.image.exclude", threadId, Map.of("turnId", turnId, "imageRef", imageRef));
        return ResponseEntity.noContent().build();
    }

    /**
     * Hides one source chunk from a chat turn's 출처 목록 (owner-scoped, same shape as
     * {@link #excludeTurnImage}).
     *
     * <p>표시 전용이다 — 이 답변이 그 청크를 근거로 만들어졌다는 사실은 그대로이므로 재사용 검증은
     * 계속 그 청크를 본다({@code QuestionReuseRepository.hideSourceRef}). 사용자가 목록을 정리한
     * 것과 "이 답변이 아직 유효한가"는 다른 질문이다.
     */
    @PatchMapping("/ui/threads/{threadId}/turns/{turnId}/sources/exclude")
    @ResponseBody
    public ResponseEntity<Void> excludeTurnSource(ThreadContext ctx, @PathVariable String threadId,
                                                  @PathVariable long turnId, @RequestParam String chunkId) {
        if (chunkId == null || chunkId.isBlank()) {
            throw new IllegalArgumentException("chunkId is required");
        }
        if (questionReuseService == null) {
            return ResponseEntity.notFound().build();
        }
        String userId = ctx.userId();
        if (memoryService.getFeedback(userId, threadId, turnId).isEmpty()) {
            return ResponseEntity.notFound().build();   // 없는 턴이거나 남의 턴
        }
        if (!questionReuseService.hideSourceForTurn(turnId, userId, threadId, chunkId)) {
            return ResponseEntity.notFound().build();   // 그 턴의 출처가 아니거나 이미 숨김
        }
        auditLogger.log("turn.source.exclude", threadId, Map.of("turnId", turnId, "chunkId", chunkId));
        return ResponseEntity.noContent().build();
    }

    /**
     * 답변 뒤에 만든 것 — 다듬은 질문(원문과 다를 때만)과 이어서 물어볼 만한 질문 — 을 기다렸다 돌려준다
     * ({@code PostAnswerService.awaitExtras}). 채팅 화면이 답변 직후 한 번 부르고, 대화를 다시 열 때는
     * {@code waitMs=0} 으로 지금 있는 것만 묻는다 — 그때는 대화마다 저장된 마지막 답변의 추가 질문
     * (V8 {@code thread_follow_up})이 나온다.
     *
     * <p><b>204 가 정상 응답의 대부분이다</b> — 대상이 아니던 턴, 설정이 꺼진 경우, 결과를 아직 못 받은 경우, 마지막
     * 답변이 아닌 턴, 남의 턴. 이들을 가르지 않는 이유는 화면이 하는 일이 같고(아무것도 붙이지 않는다), 남의 턴인지
     * 알려 주면 턴 id 를 훑어볼 이유가 생기기 때문이다.
     */
    @GetMapping("/ui/threads/{threadId}/turns/{turnId}/extras")
    @ResponseBody
    public ResponseEntity<PostAnswerService.Extras> turnExtras(ThreadContext ctx, @PathVariable String threadId,
                                                               @PathVariable long turnId,
                                                               @RequestParam(defaultValue = "20000") long waitMs) {
        if (postAnswerService == null) return ResponseEntity.noContent().build();
        return postAnswerService.awaitExtras(turnId, ctx.userId(), threadId, Duration.ofMillis(Math.max(0, waitMs)))
                .filter(extras -> !extras.isEmpty())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    // ── LLM usage ─────────────────────────────────────────────────────

    @GetMapping("/llm-usage")
    public String llmUsagePage(Model model) {
        model.addAttribute("reports", buildProviderReports());
        return "llm-usage";
    }

    /** HTMX fragment — auto-refreshed every 30 s from the llm-usage page. */
    @GetMapping("/ui/llm-usage/cards")
    public String llmUsageCards(Model model) {
        model.addAttribute("reports", buildProviderReports());
        return "fragments/llm-usage-cards :: cards";
    }

    // ── REST API ──────────────────────────────────────────────────────

    /** 이 프로세스의 기동 id — 클래스가 올라갈 때 한 번 만든다. */
    public static final String BOOT_ID = java.util.UUID.randomUUID().toString();

    @GetMapping("/api/v1/health")
    @ResponseBody
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "service", "rag-agent",
                "timestamp", Instant.now().toString(),
                // 기동마다 새 값 — 재시작 화면이 바뀌는 것으로 끝을 안다(FIRST_RUN_SETUP_DESIGN §5.4). 공개해도 되는 값이다.
                "bootId", BOOT_ID
        );
    }

    /**
     * In-flight vs. capacity for the "main" LOCAL LLM tier ({@code role=LOCAL, priority=1}),
     * polled by the header's {@code LLM: inUse/capacity} indicator every ~3s. {@code available=false}
     * (no {@code inUse}/{@code capacity}) when no such provider is currently available — the
     * indicator hides itself in that case rather than showing a meaningless {@code 0/0}.
     *
     * <p>{@code inUse} folds in {@link EmbeddingConcurrencyTracker#get()} and {@link
     * BackgroundLlmConcurrencyTracker#get()} — embedding calls (indexing or query-time) and
     * indexing/background chat LLM calls (keyword+context extraction, MD correction, TXT
     * structuring, summarization, title generation, indexing-time Vision) never acquire {@link
     * LlmRouter}'s chat concurrency permits, so without these the indicator would sit at 0 during
     * indexing no matter how busy the LOCAL model actually is. The combined total is clamped to
     * {@code capacity} so the display never shows something like {@code 5/3} — neither embedding
     * concurrency (`EMBED_MAX_CONCURRENT_BATCHES`, possibly a different endpoint entirely) nor
     * background LLM concurrency (`app.indexing.max-concurrent-llm-calls`) shares the chat tier's
     * budget, so a raw sum could otherwise exceed it.
     *
     * <p>닿지 않는 것으로 확인된 서버는 용량에서 뺀다({@link ModelServerWatch} — 결과가 낡았으면 뒤에서 다시 묻는다). {@code llm}·
     * {@code embedding} 은 상태 점이 읽는 {@link ModelServerWatch.State} 이름이다.
     */
    @GetMapping("/api/v1/llm/concurrency")
    @ResponseBody
    public Map<String, Object> getLlmConcurrency() {
        if (serverWatch != null) serverWatch.refreshIfStale();
        return (serverWatch == null ? llmRouter.localTier1Concurrency() : llmRouter.localTier1Concurrency(serverWatch::isDown))
                .<Map<String, Object>>map(s -> {
                    int inUse = Math.min(s.capacity(),
                            s.inUse() + embeddingConcurrencyTracker.get() + backgroundConcurrencyTracker.get());
                    return Map.of(
                            "available", true,
                            "inUse", inUse,
                            "capacity", s.capacity(),
                            "blockedSeconds", s.blockedSeconds(),
                            "llm", (serverWatch == null ? ModelServerWatch.State.UNKNOWN : serverWatch.localLlm()).name(),
                            "embedding", (serverWatch == null ? ModelServerWatch.State.UNKNOWN : serverWatch.embedding()).name());
                })
                .orElseGet(() -> Map.of("available", false));
    }

    /** 연결·목록·상태 조회의 타임아웃(초). 헤더 표시기 폴링과 같은 리듬으로 불려도 쌓이지 않게 짧다. */
    private static final int PING_CONNECT_TIMEOUT_SECONDS = 3;
    private static final int PING_READ_TIMEOUT_SECONDS = 5;
    /** {@code deep=true} 의 1토큰 완성 읽기 타임아웃 기본·상한(초). */
    private static final int PING_INFERENCE_TIMEOUT_DEFAULT_SECONDS = 15;
    private static final int PING_INFERENCE_TIMEOUT_MAX_SECONDS = 60;

    /**
     * "로컬 LLM 이 살아 있는가" — {@link LlmPing} 이 세 단계(닿는가 / 모델이 로드됐는가 / 실제로
     * 추론이 되는가)를 따로 답한다. 대상은 헤더 표시기와 같은 {@code role=LOCAL, priority=1} 프로바이더
     * 전부이며, 없으면 {@code {"available": false}}.
     *
     * <p>{@code deep=true} 는 {@code max_tokens=1} 완성 한 번을 실제로 보낸다 — 이번 GPU 소실 같은
     * "서버는 살아 있는데 엔진이 죽은" 경우를 잡는 유일한 검사다. 관리자 전용으로 두지 않는 이유:
     * 채팅이 게스트에게 열려 있는 배포에서는 누구나 이미 전체 답변 생성을 시킬 수 있어, 1토큰 요청을
     * 그보다 엄격하게 막아도 얻는 것이 없다(속도 제한은 {@code default} 버킷이 그대로 건다).
     *
     * <p>모니터링 스크립트가 {@code curl -f} 로 쓸 수 있게 <b>하나라도 실패하면 503</b>, 전부 통과하면
     * 200 이다 — 본문은 두 경우 모두 같은 모양이다.
     */
    @GetMapping("/api/v1/llm/ping")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> pingLlm(
            @RequestParam(name = "deep", defaultValue = "false") boolean deep,
            @RequestParam(name = "timeoutSeconds", defaultValue = "" + PING_INFERENCE_TIMEOUT_DEFAULT_SECONDS)
            int timeoutSeconds) {
        List<LlmProvider> targets = llmRouter.localTier1Providers();
        if (targets.isEmpty()) {
            return ResponseEntity.ok(Map.of("available", false));
        }
        int inferenceTimeout = Math.max(1, Math.min(timeoutSeconds, PING_INFERENCE_TIMEOUT_MAX_SECONDS));
        List<LlmPing.Result> results = targets.stream()
                .map(p -> LlmPing.probe(p, deep,
                        PING_CONNECT_TIMEOUT_SECONDS, PING_READ_TIMEOUT_SECONDS, inferenceTimeout,
                        Math.max(0, circuitBreaker.secondsUntilUnblocked(p.name())),
                        isAdminRequest()))
                .toList();
        boolean ok = results.stream().allMatch(LlmPing.Result::ok);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", true);
        body.put("ok", ok);
        body.put("deep", deep);
        body.put("checkedAt", Instant.now().toString());
        body.put("providers", results);
        return ResponseEntity.status(ok ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    /** base-url 은 내부 호스트라 관리자 응답에만 싣는다 — 판정 자체는 누구에게나 같다. */
    private static boolean isAdminRequest() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated()
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    /** Provider-level daily / weekly / monthly summary + Circuit Breaker state, plus one embedding row (§6.6) and orphan rows (§6.8). */
    @GetMapping("/api/v1/llm/usage")
    @ResponseBody
    public List<UsageReport> getLlmUsage() {
        Map<String, Instant> blocked = circuitBreaker.getBlockedProviders();
        Stream<UsageReport> chatUsage = visibleChatProviders().stream()
                .map(cfg -> {
                    String name = cfg.name();
                    Instant until = blocked.get(name);
                    return new UsageReport(
                            name,
                            cfg.type(),
                            cfg.model(),
                            usageRepo.getDaily(name),
                            usageRepo.getWeekly(name),
                            usageRepo.getMonthly(name),
                            until != null ? until.toString() : null
                    );
                });
        UsageReport embedUsage = new UsageReport(
                EMBED,
                "EMBEDDING",
                props.embeddingSafe().model(),
                usageRepo.getDaily(EMBED),
                usageRepo.getWeekly(EMBED),
                usageRepo.getMonthly(EMBED),
                null
        );
        Stream<UsageReport> backgroundUsage = backgroundCategories().stream()
                .map(prefix -> new UsageReport(
                        BackgroundUsage.label(prefix),
                        "BACKGROUND",
                        backgroundModelLabel(prefix),
                        usageRepo.getDailyByPrefix(prefix),
                        usageRepo.getWeeklyByPrefix(prefix),
                        usageRepo.getMonthlyByPrefix(prefix),
                        null
                ));
        Stream<UsageReport> orphanUsage = orphanProviderNames().stream().sorted()
                .map(name -> new UsageReport(
                        name,
                        "ORPHAN",
                        null,
                        usageRepo.getDaily(name),
                        usageRepo.getWeekly(name),
                        usageRepo.getMonthly(name),
                        null
                ));
        return Stream.of(chatUsage, Stream.of(embedUsage), backgroundUsage, orphanUsage)
                .flatMap(s -> s).toList();
    }

    /** Daily token history per provider for Chart.js stacked bar chart, plus embedding (§6.6) and orphan (§6.8) rows. */
    @GetMapping("/api/v1/llm/usage/history")
    @ResponseBody
    public Map<String, List<LlmUsageRepository.DailyRow>> getLlmUsageHistory(
            @RequestParam(defaultValue = "30") int days) {
        int safeDays = Math.min(Math.max(days, 1), 365);
        Map<String, List<LlmUsageRepository.DailyRow>> history = new HashMap<>();
        for (AppProperties.ProviderConfig cfg : visibleChatProviders()) {
            history.put(cfg.name(), usageRepo.getDailyHistory(cfg.name(), safeDays));
        }
        history.put(EMBED, usageRepo.getDailyHistory(EMBED, safeDays));
        for (String prefix : backgroundCategories()) {
            history.put(BackgroundUsage.label(prefix), usageRepo.getDailyHistoryByPrefix(prefix, safeDays));
        }
        for (String name : orphanProviderNames()) {
            history.put(name, usageRepo.getDailyHistory(name, safeDays));
        }
        return history;
    }

    /**
     * Deletes all llm_usage rows for a genuinely orphaned provider name (§6.8) — one that
     * isn't in the current chat provider config and isn't the embedding row. Rejects (400)
     * any name still live in config so an operator can never wipe an
     * active provider's history through this endpoint. Scoped under /admin/** so it inherits
     * ROLE_ADMIN gating (SecurityConfig) and no-auth mode's automatic admin identity for
     * /admin/** paths (NoAuthAutoLoginFilter) with no new plumbing.
     */
    @DeleteMapping("/admin/llm-usage/{provider:.+}")
    public String deleteOrphanUsage(@PathVariable String provider, Model model) {
        if (!orphanProviderNames().contains(provider)) {
            throw new IllegalArgumentException("Not an orphan provider (still in config): " + provider);
        }
        int deleted = usageRepo.deleteByProvider(provider);
        auditLogger.log("llm-usage.delete-orphan", provider, Map.of("deletedRows", deleted));
        model.addAttribute("reports", buildProviderReports());
        return "fragments/llm-usage-cards :: cards";
    }

    // ── Response records ──────────────────────────────────────────────

    public record UsageReport(
            String provider,
            String type,
            String model,
            LlmUsageRepository.PeriodSummary daily,
            LlmUsageRepository.PeriodSummary weekly,
            LlmUsageRepository.PeriodSummary monthly,
            String blockedUntil
    ) {}

    // ── Helpers ───────────────────────────────────────────────────────

    /**
     * Chat provider cards/rows, one always-shown embedding card (§6.6), any background-usage
     * cards (conversation summarization, indexing keyword extraction/format correction,
     * thread title generation; only shown once they have history), plus any orphan cards
     * (§6.8). Embedding/background have no ProviderRole (role=null → no role badge) and are
     * never circuit-broken (blockedUntil=null) — the type badge ("EMBEDDING"/"BACKGROUND") is
     * what visually separates them from chat providers. Orphan cards similarly use
     * type="ORPHAN", are never "configured" (dims the card, reusing the existing opacity
     * styling), and set deletable=true so the fragment renders a delete button only for them.
     */
    private List<LlmProviderReport> buildProviderReports() {
        Map<String, Instant> blocked = circuitBreaker.getBlockedProviders();
        Stream<LlmProviderReport> chatReports = visibleChatProviders().stream()
                .map(cfg -> new LlmProviderReport(
                        cfg.name(),
                        cfg.type(),
                        cfg.role(),
                        cfg.model(),
                        usageRepo.getDaily(cfg.name()),
                        usageRepo.getWeekly(cfg.name()),
                        usageRepo.getMonthly(cfg.name()),
                        blocked.get(cfg.name()),
                        isConfigured(cfg),
                        false
                ));
        LlmProviderReport embedReport = new LlmProviderReport(
                EMBED,
                "EMBEDDING",
                null,
                props.embeddingSafe().model(),
                usageRepo.getDaily(EMBED),
                usageRepo.getWeekly(EMBED),
                usageRepo.getMonthly(EMBED),
                null,
                true,
                false
        );
        Stream<LlmProviderReport> backgroundReports = backgroundCategories().stream()
                .map(prefix -> new LlmProviderReport(
                        BackgroundUsage.label(prefix),
                        "BACKGROUND",
                        null,
                        backgroundModelLabel(prefix),
                        usageRepo.getDailyByPrefix(prefix),
                        usageRepo.getWeeklyByPrefix(prefix),
                        usageRepo.getMonthlyByPrefix(prefix),
                        null,
                        true,
                        false
                ));
        Stream<LlmProviderReport> orphanReports = orphanProviderNames().stream().sorted()
                .map(name -> new LlmProviderReport(
                        name,
                        "ORPHAN",
                        null,
                        null,
                        usageRepo.getDaily(name),
                        usageRepo.getWeekly(name),
                        usageRepo.getMonthly(name),
                        null,
                        false,
                        true
                ));
        return Stream.of(chatReports, Stream.of(embedReport), backgroundReports, orphanReports)
                .flatMap(s -> s).toList();
    }

    /**
     * Chat providers to surface in the cards/table/chart (§6.7). Configured (§isEnabled) providers
     * always show, even with zero usage. Unconfigured providers (missing api-key for a cloud
     * provider, or a blank base-url for any provider including LOCAL — see {@link
     * AppProperties.ProviderConfig#isEnabled()}) show only if they have historical usage — hides
     * never-used placeholder providers while preserving history for ones that were used and later
     * had their key/url removed. Applied once here so all three usage surfaces (cards, REST usage,
     * REST history) agree on the same visible set.
     */
    private List<AppProperties.ProviderConfig> visibleChatProviders() {
        Set<String> used = usageRepo.usedProviders();
        return props.llmSafe().providers().stream()
                .filter(cfg -> isConfigured(cfg) || used.contains(cfg.name()))
                .toList();
    }

    /** Delegates to {@link AppProperties.ProviderConfig#isEnabled()} — the same LOCAL-exempt
     *  api-key + always-required base-url check {@code LlmConfig.llmRouter()} uses to decide
     *  which providers actually get registered, so a provider never shows "정상" here unless
     *  it would truly answer a chat call. */
    private static boolean isConfigured(AppProperties.ProviderConfig cfg) {
        return cfg.isEnabled();
    }

    /**
     * {@link BackgroundUsage} categories (prefix, e.g. {@code "title:"}) with at least one recorded
     * call — conversation summarization, indexing keyword extraction/format correction, thread
     * title generation. One card/row per category, merged across whichever underlying LOCAL
     * provider(s) actually served each call (local/local-fast/local-2, §6.21) — an operator cares
     * about "how much did title generation cost", not which local slot happened to answer each
     * call, and splitting by provider name here previously produced confusing duplicate cards
     * (e.g. both {@code title:local} and {@code title:local-fast}) for what is really one workload.
     * Only categories with actual history are shown (unlike embedding's always-shown single row,
     * there's no single "current" background provider to default to, and several prefixes exist),
     * sorted for stable rendering.
     */
    private Set<String> backgroundCategories() {
        Set<String> used = usageRepo.usedProviders();
        Set<String> categories = new java.util.TreeSet<>();
        for (String prefix : BackgroundUsage.prefixes()) {
            if (used.stream().anyMatch(name -> name.startsWith(prefix))) {
                categories.add(prefix);
            }
        }
        return categories;
    }

    /**
     * Comma-joined underlying provider names (the part after the prefix) that contributed to a
     * background category, e.g. {@code "title:"} → {@code "local, local-fast"}. Shown in the
     * card/row's model-name slot in place of a real model name, since a merged category has no
     * single model — this is what actually answered the calls. In practice that is the LOCAL
     * tier(s), though nothing forces it: background calls route COST_FIRST, so a deployment with no
     * LOCAL provider falls through to a cloud one.
     */
    private String backgroundModelLabel(String prefix) {
        return usageRepo.usedProviderNamesWithPrefix(prefix).stream()
                .map(name -> name.substring(prefix.length()))
                .sorted()
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * Provider names with historical usage that don't correspond to any live config today
     * (§6.8) — a chat provider removed entirely from app.llm.providers. Embedding and background
     * usage are excluded — they're expected, ongoing usage, not stale config (embedding is one
     * model-less name, so there is no "old embedding model" row to orphan). Unlike §6.7's plain
     * inactive filter (which only hides/shows names still present in config), these are
     * actively surfaced so an operator can review and delete them.
     */
    private Set<String> orphanProviderNames() {
        Set<String> orphans = new HashSet<>(usageRepo.usedProviders());
        props.llmSafe().providers().forEach(cfg -> orphans.remove(cfg.name()));
        orphans.remove(EMBED);
        orphans.removeIf(BackgroundUsage::isBackground);
        return orphans;
    }
}
