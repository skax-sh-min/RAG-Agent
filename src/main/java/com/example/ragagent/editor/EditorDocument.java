package com.example.ragagent.editor;

import com.example.ragagent.service.AdminService;

import java.nio.file.Path;
import java.util.List;

/**
 * 편집 화면에 연 문서의 한 시점 — 변환 MD, 그 블록들, 저장된 청크, 둘을 잇는 줄 대응표.
 *
 * @param token MD 와 모든 청크 본문의 해시. 화면이 이 값을 들고 있다가 저장할 때 함께 보내고, 그사이 무엇이든 바뀌었으면 달라진다
 * @param state 편집할 수 있는가 — {@link State#OK} 가 아니면 읽기만 한다
 * @param crlf  MD 파일의 줄 끝이 CRLF 인가(저장할 때 같은 모양으로 쓴다) — 섞여 있으면 많은 쪽
 */
public record EditorDocument(String docId, String filename, String displayName, String version, Path mdPath, boolean crlf, List<String> lines,
                             List<MarkdownBlocks.Block> blocks, List<AdminService.ChunkRow> chunks, DocumentLineMap map, String token, State state) {

    public enum State {
        OK,
        /** 청크와 MD 가 절반 넘게 다르다 — 재인덱싱이 먼저다. */
        DIVERGED,
        /** 변환 MD 가 없다(스캔 PDF 등). */
        NO_MD,
        /** 저장된 청크를 하나도 읽지 못했다(문서 인덱싱 실패이거나 벡터 스토어가 답하지 않는다). */
        NO_CHUNKS
    }

    public String title() {
        return displayName == null || displayName.isBlank() ? filename : displayName;
    }

    List<String> chunkTexts() {
        return chunks.stream().map(AdminService.ChunkRow::fullText).toList();
    }
}
