package com.example.ragagent.controller;

import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.editor.CarryOverService;
import com.example.ragagent.ingestion.CarryOver;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.EditionName;
import com.example.ragagent.security.UploadValidator;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.StorageQuotaService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 올리기 전에 이전 판과 견준다(DOCUMENT_VERSION_DESIGN §7.3). 파일을 받지만 아무것도 남기지 않으므로 업로드 요청 제한에 넣지 않았다 — {@code /admin/**} 라
 * 관리자만 부른다.
 */
@Controller
public class DocumentCompareController {

    private final CarryOverService carryOver;
    private final RagService ragService;
    private final DocumentVersions versions;
    private final StorageQuotaService quota;

    public DocumentCompareController(CarryOverService carryOver, RagService ragService, DocumentVersions versions, StorageQuotaService quota) {
        this.carryOver = carryOver;
        this.ragService = ragService;
        this.versions = versions;
        this.quota = quota;
    }

    /** @param replaces 새 판으로 바꿀 같은 버전의 문서, 없으면 비운다 */
    @PostMapping("/admin/documents/compare")
    public String compare(ThreadContext ctx, @RequestParam MultipartFile file, @RequestParam(required = false) String version,
                          @RequestParam(defaultValue = "false") boolean addHeadingNumbers, @RequestParam(required = false) String replaces, Model model) throws IOException {
        quota.checkCanAccept(file.getSize(), file.getOriginalFilename());
        String filename = UploadValidator.sanitizeFilename(file.getOriginalFilename());
        UploadValidator.checkExtension(filename);
        String replaced = replaces == null || replaces.isBlank() ? null : replaces;
        Path staged = UploadValidator.stageToTemp(file, filename, ragService.userDocumentsDir(ctx.userId()).resolve(".uploads"));
        try {
            model.addAttribute("result", carryOver.compare(staged, filename, versions.resolve(version), addHeadingNumbers, replaced, CarryOver.Previous.AUTO));
        } finally {
            Files.deleteIfExists(staged);
        }
        return result(ctx, filename, replaced, model);
    }

    private String result(ThreadContext ctx, String filename, String replaced, Model model) {
        model.addAttribute("supported", CarryOverService.supports(filename));
        model.addAttribute("replaces", replaced);
        model.addAttribute("replacesName", replaced == null ? null : ragService.findDocument(ctx.userId(), replaced).map(d -> d.displayLabel())
                .orElse(DocRegistry.filenameFromDocId(replaced)));
        return "fragments/doc-compare :: result";
    }

    /** 물어볼 문서가 이보다 많으면 이름이 흔한 것이라 물음이 되지 않는다. */
    private static final int MAX_ASKED = 3;

    /**
     * 고른 파일이 이 버전에 있는 문서의 새 판인지 <b>묻는다</b> — 파일 이름만 보고({@link EditionName}), 파일은 받지 않는다. 물음일 뿐이라 답하지 않으면 따로
     * 올라간다. 비슷한 이름이 없으면 빈 응답이다.
     *
     * @param replaces 바꾸기로 했으면 그 문서 — 묻는 대신 그 문서를 바꾼다고 알린다. 절을 견주지 못하는 형식은 파일을 보내도 할 일이 없어 이것만 부른다
     */
    @GetMapping("/admin/documents/edition-hint")
    public String editionHint(ThreadContext ctx, @RequestParam String name, @RequestParam(required = false) String version,
                              @RequestParam(required = false) String replaces, Model model, HttpServletResponse response) {
        String filename = UploadValidator.sanitizeFilename(name);
        if (replaces != null && !replaces.isBlank()) {
            model.addAttribute("result", new CarryOverService.Comparison(null, null, null));
            return result(ctx, filename, replaces, model);
        }
        String at = versions.resolve(version);
        Map<EditionName.Match, List<DocumentInfo>> found = ragService.listDocuments(ctx.userId()).stream().filter(d -> at.equals(d.version()))
                .collect(Collectors.groupingBy(d -> EditionName.compare(filename, d.filename())));
        List<DocumentInfo> asked = Stream.of(EditionName.Match.IDENTICAL, EditionName.Match.SAME, EditionName.Match.LOOSE)
                .map(m -> found.getOrDefault(m, List.of())).filter(l -> !l.isEmpty()).findFirst().orElse(List.of());
        if (asked.isEmpty() || asked.size() > MAX_ASKED) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return null;
        }
        model.addAttribute("documents", asked);
        return "fragments/doc-compare :: ask";
    }
}
