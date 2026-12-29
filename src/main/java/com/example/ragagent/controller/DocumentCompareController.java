package com.example.ragagent.controller;

import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.editor.CarryOverService;
import com.example.ragagent.ingestion.CarryOver;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.security.UploadValidator;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.StorageQuotaService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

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
        model.addAttribute("supported", CarryOverService.supports(filename));
        model.addAttribute("replaces", replaced);
        model.addAttribute("replacesName", replaced == null ? null : ragService.findDocument(ctx.userId(), replaced).map(d -> d.displayLabel())
                .orElse(DocRegistry.filenameFromDocId(replaced)));
        return "fragments/doc-compare :: result";
    }
}
