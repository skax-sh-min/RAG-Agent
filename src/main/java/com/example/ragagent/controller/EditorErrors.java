package com.example.ragagent.controller;

import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.DocumentSaveService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

import java.nio.charset.StandardCharsets;

/**
 * 변환 MD 를 고치는 두 화면(문서 편집 · 청크)의 거절 응답 — 화면이 할 일이 다르므로 상태로 가르고, 사유는 평문으로 그대로 보인다: 422 쓸 수 없는 내용 ·
 * 423 지금은 못 한다 · 409 그사이 바뀌었다 · 404 없다.
 */
abstract class EditorErrors {

    /** 문자셋을 밝히지 않으면 ISO-8859-1 로 나가 한국어가 깨진다. */
    private static final MediaType TEXT_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);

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
}
