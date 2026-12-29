package com.example.ragagent.repository;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.service.QuestionReuseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * § 출처 위치 스냅샷 — {@code turn_source_ref.filename}/{@code page_or_slide}/{@code chapter_no}.
 *
 * <p>이 테이블은 청크 id 와 해시만 스냅샷하고 <b>위치는 라이브 조인</b>으로 가져왔다. 청크가
 * 지워지면 그 조인이 비어, 다시 연 대화의 출처가 파일명 자리에 16진 {@code doc_id} 를, 페이지
 * 자리에 아무것도 갖지 못했다 — 답변이 실제로 근거로 삼은 청크인데도 "어느 문서 몇 쪽이었나"를
 * 답할 수 없었다.
 *
 * <p>핵심 계약은 <b>우선순위</b>다: 라이브 값이 언제나 이긴다. 청크가 살아 있는데 재인덱싱으로
 * 위치가 바뀌었다면 지금 위치가 사실이고, 스냅샷은 그것이 사라졌을 때만 쓰이는 폴백이다.
 */
class QuestionReusePositionSnapshotTest {

    private Path dbFile;
    private JdbcTemplate jdbc;
    private QuestionReuseRepository repo;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = Files.createTempFile("rag-test-position-snapshot-", ".db");
        jdbc = SqliteTestDatabase.open(dbFile);
        SqliteTestDatabase.createSearchIndexTables(jdbc);
        jdbc.update("INSERT INTO conversation_turns (id, user_id, thread_id, question, answer) VALUES (7, 'u1', 't1', 'q', 'a')");
        jdbc.update("INSERT INTO conversation_turns (id, user_id, thread_id, question, answer) VALUES (8, 'u1', 't1', 'q', 'a')");
        repo = new QuestionReuseRepository(jdbc, jdbc);
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(dbFile);
    }

    /** 턴 저장 시점의 위치를 함께 떠 둔다 — 참여도는 0이 아니어야 삭제 후에도 목록에 남는다. */
    private void saveWithSnapshot(long turnId, String chunkId) {
        repo.saveTurnSourceRefs(turnId, "u1", "t1", List.of(
                new QuestionReuseRepository.SourceSnapshot(
                        chunkId, "d1", "h1", 0.5, "active", "설계문서.pdf", "12", "0")));
    }

    /** 청크가 살아 있는 상태 — 라이브 조인이 채워진다. */
    private void chunkIsAlive(String chunkId, String filename, String page) {
        jdbc.update("INSERT INTO chunk_fts_key (spring_doc_id, fts_rowid, doc_id, version, filename, page, chapter, content_hash) "
                + "VALUES (?, 1, 'd1', 'latest', ?, ?, '0', 'h1')", chunkId, filename, page);
    }

    private QuestionReuseRepository.SourcePreviewRow previewOf(long turnId) {
        List<QuestionReuseRepository.SourcePreviewRow> rows = repo.findSourcePreviewRows(turnId);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    @Test
    @DisplayName("청크가 지워져도 스냅샷이 파일명·페이지를 채운다 — 예전에는 둘 다 비었다")
    void deletedChunk_positionComesFromTheSnapshot() {
        saveWithSnapshot(7L, "c1");
        // chunk_fts_key/vec_document_chunks 에 행을 넣지 않는다 = 청크가 지워진 상태.
        repo.markSourceRefsStaleByChunkIds(List.of("c1"), SourceRef.STALE_DELETED);

        QuestionReuseRepository.SourcePreviewRow row = previewOf(7L);

        assertThat(row.filename()).isEqualTo("설계문서.pdf");
        assertThat(row.pageOrSlide()).isEqualTo("12");
        assertThat(row.status()).isEqualTo("deleted");
    }

    @Test
    @DisplayName("청크가 살아 있으면 라이브 값이 이긴다 — 재인덱싱으로 위치가 바뀌면 지금 위치가 사실이다")
    void liveChunk_beatsTheSnapshot() {
        saveWithSnapshot(7L, "c1");
        chunkIsAlive("c1", "설계문서-v2.pdf", "34");

        QuestionReuseRepository.SourcePreviewRow row = previewOf(7L);

        assertThat(row.filename()).isEqualTo("설계문서-v2.pdf");
        assertThat(row.pageOrSlide()).isEqualTo("34");
    }

    private SourceRef refOf(String then, String now) {
        repo.saveTurnSourceRefs(7L, "u1", "t1", List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "가이드.docx_ab12cd34", "h1", 0.5, "active", "가이드.docx", "1", then)));
        if (now != null) {
            jdbc.update("INSERT INTO chunk_fts_key (spring_doc_id, fts_rowid, doc_id, version, filename, page, chapter, content_hash) "
                    + "VALUES ('c1', 1, '가이드.docx_ab12cd34', 'latest', '가이드.docx', '1', ?, 'h1')", now);
        }
        return new QuestionReuseService(repo, new DocRegistry(jdbc)).sourceRefsForTurn(7L).getFirst();
    }

    @Test
    @DisplayName("문서가 고쳐져 2.1.3 이 2.1.4 가 되면 — 이름에는 지금 번호, 답변 당시의 번호는 따로")
    void movedSection_carriesBothNumbers() {
        SourceRef ref = refOf("2.1.3", "2.1.4");

        assertThat(ref.label()).isEqualTo("가이드.docx | ch 2.1.4");
        assertThat(ref.positionThen()).isEqualTo("2.1.3");
        assertThat(ref.pageOrSlide()).as("docx 에는 쪽이 없다").isNull();
    }

    private static final String UTIL = "### 26.20 메서드: `toURLs`\n파일 배열을 URL 배열로 변환한다.\n### 26.21 메서드: `copyFileToDirectory`\n원본 파일을 지정한 디렉토리에 복사한다.";

    private SourceRef reopened(String then, String now, String status, double share) {
        jdbc.update("DELETE FROM turn_source_ref");
        jdbc.update("DELETE FROM vec_document_chunks");
        jdbc.update("UPDATE conversation_turns SET answer = ? WHERE id = 7", "원본 파일을 지정한 디렉토리에 복사합니다.");
        repo.saveTurnSourceRefs(7L, "u1", "t1", List.of(new QuestionReuseRepository.SourceSnapshot("c1", "util.md_ab12cd34", "h1", share, "active", "util.md", "1", then)));
        if (SourceRef.STALE_MODIFIED.equals(status)) repo.markSourceRefsStaleByChunkIds(List.of("c1"), status);
        jdbc.update("INSERT INTO vec_document_chunks (spring_doc_id, content, metadata, version, doc_id, created_at) VALUES ('c1', ?, ?, 'latest', 'util.md_ab12cd34', '2026-12-29')", UTIL,
                "{\"filename\":\"util.md\",\"chapter_no\":\"" + now + "\"}");
        return new QuestionReuseService(repo, new DocRegistry(jdbc)).sourceRefsForTurn(7L).getFirst();
    }

    @Test
    @DisplayName("다시 연 대화도 답변이 쓴 절을 보인다 — 저장한 것이 아니라 지금 글로 가리므로, 앞에 절이 생겨 밀렸으면 지금 번호와 그때 번호가 함께 나온다")
    void reopenedChat_namesTheSectionUsed() {
        SourceRef same = reopened("26.20", "26.20", "active", 0.5);
        assertThat(same.label()).isEqualTo("util.md | ch 26.21");
        assertThat(same.sectionTitles()).isEqualTo("메서드: copyFileToDirectory");
        assertThat(same.positionThen()).isNull();

        SourceRef moved = reopened("26.20", "26.22", "active", 0.5);
        assertThat(moved.label()).isEqualTo("util.md | ch 26.23");
        assertThat(moved.positionThen()).isEqualTo("26.21");

        SourceRef edited = reopened("26.20", "26.22", "modified", 0.5);
        assertThat(edited.label()).isEqualTo("util.md | ch 26.23");
        assertThat(edited.positionThen()).as("글이 바뀐 청크는 그 안에서 얼마나 밀렸는지 모른다").isNull();

        SourceRef unused = reopened("26.20", "26.22", "active", 0);
        assertThat(unused.label()).as("답변에 쓰이지 않은 출처는 첫 절 그대로").isEqualTo("util.md | ch 26.22");
        assertThat(unused.positionThen()).isEqualTo("26.20");
    }

    @Test
    @DisplayName("앞에 슬라이드가 생겨 7쪽이 8쪽이 되면 — 이름에는 지금 쪽, 답변 당시의 쪽은 따로")
    void movedSlide_carriesBothPages() {
        repo.saveTurnSourceRefs(7L, "u1", "t1", List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1", 0.5, "active", "교육자료.pptx", "7", "0")));
        chunkIsAlive("c1", "교육자료.pptx", "8");

        SourceRef ref = new QuestionReuseService(repo, new DocRegistry(jdbc)).sourceRefsForTurn(7L).getFirst();

        assertThat(ref.label()).isEqualTo("교육자료.pptx | p.8");
        assertThat(ref.positionThen()).isEqualTo("p.7");

        jdbc.update("UPDATE chunk_fts_key SET page = '7'");
        assertThat(new QuestionReuseService(repo, new DocRegistry(jdbc)).sourceRefsForTurn(7L).getFirst().positionThen()).isNull();
    }

    @Test
    @DisplayName("번호가 그대로거나, 그때 번호를 모르거나, 청크가 지워졌으면 답변 당시의 번호를 따로 말하지 않는다")
    void sameUnknownOrDeleted_saysNothing() {
        assertThat(refOf("2.1.3", "2.1.3").positionThen()).isNull();
        jdbc.update("DELETE FROM turn_source_ref");
        jdbc.update("DELETE FROM chunk_fts_key");
        assertThat(refOf("0", "2.1.4").positionThen()).isNull();
        jdbc.update("DELETE FROM turn_source_ref");
        jdbc.update("DELETE FROM chunk_fts_key");
        SourceRef deleted = refOf("2.1.3", null);
        assertThat(deleted.label()).isEqualTo("가이드.docx | ch 2.1.3");
        assertThat(deleted.positionThen()).isNull();
    }

    @Test
    @DisplayName("스냅샷 이전에 저장된 구 행은 예전 그대로 — 위치 없이 온다(backfill 불가)")
    void legacyRowWithoutSnapshot_behavesAsBefore() {
        // 위치 셋을 모르는 5-인자 생성자 = 이 컬럼들이 생기기 전에 저장된 행과 같은 모양.
        repo.saveTurnSourceRefs(7L, "u1", "t1", List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1", 0.5, "active")));
        repo.markSourceRefsStaleByChunkIds(List.of("c1"), SourceRef.STALE_DELETED);

        QuestionReuseRepository.SourcePreviewRow row = previewOf(7L);

        assertThat(row.filename()).isNull();
        assertThat(row.pageOrSlide()).isNull();
    }

    @Test
    @DisplayName("구 행 + 지워진 청크로 대화를 다시 열면 — 실제 스키마 위에서 docId 의 파일명 부분이 라벨이 된다")
    void legacyRowWithoutSnapshot_serviceLabelsItFromTheDocIdOnTheRealSchema() {
        // 목이 아닌 진짜 DocRegistry 를 같은 파일에 — 예전 DocRegistry.findFilenames() 는 doc_registry 에
        // 없는 filename 컬럼을 조회해 이 경로의 대화 열기(GET /chat/{threadId})를 500 으로 만들었는데,
        // 서비스 테스트가 그 메서드를 목으로 대신해 SQL 이 한 번도 실행되지 않았다.
        DocRegistry registry = new DocRegistry(jdbc);
        repo.saveTurnSourceRefs(7L, "u1", "t1", List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "설계문서.pdf_ab12cd34", "h1", 0.5, "active")));
        repo.markSourceRefsStaleByChunkIds(List.of("c1"), SourceRef.STALE_DELETED);

        List<SourceRef> refs = new QuestionReuseService(repo, registry).sourceRefsForTurn(7L);

        assertThat(refs).hasSize(1);
        assertThat(refs.get(0).label()).isEqualTo("설계문서.pdf");
        assertThat(refs.get(0).staleBadge()).isEqualTo("삭제됨");
    }

    @Test
    @DisplayName("재사용 턴으로 복사할 때 위치도 함께 간다 — 빠뜨리면 재사용 답변만 위치를 잃는다")
    void cloneCarriesTheSnapshot() {
        saveWithSnapshot(7L, "c1");
        repo.markSourceRefsStaleByChunkIds(List.of("c1"), SourceRef.STALE_DELETED);

        repo.cloneTurnSourceRefs(7L, 8L, "u1", "t1");

        QuestionReuseRepository.SourcePreviewRow row = previewOf(8L);
        assertThat(row.filename()).isEqualTo("설계문서.pdf");
        assertThat(row.pageOrSlide()).isEqualTo("12");
    }
}
