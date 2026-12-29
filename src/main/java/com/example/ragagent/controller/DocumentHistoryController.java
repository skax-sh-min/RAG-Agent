package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.editor.DocumentDiffService;
import com.example.ragagent.editor.DocumentDiffService.Diff;
import com.example.ragagent.editor.DocumentDiffService.Section;
import com.example.ragagent.editor.DocumentDiffService.Side;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.exception.RagException;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.repository.DocumentSnapshotRepository.Snapshot;
import com.example.ragagent.service.DocumentSnapshotService;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.workflow.ReviewDiff;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 문서 이력 — 찍기 · 비교 · 되돌리기(DOCUMENT_VERSION_DESIGN §8). {@code /admin/**} 아래라 모든 인증 모드에서 관리자 전용이다. 되돌리기는 임베딩을 다시 할 수
 * 있어 {@link IndexingProgressService#startWorker} 로 돌린다.
 */
@Controller
public class DocumentHistoryController {

    private static final Logger log = LoggerFactory.getLogger(DocumentHistoryController.class);

    /** 글을 나란히 보이는 절의 상한 — 넘으면 제목만 센다. */
    private static final int MAX_SHOWN = 150;

    private final DocumentSnapshotService snapshots;
    private final DocumentDiffService diffs;
    private final DocumentVersions versions;
    private final IndexingProgressService progress;
    private final AuditLogger audit;
    private final MessageSource messages;

    public DocumentHistoryController(DocumentSnapshotService snapshots, DocumentDiffService diffs, DocumentVersions versions, IndexingProgressService progress,
                                     AuditLogger audit, MessageSource messages) {
        this.snapshots = snapshots;
        this.diffs = diffs;
        this.versions = versions;
        this.progress = progress;
        this.audit = audit;
        this.messages = messages;
    }

    // ── 이력 ─────────────────────────────────────────────────────────────────

    @GetMapping("/admin/documents/{docId}/history")
    public String panel(@PathVariable String docId, Model model) {
        Side now = diffs.side(DocumentDiffService.ref(docId));
        List<Side> others = diffs.choices(docId);
        model.addAttribute("doc", now);
        model.addAttribute("items", snapshots.list(docId));
        model.addAttribute("partners", others.stream().filter(s -> s.snapshot() == null && !s.docId().equals(docId)).toList());
        model.addAttribute("restoreSupported", snapshots.restoreSupported());
        return "fragments/doc-history :: panel";
    }

    @PostMapping("/admin/documents/{docId}/history")
    public String take(ThreadContext ctx, @PathVariable String docId, @RequestParam(required = false) String label, @RequestParam(required = false) String note, Model model) {
        Snapshot s = snapshots.take(docId, label, note, ctx.userId());
        audit.log("document.snapshot", docId, Map.of("snapshot", s.id(), "chunks", s.chunks()));
        return panel(docId, model);
    }

    /** 이름과 메모를 고친다 — 자동으로 찍은 것도 이름을 붙이면 지워지지 않는다. */
    @PostMapping("/admin/document-history/{id}")
    public String describe(@PathVariable long id, @RequestParam(required = false) String label, @RequestParam(required = false) String note, Model model) {
        snapshots.describe(id, label, note);
        return panel(snapshots.require(id).docId(), model);
    }

    @DeleteMapping("/admin/document-history/{id}")
    public String delete(@PathVariable long id, Model model) {
        String docId = snapshots.require(id).docId();
        snapshots.delete(id);
        audit.log("document.snapshot.delete", docId, Map.of("snapshot", id));
        return panel(docId, model);
    }

    @PostMapping("/admin/document-history/{id}/restore")
    public ResponseEntity<Map<String, Object>> restore(ThreadContext ctx, @PathVariable long id, Locale locale) {
        Snapshot s = snapshots.require(id);
        AuditLogger.Actor who = audit.actorOf(ctx.userId());     // 워커에는 로그인도 요청도 없다
        String taskId = progress.newTaskId();
        progress.startWorker(taskId, "doc-restore-", () -> {
            try {
                DocumentSnapshotService.Restored r = snapshots.restore(id, (done, total) -> progress.publish(taskId,
                        IndexingProgressEvent.of("embedding", done, total, null, text("history.step.embedding", locale))), () -> progress.beginUploadCommit(taskId));
                audit.log(who, "document.restore", r.docId(), Map.of("snapshot", id, "from", s.docId(), "chunks", r.chunks(), "embedded", r.embedded()));
                progress.publish(taskId, IndexingProgressEvent.of("done", 0, 0, null, text("history.done", locale, r.chunks(), r.embedded())));
            } catch (IndexingCancelledException e) {
                progress.publish(taskId, IndexingProgressEvent.cancelled());
            } catch (RefusedException e) {
                progress.publish(taskId, IndexingProgressEvent.error(s.docId(), String.join("\n", texts(e, locale))));
            } catch (RagException e) {
                progress.publish(taskId, IndexingProgressEvent.error(s.docId(), e.getMessage()));
            } catch (Exception e) {
                log.error("[HISTORY] 되돌리지 못했다 snapshot={}", id, e);
                progress.publish(taskId, IndexingProgressEvent.error(s.docId(), text("history.failed", locale)));
            }
        });
        return ResponseEntity.accepted().body(Map.of("taskId", taskId));
    }

    // ── 비교 ─────────────────────────────────────────────────────────────────

    /** 화면의 절 하나 — 두 칸의 강조는 수정안 검토 화면과 같은 것을 쓴다. */
    public record Shown(Section section, ReviewDiff.Panes panes) {}

    @GetMapping("/admin/documents/diff")
    public String diff(@RequestParam String left, @RequestParam String right, Model model) {
        Side a = diffs.side(left), b = diffs.side(right);
        model.addAttribute("left", a);
        model.addAttribute("right", b);
        List<Side> choices = diffs.choices(b.docId());
        // 잇지 않은 두 문서를 주소로 직접 골랐을 때도 고른 것이 목록에 보이게
        model.addAttribute("choices", choices.stream().anyMatch(s -> s.ref().equals(left)) ? choices : java.util.stream.Stream.concat(java.util.stream.Stream.of(a), choices.stream()).toList());
        model.addAttribute("multipleVersions", versions.multiple());
        Diff d = diffs.diff(a, b);
        model.addAttribute("diff", d);
        model.addAttribute("shown", d.sections().stream().limit(MAX_SHOWN).map(s -> new Shown(s, s.change().equals("moved") ? null : ReviewDiff.of(s.before(), s.after()))).toList());
        return "document-diff";
    }

    @GetMapping("/admin/versions/diff")
    public String versionDiff(@RequestParam String left, @RequestParam String right, Model model) {
        model.addAttribute("versionDiff", diffs.versions(versions.resolve(left), versions.resolve(right)));
        return "version-diff";
    }

    /** 할 수 없는 까닭은 상태 코드가 아니라 {@code detail} 로 말한다 — 화면은 그것을 그대로 보인다. */
    @ExceptionHandler(RefusedException.class)
    public ResponseEntity<ProblemDetail> refused(RefusedException e, Locale locale) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, String.join("\n", texts(e, locale))));
    }

    private List<String> texts(RefusedException e, Locale locale) {
        return e.reasons().stream().map(w -> text(w.messageKey(), locale, w.args().toArray())).distinct().collect(Collectors.toList());
    }

    private String text(String key, Locale locale, Object... args) {
        return messages.getMessage(key, args, locale);
    }
}
