package com.example.ragagent.controller;

import com.example.ragagent.editor.ChunkScreenService;
import com.example.ragagent.security.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * {@code /admin} 청크 화면의 저장과 삭제 — 변환 MD 와 이어진 청크면 MD 도 함께 바꾼다({@link ChunkScreenService}). 조회·재인덱싱은 {@link AdminController}
 * 에 있다. 거절은 {@link EditorErrors}: 422 면 아무것도 저장되지 않았고, 화면은 사유를 보인 뒤 {@code chunkOnly} 로 다시 보낼지 묻는다.
 */
@Controller
public class ChunkEditController extends EditorErrors {

    private final ChunkScreenService service;
    private final CurrentUser currentUser;

    public ChunkEditController(ChunkScreenService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    /** 고치거나 지우면 변환 MD 도 함께 바뀌는 청크인가 — 저장·삭제하기 전에 화면이 알린다. */
    @GetMapping("/admin/chunks/{chunkId}/link")
    @ResponseBody
    public Map<String, ChunkScreenService.Link> link(@PathVariable String chunkId, @RequestParam String collection) {
        return Map.of("link", service.link(collection, chunkId));
    }

    /** 202 면 MD 와 함께 저장하기 시작했다 — 진행은 {@code /ui/documents/progress/{taskId}} 로 본다. 200 이면 청크만 저장했거나 확인을 받아야 한다. */
    @PostMapping("/admin/chunks/{chunkId}")
    public ResponseEntity<ChunkScreenService.Result> save(@PathVariable String chunkId, @RequestParam String collection, @RequestBody ChunkScreenService.Request req) {
        return answer(service.save(collection, chunkId, req, currentUser.userId()));
    }

    /**
     * @param chunkOnly 변환 MD 는 두고 청크만 지운다
     * @param confirmed 없으면 지우지 않고, 무엇이 바뀌는지만 돌려준다
     * @param renumber  이 삭제로 어긋나는 제목 번호도 다시 매긴다
     */
    @DeleteMapping("/admin/chunks/{chunkId}")
    public ResponseEntity<ChunkScreenService.Result> delete(@PathVariable String chunkId, @RequestParam String collection,
                                                            @RequestParam(defaultValue = "false") boolean chunkOnly,
                                                            @RequestParam(defaultValue = "false") boolean confirmed,
                                                            @RequestParam(defaultValue = "false") boolean renumber) {
        return answer(service.delete(collection, chunkId, chunkOnly, confirmed, renumber, currentUser.userId()));
    }

    private static ResponseEntity<ChunkScreenService.Result> answer(ChunkScreenService.Result r) {
        return ResponseEntity.status(r.done() == ChunkScreenService.Done.MD ? HttpStatus.ACCEPTED : HttpStatus.OK).body(r);
    }
}
