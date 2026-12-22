package com.example.ragagent.controller;

import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.EditorDocument;
import com.example.ragagent.editor.EditorView;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 문서 편집 화면(DOCUMENT_EDITOR_DESIGN) — 문서 하나를 이어서 보면서 고친다. 전부 {@code /admin/**} 아래라 관리자만 열린다(보안 체인 — 여기서 따로
 * 검사하지 않는다). {@link AdminController} 와 따로 둔 이유는 생성자에 협력자를 얹으면 슬라이스 테스트가 흔들리기 때문이다({@code EmbeddingRebuildController}
 * 선례).
 */
@Controller
public class DocumentEditController {

    /** 사유 평문 — 문자셋을 밝히지 않으면 ISO-8859-1 로 나가 한국어가 깨진다. */
    private static final MediaType TEXT_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);
    /** 한 번에 내주는 블록 수의 상한. */
    static final int MAX_BLOCKS = 400;

    private final DocumentEditService service;

    public DocumentEditController(DocumentEditService service) {
        this.service = service;
    }

    @ExceptionHandler(DocumentEditService.ChangedException.class)
    public ResponseEntity<String> changed(DocumentEditService.ChangedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(TEXT_UTF8).body(e.getMessage());
    }

    @ExceptionHandler(DocumentEditService.NotFoundException.class)
    public ResponseEntity<String> notFound(DocumentEditService.NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(TEXT_UTF8).body(e.getMessage());
    }

    /** @param chunk 이 청크가 있는 자리에서 연다(청크 화면의 [문서에서 보기]) */
    @GetMapping("/admin/documents/{docId}/edit")
    public String page(@PathVariable String docId, @RequestParam(required = false) String chunk, Model model) {
        EditorDocument d = service.open(docId);
        model.addAttribute("docId", docId);
        model.addAttribute("docTitle", d.title());
        model.addAttribute("filename", d.filename());
        model.addAttribute("startBlock", chunk == null ? 0 : EditorView.blockOfChunk(d, chunk));
        return "document-editor";
    }

    @GetMapping("/admin/documents/{docId}/edit/outline")
    @ResponseBody
    public EditorView.Outline outline(@PathVariable String docId) {
        return EditorView.outline(service.open(docId));
    }

    @GetMapping("/admin/documents/{docId}/edit/blocks")
    @ResponseBody
    public List<EditorView.BlockView> blocks(@PathVariable String docId, @RequestParam String token, @RequestParam int from, @RequestParam int to) {
        return EditorView.blocks(service.opened(docId, token), from, Math.min(to, from + MAX_BLOCKS));
    }

    @GetMapping("/admin/documents/{docId}/edit/find")
    @ResponseBody
    public List<EditorView.Found> find(@PathVariable String docId, @RequestParam String token, @RequestParam String q) {
        return EditorView.find(service.opened(docId, token), q);
    }
}
