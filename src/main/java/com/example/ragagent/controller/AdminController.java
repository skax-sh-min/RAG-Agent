package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.security.CurrentUser;
import com.example.ragagent.service.CuratedQuestionSuggester;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.ChunkReportService;
import com.example.ragagent.service.CuratedQaService;
import com.example.ragagent.service.CuratedSubmissionService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.RetrievalMetricsService;
import com.example.ragagent.service.RunningWork;
import com.example.ragagent.service.ThreadAdminService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin UI: vector-store collection/chunk viewer and editor (Chroma and sqlite-vec backends),
 * the §10.10 curated-Q&A moderation tab, and the 청크 추가 submission-review tab.
 */
@Controller
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final AdminService adminService;
    private final RagService   ragService;
    private final IndexingProgressService progressService;
    private final CuratedQaService curatedQaService;
    private final CuratedSubmissionService submissionService;
    private final RetrievalMetricsService retrievalMetricsService;
    private final ThreadAdminService threadAdminService;
    private final CuratedQuestionSuggester questionSuggester;
    private final ChunkReportService chunkReportService;
    private final AuditLogger auditLogger;
    private final CurrentUser currentUser;

    /**
     * 신고에서 수정안 만들기(6d) — 신고 상세가 폼을 보일지와 이 청크로 이미 만든 작업을 정한다. 세터 주입(슬라이스 테스트의 생성자를 흔들지 않게).
     * 둘 중 하나라도 없으면 폼을 그리지 않는다.
     */
    private com.example.ragagent.repository.ChangeJobRepository changeJobs;
    private com.example.ragagent.workflow.KnowledgeEditWorkflow knowledgeEdit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setChangeJobs(com.example.ragagent.repository.ChangeJobRepository changeJobs) {
        this.changeJobs = changeJobs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKnowledgeEdit(com.example.ragagent.workflow.KnowledgeEditWorkflow knowledgeEdit) {
        this.knowledgeEdit = knowledgeEdit;
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    public AdminController(AdminService adminService, RagService ragService,
                            IndexingProgressService progressService, CuratedQaService curatedQaService,
                            CuratedSubmissionService submissionService,
                            RetrievalMetricsService retrievalMetricsService,
                            ThreadAdminService threadAdminService,
                            CuratedQuestionSuggester questionSuggester,
                            ChunkReportService chunkReportService,
                            AuditLogger auditLogger,
                            CurrentUser currentUser) {
        this.adminService = adminService;
        this.ragService   = ragService;
        this.progressService = progressService;
        this.curatedQaService = curatedQaService;
        this.submissionService = submissionService;
        this.retrievalMetricsService = retrievalMetricsService;
        this.threadAdminService = threadAdminService;
        this.questionSuggester = questionSuggester;
        this.chunkReportService = chunkReportService;
        this.auditLogger = auditLogger;
        this.currentUser = currentUser;
    }

    // ── Page ─────────────────────────────────────────────────────────────────

    @GetMapping("/admin")
    public String adminPage(ThreadContext ctx,
                            @RequestParam(required = false) String chunk,
                            Model model) {
        var result = adminService.listCollections();
        model.addAttribute("collections",     result.items());
        model.addAttribute("chromaAvailable", result.available());
        model.addAttribute("vectorStore",     adminService.vectorStoreView());
        List<DocumentInfo> documents = ragService.listDocuments(ctx.userId());
        model.addAttribute("documents",       documents);
        Map<String, String> collectionOf = new HashMap<>();
        documents.forEach(d -> collectionOf.put(d.version(), adminService.collectionFor(d.version())));
        model.addAttribute("collectionOf",    collectionOf);
        if (chunk != null && !chunk.isBlank()) openChunkOnLoad(chunk.strip(), model);
        return "admin";
    }

    /**
     * 채팅의 「청크 수정」(관리자에게만 보이는 §10.14 신고 버튼)이 새 탭으로 보낸 청크를 열
     * 준비를 한다. <b>분기가 서버에 있는 이유</b>는 채팅이 청크 id 말고는 아무것도 모르기
     * 때문이다 — 어느 컬렉션인지도, 큐레이션 축인지도 여기서만 알 수 있다.
     *
     * <p><b>큐레이션 청크는 청크 편집기로 보내지 않는다.</b> 거기서는 요약·키워드가 읽기 전용이고
     * (단일 출처가 {@code curated_qa} 컬럼이다), 본문은 입력이 되지만 「이 청크만 재인덱싱」이
     * {@link #reindexChunk} 를 거쳐 {@code reembedRow()} 로 가면서 그 편집을 <b>그 자리에서
     * 되돌린다</b>. 고칠 수 있는 자리는 큐레이션 Q&amp;A 패널 하나다.
     *
     * <p>못 찾으면 페이지는 평소대로 열리고 화면이 그렇게 말한다 — 조용히 아무 일도 없는 것이
     * 가장 나쁘다(FTS 미가용 배포이거나 이미 지워진 청크일 수 있다).
     */
    private void openChunkOnLoad(String chunkId, Model model) {
        var location = chunkReportService.locate(chunkId);
        if (location.isEmpty()) {
            model.addAttribute("openChunkMissing", chunkId);
            return;
        }
        String version = location.get().version();
        if (CuratedQaService.CURATED_VERSION.equals(version)) {
            var rowId = CuratedQaService.rowIdOf(location.get().docId());
            if (rowId.isPresent()) model.addAttribute("openCuratedId", rowId.getAsLong());
            else model.addAttribute("openChunkMissing", chunkId);
            return;
        }
        model.addAttribute("openChunkId", chunkId);
        model.addAttribute("openChunkCollection", adminService.collectionFor(version));
    }

    // ── HTMX fragments ───────────────────────────────────────────────────────

    /** Chunk table fragment — loaded when user selects a collection (+ optional docId filter). */
    @GetMapping("/admin/chunks")
    public String chunks(ThreadContext ctx,
                         @RequestParam String collection,
                         @RequestParam(required = false) String docId,
                         @RequestParam(defaultValue = "0")  int offset,
                         @RequestParam(defaultValue = "20") int limit,
                         Model model) {
        model.addAttribute("chunks",     adminService.getChunks(collection, docId, offset, limit));
        model.addAttribute("collection", collection);
        model.addAttribute("docId",      docId);
        model.addAttribute("offset",     offset);
        model.addAttribute("limit",      limit);
        var documents = ragService.listDocuments(ctx.userId());
        model.addAttribute("documents",  documents);
        // 청크 목록의 '파일명' 칸은 문서 레지스트리의 표시 이름(displayLabel)을 보여준다 — 청크 메타데이터의 filename 은
        // 인덱싱 때의 원본 파일명이라, 레지스트리에서 이름을 바꾼 문서는 두 화면이 달라 보였다. 레지스트리에 없는 청크
        // (큐레이션 등)는 템플릿이 메타데이터 filename 으로 되돌린다.
        Map<String, String> docLabels = new HashMap<>();
        for (var d : documents) {
            if (d.docId() != null) docLabels.put(d.docId(), d.displayLabel());
        }
        model.addAttribute("docLabels", docLabels);
        return "fragments/admin-chunks :: table";
    }

    // ── REST actions ──────────────────────────────────────────────────────────

    /**
     * Recomputes every document's stored chunk count from the vector store — a one-off repair for
     * rows that drifted while chunk deletion did not maintain them. Kept under {@code /admin/**}
     * (ROLE_ADMIN gated, §6.17) like every other registry-mutating action.
     */
    @PostMapping("/admin/registry/reconcile-chunks")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> reconcileChunkCounts() {
        AdminService.ReconcileResult r = adminService.reconcileChunkCounts();
        log.info("[REGISTRY] 청크 수 재계산 요청 처리: 대조 {}건, 수정 {}건", r.checked(), r.fixed());
        return ResponseEntity.ok(Map.of("checked", r.checked(), "fixed", r.fixed()));
    }

    /** Get full chunk data (text + metadata) for the edit panel. */
    @GetMapping("/admin/chunks/{chunkId}/detail")
    @ResponseBody
    public ResponseEntity<?> chunkDetail(@PathVariable String chunkId,
                                          @RequestParam String collection) {
        AdminService.ChunkRow row = adminService.getChunk(collection, chunkId);
        if (row == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of(
                "id",       row.id(),
                "text",     row.fullText(),
                // 저장할 때 되돌려 보낸다 — 그사이 다른 화면이 고친 본문을 덮어쓰지 않게
                "textHash", TextHash.sha256(row.fullText()),
                "metadata", row.metadata(),
                // chunk_context 를 화면이 다시 나누지 않도록 서버가 갈라서 준다 — 그 규칙은
                // doc_type 에 따라 갈리고 소비하는 자리가 둘이라, 화면에 두면 한쪽만 고쳐진다
                // (AdminService.ChunkRow.contextBreadcrumb 주석 참고).
                "contextBreadcrumb", row.contextBreadcrumb(),
                "contextSummary",    row.contextSummary(),
                "enrichmentEditable", row.hasBreadcrumb()
        ));
    }

    /**
     * Re-embed + re-index (FTS) a single chunk against its current stored text — unlike a
     * chunk-only save ({@link ChunkEditController#save}), this actually calls the embedding API (and optionally the keyword-
     * extraction LLM) so search results reflect a prior text/keyword edit. Synchronous: single-chunk
     * cost is low enough that the admin button can just wait for the result (contrast with the
     * document-level {@code /admin/documents/{docId}/reindex}, which is async + SSE-tracked).
     */
    @PostMapping("/admin/chunks/{chunkId}/reindex")
    @ResponseBody
    public ResponseEntity<Void> reindexChunk(@PathVariable String chunkId,
                                              @RequestParam String collection,
                                              @RequestBody(required = false) Map<String, Object> body) {
        boolean regenerateKeywords = body != null && Boolean.TRUE.equals(body.get("regenerateKeywords"));
        // 축마다 검색 텍스트를 만드는 규칙이 다르다. 큐레이션 청크를 문서 청크용 경로로 보내면
        // 질문이 빠진 채 재임베딩된다(AdminService.reindexChunk 의 가드 주석 참고) — 그래서
        // 여기서 갈라 각자의 규칙을 소유한 서비스로 보낸다. 두 서비스를 이미 들고 있는 것이
        // 이 컨트롤러이므로 어느 쪽에도 새 의존을 만들지 않는다.
        AdminService.ChunkRow row = adminService.getChunk(collection, chunkId);
        if (row == null) return ResponseEntity.notFound().build();
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.CHUNK_REINDEX)) {
            boolean ok = row.curatedRowId().isPresent()
                    ? curatedQaService.reembedRow(row.curatedRowId().getAsLong(), "admin-reindex")
                    : adminService.reindexChunk(collection, chunkId, regenerateKeywords);
            return ok ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
        }
    }

    // ── §10.10 Curated Q&A moderation ───────────────────────────────────────────

    /**
     * Curated Q&A panel fragment — lazy-loaded only when the admin expands the section
     * (the section is collapsed by default so {@code listActive()} doesn't run a DB query
     * on every {@code /admin} page load). Paginated (20/50/100 per page, default 20) so the
     * panel stays usable as the curated set grows past the old 50-row cap.
     */
    @GetMapping("/admin/curated")
    public String curatedPanel(@RequestParam(defaultValue = "0")  int offset,
                                @RequestParam(defaultValue = "20") int limit,
                                Model model) {
        model.addAttribute("curatedEntries", curatedQaService.listActive(offset, limit));
        model.addAttribute("offset", offset);
        model.addAttribute("limit",  limit);
        return "fragments/admin-curated :: panel";
    }

    /** Get full curated entry data for the edit panel. */
    @GetMapping("/admin/curated/{id}/detail")
    @ResponseBody
    public ResponseEntity<?> curatedDetail(@PathVariable long id) {
        return curatedQaService.findById(id)
                .<ResponseEntity<?>>map(row -> ResponseEntity.ok(Map.of(
                        "id",       row.id(),
                        "question", row.question(),
                        "answer",   row.answer(),
                        // 요약·키워드의 단일 출처는 이 컬럼들이다 — 청크 화면의 같은 이름 칸은
                        // 재임베딩마다 여기서 다시 쓰이는 사본이라 거기서는 읽기 전용이다.
                        "summary",  row.summary()  == null ? "" : row.summary(),
                        "keywords", row.keywords() == null ? "" : row.keywords(),
                        "docVersions", row.docVersionList())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Update a curated entry's question / answer / summary / keywords — <b>one save, one re-embed</b>.
     * Admin can edit any user's entry. Every field is optional: older clients send only
     * {@code answer}, and {@code null} means "not sent" while an empty string means "clear it".
     *
     * <p>요약·키워드가 여기 있는 이유는 이곳이 그 둘의 <b>단일 출처</b>이기 때문이다. 청크 화면의
     * 같은 이름 칸은 재임베딩마다 다시 쓰이는 사본이라 그쪽에서는 읽기 전용이다
     * ({@code AdminService.mergeEditableMeta}).
     */
    @PostMapping("/admin/curated/{id}")
    @ResponseBody
    public ResponseEntity<Void> updateCurated(@PathVariable long id, @RequestBody Map<String, Object> body) {
        String newAnswer   = body.get("answer")   instanceof String s ? s : null;
        String newQuestion = body.get("question") instanceof String q ? q : null;
        String newSummary  = body.get("summary")  instanceof String s ? s : null;
        String newKeywords = body.get("keywords") instanceof String s ? s : null;
        // 적용 버전은 검색이 표에서 바로 읽는 값이라 재임베딩과 무관하다. 이름이 틀리면 아무것도 저장하기 전에 400.
        java.util.List<String> docVersions = CuratedSubmissionController.stringList(body.get("docVersions"));
        if (docVersions != null && !curatedQaService.updateScope(id, versions.toScope(docVersions))) {
            return ResponseEntity.notFound().build();
        }
        boolean updated = curatedQaService.updateEntry(id, newQuestion, newAnswer, newSummary, newKeywords);
        return updated || docVersions != null ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
    }

    /**
     * 본문을 근거로 더 구체적인 질문을 <b>제안만</b> 한다 — 저장하지 않는다.
     *
     * <p>큐레이션 축의 검색 텍스트는 {@code 질문 + 본문}이고 질문은 모든 청크에 반복 부여되므로,
     * 이 축이 어떤 질의에 걸리는지는 사실상 질문 한 줄이 정한다. 그래서 고칠 값이지만, 자동으로
     * 갈아치우면 그 판단이 사람 몰래 일어난다 — 반영 여부는 화면에서 관리자가 정한다(§10.11 의
     * "사람의 검토가 유일한 관문"과 같은 이유).
     *
     * @return {@code 200 {"question": "..."}} 또는 제안할 것이 없으면 {@code 204}
     */
    @PostMapping("/admin/curated/{id}/suggest-question")
    @ResponseBody
    public ResponseEntity<?> suggestCuratedQuestion(@PathVariable long id) {
        return curatedQaService.findById(id)
                .<ResponseEntity<?>>map(row -> questionSuggester
                        .suggest(row.question(), row.answer(), LocaleContextHolder.getLocale())
                        .<ResponseEntity<?>>map(q -> ResponseEntity.ok(Map.of("question", q)))
                        .orElseGet(() -> ResponseEntity.noContent().build()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Force-remove a curated entry regardless of the original asker's own feedback state (moderation). */
    @DeleteMapping("/admin/curated/{id}")
    @ResponseBody
    public ResponseEntity<Void> deleteCurated(@PathVariable long id) {
        boolean removed = curatedQaService.forceRemove(id);
        return removed ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
    }

    // ── 검색 진단 수치 (3단계) ──────────────────────────────────────────────────

    /**
     * Retrieval-diagnostics panel fragment — same lazy-load-on-expand pattern as
     * {@link #curatedPanel}, so {@code /admin} itself never pays for this query.
     *
     * <p>Read-only by design: it exists to answer "is retrieval behaving" across many turns, and
     * every knob it informs already lives on {@code /settings}. Deliberately not user-scoped —
     * it is a deployment-wide operator view, gated by {@code /admin/**}'s ROLE_ADMIN.
     */
    @GetMapping("/admin/retrieval-metrics")
    public String retrievalMetricsPanel(@RequestParam(required = false) String userId,
                                        @RequestParam(required = false) String threadId,
                                        @RequestParam(defaultValue = "0")  int offset,
                                        @RequestParam(defaultValue = "20") int limit,
                                        Model model) {
        // §6.25 — the two filters are mutually exclusive by construction (a conversation belongs
        // to exactly one owner), so a threadId wins and the user filter is dropped. Holding both
        // would let the panel land on a silently empty list whose cause is nowhere on screen.
        String user = (threadId != null && !threadId.isBlank()) ? null : userId;

        model.addAttribute("metricTurns",  retrievalMetricsService.recent(user, threadId, offset, limit));
        model.addAttribute("metricsTotal", retrievalMetricsService.count(user, threadId));
        model.addAttribute("metricUserIds", retrievalMetricsService.userIds());
        model.addAttribute("metricUserFilter", user);
        model.addAttribute("metricThreadFilter", threadId);
        // 대화 필터가 걸렸을 때 칩에 보여줄 이름 — id 만으로는 어느 대화인지 알 수 없다.
        model.addAttribute("metricThreadLabel",
                threadId == null || threadId.isBlank() ? null
                        : threadAdminService.deletePreview(threadId)
                                .map(ThreadAdminService.DeletePreview::displayTitle).orElse(threadId));
        model.addAttribute("offset", offset);
        model.addAttribute("limit",  limit);
        return "fragments/admin-retrieval-metrics :: panel";
    }

    /**
     * The sources of one turn — the conversation panel's per-turn 출처 view. Renders the same
     * shared table fragment the diagnostics panel uses, so the two never drift on what the
     * columns mean.
     */
    @GetMapping("/admin/retrieval-metrics/turns/{turnId}/sources")
    public String turnSources(@PathVariable long turnId, Model model) {
        model.addAttribute("sources", retrievalMetricsService.sourcesForTurn(turnId));
        return "fragments/admin-source-table :: standalone";
    }

    // ── §6.25 대화 목록 (전 사용자) ─────────────────────────────────────────────

    /**
     * 대화 목록 패널 — same lazy-load-on-expand pattern as {@link #curatedPanel}.
     *
     * <p>Deliberately <b>not</b> under {@code /api/v1/**}: that prefix is CSRF-exempt and
     * guest-open in management-only mode (§6.17), which would hand every user's conversation
     * titles to anyone. Here it inherits the {@code ROLE_ADMIN} gate, same reasoning as
     * {@link #pendingSubmissionCount}. It is also a different endpoint from {@code /ui/threads},
     * which is the signed-in user's own sidebar and stays user-scoped.
     *
     * @param userId optional owner filter; {@code sort} is parsed into a closed set
     *               ({@code ThreadAdminRepository.Sort}) since {@code ORDER BY} can't be a bind
     *               parameter
     */
    @GetMapping("/admin/threads")
    public String threadPanel(@RequestParam(required = false) String userId,
                              @RequestParam(required = false) String sort,
                              @RequestParam(defaultValue = "0")  int offset,
                              @RequestParam(defaultValue = "20") int limit,
                              Model model) {
        model.addAttribute("panel", threadAdminService.panel(userId, sort, offset, limit));
        return "fragments/admin-threads :: panel";
    }

    /**
     * One conversation's turns — the drill-down opened by 상세, fetched on demand rather than
     * rendered with the list (a deployment can hold thousands of turns across the page's rows).
     *
     * <p>The owner is resolved from the thread id server-side, and the rows carry no answer text
     * at all ({@code ThreadAdminRepository.TurnRow}) — reading an answer is a separate audited
     * call, not something this listing can be edited into exposing.
     */
    @GetMapping("/admin/threads/{threadId}/turns")
    public String threadTurns(@PathVariable String threadId, Model model) {
        model.addAttribute("turns", threadAdminService.turns(threadId));
        model.addAttribute("threadId", threadId);
        return "fragments/admin-threads :: turns";
    }

    /**
     * One turn's question and answer, in full — the drill-down's 원문 보기.
     *
     * <p>§6.25 결정 3: the panel's default shows structure, not transcripts, and reading someone's
     * answer is an explicit act that leaves an {@code admin.thread.read} audit entry naming the
     * reader, the owner and the turn. The audit is written <b>only when content actually goes
     * out</b> — an unknown turn is a 404 and not a read.
     */
    @GetMapping("/admin/threads/turns/{turnId}/content")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> turnContent(@PathVariable long turnId) {
        return threadAdminService.turnContent(turnId)
                .<ResponseEntity<Map<String, Object>>>map(c -> {
                    auditLogger.log("admin.thread.read", c.threadId(), Map.of(
                            "turnId", c.turnId(),
                            "owner", c.userId()));
                    Map<String, Object> body = new HashMap<>();
                    body.put("turnId", c.turnId());
                    body.put("askedAt", c.askedAt());
                    body.put("question", c.question());
                    body.put("answer", c.answer());
                    body.put("responseMode", c.responseMode());
                    return ResponseEntity.ok(body);
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * What deleting this conversation would cost — the numbers behind the confirmation dialog,
     * read at click time rather than taken from the rendered row (the panel may be minutes old,
     * and this is an irreversible cross-user action).
     */
    @GetMapping("/admin/threads/{threadId}/delete-preview")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> threadDeletePreview(@PathVariable String threadId) {
        return threadAdminService.deletePreview(threadId)
                .<ResponseEntity<Map<String, Object>>>map(p -> ResponseEntity.ok(Map.of(
                        "threadId",     p.threadId(),
                        "title",        p.displayTitle(),
                        "userId",       p.userId(),
                        "turnCount",    p.turnCount(),
                        "reusedOut",    p.reusedOut(),
                        "diagCount",    p.diagCount(),
                        "curatedCount", p.curatedCount())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Deletes one conversation, on any user's behalf.
     *
     * <p><b>Takes only a thread id.</b> {@code thread_meta.thread_id} is the primary key, so the
     * owner is resolved server-side ({@code ThreadAdminService.delete}); accepting a {@code userId}
     * here would mean exposing a parameter that names whose conversation to destroy.
     *
     * <p>There is deliberately no bulk-delete endpoint — the same reason submission approval has
     * none, and more strongly, because this one is irreversible and reaches across users.
     */
    @DeleteMapping("/admin/threads/{threadId}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> deleteThread(@PathVariable String threadId) {
        return threadAdminService.delete(threadId)
                .<ResponseEntity<Map<String, Object>>>map(r -> {
                    auditLogger.log("admin.thread.delete", threadId, Map.of(
                            "owner", r.userId(),
                            "turnCount", r.turnCount(),
                            "curatedRetracted", r.curatedRetracted()));
                    return ResponseEntity.ok(Map.of(
                            "deleted", true,
                            "turnCount", r.turnCount(),
                            "curatedRetracted", r.curatedRetracted()));
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ── 청크 추가 게시판 — 제안 검토 ────────────────────────────────────────────

    /**
     * Submission panel fragment — same lazy-load-on-expand pattern as {@link #curatedPanel}.
     * Defaults to {@code pending} (the actionable set: "아직 등록되지 않은 청크").
     */
    @GetMapping("/admin/submissions")
    public String submissionPanel(@RequestParam(defaultValue = "pending") String status,
                                  @RequestParam(defaultValue = "0")  int offset,
                                  @RequestParam(defaultValue = "20") int limit,
                                  Model model) {
        // "all" is the UI's word for "no filter"; the repository's is null/blank.
        String filter = "all".equals(status) ? null : status;
        model.addAttribute("submissions", submissionService.listForAdmin(filter, offset, limit));
        model.addAttribute("submissionStatus", status);
        model.addAttribute("offset", offset);
        model.addAttribute("limit",  limit);
        return "fragments/admin-submissions :: panel";
    }

    /**
     * Drives the header badge (polled ~60 s). Deliberately under {@code /admin/**} rather than
     * {@code /api/v1/**}: the latter is CSRF-exempt and guest-open in management-only mode, which
     * would hand the pending count to anyone; here it inherits the {@code ROLE_ADMIN} gate.
     */
    @GetMapping("/admin/submissions/pending-count")
    @ResponseBody
    public Map<String, Integer> pendingSubmissionCount() {
        return Map.of("count", submissionService.countPending());
    }

    /** Full submission text for the review panel — never truncated (see below). */
    @GetMapping("/admin/submissions/{id}/detail")
    @ResponseBody
    public ResponseEntity<?> submissionDetail(@PathVariable long id) {
        return submissionService.findById(id)
                .<ResponseEntity<?>>map(s -> {
                    Map<String, Object> body = new java.util.HashMap<>(Map.of(
                            "id",     s.id(),
                            "title",  s.title(),
                            "body",   s.body(),
                            "tags",   s.tags() == null ? "" : s.tags(),
                            "docVersions", s.docVersionList(),
                            "author", s.authorUserId(),
                            "status", s.displayStatus(),
                            // 승인 시 몇 개 청크로 나뉘는지 미리 보여준다(승인 후에는 실제 생성된 개수).
                            "chunkPreview", s.chunkCount() > 0
                                    ? s.chunkCount() : submissionService.previewChunkCount(s.body())));
                    // §10.11 — 좋아요 출신이면 원 대화와 두 글자 표기를 함께 싣는다. [DN] 은 문서를
                    // 하나도 읽지 않은 답변이라는 뜻이고, 본문만 봐서는 절대 알 수 없다.
                    submissionService.originOf(s).ifPresent(o -> {
                        body.put("sourceThreadId", o.threadId());
                        body.put("sourceTurnId", o.turnId());
                        if (o.modeLabel() != null) body.put("modeLabel", o.modeLabel());
                    });
                    return ResponseEntity.ok(body);
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 임베딩 실행 — approves the submission and indexes it as a curated chunk. The optional
     * {@code title}/{@code body} in the request body are the admin's edits; they replace the
     * author's text on both the curated row and the submission itself.
     *
     * <p>This is the only checkpoint between user-authored text and the {@code [검색된 문서]} block
     * of an answer prompt — the review UI shows the body in full for exactly that reason, and there
     * is deliberately no bulk-approve or auto-approve path.
     */
    /** 문서 버전의 이름을 푸는 곳 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private com.example.ragagent.service.DocumentVersions versions = com.example.ragagent.service.DocumentVersions.latestOnly();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentVersions(com.example.ragagent.service.DocumentVersions versions) {
        this.versions = versions;
    }

    /** 준비 상태 — 없으면(슬라이스 테스트) 검사하지 않는다. 생성자가 길어 세터 주입. */
    private com.example.ragagent.readiness.FeatureReadinessService readiness;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReadiness(com.example.ragagent.readiness.FeatureReadinessService readiness) {
        this.readiness = readiness;
    }

    @PostMapping("/admin/submissions/{id}/approve")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> approveSubmission(
            @PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        // 임베딩·벡터 저장소가 설정 필요면 승인(=임베딩)을 받지 않는다 — 받아 두면 "임베딩 실패"로만 남는다(FIRST_RUN_SETUP_DESIGN §6.4)
        if (readiness != null) readiness.requireDocumentSearch();

        String title = (body != null && body.get("title") instanceof String s) ? s : null;
        String text  = (body != null && body.get("body")  instanceof String s) ? s : null;
        // null tags = "관리자가 태그를 건드리지 않음" → 제안에 저장된 값 유지. 빈 문자열은 "모두 해제".
        List<String> tags = (body != null && body.get("tags") instanceof String s)
                ? com.example.ragagent.model.TagUtils.parseTagList(s) : null;

        java.util.List<String> docVersions = body == null ? null : CuratedSubmissionController.stringList(body.get("docVersions"));

        return submissionService.approve(id, currentUser.userId(), title, text, tags, docVersions)
                .map(curatedId -> ResponseEntity.ok(Map.<String, Object>of("curatedId", curatedId)))
                .orElseGet(() -> ResponseEntity.status(409).body(Map.<String, Object>of(
                        "status", "not_pending",
                        "message", "이미 처리되었거나 철회된 제안입니다.")));
    }

    /** 거부 — {@code reason} is required (it is the author's only feedback). */
    @PostMapping("/admin/submissions/{id}/reject")
    @ResponseBody
    public ResponseEntity<Void> rejectSubmission(@PathVariable long id,
                                                 @RequestBody Map<String, Object> body) {
        String reason = body.get("reason") instanceof String s ? s : null;
        boolean ok = submissionService.reject(id, currentUser.userId(), reason);
        return ok ? ResponseEntity.ok().build() : ResponseEntity.status(409).build();
    }

    // ── §10.14 청크 오류 신고 ─────────────────────────────────────────────────

    /**
     * 신고 대기열 — 같은 lazy-load 패턴. <b>행의 단위는 신고가 아니라 청크</b>다: 한 청크에 여러
     * 사람이 신고하는 것이 정상이고, 관리자가 하는 일은 그 청크를 고치는 하나이기 때문이다.
     */
    @GetMapping("/admin/chunk-reports")
    public String chunkReportPanel(@RequestParam(defaultValue = "0")  int offset,
                                   @RequestParam(defaultValue = "20") int limit,
                                   Model model) {
        model.addAttribute("groups", chunkReportService.openGroups(offset, limit));
        model.addAttribute("offset", offset);
        model.addAttribute("limit",  limit);
        return "fragments/admin-chunk-reports :: panel";
    }

    /**
     * 헤더 배지(60초 폴링) — {@link #pendingSubmissionCount} 와 같은 이유로 {@code /admin/**} 아래에
     * 둔다. 값은 <b>열린 신고를 가진 청크 수</b>이지 신고 건수가 아니다(한 청크에 열 명이 신고해도
     * 관리자가 할 일은 하나다).
     */
    @GetMapping("/admin/chunk-reports/open-count")
    @ResponseBody
    public Map<String, Integer> openChunkReportCount() {
        return Map.of("count", chunkReportService.openChunkCount());
    }

    /**
     * 한 청크에 달린 신고 <b>전부</b>를 한 화면에 — 사유·코멘트·당시 질문 + 신고 시점 원문 스냅샷 +
     * 현재 내용 + 그 사이 청크가 바뀌었는지. 서버 렌더 프래그먼트인 이유는 사유 문구가 메시지
     * 번들에 있어서다(채팅 신고 폼과 같은 키를 읽어야 문구가 갈라지지 않는다).
     *
     * <p>{@code collection} 은 기존 청크 편집 오프캔버스를 그대로 열기 위한 값이다
     * ({@code openChunkEdit(chunkId, collection)}) — 신고 패널은 자체 편집기를 갖지 않는다.
     */
    @GetMapping("/admin/chunk-reports/chunks/{chunkId}")
    public String chunkReportDetail(@PathVariable String chunkId, Model model) {
        var detail = chunkReportService.chunkDetail(chunkId).orElse(null);
        model.addAttribute("detail", detail);
        model.addAttribute("collection",
                detail == null ? null : adminService.collectionFor(detail.version()));
        // 문서 편집 화면으로 가는 링크 — 재인덱싱으로 없어진 청크여도 그 화면이 비슷한 자리를 찾는다. 문서가 지워졌으면 없다.
        model.addAttribute("reportInDocument", detail != null && !detail.curated() && detail.docId() != null
                && ragService.findDocument(currentUser.userId(), detail.docId()).isPresent());
        // 6d — 이 신고로 수정안 만들기. 큐레이션 청크·이미 사라진 청크는 대상이 될 수 없다(워크플로도 거절한다).
        model.addAttribute("reportEditEnabled", detail != null && knowledgeEdit != null && changeJobs != null
                && !detail.curated() && detail.currentContent() != null);
        model.addAttribute("reportJobs", detail == null || changeJobs == null
                ? java.util.List.of() : changeJobs.recentForReportChunk(chunkId, 5));
        if (detail != null) {
            // 지시문 칸의 초기값 — 신고 코멘트(오래된 것부터). 관리자가 고쳐 보낸다.
            model.addAttribute("reportInstruction", String.join("\n", detail.reports().stream()
                    .map(v -> v.report().comment()).filter(c -> c != null && !c.isBlank()).distinct().toList()));
        }
        return "fragments/admin-chunk-reports :: detail";
    }

    /**
     * 「처리 완료」 — 이 청크의 열린 신고를 전부 닫는다. 청크 자체는 건드리지 않는다: 실제 수정은
     * 청크 편집({@link ChunkEditController#save}/{@link #reindexChunk})의 일이고, 그래야 편집 시각 스탬프와
     * 재사용 무효화가 한 경로에만 붙는다.
     */
    @PostMapping("/admin/chunk-reports/chunks/{chunkId}/resolve")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> resolveChunkReports(
            @PathVariable String chunkId, @RequestBody(required = false) Map<String, Object> body) {
        String note = (body != null && body.get("note") instanceof String s) ? s : null;
        int closed = chunkReportService.resolveChunk(chunkId, currentUser.userId(), note);
        return closed > 0
                ? ResponseEntity.ok(Map.of("closed", closed))
                : ResponseEntity.status(409).body(Map.of(
                        "status", "not_open", "message", "이미 처리된 신고입니다."));
    }

    /** 「반려」 — 사유 필수. */
    @PostMapping("/admin/chunk-reports/chunks/{chunkId}/reject")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> rejectChunkReports(
            @PathVariable String chunkId, @RequestBody Map<String, Object> body) {
        String reason = body.get("reason") instanceof String s ? s : null;
        int closed = chunkReportService.rejectChunk(chunkId, currentUser.userId(), reason);
        return closed > 0
                ? ResponseEntity.ok(Map.of("closed", closed))
                : ResponseEntity.status(409).body(Map.of(
                        "status", "not_open", "message", "이미 처리된 신고입니다."));
    }

    /** 0 when the document isn't in the registry — a missing document is the re-index call's own
     *  error to report, not something the pre-flight should turn into a confusing warning. */
    private long countEditedChunks(String userId, String docId) {
        return ragService.findDocument(userId, docId)
                .map(d -> adminService.countEditedChunks(adminService.collectionFor(d.version()), docId))
                .orElse(0L);
    }

    /**
     * Re-index a document from its saved Markdown file (corrected or raw). Async — starts the
     * work on a virtual thread and returns {@code {taskId}} immediately (202); progress and the
     * terminal outcome are reported via the shared SSE endpoint (same one uploads/sync use):
     * {@code GET /ui/documents/progress/{taskId}}.
     *
     * <p>Pre-flight: unless {@code force=true}, two read-only checks run first and a {@code 409}
     * describing what they found is returned <em>without starting any work</em>, so the operator can
     * proceed anyway ({@code force=true}) or stop:
     *
     * <ol>
     *   <li>code-fence defects in the saved MD (with line numbers). This path never repairs fences
     *       itself — it does not re-run the rewriting correction passes (see
     *       {@code DocumentIndexer.postProcessIfNeeded}) — so a defect found here would otherwise be
     *       baked into the new chunks silently;</li>
     *   <li>chunks hand-edited in {@code /admin} ({@link MetaKey#EDITED_AT}). Re-indexing rebuilds
     *       every chunk from the MD file, which never received those edits, so they are about to be
     *       discarded — this is the warning that makes that consequence visible before the fact
     *       rather than after.</li>
     * </ol>
     *
     * <p>Both are reported in one response: they are independent findings about the same click, and
     * asking the operator twice in a row would train them to click through both.
     */
    @PostMapping("/admin/documents/{docId}/reindex")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> reindexFromMd(
            ThreadContext ctx,
            @PathVariable String docId,
            @RequestParam(defaultValue = "false") boolean force) {

        if (!force) {
            var problems = ragService.checkReindexFenceHealth(docId);
            long editedChunks = countEditedChunks(ctx.userId(), docId);
            if (!problems.isEmpty() || editedChunks > 0) {
                log.info("[REINDEX] 사전 확인 요청: docId={}, 펜스 문제={}건, 편집된 청크={}개",
                        docId, problems.size(), editedChunks);
                return ResponseEntity.status(409).body(Map.of(
                        "status", "preflight_warnings",
                        "docId", docId,
                        "editedChunks", editedChunks,
                        "problems", problems.stream().map(p -> Map.of(
                                "line", p.line(), "kind", p.kind(), "message", p.message())).toList()));
            }
        }

        String taskId = progressService.newTaskId();

        progressService.startWorker(taskId, "idx-reindex-", () -> {
            try {
                ragService.reindexFromMd(docId, event -> progressService.publish(taskId, event));
                progressService.publish(taskId, IndexingProgressEvent.of("done", 0, 0, docId, "재인덱싱 완료"));
            } catch (Exception e) {
                log.warn("[REINDEX] 재인덱싱 실패: docId={}, {}", docId, e.getMessage());
                progressService.publish(taskId, IndexingProgressEvent.error(docId, e.getMessage()));
            }
        });

        return ResponseEntity.accepted().body(Map.of("taskId", taskId));
    }
}
