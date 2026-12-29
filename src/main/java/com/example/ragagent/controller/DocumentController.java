package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.model.*;
import com.example.ragagent.exception.DocumentIndexingException;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.export.ExportFormat;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.CarryOver;
import com.example.ragagent.security.UploadValidator;
import com.example.ragagent.service.DocumentExportService;
import com.example.ragagent.service.DocumentImageMoveService;
import com.example.ragagent.service.DocumentRenameService;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.StorageQuotaService;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.TaskType;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Document management: UI pages, HTMX upload/sync/list/delete fragments,
 * and REST /api/v1/documents + /api/v1/images.
 */
@Controller
public class DocumentController {

    private static final Logger log = LoggerFactory.getLogger(DocumentController.class);

    private final RagService ragService;
    private final IndexingProgressService progressService;
    private final AuditLogger auditLogger;
    private final DocumentExportService exportService;
    private final LlmRouter llmRouter;
    /** Only for the {@code includeCurated} union in {@link #listTags} — the document tag list is
     *  read from {@code doc_registry}, which curated rows are not in, so their tags have to come
     *  straight from {@code curated_qa}. */
    private final com.example.ragagent.repository.CuratedQaRepository curatedQaRepository;
    /** §6.15 — deployment-wide storage cap, consulted before either upload path writes anything. */
    private final StorageQuotaService storageQuotaService;

    public DocumentController(RagService ragService,
                               IndexingProgressService progressService,
                               AuditLogger auditLogger,
                               DocumentExportService exportService,
                               LlmRouter llmRouter,
                               com.example.ragagent.repository.CuratedQaRepository curatedQaRepository,
                               StorageQuotaService storageQuotaService) {
        this.ragService = ragService;
        this.progressService = progressService;
        this.auditLogger = auditLogger;
        this.exportService = exportService;
        this.llmRouter = llmRouter;
        this.curatedQaRepository = curatedQaRepository;
        this.storageQuotaService = storageQuotaService;
    }

    /** 버전 이름을 푸는 곳 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    // ── Page ──────────────────────────────────────────────────────────

    @GetMapping("/documents")
    public String documents(ThreadContext ctx, Model model) {
        java.util.List<DocumentInfo> docs = ragService.listDocuments(ctx.userId());
        model.addAttribute("documents", docs);
        model.addAttribute("docsWithImages", docsWithImages(docs));
        addLabels(docs, model);
        model.addAttribute("defaultDocVersion", versions.defaultName());
        model.addAttribute("docVersions", versions.names());
        boolean imageDescriptionAvailable = llmRouter.hasEnabledProviderFor(TaskType.VISION);
        model.addAttribute("imageDescriptionAvailable", imageDescriptionAvailable);
        return "documents";
    }

    // ── HTMX actions ─────────────────────────────────────────────────

    /**
     * Accepts the file synchronously (transfer + magic-byte check), then starts indexing
     * asynchronously on a virtual thread. Returns {taskId} immediately (HTTP 202).
     *
     * <p>{@code skipLlmCorrection=true} (a {@code .md} file only — ignored for every other type)
     * takes the author's markdown without the LLM rewrite. Since that rewrite is what normally
     * repairs a broken code fence, a read-only pre-flight runs first ({@link #fencePreflight}) and,
     * unless {@code force=true}, a {@code 409} listing the defects comes back <em>before anything is
     * persisted</em> — the same contract as the re-index pre-flight in {@code AdminController}. The
     * client shows the list and re-sends with {@code force=true} if the operator chooses to proceed.
     */
    @PostMapping("/ui/documents/upload")
    @ResponseBody
    public ResponseEntity<?> uploadDocument(
            ThreadContext ctx,
            @RequestParam MultipartFile file,
            @RequestParam(required = false) String version,
            @RequestParam(required = false) String tags,
            @RequestParam(name = "addImageDescriptions", defaultValue = "false") boolean addImageDescriptions,
            @RequestParam(name = "addHeadingNumbers", defaultValue = "false") boolean addHeadingNumbers,
            @RequestParam(name = "skipLlmCorrection", defaultValue = "false") boolean skipLlmCorrection,
            @RequestParam(name = "force", defaultValue = "false") boolean force,
            @RequestParam(required = false) String previous,
            @RequestParam(required = false) List<Integer> keep,
            @RequestParam(required = false) String replaces) throws IOException {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        final CarryOver.Previous carry = CarryOver.Previous.parse(previous, keep);
        final String replaced = replaces == null || replaces.isBlank() ? null : replaces;
        requireUploadReady();
        // §6.15 — before stageToTemp(), so a doomed upload never writes a byte anywhere.
        // Propagates as 413 + ProblemDetail via GlobalExceptionHandler (RAG-UP-002).
        storageQuotaService.checkCanAccept(file.getSize(), file.getOriginalFilename());
        String filename;
        Path tmp;
        final List<String> tagList;
        final String ver;
        try {
            ver = versions.resolve(version);
            filename = UploadValidator.sanitizeFilename(file.getOriginalFilename());
            UploadValidator.checkExtension(filename);
            // Tags are validated BEFORE staging: they don't depend on the file, and when this threw
            // after stageToTemp() the staged copy (up to the 200MB multipart limit) leaked — the
            // finally that deletes it lives in the block below, which this return never reaches.
            tagList = TagUtils.parseCsv(tags);
            tmp = UploadValidator.stageToTemp(file, filename, ragService.userDocumentsDir(ctx.userId()).resolve(".uploads"));
        } catch (UnsupportedFileTypeException e) {
            log.warn("Rejected upload: {}", e.getMessage());
            return rejected(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (IllegalArgumentException e) {
            log.warn("Rejected upload: {}", e.getMessage());
            return rejected(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        final String userId = ctx.userId();
        // On the staged copy, BEFORE persisting: a 409 here must leave nothing on disk, or the
        // next directory sync would index the file the operator just declined (with defaults).
        final boolean skipLlm = skipLlmCorrection && isMarkdown(filename);
        if (skipLlm && !force) {
            var problems = fencePreflight(tmp, filename);
            if (problems != null) {
                cleanStagedUpload(tmp);
                return ResponseEntity.status(HttpStatus.CONFLICT).body(problems);
            }
        }
        Path dest;
        try {
            dest = uploadDestination(tmp, filename, ragService.userDocumentsDir(userId, ver), replaced);
        } catch (IllegalArgumentException e) {
            cleanStagedUpload(tmp);
            log.warn("Rejected upload: {}", e.getMessage());
            return rejected(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            cleanStagedUpload(tmp);
            throw e;
        }

        String taskId = progressService.newTaskId();
        final String fname = dest.getFileName().toString();

        progressService.startWorker(taskId, "idx-upload-", () -> {
            try {
                DocumentInfo info = ragService.indexUpload(userId, tmp, dest, ver, tagList,
                    addImageDescriptions, addHeadingNumbers, skipLlm, carry, replaced,
                        event -> progressService.publish(taskId, event),
                        () -> progressService.beginUploadCommit(taskId));
                progressService.publish(taskId, IndexingProgressEvent.done(info));
                auditLogger.log("document.upload", info.docId(),
                    Map.of("filename", fname, "version", ver, "chunks", info.chunks(),
                        "addImageDescriptions", addImageDescriptions,
                        "addHeadingNumbers", addHeadingNumbers,
                        "skipLlmCorrection", skipLlm, "replaces", replaced == null ? "" : replaced));
            } catch (IndexingCancelledException e) {
                log.info("[UPLOAD] cancelled by user: taskId={} file={}", taskId, fname);
            } catch (Exception e) {
                String msg = isChromaDown(e) ? "ChromaDB 연결 실패" : e.getMessage();
                log.error("Async index error for {}", fname, e);
                progressService.publish(taskId, IndexingProgressEvent.error(fname, msg));
            } finally {
                cleanStagedUpload(tmp);
            }
        });

        return ResponseEntity.accepted().body(Map.of("taskId", taskId));
    }

    private static boolean isMarkdown(String filename) {
        return filename.toLowerCase().endsWith(".md");
    }

    /**
     * Read-only fence pre-flight for a {@code .md} upload with {@code skipLlmCorrection=true}: the
     * {@code 409} body when the staged file has code-fence defects, {@code null} when it is clean.
     * Same shape as the re-index pre-flight body ({@code status=preflight_warnings} + {@code problems}
     * with {@code line}/{@code kind}/{@code message}) so both clients render it the same way. The
     * defects are listed, never repaired here — the operator fixes the file or re-sends with
     * {@code force=true}, and {@code DocumentIndexer} then logs what they proceeded with.
     */
    private Map<String, Object> fencePreflight(Path stagedFile, String filename) {
        var problems = ragService.checkUploadFenceHealth(stagedFile);
        if (problems.isEmpty()) return null;
        log.info("[UPLOAD] 사전 확인 요청: file={}, 펜스 문제={}건 (LLM 교정 건너뜀)", filename, problems.size());
        return Map.of(
                "status", "preflight_warnings",
                "filename", filename,
                "problems", problems.stream().map(p -> Map.of(
                        "line", p.line(), "kind", p.kind(), "message", p.message())).toList());
    }

    /** Rejection body for the upload XHR — {@code message} carries the server's own reason, which
     *  {@code documents.html} shows verbatim. Without it every cause (bad tag, unsupported
     *  extension, magic-byte mismatch) collapsed into a generic "파일이 비어 있습니다"/"서버 오류". */
    private static ResponseEntity<Map<String, String>> rejected(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .body(Map.of("message", message == null ? "" : message));
    }

    /** SSE stream for indexing progress. */
    @GetMapping(value = "/ui/documents/progress/{taskId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public SseEmitter indexingProgress(@PathVariable String taskId) {
        return progressService.subscribe(taskId);
    }

    /** One-shot status check — lets a client that lost its SSE connection (page reload, long
     *  sleep/network drop) learn a task's outcome without opening a new stream. */
    @GetMapping("/ui/documents/progress/{taskId}/status")
    @ResponseBody
    public IndexingProgressEvent indexingProgressStatus(@PathVariable String taskId) {
        return progressService.status(taskId);
    }

    /** §6.16.1 — cancels an in-progress task, unless the upload has started publication. */
    @PostMapping("/ui/documents/progress/{taskId}/cancel")
    @ResponseBody
    public ResponseEntity<Void> cancelIndexing(@PathVariable String taskId) {
        return progressService.cancel(taskId) ? ResponseEntity.noContent().build()
                : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    @DeleteMapping("/ui/documents/{docId}")
    @ResponseBody
    public ResponseEntity<Void> deleteDocumentUi(
            ThreadContext ctx,
            @PathVariable String docId,
            @RequestParam(required = false) String version) throws IOException {
        String ver = versions.resolve(version);
        ragService.deleteDocument(ctx.userId(), docId, ver);
        auditLogger.log("document.delete", docId, Map.of("version", ver));
        return ResponseEntity.ok().build();
    }

    /**
     * Exports a document's indexed chunks as a downloadable MD / TXT / DOCX file (§ 문서 내보내기).
     * Chunks are the source (not the saved converted MD), so the download reflects the current
     * index including {@code /admin} chunk edits — {@code ChunkReassembler} undoes the
     * retrieval-oriented duplication first. An MD export with images is delivered as a ZIP.
     */
    @GetMapping("/ui/documents/{docId}/export")
    @ResponseBody
    public ResponseEntity<byte[]> exportDocument(
            @PathVariable String docId,
            @RequestParam(required = false) String version,
            @RequestParam(defaultValue = "md") String format,
            @RequestParam(defaultValue = "false") boolean includeImageDescriptions,   // 기본은 그림 설명 태그 제외
            @RequestParam(defaultValue = "false") boolean addHeadingNumbersAndToc) {

        ExportFormat target = ExportFormat.parse(format);   // unknown → 400 via GlobalExceptionHandler
        String ver = versions.resolve(version);
        DocumentExportService.Result result = exportService.export(
                docId, ver, target,
                new DocumentExportService.Options(includeImageDescriptions, addHeadingNumbersAndToc));

        auditLogger.log("document.export", docId, Map.of(
                "version", ver, "format", target.name(), "bytes", result.content().length));

        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(result.filename(), StandardCharsets.UTF_8)   // RFC 5987 — Korean filenames
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header(HttpHeaders.CONTENT_TYPE, result.contentType())
                .body(result.content());
    }

    /** Tags-cell edit form (HTMX fragment) — pre-filled with the document's current tags. */
    @GetMapping("/ui/documents/{docId}/tags/edit")
    public String editTagsForm(ThreadContext ctx, @PathVariable String docId, Model model) {
        DocumentInfo doc = ragService.findDocument(ctx.userId(), docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        model.addAttribute("doc", doc);
        model.addAttribute("tagsCsv", String.join(", ", doc.tags()));
        return "fragments/doc-table-body :: tagsEdit";
    }

    /** Tags-cell view fragment — also used as the Cancel target for the edit form. */
    @GetMapping("/ui/documents/{docId}/tags/view")
    public String viewTagsCell(ThreadContext ctx, @PathVariable String docId, Model model) {
        DocumentInfo doc = ragService.findDocument(ctx.userId(), docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        model.addAttribute("doc", doc);
        return "fragments/doc-table-body :: tagsView";
    }

    /** Replaces a document's search-scope tags (metadata-only — no re-embedding). */
    @PatchMapping("/ui/documents/{docId}/tags")
    public String updateTagsUi(ThreadContext ctx, @PathVariable String docId,
                                @RequestParam(defaultValue = "") String tags, Model model) {
        List<String> tagList = TagUtils.parseCsv(tags);   // policy violation → 400 (IllegalArgumentException)
        DocumentInfo doc = ragService.updateDocumentTags(ctx.userId(), docId, tagList);
        auditLogger.log("document.tags_update", docId, Map.of("tags", doc.tags()));
        model.addAttribute("doc", doc);
        return "fragments/doc-table-body :: tagsView";
    }

    /** Display-name-cell edit form (HTMX fragment) — pre-filled with the document's current override. */
    @GetMapping("/ui/documents/{docId}/display-name/edit")
    public String editDisplayNameForm(ThreadContext ctx, @PathVariable String docId, Model model) {
        DocumentInfo doc = ragService.findDocument(ctx.userId(), docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        model.addAttribute("doc", doc);
        return "fragments/doc-table-body :: nameEdit";
    }

    /** Display-name-cell view fragment — also used as the Cancel target for the edit form. */
    @GetMapping("/ui/documents/{docId}/display-name/view")
    public String viewDisplayNameCell(ThreadContext ctx, @PathVariable String docId, Model model) {
        DocumentInfo doc = ragService.findDocument(ctx.userId(), docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        model.addAttribute("doc", doc);
        model.addAttribute("staleNames", staleNames());
        return "fragments/doc-table-body :: nameView";
    }

    private DocumentRenameService renameService;

    /** 이름 바꾸기 — 세터 주입(슬라이스 테스트에는 없다). */
    @Autowired(required = false)
    public void setRenameService(DocumentRenameService renameService) {
        this.renameService = renameService;
    }

    private DocumentRenameService requireRenamer() {
        if (renameService == null) throw new IllegalStateException("이름 바꾸기를 쓸 수 없습니다");
        return renameService;
    }

    /** 검색용 글이 옛 이름으로 남은 문서 — 조회가 실패하면 표시만 빠진다. */
    private java.util.Set<String> staleNames() {
        if (renameService == null) return java.util.Set.of();
        try {
            return renameService.outdated();
        } catch (RuntimeException e) {
            log.warn("[DOC-NAME] 옛 이름으로 남은 문서를 읽지 못했다: {}", e.getMessage());
            return java.util.Set.of();
        }
    }

    /**
     * 문서의 이름과 판을 바꾼다(이름을 비우면 원본 파일명). 이름은 곧바로 목록 · 프롬프트 · 출처에 쓰이고, 검색용 글은 뒤에서 다시 임베딩한다 — 그 작업의
     * 번호를 {@code HX-Trigger} 의 {@code doc-name-task} 로 알린다.
     */
    @PatchMapping("/ui/documents/{docId}/display-name")
    public String updateDisplayNameUi(ThreadContext ctx, @PathVariable String docId, @RequestParam(defaultValue = "") String displayName,
                                       @RequestParam(required = false) String edition, Locale locale, HttpServletResponse response, Model model) {
        DocumentInfo doc = requireRenamer().rename(ctx.userId(), docId, displayName, edition);
        auditLogger.log("document.rename", docId, Map.of("name", doc.displayLabel(), "edition", doc.edition() == null ? "" : doc.edition()));
        String taskId = renameService.refresh(List.of(docId), locale);
        if (taskId != null) response.setHeader("HX-Trigger", "{\"doc-name-task\":{\"taskId\":\"" + taskId + "\"}}");
        model.addAttribute("doc", doc);
        model.addAttribute("nameApplying", taskId != null);
        return "fragments/doc-table-body :: nameView";
    }

    /**
     * 옛 이름으로 남은 검색용 글을 다시 만든다 — {@code docIds} 가 없으면 전부. 진행은 업로드와 같은 {@code /ui/documents/progress/{taskId}}.
     * {@code /admin/**} 아래라 관리자 전용이다.
     */
    @PostMapping("/admin/document-names/refresh")
    @ResponseBody
    public Map<String, String> refreshNames(@RequestParam org.springframework.util.MultiValueMap<String, String> form, Locale locale) {
        requireUploadReady();                                    // 임베딩 서버가 설정돼 있어야 한다
        List<String> docIds = DocumentVersionController.docIds(form);
        java.util.Collection<String> ids = docIds.isEmpty() ? requireRenamer().outdated() : docIds;
        String taskId = requireRenamer().refresh(ids, locale);
        auditLogger.log("document.name_refresh", null, Map.of("documents", ids.size()));
        return taskId == null ? Map.of() : Map.of("taskId", taskId);
    }

    // ── 그림 위치 (문서 하나의 그림 전부를 디스크↔DB 로) ─────────────────────────────────────────

    private DocumentImageMoveService imageMoveService;

    /** 문서를 넣을 수 있는가 — 없으면(슬라이스 테스트) 검사하지 않는다. */
    private com.example.ragagent.readiness.FeatureReadinessService readiness;

    @Autowired(required = false)
    public void setReadiness(com.example.ragagent.readiness.FeatureReadinessService readiness) {
        this.readiness = readiness;
    }

    /**
     * 임베딩·벡터 저장소가 설정되지 않았으면 파일을 받기 전에 거절한다 — 503 {@code RAG-CFG-001}(FIRST_RUN_SETUP_DESIGN §6.4).
     * 화면은 버튼을 끄지만 그것은 안내일 뿐이다. 받아 두고 인덱싱에서 실패하면 디렉터리에 파일만 남는다.
     */
    private void requireUploadReady() {
        if (readiness != null) readiness.requireDocumentSearch();
    }

    @Autowired(required = false)
    public void setImageMoveService(DocumentImageMoveService imageMoveService) {
        this.imageMoveService = imageMoveService;
    }

    /** 「그림 위치」 다이얼로그 본문(HTMX 조각) — 각 쪽의 파일 수·링크 수와 옮기기 버튼. 관리자 전용(SecurityConfig). */
    @GetMapping("/ui/documents/{docId}/images")
    public String imagesPanel(@PathVariable String docId, Model model) throws IOException {
        model.addAttribute("status", requireImageMover().status(docId));
        return "fragments/doc-images :: panel";
    }

    /**
     * 이 문서(와 내용이 같은 문서들)의 그림 전부를 {@code target}({@code db}/{@code local}) 쪽으로 옮긴 뒤 같은 다이얼로그 본문을
     * 결과와 함께 돌려준다. 다른 쓰기 작업이 진행 중이면 아무것도 바꾸지 않고 그 사유를 결과 자리에 싣는다(토스트가 아니라 다이얼로그에).
     */
    @PostMapping("/ui/documents/{docId}/images/move")
    public String moveImages(@PathVariable String docId, @RequestParam String target, Model model) throws IOException {
        ImageLocation location = switch (target) {
            case "db" -> ImageLocation.DB;
            case "local" -> ImageLocation.LOCAL;
            default -> throw new IllegalArgumentException("target 은 db 또는 local 이어야 합니다: " + target);
        };
        DocumentImageMoveService mover = requireImageMover();
        DocumentImageMoveService.Result result;
        try {
            result = mover.move(docId, location);
        } catch (IllegalStateException busy) {
            result = new DocumentImageMoveService.Result(location, 0, 0, 0, 0, false, 0, busy.getMessage());
        }
        auditLogger.log("document.images_move", docId, Map.of(
                "target", location.value(), "completed", result.completed(),
                "chunks", result.chunks(), "copied", result.copiedFiles()));
        model.addAttribute("result", result);
        model.addAttribute("status", mover.status(docId));
        return "fragments/doc-images :: panel";
    }

    /** 「그림」 버튼을 켤 행 — 그림이 저장된 문서. 옮기기 서비스가 없거나 조회가 실패하면 빈 집합(버튼은 꺼진다). */
    private java.util.Set<String> docsWithImages(java.util.List<DocumentInfo> docs) {
        if (imageMoveService == null) return java.util.Set.of();
        try {
            return imageMoveService.docIdsWithImages(docs);
        } catch (RuntimeException e) {
            log.warn("[IMAGE] 그림 있는 문서 판정 실패: {}", e.getMessage());
            return java.util.Set.of();
        }
    }

    private DocumentImageMoveService requireImageMover() {
        if (imageMoveService == null) throw new IllegalStateException("그림 옮기기를 쓸 수 없습니다");
        return imageMoveService;
    }

    @GetMapping("/ui/documents/list")
    public String documentList(ThreadContext ctx, Model model) {
        java.util.List<DocumentInfo> docs = ragService.listDocuments(ctx.userId());
        model.addAttribute("documents", docs);
        model.addAttribute("docsWithImages", docsWithImages(docs));
        addLabels(docs, model);
        return "fragments/doc-table-body :: body";
    }

    private com.example.ragagent.service.DocumentFamilyService familyService;

    /** 버전이 다른 같은 문서 — 세터 주입(슬라이스 테스트에는 없다). */
    @Autowired(required = false)
    public void setFamilyService(com.example.ragagent.service.DocumentFamilyService familyService) {
        this.familyService = familyService;
    }

    /** 문서마다 함께 보일 것 — 옛 이름으로 남은 검색용 글, 이은 문서. */
    private void addLabels(java.util.List<DocumentInfo> docs, Model model) {
        if (familyService != null) model.addAttribute("partners", familyService.partners(docs));
        java.util.Set<String> stale = staleNames();
        model.addAttribute("staleNames", stale);
        model.addAttribute("staleNameChunks", docs.stream().filter(d -> stale.contains(d.docId())).mapToInt(DocumentInfo::chunks).sum());
    }

    /**
     * Distinct tags in use (optional version scope) — powers tag-suggestion chips on upload/chat.
     * {@code excludeCommon=true} (chat search-scope chips only) drops tags present on every
     * document in scope, since selecting one is a no-op filter; the upload-tagging suggestion
     * list (documents.html) always wants the full set, so it never sets this flag.
     */
    @GetMapping("/api/v1/tags")
    @ResponseBody
    public List<String> listTags(@RequestParam(required = false) String version,
                                  @RequestParam(defaultValue = "false") boolean excludeCommon,
                                  @RequestParam(defaultValue = "false") boolean includeCurated) {
        // 비우면 모든 버전의 태그다 — 채팅과 업로드는 늘 버전을 보내고, 지식 제안 폼만 비운다.
        String scope = version == null || version.isBlank() ? null : versions.resolve(version);
        List<String> docTags = excludeCommon
                ? ragService.listTagsExcludingCommon(scope)
                : ragService.listTags(scope);
        if (!includeCurated) return docTags;

        // 문서 태그 목록의 출처는 doc_registry 이고 큐레이션 항목은 거기 없으므로 그 목록에 잡히지
        // 않는다. 제안 등록 폼은 합집합을 써야 다른 사용자가 만든 태그를 재사용할 수 있고 표기가
        // 갈리지 않는다.
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(docTags);
        merged.addAll(curatedQaRepository.distinctActiveTags());
        return List.copyOf(merged);
    }

    /** Distinct versions in use for version-selector UI. */
    @GetMapping("/api/v1/versions")
    @ResponseBody
    public List<String> listVersions() {
        return ragService.listVersions();
    }

    // ── REST API ──────────────────────────────────────────────────────

    /** Same contract as the HTMX upload for {@code skipLlmCorrection}/{@code force} — a {@code .md}
     *  with fence defects gets a {@code 409} pre-flight body instead of a {@link DocumentInfo}
     *  unless {@code force=true}. */
    @PostMapping("/api/v1/documents")
    @ResponseBody
    public ResponseEntity<?> uploadDocumentApi(
            ThreadContext ctx,
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "version", required = false) String rawVersion,
            @RequestParam(value = "tags", required = false) String tags,
            @RequestParam(name = "addImageDescriptions", defaultValue = "false") boolean addImageDescriptions,
            @RequestParam(name = "addHeadingNumbers", defaultValue = "false") boolean addHeadingNumbers,
            @RequestParam(name = "skipLlmCorrection", defaultValue = "false") boolean skipLlmCorrection,
            @RequestParam(name = "force", defaultValue = "false") boolean force,
            @RequestParam(required = false) String previous,
            @RequestParam(required = false) List<Integer> keep,
            @RequestParam(required = false) String replaces) throws IOException {

        if (file.isEmpty()) return ResponseEntity.badRequest().build();
        String replaced = replaces == null || replaces.isBlank() ? null : replaces;

        requireUploadReady();
        storageQuotaService.checkCanAccept(file.getSize(), file.getOriginalFilename());   // §6.15

        // Same order as the HTMX path, for the same reason: tag validation can't leak a staged copy
        // if nothing is staged yet. Both exceptions reach GlobalExceptionHandler as a ProblemDetail
        // (422 RAG-UP-001 / 400) — a REST client gets the reason instead of an empty body.
        String version = versions.resolve(rawVersion);
        String filename = UploadValidator.sanitizeFilename(file.getOriginalFilename());
        UploadValidator.checkExtension(filename);
        final List<String> tagList = TagUtils.parseCsv(tags);
        String userId = ctx.userId();
        Path staged = UploadValidator.stageToTemp(file, filename, ragService.userDocumentsDir(userId).resolve(".uploads"));
        try {
            boolean skipLlm = skipLlmCorrection && isMarkdown(filename);
            if (skipLlm && !force) {
                var problems = fencePreflight(staged, filename);
                if (problems != null) return ResponseEntity.status(HttpStatus.CONFLICT).body(problems);
            }
            Path dest = uploadDestination(staged, filename, ragService.userDocumentsDir(userId, version), replaced);
            DocumentInfo info = ragService.indexUpload(userId, staged, dest, version, tagList,
                    addImageDescriptions, addHeadingNumbers, skipLlm, CarryOver.Previous.parse(previous, keep), replaced, e -> {}, () -> {});
            auditLogger.log("document.upload", info.docId(),
                    Map.of("filename", dest.getFileName().toString(), "version", version, "chunks", info.chunks(),
                    "addImageDescriptions", addImageDescriptions,
                    "addHeadingNumbers", addHeadingNumbers,
                    "skipLlmCorrection", skipLlm, "replaces", replaced == null ? "" : replaced));
            return ResponseEntity.ok(info);
        } finally {
            cleanStagedUpload(staged);
        }
    }

    @PostMapping("/api/v1/documents/sync")
    @ResponseBody
    public ResponseEntity<SyncResult> syncDocumentsApi(
            ThreadContext ctx,
            @RequestParam(value = "version", required = false) String version) throws IOException {
        requireUploadReady();
        SyncResult result = ragService.syncDirectory(ctx.userId(), versions.resolve(version));
        auditLogger.log("document.sync", null,
                Map.of("indexed", result.indexed().size(),
                       "updated", result.updated().size(),
                       "deleted", result.deleted().size()));
        return ResponseEntity.ok(result);
    }

    @GetMapping("/api/v1/documents")
    @ResponseBody
    public ResponseEntity<List<DocumentInfo>> listDocumentsApi(ThreadContext ctx) {
        return ResponseEntity.ok(ragService.listDocuments(ctx.userId()));
    }

    @DeleteMapping("/api/v1/documents/{docId}")
    @ResponseBody
    public ResponseEntity<Void> deleteDocumentApi(
            ThreadContext ctx,
            @PathVariable String docId,
            @RequestParam(value = "version", required = false) String version) throws IOException {
        String ver = versions.resolve(version);
        ragService.deleteDocument(ctx.userId(), docId, ver);
        auditLogger.log("document.delete", docId, Map.of("version", ver));
        return ResponseEntity.noContent().build();
    }

    // Only these are ever served inline as image/*. Anything else — notably SVG, which can
    // carry an executable <script>/onload and would run same-origin if rendered inline — is
    // forced to download instead.
    private static final Set<String> SAFE_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "webp");

    /**
     * Serves extracted images. Rejects path traversal in docId / filename.
     */
    @GetMapping("/api/v1/images/{docId}/{filename}")
    @ResponseBody
    public ResponseEntity<Resource> getImage(
            ThreadContext ctx,
            @PathVariable String docId,
            @PathVariable String filename) throws IOException {
        if (docId.contains("..") || docId.contains("/") || docId.contains("\\")
                || filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
            return ResponseEntity.badRequest().build();
        }
        Path imagesBase = ragService.userDocumentsDir(ctx.userId()).getParent().resolve("images").normalize();
        Path imgPath = imagesBase.resolve(docId).resolve(filename).normalize();
        // Defense in depth alongside the reject-list above: the resolved path must still
        // land inside imagesBase.
        if (!imgPath.startsWith(imagesBase)) {
            return ResponseEntity.badRequest().build();
        }
        if (!Files.exists(imgPath) || !Files.isRegularFile(imgPath)) {
            return ResponseEntity.notFound().build();
        }

        if (!SAFE_IMAGE_EXTENSIONS.contains(fileExtension(filename))) {
            // Non-raster (SVG, EMF/WMF, etc.) — never render inline. Force download under a
            // locked-down per-response CSP so an embedded script can't execute same-origin
            // even if a browser is coaxed into displaying it directly.
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(filename).build().toString())
                    .header("Content-Security-Policy", "default-src 'none'; sandbox")
                    .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                    .header("X-Robots-Tag", "noindex, nofollow")
                    .body(new FileSystemResource(imgPath));
        }

        String contentType = Files.probeContentType(imgPath);
        if (contentType == null) contentType = "application/octet-stream";
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(contentType))
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                .header("X-Robots-Tag", "noindex, nofollow")
                .body(new FileSystemResource(imgPath));
    }

    /** DB 에 둔 그림의 저장소 — 세터로 받는다(이 컨트롤러의 슬라이스 테스트가 협력자를 목으로 꾸린다). 없으면 DB 링크는 404. */
    private ImageStorage imageStorage;

    @Autowired(required = false)
    public void setImageStorage(ImageStorage imageStorage) {
        this.imageStorage = imageStorage;
    }

    /**
     * DB 에 둔 문서 그림({@code images/db/{dir}/{file}} 링크 — 화면은 {@code "/api/v1/" + 링크}로 부른다). 응답 규칙은 디스크 그림
     * ({@link #getImage})과 같다: 래스터 확장자만 inline, 나머지는 잠근 CSP 로 강제 다운로드. 경로 조각 검사는 {@link ImageRef#parse}
     * 가 한다(DB 키 모양만 받는다).
     */
    @GetMapping("/api/v1/images/db/{dir}/{filename}")
    @ResponseBody
    public ResponseEntity<Resource> getDbImage(@PathVariable String dir, @PathVariable String filename) {
        var ref = ImageRef.parse(ImageRef.DB_PREFIX + dir + "/" + filename);
        if (ref.isEmpty()) return ResponseEntity.badRequest().build();
        if (imageStorage == null) return ResponseEntity.notFound().build();
        var bytes = imageStorage.read(ref.get());
        if (bytes.isEmpty()) return ResponseEntity.notFound().build();
        Resource body = new ByteArrayResource(bytes.get());
        if (!SAFE_IMAGE_EXTENSIONS.contains(fileExtension(filename))) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(filename).build().toString())
                    .header("Content-Security-Policy", "default-src 'none'; sandbox")
                    .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                    .header("X-Robots-Tag", "noindex, nofollow")
                    .body(body);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(rasterContentType(filename)))
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                .header("X-Robots-Tag", "noindex, nofollow")
                .body(body);
    }

    private static String rasterContentType(String filename) {
        return switch (fileExtension(filename)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> "application/octet-stream";
        };
    }

    private static String fileExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return (dot < 0 || dot == filename.length() - 1)
                ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static boolean isChromaDown(Throwable t) {
        while (t != null) {
            if (t instanceof ResourceAccessException) return true;
            t = t.getCause();
        }
        return false;
    }

    /**
     * Selects the eventual source path without making the staged file visible to directory sync.
     * Preserves the existing name for identical content, or adds a suffix for different content.
     *
     * @throws IllegalArgumentException if the resolved destination escapes documentsDir
     */
    /** @param replaces 이 파일로 바꿀 문서 — 그 문서와 이름이 같으면 {@code _v2} 를 붙이지 않고 그 자리에 둔다(옛 원본은 저장할 때 백업으로 옮긴다) */
    private static Path uploadDestination(Path staged, String filename, Path documentsDir, String replaces) throws IOException {
        Files.createDirectories(documentsDir);
        Path base = documentsDir.toAbsolutePath().normalize();
        Path dest = base.resolve(filename).normalize();
        if (!dest.startsWith(base)) {
            throw new IllegalArgumentException("path escapes documentsDir: " + filename);
        }
        if (Files.exists(dest) && computeSha256(staged).equals(computeSha256(dest))) {
            log.debug("Upload no-op: identical content for {}", filename);
            return dest;
        }
        if (Files.exists(dest) && !(replaces != null && com.example.ragagent.ingestion.DocRegistry.filenameFromDocId(replaces).equals(filename))) {
            dest = versionedPath(dest);
        }
        return dest;
    }

    private static void cleanStagedUpload(Path staged) {
        try {
            Files.deleteIfExists(staged);
        } catch (IOException e) {
            log.warn("Unable to clean staged upload {}", staged, e);
        }
    }

    private static String computeSha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
                byte[] buf = new byte[8192];
                while (in.read(buf) != -1) { /* drain */ }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new DocumentIndexingException("SHA-256 not available", e);
        }
    }

    private static Path versionedPath(Path base) {
        String name = base.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext  = dot > 0 ? name.substring(dot)    : "";
        Path dir = base.getParent();
        for (int v = 2; v <= 99; v++) {
            Path candidate = dir.resolve(stem + "_v" + v + ext);
            if (!Files.exists(candidate)) return candidate;
        }
        return dir.resolve(stem + "_v" + Instant.now().toEpochMilli() + ext);
    }
}
