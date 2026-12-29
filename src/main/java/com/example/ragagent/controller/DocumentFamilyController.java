package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentFamilyService.Linked;
import com.example.ragagent.service.DocumentRenameService;
import com.example.ragagent.service.DocumentVersionService.Why;
import com.example.ragagent.service.DocumentVersions;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 두 버전의 같은 문서를 잇는 다이얼로그 (DOCUMENT_VERSION_DESIGN §7.1) — 「버전」 카드의 [문서 잇기]. {@code /admin/**} 아래라 관리자 전용이다.
 * 잇거나 끊으면 다이얼로그를 다시 그려 주고, 문서 목록과 카드는 {@code HX-Trigger} 의 {@code doc-links-changed} 를 듣고 새로 읽는다.
 */
@Controller
public class DocumentFamilyController {

    /** 짝 하나의 값 {@code 왼쪽 id/오른쪽 id} — 파일명에는 {@code /} 가 들어갈 수 없다. */
    private static final char PAIR = '/';

    private final DocumentFamilyService families;
    private final DocumentRenameService names;
    private final DocumentVersions versions;
    private final AuditLogger audit;
    private final MessageSource messages;

    public DocumentFamilyController(DocumentFamilyService families, DocumentRenameService names, DocumentVersions versions,
                                    AuditLogger audit, MessageSource messages) {
        this.families = families;
        this.names = names;
        this.versions = versions;
        this.audit = audit;
        this.messages = messages;
    }

    @GetMapping("/admin/versions/links")
    public String dialog(@RequestParam String left, @RequestParam String right, Model model) {
        return show(left, right, model);
    }

    private String show(String left, String right, Model model) {
        model.addAttribute("versions", versions.names());
        model.addAttribute("left", left);
        model.addAttribute("right", right);
        if (!left.equals(right)) model.addAttribute("comparison", families.compare(left, right));
        return "fragments/doc-links :: dialog";
    }

    /** 카드의 배지 — 기본 버전과 견준 후보 수. 카드를 그린 뒤에 따로 묻는다(문서가 많으면 변환 MD 를 읽는 데 시간이 든다). */
    @GetMapping(value = "/admin/versions/links/count", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String count(@RequestParam String version, Locale locale) {
        int n = families.compare(versions.defaultName(), version).candidates().size();
        return n == 0 ? "" : text("link.count", locale, n);
    }

    /** {@code pair} 를 모두 잇는다 — 후보 목록에서 고른 것이거나, 직접 고른 {@code manualLeft}·{@code manualRight}. */
    @PostMapping("/admin/versions/links")
    public String link(ThreadContext ctx, @RequestParam MultiValueMap<String, String> form, @RequestParam String left, @RequestParam String right,
                       @RequestParam(defaultValue = "false") boolean fill, Locale locale, HttpServletResponse response, Model model) {
        List<Map.Entry<String, String>> pairs = new ArrayList<>();
        for (String p : form.getOrDefault("pair", List.of())) {
            int at = p.indexOf(PAIR);
            if (at > 0) pairs.add(Map.entry(p.substring(0, at), p.substring(at + 1)));
        }
        String a = form.getFirst("manualLeft"), b = form.getFirst("manualRight");
        if (a != null && !a.isBlank() && b != null && !b.isBlank()) pairs.add(Map.entry(a, b));

        Linked done = families.linkAll(ctx.userId(), pairs, fill);
        for (Map.Entry<String, String> p : pairs) audit.log("document.link", p.getKey(), Map.of("other", p.getValue()));
        String task = done.renamed().isEmpty() ? null : names.refresh(done.renamed(), locale);
        changed(response, task);
        List<String> problems = new ArrayList<>(done.refused().stream().map(w -> why(w, locale)).toList());
        problems.addAll(done.skipped());
        model.addAttribute("result", pairs.isEmpty() ? text("link.none-chosen", locale)
                : text("link.done", locale, done.linked(), done.renamed().size(), done.tagged()));
        model.addAttribute("problems", problems);
        return show(left, right, model);
    }

    @PostMapping("/admin/versions/links/remove")
    public String unlink(@RequestParam String docId, @RequestParam String left, @RequestParam String right, HttpServletResponse response, Model model) {
        families.unlink(docId);
        audit.log("document.unlink", docId);
        changed(response, null);
        return show(left, right, model);
    }

    private static void changed(HttpServletResponse response, String nameTask) {
        response.setHeader("HX-Trigger", nameTask == null ? "{\"doc-links-changed\":{}}"
                : "{\"doc-links-changed\":{},\"doc-name-task\":{\"taskId\":\"" + nameTask + "\"}}");
    }

    private String why(Why w, Locale locale) {
        return text(w.messageKey(), locale, w.args().toArray());
    }

    private String text(String key, Locale locale, Object... args) {
        return messages.getMessage(key, args, locale);
    }
}
