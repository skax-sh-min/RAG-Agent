package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.service.ChunkImageService;
import com.example.ragagent.service.DocumentImageOverwriteService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * {@code /admin} 청크 편집의 그림 추가·삭제·교체. 전부 {@code /admin/**} 아래라 관리자만 부른다(보안 설정이 게이트).
 * 저장하지 않는다 — 본문 텍스트를 받아 바뀐 텍스트를 돌려줄 뿐이고, 저장은 청크 「저장」 하나다({@link ChunkImageService} 참고).
 */
@Controller
public class AdminChunkImageController {

    private final ChunkImageService chunkImageService;
    private final DocumentImageOverwriteService overwriteService;
    private final AuditLogger auditLogger;

    public AdminChunkImageController(ChunkImageService chunkImageService, DocumentImageOverwriteService overwriteService,
                                     AuditLogger auditLogger) {
        this.chunkImageService = chunkImageService;
        this.overwriteService = overwriteService;
        this.auditLogger = auditLogger;
    }

    /** 그림 파일 업로드 → {@code {path, url}}. 본문에 넣는 것은 이어서 {@code edit(insert|replace)} 가 한다. */
    @PostMapping(value = "/admin/chunk-images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, String>> upload(@RequestParam("file") MultipartFile file) throws IOException {
        String path = chunkImageService.upload(file);
        return ResponseEntity.ok(Map.of("path", path, "url", ChunkImageService.urlOf(path)));
    }

    /** 본문 속 마커 목록 — 편집 패널의 「이미지」 목록을 그린다. */
    @PostMapping("/admin/chunk-images/markers")
    @ResponseBody
    public ResponseEntity<List<ChunkImageService.MarkerView>> markers(@RequestBody Map<String, Object> body) {
        String text = body.get("text") instanceof String s ? s : "";
        return ResponseEntity.ok(chunkImageService.markers(text));
    }

    /**
     * 「붙여넣기로 내용 바꾸기」 전에 보여 줄 범위 — 이 그림을 쓰는 문서들, 썸네일로 단 과거 답변 수, 원래 형식. 문서 그림이 아니면 400.
     */
    @GetMapping("/admin/chunk-images/overwrite-info")
    @ResponseBody
    public ResponseEntity<DocumentImageOverwriteService.Info> overwriteInfo(@RequestParam String path) {
        return ResponseEntity.ok(overwriteService.info(path));
    }

    /**
     * 문서 그림의 <b>내용만</b> 바꾼다(이름·링크 그대로, 원래 형식으로 변환) — 본문 편집과 달리 <b>곧바로 저장된다</b>. 행의 ↔ 교체와는
     * 다른 동작이다({@link DocumentImageOverwriteService}).
     */
    @PostMapping(value = "/admin/chunk-images/overwrite", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> overwrite(@RequestParam String path,
                                                         @RequestParam("file") MultipartFile file) throws IOException {
        int bytes = overwriteService.overwrite(path, file.getBytes());
        auditLogger.log("chunk.image_overwrite", path, Map.of("bytes", bytes));
        return ResponseEntity.ok(Map.of("path", path, "bytes", bytes, "version", System.currentTimeMillis()));
    }

    /** 그림 추가(insert) · 교체(replace) · 삭제(remove) · 설명 생성(describe) · 설명만 지우기(clear-description) — 바뀐 본문과 마커 목록을 돌려준다. */
    @PostMapping("/admin/chunk-images/edit")
    @ResponseBody
    public ResponseEntity<ChunkImageService.EditResult> edit(@RequestBody ChunkImageService.EditRequest request) {
        return ResponseEntity.ok(chunkImageService.edit(request));
    }
}
