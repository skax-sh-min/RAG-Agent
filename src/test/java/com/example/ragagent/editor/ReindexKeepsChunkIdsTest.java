package com.example.ragagent.editor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 문서 재인덱싱(↺)은 청크를 다시 만들지만, 글이 이어지는 청크의 id 는 그대로 둔다. */
class ReindexKeepsChunkIdsTest extends IndexingHarness {

    private void rewriteMd(String docId, java.util.function.UnaryOperator<String> edit) throws Exception {
        for (String suffix : List.of("_corrected.md", ".md")) {
            Path p = data.resolve("converted").resolve(docId + suffix);
            if (Files.exists(p)) Files.writeString(p, edit.apply(Files.readString(p)));
        }
    }

    private String idOf(String docId, String text) {
        return jdbc.queryForObject("SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ? AND content LIKE ?", String.class, docId, "%" + text + "%");
    }

    @Test
    @DisplayName("고친 것이 없으면 id 가 모두 그대로다 — 맥락 · 키워드 · 벡터는 전처럼 새로 만든다")
    void sameTextKeepsEveryId() throws Exception {
        String id = index("guide.md", V9, "latest").docId();
        List<String> ids = column("spring_doc_id", id);
        forget();

        indexer.reindexFromMd(id);

        assertThat(ids).hasSizeGreaterThan(3);
        assertThat(column("spring_doc_id", id)).isEqualTo(ids);
        assertThat(registry.findByDocId(id).orElseThrow().springDocIds()).isEqualTo(ids);
        assertThat(enriched).hasSameSizeAs(ids);
        assertThat(embedded).hasSameSizeAs(ids);
        assertThat(jdbc.queryForList("SELECT spring_doc_id FROM vec_embeddings", String.class)).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(jdbc.queryForList("SELECT spring_doc_id FROM chunk_fts", String.class)).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(jdbc.queryForList("SELECT spring_doc_id FROM chunk_fts_key", String.class)).containsExactlyInAnyOrderElementsOf(ids);
        verify(reuse, never()).markChunksDeleted(anyList());
        verify(reuse, never()).invalidateChunkIfHashChanged(anyString(), any());
    }

    @Test
    @DisplayName("앞에 장을 더하고 하나를 고치고 하나를 지운 문서 — 번호만 밀린 청크는 그대로, 고친 청크는 '수정됨', 지운 청크만 '삭제됨'")
    void editedDocument() throws Exception {
        String id = index("guide.md", V9, "latest").docId();
        String install = idOf(id, "자바를 깔고"), port = idOf(id, "8080"), run = idOf(id, "스크립트를 돌린다"), check = idOf(id, "로그를 본다");
        assertThat(new HashSet<>(List.of(install, port, run, check))).hasSize(4);
        String chapter = jdbc.queryForObject("SELECT " + meta("chapter_no") + " FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, install);
        forget();
        rewriteMd(id, md -> md.replaceFirst("## 1\\. 설치", "## 1. 개요\n\n" + "문서의 쓰임을 말한다. ".repeat(10) + "\n\n## 1. 설치").replace("포트는 8080 이다. 포트는 8080 이다.", "포트는 8080 이다.\n포트를 바꾸려면 설정 파일을 연다.")
                .replaceFirst("(?s)## 3\\. 실행.*?(?=## 4\\.)", ""));

        indexer.reindexFromMd(id);

        assertThat(idOf(id, "자바를 깔고")).isEqualTo(install);
        assertThat(jdbc.queryForObject("SELECT " + meta("chapter_no") + " FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, install)).isNotEqualTo(chapter).isEqualTo("2");
        assertThat(idOf(id, "로그를 본다")).isEqualTo(check);
        verify(reuse).carryChunkHash(install, "h", "h");
        verify(reuse, never()).invalidateChunkIfHashChanged(install, "h");
        verify(reuse).markChunksDeleted(org.mockito.ArgumentMatchers.argThat(gone -> gone.contains(run) && !gone.contains(install) && !gone.contains(check)));
        assertThat(column("spring_doc_id", id)).doesNotContain(run).doesNotHaveDuplicates();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chunk_fts WHERE spring_doc_id = ?", Integer.class, run)).isZero();
    }

    @Test
    @DisplayName("글의 일부가 빠진 청크는 id 를 잇되 '수정됨'이다 — 답변의 근거가 빠진 쪽에 있었을 수 있다")
    void partlyChangedChunk() throws Exception {
        String body = "첫 줄은 그대로 남는 긴 글이다. 여기에 절반이 넘는 내용이 있다.\n둘째 줄은 고친다.";
        String id = index("guide.md", "# 가이드\n\n## 설정\n\n" + body + "\n", "latest").docId();
        String chunk = idOf(id, "둘째 줄은 고친다");
        forget();
        rewriteMd(id, md -> md.replace("둘째 줄은 고친다.", "둘째 줄을 고쳤다."));

        indexer.reindexFromMd(id);

        assertThat(idOf(id, "둘째 줄을 고쳤다")).isEqualTo(chunk);
        verify(reuse).invalidateChunkIfHashChanged(chunk, "h");
        verify(reuse, never()).markChunksDeleted(anyList());
    }

    @Test
    @DisplayName("나누는 크기를 바꾼 뒤 재인덱싱해도 옛 청크 대부분이 이어진다")
    void anotherChunkSize() throws Exception {
        String id = index("guide.md", V9, "latest").docId();
        List<String> ids = column("spring_doc_id", id);
        when(props.chunkSizeSafe()).thenReturn(900);
        when(props.minChunkSizeSafe()).thenReturn(600);

        indexer.reindexFromMd(id);

        List<String> now = column("spring_doc_id", id);
        assertThat(now).hasSizeLessThan(ids.size()).doesNotHaveDuplicates().allMatch(ids::contains);
    }

    @Test
    @DisplayName("임베딩이나 저장이 실패하면 아무것도 바뀌지 않는다 — 같은 id 를 덮으므로 반쯤 바뀌면 되돌릴 것이 없다")
    void failureChangesNothing() throws Exception {
        String id = index("guide.md", V9, "latest").docId();
        List<String> before = everything(id);
        String entry = registry.findByDocId(id).orElseThrow().toString();

        doThrow(new IllegalStateException("임베딩 서버가 죽었다")).when(store).embed(anyList(), any());
        assertThatThrownBy(() -> indexer.reindexFromMd(id)).hasMessageContaining("임베딩 서버");
        assertThat(everything(id)).isEqualTo(before);

        org.mockito.Mockito.doCallRealMethod().when(store).embed(anyList(), any());
        doThrow(new IllegalStateException("FTS 실패")).when(fts).indexChunks(anyList());
        assertThatThrownBy(() -> indexer.reindexFromMd(id)).hasMessageContaining("FTS");
        assertThat(everything(id)).isEqualTo(before);
        assertThat(registry.findByDocId(id).orElseThrow().toString()).isEqualTo(entry);
    }

    @Test
    @DisplayName("벡터가 앱의 트랜잭션에 들지 않는 저장소(Chroma)는 전처럼 새 id 로 다 쓴 뒤 옛 것을 지운다")
    void nonTransactionalStoreUsesNewIds() throws Exception {
        String id = index("guide.md", V9, "latest").docId();
        List<String> ids = column("spring_doc_id", id);
        doReturn(false).when(store).transactional();

        indexer.reindexFromMd(id);

        assertThat(column("spring_doc_id", id)).hasSameSizeAs(ids).doesNotContainAnyElementsOf(ids);
        verify(reuse).markChunksDeleted(ids);
    }
}
