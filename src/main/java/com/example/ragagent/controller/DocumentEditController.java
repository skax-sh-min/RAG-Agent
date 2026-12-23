package com.example.ragagent.controller;

import com.example.ragagent.editor.BlockEdits;
import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.DocumentSaveService;
import com.example.ragagent.editor.EditorDocument;
import com.example.ragagent.editor.EditorView;
import com.example.ragagent.security.CurrentUser;
import com.example.ragagent.service.VisionDescriptionService;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
    private final DocumentSaveService saves;
    private final CurrentUser currentUser;
    private final MessageSource messages;

    public DocumentEditController(DocumentEditService service, DocumentSaveService saves, CurrentUser currentUser, MessageSource messages) {
        this.service = service;
        this.saves = saves;
        this.currentUser = currentUser;
        this.messages = messages;
    }

    /** 저장 요청 — 수정과 함께, 화면이 보여 준 계획의 지문을 보낸다. */
    public record SaveRequest(DocumentEditService.Draft draft, String digest, boolean keywords) {}

    /** 화면에서 고치던 블록 — {@code block} 은 원래 블록의 시작 줄 번호, 새로 넣은 블록이면 {@code null}. */
    public record MarkdownRequest(String token, Integer block, BlockEdits.Content content) {}

    /** 쓸 수 없는 내용(코드 안의 ``` 줄, 어긋난 구간 등) — 사유를 그대로 보인다. */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> refused(IllegalArgumentException e) {
        return ResponseEntity.unprocessableEntity().contentType(TEXT_UTF8).body(e.getMessage());
    }

    @ExceptionHandler({DocumentSaveService.BusyException.class, DocumentSaveService.PlanChangedException.class})
    public ResponseEntity<String> notNow(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.LOCKED).contentType(TEXT_UTF8).body(e.getMessage());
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
        model.addAttribute("maxCaption", VisionDescriptionService.MAX_CAPTION_CHARS);
        model.addAttribute("startBlock", chunk == null ? 0 : EditorView.blockOfChunk(d, chunk));
        return "document-editor";
    }

    @GetMapping("/admin/documents/{docId}/edit/outline")
    @ResponseBody
    public EditorView.Outline outline(@PathVariable String docId) {
        EditorDocument d = service.open(docId);
        return EditorView.outline(d, saves.pendingProposals(docId), saves.lastSave(d));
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

    /** 청크와 MD 가 다른 구간의 차이 — {@code index} 는 목차가 준 구간 번호. */
    @GetMapping("/admin/documents/{docId}/edit/region")
    @ResponseBody
    public EditorView.RegionView region(@PathVariable String docId, @RequestParam String token, @RequestParam int index) {
        return EditorView.region(service.opened(docId, token), index);
    }

    /** 저장하면 어떤 청크가 바뀌는가 — 아무것도 쓰지 않고 LLM 도 부르지 않는다. */
    @PostMapping("/admin/documents/{docId}/edit/plan")
    @ResponseBody
    public EditorView.PlanView plan(@PathVariable String docId, @RequestBody DocumentEditService.Draft draft, Locale locale) {
        DocumentEditService.Planned p = service.plan(service.opened(docId, draft.token()), draft);
        return EditorView.plan(p, service.misnumbered(p), messages, locale);
    }

    /** 고치던 블록의 MD 글자 — 아무것도 쓰지 않는다. */
    @PostMapping("/admin/documents/{docId}/edit/markdown")
    @ResponseBody
    public Map<String, String> markdown(@PathVariable String docId, @RequestBody MarkdownRequest req) {
        return Map.of("raw", service.markdown(service.opened(docId, req.token()), req.block(), req.content()));
    }

    /** 저장 시작 — 진행은 {@code /ui/documents/progress/{taskId}} 로 본다. 409 = 문서가 바뀜, 423 = 다른 작업 중이거나 계획이 달라짐, 422 = 저장할 수 없는 내용. */
    @PostMapping("/admin/documents/{docId}/edit/save")
    public ResponseEntity<Map<String, String>> save(@PathVariable String docId, @RequestBody SaveRequest req) {
        return ResponseEntity.accepted().body(Map.of("taskId", saves.save(docId, req.draft(), req.digest(), req.keywords(), currentUser.userId())));
    }

    /** 마지막 저장을 취소한다. */
    @PostMapping("/admin/documents/{docId}/edit/undo")
    public ResponseEntity<Map<String, String>> undo(@PathVariable String docId, @RequestParam String token) {
        return ResponseEntity.accepted().body(Map.of("taskId", saves.undo(docId, token, currentUser.userId())));
    }

    /** 문서가 바뀐 뒤, 모아 둔 수정을 지금 문서에 다시 얹는다(얹지 못한 것은 따로 돌려준다). */
    @PostMapping("/admin/documents/{docId}/edit/rebase")
    @ResponseBody
    public DocumentEditService.Rebased rebase(@PathVariable String docId, @RequestParam String token, @RequestBody List<DocumentEditService.Moved> moved) {
        return service.rebase(service.opened(docId, token), moved);
    }
}
