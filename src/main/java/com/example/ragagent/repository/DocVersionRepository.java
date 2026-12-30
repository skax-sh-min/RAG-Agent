package com.example.ragagent.repository;

import com.example.ragagent.model.DocumentVersion;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 문서 버전의 목록({@code doc_version}, Flyway V22). 읽는 쪽은 이 저장소가 아니라 {@code DocumentVersions} 의 메모리 사본을 쓴다 —
 * 검색 한 번마다 여러 번 묻는 값이다.
 */
@Repository
public class DocVersionRepository {

    public record Row(String name, boolean isDefault) {}

    private final JdbcTemplate jdbc;

    public DocVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 기본 버전이 앞, 그다음은 이름순. */
    public List<Row> findAll() {
        return jdbc.query("SELECT name, is_default FROM doc_version ORDER BY is_default DESC, name",
                (rs, n) -> new Row(rs.getString("name"), rs.getInt("is_default") != 0));
    }

    /** @return 새로 만들었으면 {@code true} — 이미 있는 이름이면 아무것도 하지 않는다 */
    public boolean addIfAbsent(String name) {
        return jdbc.update("INSERT OR IGNORE INTO doc_version(name, created_at) VALUES (?, ?)", name, DbTimestamp.now()) > 0;
    }

    // ── 이름 바꾸기 · 옮기기 (DOCUMENT_VERSION_DESIGN §4.3) — 모두 호출자의 트랜잭션 안에서 부른다 ─────────────

    /**
     * 버전의 이름을 저장된 모든 자리에서 바꾼다 — 문서·대화·턴·작업·신고·큐레이션의 적용 버전. 벡터와 키워드 색인은 따로 옮긴다. 새 표에 버전 칸을
     * 만들면 여기에도 더할 것({@code DocVersionRepositoryTest} 가 버전 칸을 모두 찾아 견준다).
     */
    public void renameEverywhere(String from, String to) {
        jdbc.update("UPDATE doc_version SET name = ? WHERE name = ?", to, from);
        jdbc.update("UPDATE doc_registry SET version = ? WHERE version = ?", to, from);
        jdbc.update("UPDATE chunk_report SET version = ? WHERE version = ?", to, from);
        // 제목을 다시 만들지 정하는 조건이 "[버전] 새 대화" 와 글자까지 같은지다(ThreadMetaService.generateTitleAsync) — 앞의 [버전] 도 함께.
        String prefix = "[" + from + "]";
        jdbc.update("UPDATE thread_meta SET title = ? || substr(title, ?) WHERE version = ? AND substr(title, 1, ?) = ?",
                "[" + to + "]", prefix.length() + 1, from, prefix.length(), prefix);
        jdbc.update("UPDATE thread_meta SET version = ? WHERE version = ?", to, from);
        jdbc.update("UPDATE conversation_turns SET doc_version = ? WHERE doc_version = ?", to, from);
        jdbc.update("UPDATE change_job SET doc_version = ? WHERE doc_version = ?", to, from);
        jdbc.update("UPDATE curated_qa SET source_doc_version = ? WHERE source_doc_version = ?", to, from);
        for (String table : List.of("curated_qa", "curated_submission")) {
            jdbc.query("SELECT id, doc_versions FROM " + table + " WHERE doc_versions IS NOT NULL",
                    (rs, n) -> new Object[] {rs.getLong("id"), rs.getString("doc_versions")}).forEach(row -> {
                List<String> scope = DocumentVersion.parseScope((String) row[1]);
                if (!scope.contains(from)) return;
                jdbc.update("UPDATE " + table + " SET doc_versions = ? WHERE id = ?", String.join(DocumentVersion.SCOPE_SEPARATOR,
                        scope.stream().map(v -> v.equals(from) ? to : v).distinct().toList()), row[0]);
            });
        }
    }

    /** {@code from} 에 쓰는 큐레이션 항목과 제안을 {@code to} 에도 쓰게 한다 — 버전을 가려 적은 것만이다. 가리지 않은 것은 처음부터 모든 버전에 쓴다. */
    public void widenCuratedScope(String from, String to) {
        for (String table : List.of("curated_qa", "curated_submission")) {
            jdbc.query("SELECT id, doc_versions FROM " + table + " WHERE doc_versions IS NOT NULL",
                    (rs, n) -> new Object[] {rs.getLong("id"), rs.getString("doc_versions")}).forEach(row -> {
                List<String> scope = new java.util.ArrayList<>(DocumentVersion.parseScope((String) row[1]));
                if (!scope.contains(from) || scope.contains(to)) return;
                scope.add(to);
                jdbc.update("UPDATE " + table + " SET doc_versions = ? WHERE id = ?", String.join(DocumentVersion.SCOPE_SEPARATOR, scope), row[0]);
            });
        }
    }

    /** 고른 문서만 다른 버전으로 — 대화·턴·작업은 그때의 버전 그대로 남는다. */
    public void moveDocuments(List<String> docIds, String to) {
        for (String docId : docIds) {
            jdbc.update("UPDATE doc_registry SET version = ? WHERE doc_id = ?", to, docId);
            jdbc.update("UPDATE chunk_report SET version = ? WHERE doc_id = ?", to, docId);
        }
    }

    /** 기본 버전을 바꾼다 — 기본은 하나뿐이라(부분 UNIQUE) 먼저 내린다. */
    public void setDefault(String name) {
        jdbc.update("UPDATE doc_version SET is_default = 0 WHERE is_default = 1");
        jdbc.update("UPDATE doc_version SET is_default = 1 WHERE name = ?", name);
    }

    public void delete(String name) {
        jdbc.update("DELETE FROM doc_version WHERE name = ? AND is_default = 0", name);
    }

    /** 이 버전을 쓰는 대화 수. */
    public int countConversations(String name) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM thread_meta WHERE version = ?", Integer.class, name);
        return n == null ? 0 : n;
    }

    /** <b>이 버전에만</b> 쓰는 큐레이션 항목과 제안의 수 — 버전이 사라지면 어느 검색에도 나오지 않게 된다. */
    public int countCuratedOnlyIn(String name) {
        Integer n = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM curated_qa WHERE status = 'active' AND doc_versions = ?) "
                + "+ (SELECT COUNT(*) FROM curated_submission WHERE status = 'pending' AND doc_versions = ?)", Integer.class, name, name);
        return n == null ? 0 : n;
    }

    /** {@code from} 에서는 쓰는데 {@code to} 에서는 쓰지 않는 큐레이션 항목의 질문. */
    public List<String> curatedOnlyUsedIn(String from, String to) {
        return jdbc.query("SELECT question, doc_versions FROM curated_qa WHERE status = 'active' AND doc_versions IS NOT NULL ORDER BY id",
                        (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).stream()
                .filter(q -> DocumentVersion.scopeCovers(q[1], from) && !DocumentVersion.scopeCovers(q[1], to)).map(q -> q[0]).toList();
    }

    /**
     * 문서는 있는데 목록에 없는 버전을 채운다 — 옛 앱으로 되돌렸다가 다시 올린 배포는 그사이 만든 버전이 목록에 없다.
     *
     * @return 더한 수
     */
    public int adoptFromDocuments() {
        return jdbc.update("""
                INSERT OR IGNORE INTO doc_version(name)
                SELECT DISTINCT version FROM doc_registry
                 WHERE version IS NOT NULL AND TRIM(version) <> '' AND LOWER(TRIM(version)) <> 'curated'
                """);
    }
}
