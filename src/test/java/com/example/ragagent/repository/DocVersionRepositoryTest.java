package com.example.ragagent.repository;

import com.example.ragagent.SqliteTestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 버전 이름표가 저장된 모든 자리 (DOCUMENT_VERSION_DESIGN §4.3). */
class DocVersionRepositoryTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private DocVersionRepository repo;

    @BeforeEach
    void open() {
        jdbc = SqliteTestDatabase.open(dir.resolve("versions.db"));
        repo = new DocVersionRepository(jdbc);
    }

    /** 버전 칸이 있는 표와, 그 칸을 바꾸는 곳. 새 칸이 생기면 이 테스트가 알려 준다 — 이름을 바꿀 때 함께 바꿀지 정하고 여기에 적을 것. */
    private static final Set<String> KNOWN = Set.of(
            "doc_registry.version", "chunk_report.version", "thread_meta.version", "conversation_turns.doc_version",
            "change_job.doc_version", "curated_qa.source_doc_version", "curated_qa.doc_versions", "curated_submission.doc_versions",
            // 벡터와 키워드 색인 — VectorStoreProvider.moveVersion · KeywordSearchRepository.moveVersion
            "vec_document_chunks.version", "chunk_fts.version", "chunk_fts_key.version",
            // 문서 버전이 아니다
            "flyway_schema_history.version");

    @Test
    @DisplayName("버전 칸이 있는 표를 빠뜨리지 않는다")
    void everyVersionColumnIsKnown() {
        SqliteTestDatabase.createSearchIndexTables(jdbc);
        Set<String> found = new TreeSet<>();
        for (String table : jdbc.queryForList("SELECT name FROM sqlite_master WHERE type = 'table'", String.class)) {
            for (Map<String, Object> column : jdbc.queryForList("SELECT name FROM pragma_table_info('" + table + "')")) {
                String name = String.valueOf(column.get("name"));
                if (name.toLowerCase().contains("version")) found.add(table + "." + name);
            }
        }
        assertThat(found).containsExactlyInAnyOrderElementsOf(KNOWN);
    }

    private void thread(String id, String title, String version) {
        jdbc.update("INSERT INTO thread_meta(thread_id, title, version, created_at, updated_at) VALUES (?, ?, ?, 't', 't')", id, title, version);
    }

    private void curated(long id, String versions) {
        jdbc.update("INSERT INTO curated_qa(id, source_user_id, source_thread_id, question, answer, created_at, updated_at, doc_versions, source_doc_version) "
                + "VALUES (?, 'u', 't', 'q', 'a', 't', 't', ?, 'latest')", id, versions);
    }

    @Test
    @DisplayName("이름을 바꾸면 대화 · 제목 앞 · 턴 · 작업 · 신고 · 큐레이션이 함께 바뀐다 — 다른 버전은 그대로")
    void renamesEveryLabel() {
        repo.addIfAbsent("10.0");
        thread("a", "[latest] 새 대화", "latest");
        thread("b", "[latest] 포트 [latest] 설정", "latest");
        thread("c", "이름을 고친 대화", "latest");
        thread("d", "[10.0] 새 대화", "10.0");
        jdbc.update("INSERT INTO conversation_turns(thread_id, question, answer, doc_version) VALUES ('a', 'q', 'a', 'latest'), ('d', 'q', 'a', '10.0')");
        jdbc.update("INSERT INTO change_job(kind, request_text, requested_by, status, doc_version) VALUES ('impact', 'r', 'u', 'done', 'latest')");
        jdbc.update("INSERT INTO chunk_report(chunk_id, doc_id, version, reporter_user_id, reason_code, comment, created_at) "
                + "VALUES ('c1', 'd1', 'latest', 'u', 'wrong', 'c', 't')");
        curated(1, "latest");
        curated(2, "10.0\nlatest");
        curated(3, null);
        curated(4, "10.0");
        jdbc.update("INSERT INTO curated_submission(author_user_id, title, body, created_at, updated_at, doc_versions) VALUES ('u', 't', 'b', 't', 't', 'latest')");

        repo.renameEverywhere("latest", "9.0");

        assertThat(repo.findAll()).containsExactly(new DocVersionRepository.Row("9.0", true), new DocVersionRepository.Row("10.0", false));
        assertThat(jdbc.queryForList("SELECT title || '|' || version FROM thread_meta ORDER BY thread_id", String.class)).containsExactly(
                "[9.0] 새 대화|9.0", "[9.0] 포트 [latest] 설정|9.0", "이름을 고친 대화|9.0", "[10.0] 새 대화|10.0");
        assertThat(jdbc.queryForList("SELECT doc_version FROM conversation_turns ORDER BY id", String.class)).containsExactly("9.0", "10.0");
        assertThat(jdbc.queryForObject("SELECT doc_version FROM change_job", String.class)).isEqualTo("9.0");
        assertThat(jdbc.queryForObject("SELECT version FROM chunk_report", String.class)).isEqualTo("9.0");
        assertThat(jdbc.queryForList("SELECT doc_versions FROM curated_qa ORDER BY id", String.class)).containsExactly("9.0", "10.0\n9.0", null, "10.0");
        assertThat(jdbc.queryForList("SELECT DISTINCT source_doc_version FROM curated_qa", String.class)).containsExactly("9.0");
        assertThat(jdbc.queryForObject("SELECT doc_versions FROM curated_submission", String.class)).isEqualTo("9.0");
    }

    @Test
    @DisplayName("이미 있는 이름으로는 바꿀 수 없다 — 두 버전이 섞이지 않게")
    void refusesATakenName() {
        repo.addIfAbsent("10.0");
        assertThatThrownBy(() -> repo.renameEverywhere("latest", "10.0")).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("기본은 언제나 하나 — 기본 버전은 지워지지 않는다")
    void oneDefault() {
        repo.addIfAbsent("9.0");
        repo.setDefault("9.0");
        assertThat(repo.findAll()).containsExactly(new DocVersionRepository.Row("9.0", true), new DocVersionRepository.Row("latest", false));
        repo.delete("9.0");
        repo.delete("latest");
        assertThat(repo.findAll()).extracting(DocVersionRepository.Row::name).isEqualTo(List.of("9.0"));
    }

    @Test
    @DisplayName("이 버전에만 쓰는 큐레이션 항목을 센다 — 다른 버전에도 쓰거나 모든 버전인 것은 아니다")
    void countsCuratedOnlyInThisVersion() {
        curated(1, "latest");
        curated(2, "10.0\nlatest");
        curated(3, null);
        assertThat(repo.countCuratedOnlyIn("latest")).isEqualTo(1);
        assertThat(repo.countCuratedOnlyIn("10.0")).isZero();
    }
}
