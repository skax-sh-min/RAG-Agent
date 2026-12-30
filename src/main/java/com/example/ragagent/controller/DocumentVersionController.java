package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.service.DocumentVersionService;
import com.example.ragagent.service.DocumentVersionService.Action;
import com.example.ragagent.service.DocumentVersionService.Plan;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersionService.Result;
import com.example.ragagent.service.DocumentVersionService.Row;
import com.example.ragagent.service.DocumentVersionService.Step;
import com.example.ragagent.service.DocumentVersionService.Why;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import com.example.ragagent.context.ThreadContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 문서 관리 화면의 「버전」 카드 (DOCUMENT_VERSION_DESIGN §4.5) — 이름 바꾸기 · 문서 옮기기 · 복사 · 기본 버전 · 빈 버전 지우기. {@code /admin/**}
 * 아래라 모든 인증 모드에서 관리자 전용이다.
 *
 * <p>버전 이름에는 {@code #} · 공백 · {@code :} 이 들어갈 수 있어 경로가 아니라 폼 값으로 받는다. 이름 바꾸기와 옮기기는
 * {@link IndexingProgressService#startWorker} 로 돌린다 — 그래야 app-launcher 가 도중에 앱을 멈추지 않고, 화면은 업로드와 같은 진행 주소를 본다.
 */
@Controller
public class DocumentVersionController {

    private static final Logger log = LoggerFactory.getLogger(DocumentVersionController.class);

    private final DocumentVersionService service;
    private final DocumentVersions versions;
    private final RagService ragService;
    private final IndexingProgressService progress;
    private final AuditLogger audit;
    private final MessageSource messages;

    public DocumentVersionController(DocumentVersionService service, DocumentVersions versions, RagService ragService,
                                     IndexingProgressService progress, AuditLogger audit, MessageSource messages) {
        this.service = service;
        this.versions = versions;
        this.ragService = ragService;
        this.progress = progress;
        this.audit = audit;
        this.messages = messages;
    }

    @GetMapping("/admin/versions")
    public String card(Model model) {
        List<Row> rows = service.overview();
        model.addAttribute("versionRows", rows);
        model.addAttribute("supported", service.supported());
        // 버전을 아직 나누지 않은 배포 — 지금 문서의 버전 이름부터 묻는다
        model.addAttribute("firstSplit", rows.size() == 1 && rows.getFirst().documents() > 0
                && DocumentVersion.usesRootFolder(rows.getFirst().name()));
        return "fragments/doc-versions :: card";
    }

    /** 이름 바꾸기 · 옮기기 다이얼로그의 본문 — 새 이름을 이미 받았으면(첫 버전 나누기) 미리보기까지. */
    @GetMapping("/admin/versions/dialog")
    public String dialog(ThreadContext ctx, @RequestParam String action, @RequestParam String from,
                         @RequestParam(defaultValue = "") String to, Locale locale, Model model) {
        Action what = actionOf(action);
        boolean move = what == Action.MOVE;
        if (!move && !to.isBlank()) showPlan(what == Action.COPY ? service.planCopy(from, to) : service.planRename(from, to), locale, model);
        model.addAttribute("action", action);
        model.addAttribute("from", from);
        model.addAttribute("to", to);
        model.addAttribute("targets", versions.names().stream().filter(v -> !v.equals(from)).toList());
        model.addAttribute("documents", !move ? List.of() : ragService.listDocuments(ctx.userId()).stream()
                .filter(d -> from.equals(d.version())).sorted(Comparator.comparing(DocumentInfo::filename)).toList());
        return "fragments/doc-versions :: dialog";
    }

    /** 무엇이 바뀌는지 — 아무것도 쓰지 않는다. */
    @PostMapping("/admin/versions/plan")
    public String plan(@RequestParam String action, @RequestParam String from, @RequestParam(defaultValue = "") String to,
                       @RequestParam MultiValueMap<String, String> form, Locale locale, Model model) {
        showPlan(switch (actionOf(action)) {
            case RENAME -> service.planRename(from, to);
            case MOVE -> service.planMove(docIds(form), to);
            case COPY -> service.planCopy(from, to);
        }, locale, model);
        return "fragments/doc-versions :: plan";
    }

    /**
     * 고른 문서들 — {@code @RequestParam List<String>} 으로 받지 않는다. 값이 하나면 스프링이 쉼표에서 나누는데, 폴더에 직접 넣어 동기화한 문서의 id 에는
     * 쉼표가 들어 있을 수 있다.
     */
    static List<String> docIds(MultiValueMap<String, String> form) {
        return form.getOrDefault("docIds", List.of());
    }

    private void showPlan(Plan plan, Locale locale, Model model) {
        model.addAttribute("plan", plan);
        model.addAttribute("blockers", texts(plan.blockers(), locale));
    }

    @PostMapping("/admin/versions/rename")
    public ResponseEntity<Map<String, Object>> rename(ThreadContext ctx, @RequestParam String from, @RequestParam String to, Locale locale) {
        return start(ctx, service.planRename(from, to), locale);
    }

    @PostMapping("/admin/versions/move")
    public ResponseEntity<Map<String, Object>> move(ThreadContext ctx, @RequestParam MultiValueMap<String, String> form, @RequestParam String to, Locale locale) {
        return start(ctx, service.planMove(docIds(form), to), locale);
    }

    @PostMapping("/admin/versions/copy")
    public ResponseEntity<Map<String, Object>> copy(ThreadContext ctx, @RequestParam String from, @RequestParam String to, Locale locale) {
        return start(ctx, service.planCopy(from, to), locale);
    }

    private ResponseEntity<Map<String, Object>> start(ThreadContext ctx, Plan plan, Locale locale) {
        if (!plan.possible()) throw new RefusedException(plan.blockers());
        AuditLogger.Actor who = audit.actorOf(ctx.userId());     // 워커에는 로그인도 요청도 없다
        String taskId = progress.newTaskId();
        progress.startWorker(taskId, "doc-version-", () -> {
            try {
                Result r = service.apply(plan, () -> progress.beginUploadCommit(taskId), step -> progress.publish(taskId,
                        IndexingProgressEvent.of("version", plan.steps().indexOf(step) + 1, plan.steps().size(), null, text("version.step." + step.name(), locale))));
                audit.log(who, "document.version." + nameOf(plan), r.plan().from(), Map.of(
                        "to", r.plan().to(), "documents", r.plan().documents(), "chunks", r.plan().chunks(), "files", r.files(),
                        "backup", String.valueOf(r.backup())));
                progress.publish(taskId, IndexingProgressEvent.of("done", 0, 0, null, doneText(r, locale)));
            } catch (IndexingCancelledException e) {
                log.info("[VERSION] 취소했다 — 아무것도 바뀌지 않았다");
                progress.publish(taskId, IndexingProgressEvent.cancelled());
            } catch (RefusedException e) {
                progress.publish(taskId, IndexingProgressEvent.error(null, String.join("\n", texts(e.reasons(), locale))));
            } catch (Exception | Error e) {
                log.error("[VERSION] 실패: '{}' → '{}'", plan.from(), plan.to(), e);
                progress.publish(taskId, IndexingProgressEvent.error(null, text("version.failed", locale, String.valueOf(e.getMessage()))));
            }
        });
        return ResponseEntity.accepted().body(Map.of("taskId", taskId));
    }

    private String doneText(Result r, Locale locale) {
        Plan p = r.plan();
        String done = text("version.done." + nameOf(p), locale, p.from(), p.to(), p.documents());
        return r.leftover().isEmpty() ? done : done + "\n" + text("version.done.leftover", locale, String.join(", ", r.leftover()));
    }

    /** 기본 버전을 바꾸기 전에 — 바꾸면 기본 검색에서 빠지는 것을 보인다(§7.4). */
    @GetMapping("/admin/versions/check")
    public String check(@RequestParam String name, Locale locale, Model model) {
        DocumentVersionService.SwitchCheck check = service.checkDefault(name);
        model.addAttribute("check", check);
        model.addAttribute("blockers", texts(check.blockers(), locale));
        return "fragments/doc-links :: check";
    }

    /** 화면 곳곳(업로드의 버전, 문서 목록, 기본 표시)이 바뀌므로 페이지를 새로 그리게 한다. */
    @PostMapping("/admin/versions/default")
    public ResponseEntity<Void> setDefault(@RequestParam String name) {
        String old = versions.defaultName();
        service.setDefault(name);
        audit.log("document.version.default", name, Map.of("before", old));
        return ResponseEntity.noContent().header("HX-Refresh", "true").build();
    }

    @PostMapping("/admin/versions/delete")
    public ResponseEntity<Void> delete(@RequestParam String name) {
        service.delete(name);
        audit.log("document.version.delete", name);
        return ResponseEntity.noContent().header("HX-Refresh", "true").build();
    }

    /** 할 수 없는 까닭은 상태 코드가 아니라 {@code detail} 로 말한다 — 화면은 그것을 그대로 보인다. */
    @ExceptionHandler(RefusedException.class)
    public ResponseEntity<ProblemDetail> refused(RefusedException e, Locale locale) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, String.join("\n", texts(e.reasons(), locale))));
    }

    private static Action actionOf(String action) {
        return switch (action) {
            case "rename" -> Action.RENAME;
            case "move" -> Action.MOVE;
            case "copy" -> Action.COPY;
            default -> throw new IllegalArgumentException("action 은 rename · move · copy 중 하나여야 합니다: " + action);
        };
    }

    private static String nameOf(Plan p) {
        return p.action().name().toLowerCase(Locale.ROOT);
    }

    private List<String> texts(List<Why> reasons, Locale locale) {
        return reasons.stream().map(w -> text(w.messageKey(), locale, w.args().toArray())).distinct().collect(Collectors.toList());
    }

    private String text(String key, Locale locale, Object... args) {
        return messages.getMessage(key, args, locale);
    }
}
