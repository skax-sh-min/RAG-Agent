package com.example.ragagent.editor;

import com.example.ragagent.editor.DocumentDiffService.Section;
import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.ingestion.CarryOver.Previous;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.IndexRequest;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.repository.DocumentSnapshotRepository.Snapshot;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentSnapshotService;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 문서 이력 — 찍기 · 되돌리기 · 비교(DOCUMENT_VERSION_DESIGN §8). */
class DocumentHistoryTest extends IndexingHarness {

    /** 화면에서 올린 것처럼 — 원본이 버전의 폴더에 놓인다. */
    private DocumentInfo upload(String filename, String md, String version, String replaces) throws Exception {
        Path folder = Files.createDirectories(DocumentIndexer.sourceFolder(data.resolve("documents"), version));
        IndexRequest r = request(filename, md, version, List.of()).from(Previous.AUTO, replaces);
        return indexer.index(r, new DocumentIndexer.UploadPublication() {
            @Override
            public void beginCommit() {}

            @Override
            public void publishSource() throws java.io.IOException {
                if (replaces != null) Files.deleteIfExists(folder.resolve(com.example.ragagent.ingestion.DocRegistry.filenameFromDocId(replaces)));
                Files.copy(r.path(), folder.resolve(filename), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        });
    }

    private Path source(String filename, String version) {
        return DocumentIndexer.sourceFolder(data.resolve("documents"), version).resolve(filename);
    }

    private DocumentSnapshotService.Restored restore(long id) {
        return snapshots.restore(id, (a, b) -> {}, () -> {});
    }

    /** 색인 시각을 뺀 문서의 모습 전부. */
    private List<String> shape(String docId) throws Exception {
        List<String> out = new java.util.ArrayList<>(everything(docId).stream().map(s -> s.replaceAll("\"collected_at\":\"[^\"]*\"", "")
                // 메타데이터는 열쇠의 순서가 달라도 같은 것이다
                .chars().sorted().collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString()).sorted().toList());
        for (String suffix : List.of(".md", "_corrected.md", "_imported.md")) out.add(md(docId, suffix));
        out.add(registry.findByDocId(docId).orElseThrow().springDocIds().toString());
        out.add(String.valueOf(registry.editions().get(docId)));
        return out;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    @DisplayName("새 판으로 바꾼 문서를 되돌린다 — 청크 · 벡터 · 변환 MD · 원본 파일 · 문서 id 가 찍은 때와 같고, 임베딩도 LLM 도 부르지 않는다")
    void restoresTheOldEdition() throws Exception {
        String old = upload("guide v1.7.md", V9, "9.0", null).docId();
        registry.updateEdition(old, "v1.7");
        jdbc.update("INSERT INTO turn_source_ref (turn_id, user_id, thread_id, chunk_id, doc_id, chunk_hash, status) SELECT 1, 'u', 't', spring_doc_id, ?, content_hash, 'active' "
                + "FROM chunk_fts_key WHERE spring_doc_id = (SELECT spring_doc_id FROM vec_document_chunks WHERE content LIKE '%8080%')", old);
        List<String> before = shape(old);
        String now = upload("guide v1.8.md", V9.replace("8080", "9090").replace(section("점검", "로그를 본다."), "") + section("부록", "표를 싣는다."), "9.0", old).docId();
        assertThat(source("guide v1.7.md", "9.0")).doesNotExist();
        Snapshot auto = snapshots.list(now).getFirst().snapshot();
        assertThat(auto.reason()).isEqualTo("replace");
        assertThat(auto.originId()).isEqualTo(old);
        forget();

        DocumentSnapshotService.Restored r = restore(auto.id());

        assertThat(r.docId()).isEqualTo(old);
        assertThat(r.embedded()).isZero();
        assertThat(embedded).isEmpty();
        assertThat(enriched).isEmpty();
        assertThat(shape(old)).isEqualTo(before);
        assertThat(registry.docIds("shared")).containsExactly(old);
        assertThat(column("content", now)).isEmpty();
        assertThat(count("vec_embeddings")).isEqualTo(column("content", old).size());
        assertThat(source("guide v1.7.md", "9.0")).hasContent(V9);
        assertThat(source("guide v1.8.md", "9.0")).doesNotExist();
        assertThat(jdbc.queryForObject("SELECT doc_id FROM turn_source_ref", String.class)).isEqualTo(old);
        verify(reuse).reviveChunks(registry.findByDocId(old).orElseThrow().springDocIds());
        try (Stream<Path> files = Files.walk(data)) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(f -> f.endsWith(".restoring") || f.startsWith(now));
        }
        // 되돌리기 직전의 모습도 찍혀 있어 다시 앞으로 갈 수 있다
        Snapshot forward = snapshots.list(old).getFirst().snapshot();
        assertThat(forward.reason()).isEqualTo("restore");
        assertThat(restore(forward.id()).docId()).isEqualTo(now);
        assertThat(source("guide v1.8.md", "9.0")).exists();
        assertThat(column("content", now)).anyMatch(t -> t.contains("부록"));
    }

    @Test
    @DisplayName("재인덱싱도 되돌린다 — 원본은 그대로고, 그사이 바꾼 이름은 지금 것을 쓰느라 임베딩만 다시 한다")
    void restoresAfterReindexing() throws Exception {
        String id = upload("guide.md", V9, "9.0", null).docId();
        List<String> ids = column("spring_doc_id", id);
        indexer.reindexFromMd(id);
        assertThat(column("spring_doc_id", id)).as("글이 같은 청크는 id 도 같다").isEqualTo(ids);
        registry.updateDisplayName(id, "shared", "안내서");
        Snapshot s = snapshots.list(id).getFirst().snapshot();
        assertThat(s.reason()).isEqualTo("reindex");
        forget();

        DocumentSnapshotService.Restored r = restore(s.id());

        assertThat(column("spring_doc_id", id)).isEqualTo(ids);
        assertThat(r.embedded()).isEqualTo(ids.size());
        assertThat(enriched).isEmpty();
        assertThat(column(meta("doc_name"), id)).containsOnly("안내서");
        assertThat(column(meta("chunk_context"), id)).allMatch(c -> c.startsWith("안내서"));
        assertThat(registry.docIdsWithOldSearchName()).isEmpty();
    }

    @Test
    @DisplayName("되돌리다 실패하면 아무것도 바뀌지 않는다")
    void failedRestoreChangesNothing() throws Exception {
        String old = upload("a.md", V9, "9.0", null).docId();
        String now = upload("b.md", V9.replace("8080", "9090"), "9.0", old).docId();
        List<String> before = shape(now);
        long id = snapshots.list(now).getFirst().snapshot().id();
        doThrow(new IllegalStateException("디스크")).when(fts).indexChunks(anyList());

        assertThatThrownBy(() -> restore(id)).hasMessage("디스크");

        assertThat(shape(now)).isEqualTo(before);
        assertThat(source("b.md", "9.0")).exists();
        assertThat(source("a.md", "9.0")).doesNotExist();
        assertThat(registry.docIds("shared")).containsExactly(now);
    }

    @Test
    @DisplayName("찍기 — 같은 글은 한 벌만 두고, 자동은 열 개까지, 직접 찍은 것은 지울 때까지 남는다")
    void keepsOneCopyAndTenAutomatic() throws Exception {
        String id = upload("guide.md", V9, "9.0", null).docId();
        int chunks = column("content", id).size();
        Snapshot mine = snapshots.take(id, "  검수본 ", "배포 전", "root");
        snapshots.take(id, "또", null, "root");
        assertThat(mine.label()).isEqualTo("검수본");
        assertThat(count("doc_snapshot_body")).isEqualTo(chunks);
        assertThat(snapshots.list(id)).allMatch(DocumentSnapshotService.Item::now);

        for (int i = 0; i < 13; i++) {
            jdbc.update("UPDATE vec_document_chunks SET content = content || ' ' || ? WHERE spring_doc_id = ?", "고침" + i, column("spring_doc_id", id).getFirst());
            snapshots.beforeChange(id, com.example.ragagent.ingestion.DocumentHistory.Reason.REINDEX);
            snapshots.beforeChange(id, com.example.ragagent.ingestion.DocumentHistory.Reason.REINDEX);      // 같은 모습은 다시 찍지 않는다
        }

        List<DocumentSnapshotService.Item> all = snapshots.list(id);
        assertThat(all).filteredOn(i -> !i.snapshot().manual()).hasSize(10);
        assertThat(all).filteredOn(i -> i.snapshot().manual()).hasSize(2);
        assertThat(all.getFirst().now()).isTrue();
        assertThat(all.getLast().now()).isFalse();
        assertThat(count("doc_snapshot_body")).as("지운 자동 찍기의 글은 남지 않는다").isEqualTo(chunks + 10);

        all.forEach(i -> snapshots.delete(i.snapshot().id()));
        assertThat(count("doc_snapshot_body") + count("doc_snapshot_text") + count("doc_snapshot_chunk")).isZero();
        assertThat(data.resolve("history")).isEmptyDirectory();
    }

    @Test
    @DisplayName("문서를 지우면 이력과 원본 사본도 지운다")
    void forgottenWithTheDocument() throws Exception {
        String id = upload("guide.md", V9, "9.0", null).docId();
        snapshots.take(id, null, null, "root");
        assertThat(data.resolve("history")).isNotEmptyDirectory();

        indexer.deleteArtifacts("shared", id, "9.0");

        assertThat(count("doc_snapshot") + count("doc_snapshot_body")).isZero();
        assertThat(data.resolve("history")).isEmptyDirectory();
    }

    @Test
    @DisplayName("이력이 쓰는 그림은 새 판으로 바뀌어도 남고, 이력을 지우면 함께 지운다")
    void keepsPicturesWhileHistoryNeedsThem() throws Exception {
        String old = upload("a.md", V9, "9.0", null).docId();
        Path pictures = data.resolve("images").resolve(DocumentIndexer.imageId(registry.findByDocId(old).orElseThrow().sha256()));
        Files.createDirectories(pictures);
        Files.writeString(pictures.resolve("p.png"), "그림");

        String now = upload("b.md", V9.replace("8080", "9090"), "9.0", old).docId();
        assertThat(pictures.resolve("p.png")).exists();
        snapshots.delete(snapshots.list(now).getFirst().snapshot().id());

        assertThat(pictures).doesNotExist();
    }

    @Test
    @DisplayName("되돌릴 수 없는 때 — 원본이 남아 있지 않거나, 그 이름의 다른 파일이 있거나, 다른 작업이 쥐고 있다")
    void refusals() throws Exception {
        String old = upload("a.md", V9, "9.0", null).docId();
        String now = upload("b.md", V9.replace("8080", "9090"), "9.0", old).docId();
        DocumentSnapshotService.Item item = snapshots.list(now).getFirst();
        assertThat(item.restorable()).isTrue();
        Files.writeString(source("a.md", "9.0"), "다른 파일");
        assertThatThrownBy(() -> restore(item.snapshot().id())).isInstanceOf(RefusedException.class).hasMessageContaining("history-name-taken");
        Files.delete(source("a.md", "9.0"));
        try (var lease = locks.tryAcquire(now)) {
            assertThatThrownBy(() -> restore(item.snapshot().id())).isInstanceOf(DocumentBusyException.class);
        }
        Files.delete(data.resolve("history").resolve(item.snapshot().sha256()));
        assertThat(snapshots.list(now).getFirst().restorable()).isFalse();
        assertThatThrownBy(() -> restore(item.snapshot().id())).isInstanceOf(RefusedException.class).hasMessageContaining("history-no-source");
        assertThat(column("content", now)).isNotEmpty();
    }

    @Test
    @DisplayName("비교 — 찍은 모습과 지금, 두 버전의 같은 문서. 앱에서만 고친 절은 원본이 같다고 말한다")
    void compares() throws Exception {
        String old = upload("guide.md", V9, "9.0", null).docId();
        Snapshot s = snapshots.take(old, "처음", null, "root");
        Path corrected = data.resolve("converted").resolve(old + "_corrected.md");
        Files.writeString(corrected, Files.readString(corrected).replaceFirst("로그를 본다", "로그와 지표를 본다"));
        DocumentDiffService diffs = new DocumentDiffService(registry, snapshots, mock(DocumentFamilyService.class), props);

        DocumentDiffService.Diff mine = diffs.diff(diffs.side(DocumentDiffService.ref(s.id())), diffs.side(DocumentDiffService.ref(old)));
        assertThat(mine.sections()).singleElement().satisfies(x -> {
            assertThat(x.heading()).isEqualTo("점검");
            assertThat(x.sourceSame()).isTrue();
            assertThat(x.before()).contains("로그를 본다").doesNotContain("지표");
            assertThat(x.after()).contains("로그와 지표를 본다");
        });
        assertThat(mine.same()).isEqualTo(4 + 1);

        String next = upload("guide.md", V9.replace("8080", "9090") + section("부록", "표를 싣는다."), "10.0", null).docId();
        DocumentDiffService.Diff versions = diffs.diff(diffs.side(DocumentDiffService.ref(old)), diffs.side(DocumentDiffService.ref(next)));
        assertThat(versions.sections()).extracting(Section::change, Section::heading, Section::sourceSame)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("changed", "설정", false), org.assertj.core.groups.Tuple.tuple("added", "부록", false));
        assertThat(diffs.choices(next)).extracting(DocumentDiffService.Side::ref).containsExactly("doc:" + next, "doc:" + old, "snap:" + s.id());
        assertThatThrownBy(() -> diffs.side("snap:999")).isInstanceOf(IllegalArgumentException.class);
    }
}
