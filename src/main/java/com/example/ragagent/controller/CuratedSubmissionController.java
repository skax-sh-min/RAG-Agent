package com.example.ragagent.controller;

import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.repository.CuratedSubmissionRepository;
import com.example.ragagent.security.CurrentUser;
import com.example.ragagent.service.CuratedImageStore;
import com.example.ragagent.service.CuratedSubmissionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 청크 추가 게시판 (사용자 측) — post a chunk proposal, watch its review status.
 *
 * <p>Guest-open in every auth mode, exactly like chat: the write it performs is a pending row that
 * has no effect on search until an admin approves it. Everything is scoped to
 * {@link CurrentUser#userId()} — note that in no-auth mode this is only a per-visitor id when
 * {@code app.auth.guest-identity} is set to something other than the default {@code shared}
 * (see {@code GuestIdentityResolver}); under {@code shared} every guest sees one common list.
 */
@Controller
@RequestMapping("/curated/submissions")
public class CuratedSubmissionController {

    private static final Logger log = LoggerFactory.getLogger(CuratedSubmissionController.class);

    private static final int PAGE_SIZE = 20;

    private final CuratedSubmissionService service;
    private final CuratedImageStore imageStore;
    private final CurrentUser currentUser;

    public CuratedSubmissionController(CuratedSubmissionService service,
                                       CuratedImageStore imageStore,
                                       CurrentUser currentUser) {
        this.service = service;
        this.imageStore = imageStore;
        this.currentUser = currentUser;
    }

    /**
     * "내 제안" page — the write form plus this user's submissions and their review outcomes.
     * Rendering the page also clears the author's unread-badge state: opening the list <em>is</em>
     * reading it, so a separate "확인" click would be busywork.
     */
    @GetMapping
    public String page(@RequestParam(defaultValue = "0") int offset,
                       @RequestParam(required = false) String status,
                       @RequestParam(required = false) String fromThread,
                       @RequestParam(required = false) Long fromTurn,
                       Model model) {
        String userId = currentUser.userId();
        service.markAllReadForAuthor(userId);
        String filter = (status == null || status.isBlank() || "all".equals(status)) ? null : status;
        model.addAttribute("submissions", service.listMine(userId, filter, offset, PAGE_SIZE));
        model.addAttribute("submissionStatus", status == null ? "all" : status);
        model.addAttribute("offset", offset);
        model.addAttribute("pageSize", PAGE_SIZE);
        model.addAttribute("chunkSize", service.chunkSizeForBody());
        model.addAttribute("maxTitleLength", CuratedSubmissionService.MAX_TITLE_LEN);
        model.addAttribute("maxSummaryLength", CuratedSubmissionService.MAX_SUMMARY_LEN);
        model.addAttribute("maxKeywordsLength", CuratedSubmissionService.MAX_KEYWORDS_LEN);
        model.addAttribute("maxTags", com.example.ragagent.model.TagUtils.MAX_TAGS);
        model.addAttribute("maxImages", CuratedImageStore.MAX_IMAGES_PER_SUBMISSION);
        if (fromThread != null && fromTurn != null) {
            prefill(userId, fromThread, fromTurn, model);
        }
        return "curated-submissions";
    }

    /**
     * §10.11 — opens the form on a 좋아요한 답변. The text comes from the turn on the server
     * ({@code prefillFromTurn}), never from the query string.
     *
     * <p>A turn that already has a live proposal doesn't get a second draft (열린 항목 (a)) —
     * the page points at the existing entry instead. A duplicate would be two review items for one
     * answer, and after approval {@code curated_qa}'s {@code UNIQUE(source_turn_id)} would reject
     * the second one anyway, at a point where the author has already retyped everything.
     */
    private void prefill(String userId, String threadId, long turnId, Model model) {
        var existing = service.findLiveProposalForTurn(turnId);
        if (existing.isPresent()) {
            model.addAttribute("duplicateOfSubmissionId", existing.get().id());
            return;
        }
        service.prefillFromTurn(userId, threadId, turnId).ifPresent(p -> {
            model.addAttribute("draftTitle", p.title());
            model.addAttribute("draftBody", p.body());
            model.addAttribute("draftTags", p.tags());
            model.addAttribute("draftSummary", p.summary());
            model.addAttribute("draftDocVersions", String.join(DocumentVersion.SCOPE_SEPARATOR, p.docVersions()));
            model.addAttribute("prefill", p);
        });
    }

    /**
     * Plain form POST + redirect (not HTMX): validation failures surface as a flash message on the
     * re-rendered page. A JSON error from {@code GlobalExceptionHandler} would be the wrong shape
     * here — this is an HTML form, not an API call.
     */
    @PostMapping
    public String submit(@RequestParam String title,
                         @RequestParam String body,
                         @RequestParam(required = false) String tags,
                         @RequestParam(required = false) String summary,
                         @RequestParam(required = false) String keywords,
                         @RequestParam(required = false) String sourceThreadId,
                         @RequestParam(required = false) Long sourceTurnId,
                         @RequestParam MultiValueMap<String, String> form,
                         RedirectAttributes flash) {
        // 목록 파라미터로 바로 받지 않는다 — 값이 하나면 스프링이 쉼표에서 쪼개는데 버전 이름에는 쉼표가 들어갈 수 있다.
        List<String> docVersions = !form.containsKey("docVersionsShown") ? null
                : form.getOrDefault("docVersions", List.of());
        try {
            service.submit(currentUser.userId(), title, body,
                    com.example.ragagent.model.TagUtils.parseTagList(tags),
                    sourceThreadId, sourceTurnId, summary, keywords, docVersions);
            flash.addFlashAttribute("submitSuccess",
                    "제안이 등록되었습니다. 관리자가 검토 후 임베딩을 실행하면 검색에 반영됩니다.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("submitError", e.getMessage());
            // Hand the draft back so a rejection doesn't wipe what the user typed.
            flash.addFlashAttribute("draftTitle", title);
            flash.addFlashAttribute("draftBody", body);
            flash.addFlashAttribute("draftTags", tags);
            flash.addFlashAttribute("draftSummary", summary);
            flash.addFlashAttribute("draftKeywords", keywords);
            if (docVersions != null) {
                flash.addFlashAttribute("draftDocVersions", String.join(DocumentVersion.SCOPE_SEPARATOR, docVersions));
            }
            // 출처 턴도 함께 되돌린다 — 안 그러면 재제출에서 좋아요 출신이라는 사실이 조용히
            // 사라져 손으로 쓴 제안이 되고, 관리자는 [DN] 표기 없이 검토하게 된다.
            flash.addFlashAttribute("draftSourceThreadId", sourceThreadId);
            flash.addFlashAttribute("draftSourceTurnId", sourceTurnId);
        }
        return "redirect:/curated/submissions";
    }

    /**
     * 본문 이미지 업로드. Unlike {@link #submit} this <em>is</em> an API call (the form's JS posts
     * it and splices the returned marker into the textarea at the caret), so a JSON error body is
     * the right shape and {@code IllegalArgumentException} is left to
     * {@code GlobalExceptionHandler} → 400.
     *
     * <p>Uploading is deliberately eager — it happens while the author is still typing, before any
     * submission row exists — so that 미리보기 can show the real picture. The cost is drafts that
     * are never posted; {@code CuratedImageStore.sweepOrphans} collects those.
     */
    @PostMapping("/images")
    @ResponseBody
    public ResponseEntity<Map<String, String>> uploadImage(@RequestParam MultipartFile file) throws IOException {
        try {
            String path = imageStore.store(file);
            return ResponseEntity.ok(Map.of("path", path, "marker", "[이미지: " + path + "]"));
        } catch (UnsupportedFileTypeException e) {
            log.warn("[SUBMISSION] 이미지 업로드 거부 user={}: {}", currentUser.userId(), e.getMessage());
            return ResponseEntity.unprocessableEntity().body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 철회 — §10.11 widened to approved submissions: an author can now take back knowledge they
     * contributed, which also retracts it from search ({@code CuratedSubmissionService.withdraw}).
     * Rejected and already-withdrawn rows still refuse.
     */
    @PostMapping("/{id}/withdraw")
    public String withdraw(@PathVariable long id, RedirectAttributes flash) {
        if (service.withdraw(id, currentUser.userId())) {
            flash.addFlashAttribute("submitSuccess", "제안을 철회했습니다. 검색에서도 제외됩니다.");
        } else {
            flash.addFlashAttribute("submitError", "이미 반려·철회된 제안은 철회할 수 없습니다.");
        }
        return "redirect:/curated/submissions";
    }

    /**
     * §10.11 저자 수정 — the author's own full text, for the edit offcanvas. Scoped to the caller,
     * so this cannot be used to read someone else's draft.
     */
    @GetMapping("/{id}/detail")
    @ResponseBody
    public ResponseEntity<?> detail(@PathVariable long id) {
        return service.findById(id)
                .filter(s -> currentUser.userId().equals(s.authorUserId()))
                .<ResponseEntity<?>>map(s -> ResponseEntity.ok(Map.<String, Object>of(
                        "id",       s.id(),
                        "title",    s.title(),
                        "body",     s.body(),
                        "tags",     s.tags() == null ? "" : s.tags(),
                        "summary",  s.summary()  == null ? "" : s.summary(),
                        "keywords", s.keywords() == null ? "" : s.keywords(),
                        "docVersions", s.docVersionList(),
                        "status",   s.displayStatus(),
                        // 수정·철회가 가능한 상태인가. 반려·철회된 제안은 읽기 전용이다.
                        "editable", s.isPending()
                                || CuratedSubmissionRepository.STATUS_APPROVED.equals(s.status()))))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * §10.11 저자 수정 저장. Returns 409 when the submission is no longer editable (a reviewer got
     * to it first, or it was already withdrawn) and 400 with the validation message otherwise —
     * the offcanvas renders both inline, so unlike {@link #submit} this is a real API call.
     */
    @PostMapping("/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> update(@PathVariable long id,
                                                      @RequestBody Map<String, Object> body) {
        String title = body.get("title") instanceof String s ? s : null;
        String text  = body.get("body")  instanceof String s ? s : null;
        List<String> tags = com.example.ragagent.model.TagUtils.parseTagList(
                body.get("tags") instanceof String s ? s : null);
        String summary  = body.get("summary")  instanceof String s ? s : null;
        String keywords = body.get("keywords") instanceof String s ? s : null;
        try {
            boolean ok = service.updateByAuthor(id, currentUser.userId(), title, text, tags,
                    summary, keywords, stringList(body.get("docVersions")));
            return ok ? ResponseEntity.ok(Map.<String, Object>of("status", "pending"))
                      : ResponseEntity.status(409).body(Map.<String, Object>of(
                            "message", "이미 처리된 제안은 수정할 수 없습니다."));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("message", e.getMessage()));
        }
    }

    /** JSON 의 문자열 목록 — 없거나 목록이 아니면 {@code null}(보내지 않음). 관리자 화면({@code AdminController})도 쓴다. */
    static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) return null;
        return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    /**
     * "빈 칸 자동 생성" — 본문에서 요약·키워드를 LLM 한 번으로 만든다.
     *
     * <p>현재 입력값을 함께 받아 <b>비어 있는 칸만</b> 채운다. 판정을 서버에서 하는 이유는
     * {@code CuratedSubmissionService.enrich} 에 적어 두었다. 게스트도 부를 수 있는 경로라
     * 남용 대상이 되는데, 그 방어는 여기 있지 않다 — {@code RateLimitFilter} 의 {@code default}
     * 버킷(분당 120)이 이 경로에도 걸리고, LLM 호출 자체는 {@code LlmRouter} 의 동시성 게이트를
     * 지난다. 그래서 여기서는 본문이 비었는지만 보고 나머지는 공유 장치에 맡긴다.
     */
    @PostMapping("/enrich")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> enrich(@RequestBody Map<String, Object> req) {
        String body     = req.get("body")     instanceof String s ? s : null;
        String summary  = req.get("summary")  instanceof String s ? s : null;
        String keywords = req.get("keywords") instanceof String s ? s : null;
        try {
            CuratedSubmissionService.Enrichment out = service.enrich(body, summary, keywords);
            return ResponseEntity.ok(Map.<String, Object>of(
                    "summary",   out.summary(),
                    "keywords",  out.keywords(),
                    "llmCalled", out.llmCalled()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("message", e.getMessage()));
        }
    }

    /**
     * Header-badge poll (~60 s) — reviewed submissions this user hasn't looked at yet. Scoped to
     * the caller, so it leaks nothing regardless of auth mode.
     */
    @GetMapping("/unread-count")
    @ResponseBody
    public Map<String, Integer> unreadCount() {
        return Map.of("count", service.countUnreadForAuthor(currentUser.userId()));
    }
}
