package com.example.ragagent.editor;

import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.repository.DocumentEditRepository;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DatabaseBackupService;
import com.example.ragagent.service.IndexingProgressService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 청크 화면에서 지우며 소제목 번호도 다시 매기기 — 색인부터 삭제 · 저장 취소까지 앱과 같은 길로. */
class DeletingChunkRenumbersTest extends IndexingHarness {

    private DocumentEditService edits;
    private DocumentSaveService saves;
    private ChunkScreenService screen;
    private IndexingProgressService progress;

    private static String part(String title, String body) {
        return "#### " + title + "\n\n" + (body + " ").repeat(5) + "하나.\n\n" + (body + " ").repeat(5) + "둘.\n\n";
    }

    private static final String GUIDE = "# 가이드\n\n이 문서는 운영을 설명한다. 처음부터 차례로 읽는다.\n\n## 운영\n\n### 시작\n\n" + "서버를 켜고 화면을 연다. ".repeat(8) + "\n\n### 점검\n\n"
            + part("매일", "아침에 로그를 두 번 확인한다.") + part("주간", "월요일에 백업 파일을 옮긴다.") + part("월간", "첫날에 디스크 용량을 잰다.") + part("연간", "십이월에 인증서를 바꾼다.");

    private String open(String md) throws Exception {
        String id = index("guide.md", md, "latest").docId();
        edits = (DocumentEditService) ReflectionTestUtils.getField(carry, "edits");
        edits.setNumbering(correction);
        KeywordExtractor keywords = (KeywordExtractor) ReflectionTestUtils.getField(indexer, "keywordExtractor");
        DatabaseBackupService backups = mock(DatabaseBackupService.class);
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-edit", Instant.now(), "memory-x.db", 1, 1, null));
        when(backups.backupFile(anyString())).thenReturn(data.resolve("memory-x.db"));
        when(props.sseTimeoutMs()).thenReturn(60_000L);
        progress = new IndexingProgressService(props);
        ObjectMapper json = new ObjectMapper();
        saves = new DocumentSaveService(edits, new DocumentEditRepository(jdbc), store, fts, keywords, registry, reuse, locks, backups, progress, props, json, jdbc, "Asia/Seoul");
        screen = new ChunkScreenService(new AdminService(Optional.empty(), jdbc, props, json, store, fts, keywords), edits, saves);
        assertThat(edits.open(id).map().regions()).isEmpty();
        forget();
        return id;
    }

    private String chunk(String docId, String text) {
        return jdbc.queryForList("SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ? AND content LIKE ? ORDER BY CAST(json_extract(metadata,'$.chunk_index') AS INTEGER)", String.class, docId,
                "%" + text + "%").getFirst();
    }

    /** 청크의 글과 정보 — 되살린 청크는 메타데이터의 순서가 달라 하나씩 본다. */
    private List<String> told(String docId) throws Exception {
        List<String> out = column("spring_doc_id || content || " + meta("chapter_no") + " || " + meta("heading") + " || " + meta("chunk_context") + " || " + meta("chunk_index"), docId);
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || content FROM chunk_fts WHERE doc_id = ? ORDER BY spring_doc_id", String.class, docId));
        out.add(md(docId, "_corrected.md"));
        return out;
    }

    private void finish() throws Exception {
        for (int i = 0; i < 200 && progress.activeWorkerCount() > 0; i++) Thread.sleep(25);
        assertThat(progress.activeWorkerCount()).isZero();
    }

    private List<String> headings(String docId) throws Exception {
        return md(docId, "_corrected.md").lines().filter(l -> l.startsWith("####")).toList();
    }

    @Test
    @DisplayName("번호도 매기기를 고르면 글 · 장 번호 · MD 가 함께 당겨진다 — LLM 없이 번호가 바뀐 청크만 다시 임베딩하고, 과거 답변에는 '수정됨'이 붙지 않는다")
    void renumbers() throws Exception {
        String id = open(GUIDE);
        List<String> before = everything(id), told = told(id);
        String gone = chunk(id, "백업 파일"), monthly = chunk(id, "디스크 용량"), yearly = chunk(id, "인증서");

        ChunkScreenService.Result ask = screen.delete("latest", gone, false, false, true, "root");
        assertThat(ask.done()).isEqualTo(ChunkScreenService.Done.CONFIRM);
        assertThat(ask.summary()).isEqualTo(new DocumentSaveService.Summary(0, 0, 1, 0));
        assertThat(ask.numbering()).isEqualTo(new DocumentSaveService.Numbering(2, 2, "1.2.3 월간", "1.2.2 월간"));
        assertThat(everything(id)).isEqualTo(before);

        ChunkScreenService.Result r = screen.delete("latest", gone, false, true, true, "root");
        finish();

        assertThat(r.numbering()).isEqualTo(ask.numbering());
        assertThat(headings(id)).containsExactly("#### 1.2.1 매일", "#### 1.2.2 월간", "#### 1.2.3 연간");
        assertThat(column(meta("chapter_no"), id)).endsWith("1.2.2", "1.2.3");
        assertThat(column(meta("heading"), id)).endsWith("1.2.2 월간", "1.2.3 연간");
        assertThat(column("content", id)).anyMatch(t -> t.contains("#### 1.2.2 월간")).noneMatch(t -> t.contains("1.2.4") || t.contains("1.2.3 월간"));
        assertThat(column("spring_doc_id", id)).contains(monthly, yearly).doesNotContain(gone);
        assertThat(enriched).isEmpty();
        assertThat(embedded).hasSize(2);
        verify(reuse).markChunksDeleted(List.of(gone));
        verify(reuse).carryChunkHash(monthly, "h", "h");
        verify(reuse).carryChunkHash(yearly, "h", "h");
        verify(reuse, never()).invalidateChunkIfHashChanged(any(), any());

        forget();
        saves.undo(id, edits.open(id).token(), "root");
        finish();
        assertThat(told(id)).as("저장 취소는 번호까지 되돌린다").isEqualTo(told);
        verify(reuse).carryChunkHash(monthly, "h", "h");
    }

    @Test
    @DisplayName("고르지 않으면 글의 번호는 그대로다 — 장 번호만 당겨져 어긋나고, 문서 편집 화면이 그 수를 안다")
    void leavesNumbers() throws Exception {
        String id = open(GUIDE);
        ChunkScreenService.Result r = screen.delete("latest", chunk(id, "백업 파일"), false, true, false, "root");
        finish();

        assertThat(r.numbering()).isNull();
        assertThat(headings(id)).containsExactly("#### 1.2.1 매일", "#### 1.2.3 월간", "#### 1.2.4 연간");
        assertThat(column(meta("chapter_no"), id)).endsWith("1.2.2", "1.2.3");
        assertThat(embedded).isEmpty();
        EditorDocument d = edits.open(id);
        assertThat(edits.misnumbered(d, d.lines())).isEqualTo(2);
    }

    @Test
    @DisplayName("어긋나는 번호가 없으면 묻지 않는다 — 맨 뒤 절")
    void nothingToOffer() throws Exception {
        String id = open(GUIDE);
        assertThat(screen.delete("latest", chunk(id, "인증서"), false, false, true, "root").numbering()).isNull();
    }
}
