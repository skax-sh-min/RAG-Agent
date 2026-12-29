package com.example.ragagent.editor;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.service.AdminService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@code /admin} 청크 화면의 저장과 삭제를 어디로 보낼지 정한다 — 변환 MD 와 이어진 청크의 본문은 문서 편집과 같은 경로({@link DocumentSaveService})로 MD 까지
 * 함께 바꾸고, 그럴 수 없는 청크만 예전처럼 청크 하나만 바꾼다. 청크만 고치면 MD 와 어긋나, 그 문서를 재인덱싱할 때 수정이 사라진다.
 *
 * <p>맥락·키워드만 고친 저장은 MD 에 담을 자리가 없으므로 언제나 청크만 바꾼다(임베딩은 「이 청크만 재인덱싱」이 한다).
 */
@Service
public class ChunkScreenService {

    /** 이 청크가 변환 MD 와 이어져 있는가 — 화면이 저장하기 전에 보인다. */
    public enum Link {
        /** 이어져 있다 — 본문을 고치거나 지우면 MD 도 함께 바뀐다. */
        MD,
        /** 이 청크의 글이 MD 와 다르다. */
        DIVERGED,
        /** 문서의 절반 넘게 MD 와 다르다. */
        DOCUMENT_DIVERGED,
        /** 변환 MD 가 없다(스캔 PDF 등). */
        NO_MD,
        /** 문서의 청크가 아니다(큐레이션 청크, 레지스트리에 없는 청크). */
        NONE
    }

    /** 무엇을 했는가 — {@code MD} 는 시작했다는 뜻이고 진행은 {@code taskId} 로 본다. {@code CONFIRM} 은 아직 아무것도 하지 않았고 먼저 확인받으라는 뜻이다. */
    public enum Done { MD, CHUNK, META, NOTHING, CONFIRM }

    /**
     * @param text      본문({@code null} 이면 그대로)
     * @param metadata  맥락·키워드({@code null} 이면 그대로)
     * @param base      화면이 열었을 때의 본문 해시
     * @param chunkOnly MD 는 두고 청크만 저장한다 — MD 로 옮길 수 없는 수정임을 보고 사람이 고른 것
     * @param confirmed 다른 청크도 함께 바뀌는 것을 확인받았다
     */
    public record Request(String text, Map<String, String> metadata, String base, boolean chunkOnly, boolean confirmed) {}

    /**
     * @param link    이 청크와 변환 MD 의 관계
     * @param chunks  저장한 뒤 이 문서의 청크 수, 모르면 {@code null}
     * @param summary MD 와 함께 저장할 때 바뀌는 청크 수, 청크만 바꾸면 {@code null}
     * @param numbering 지울 때 함께 다시 매길 수 있거나({@code CONFIRM}) 다시 매긴 제목 번호, 없으면 {@code null}
     */
    public record Result(Done done, Link link, String taskId, String docId, Integer chunks, DocumentSaveService.Summary summary, DocumentSaveService.Numbering numbering) {
        public Result(Done done, Link link, String taskId, String docId, Integer chunks, DocumentSaveService.Summary summary) {
            this(done, link, taskId, docId, chunks, summary, null);
        }

        private static Result of(DocumentSaveService.Started s, String docId) {
            return new Result(s.confirm() ? Done.CONFIRM : Done.MD, Link.MD, s.taskId(), docId, s.chunks(), s.summary(), s.numbering());
        }
    }

    private final AdminService admin;
    private final DocumentEditService edits;
    private final DocumentSaveService saves;

    public ChunkScreenService(AdminService admin, DocumentEditService edits, DocumentSaveService saves) {
        this.admin = admin;
        this.edits = edits;
        this.saves = saves;
    }

    private AuditLogger audit;

    @Autowired(required = false)
    public void setAudit(AuditLogger audit) {
        this.audit = audit;
    }

    /** 청크만 바꾼 저장·삭제의 감사 기록 — 문서와 함께 바꾼 것은 {@link DocumentSaveService} 가 남긴다. 본문은 남기지 않는다. */
    private void audit(String action, String chunkId, String docId, Done done) {
        if (audit != null) audit.log(action, chunkId, Map.of("doc", docId, "changed", done == Done.META ? "context" : "text"));
    }

    /** @throws DocumentEditService.NotFoundException 청크가 없다 */
    public Link link(String collection, String chunkId) {
        return link(chunk(collection, chunkId));
    }

    private Link link(AdminService.ChunkRow row) {
        if (row.isCurated() || row.docId().isBlank()) return Link.NONE;
        EditorDocument d;
        try {
            d = edits.open(row.docId());
        } catch (DocumentEditService.NotFoundException e) {
            return Link.NONE;
        }
        int at = d.chunks().stream().map(AdminService.ChunkRow::id).toList().indexOf(row.id());
        if (at < 0) return Link.NONE;
        return switch (d.state()) {
            case NO_MD -> Link.NO_MD;
            case DIVERGED -> Link.DOCUMENT_DIVERGED;
            case NO_CHUNKS -> Link.NONE;
            case OK -> d.map().entries().get(at).aligned() ? Link.MD : Link.DIVERGED;
        };
    }

    /**
     * @throws IllegalArgumentException            MD 로 옮길 수 없는 수정 — 아무것도 저장하지 않았다
     * @throws DocumentEditService.ChangedException 화면이 연 뒤 본문이 바뀌었다
     */
    public Result save(String collection, String chunkId, Request req, String editor) {
        AdminService.ChunkRow row = chunk(collection, chunkId);
        if (req.base() != null && !req.base().equals(TextHash.sha256(row.fullText()))) throw new DocumentEditService.ChangedException();
        // 화면의 글 상자는 줄 끝을 LF 로 바꿔 보낸다 — 줄로 견줘야 고치지 않은 본문을 고친 것으로 보지 않는다
        String text = req.text() == null || MdLines.split(req.text()).equals(MdLines.split(row.fullText())) ? null : req.text();
        Map<String, String> hand = new LinkedHashMap<>();
        for (String k : List.of(MetaKey.CHUNK_CONTEXT, MetaKey.EXCERPT_KEYWORDS)) {
            String v = req.metadata() == null || row.isCurated() ? null : req.metadata().get(k);
            if (v != null && !v.equals(Objects.toString(row.metadata().get(k), ""))) hand.put(k, v);
        }
        Link link = text == null ? null : link(row);
        if (link == Link.MD && !req.chunkOnly()) {
            DocumentSaveService.Started s = saves.saveChunk(row.docId(), chunkId, TextHash.sha256(row.fullText()), text, hand, req.confirmed(), editor);
            if (s.taskId() != null || s.confirm()) return Result.of(s, row.docId());
            text = null;
        }
        if (text == null && hand.isEmpty()) return new Result(Done.NOTHING, link, null, row.docId(), null, null);
        // 위에서 문서를 여는 동안(큰 문서는 수백 ms) 저장된 글을 덮지 않는다
        if (!chunk(collection, chunkId).fullText().equals(row.fullText())) throw new DocumentEditService.ChangedException();
        admin.updateChunk(collection, chunkId, text, hand);
        Done done = text == null ? Done.META : Done.CHUNK;
        audit("chunk.edit", chunkId, row.docId(), done);
        return new Result(done, link, null, row.docId(), null, null);
    }

    /**
     * @param confirmed 거짓이면 지우지 않고 무엇이 바뀌는지만 돌려준다({@link Done#CONFIRM})
     * @param renumber  어긋나는 제목 번호도 다시 매긴다 — MD 와 함께 지울 때만
     * @throws IllegalArgumentException MD 에서 지울 수 없는 청크 — 아무것도 지우지 않았다
     */
    public Result delete(String collection, String chunkId, boolean chunkOnly, boolean confirmed, boolean renumber, String editor) {
        AdminService.ChunkRow row = chunk(collection, chunkId);
        Link link = link(row);
        if (link == Link.MD && !chunkOnly) return Result.of(saves.deleteChunk(row.docId(), chunkId, confirmed, renumber, editor), row.docId());
        if (!confirmed) return new Result(Done.CONFIRM, link, null, row.docId(), null, null);
        AdminService.DeleteResult r = admin.deleteChunk(collection, chunkId);
        audit("chunk.delete", chunkId, row.docId(), Done.CHUNK);
        return new Result(Done.CHUNK, link, null, r.docId(), r.remainingChunks(), null);
    }

    private AdminService.ChunkRow chunk(String collection, String chunkId) {
        AdminService.ChunkRow row = admin.getChunk(collection, chunkId);
        if (row == null) throw new DocumentEditService.NotFoundException(chunkId);
        return row;
    }
}
