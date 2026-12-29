package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.repository.DocVersionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 버전 목록과 별명 규칙 (DOCUMENT_VERSION_DESIGN §4.1 · §4.2). */
class DocumentVersionsTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc() {
        return SqliteTestDatabase.open(dir.resolve("versions.db"));
    }

    private static DocumentVersions load(JdbcTemplate jdbc) {
        DocumentVersions v = new DocumentVersions(new DocVersionRepository(jdbc));
        v.load();
        return v;
    }

    private static void document(JdbcTemplate jdbc, String docId, String version) {
        jdbc.update("INSERT INTO doc_registry (doc_id, user_id, sha256, version, indexed_at, chunks, spring_doc_ids, errors) "
                + "VALUES (?, 'shared', 'sha', ?, 't', 1, '[]', '[]')", docId, version);
    }

    @Test
    @DisplayName("새 배포 — latest 하나뿐이고 둘 이상으로 보지 않는다")
    void freshDeployment() {
        DocumentVersions v = load(jdbc());
        assertThat(v.defaultName()).isEqualTo("latest");
        assertThat(v.names()).containsExactly("latest");
        assertThat(v.multiple()).isFalse();
        assertThat(v.labelOf("latest")).isNull();
    }

    @Test
    @DisplayName("비었거나 latest(대소문자 무시)면 기본 버전 — 기본 버전의 이름이 바뀌면 그 이름으로 푼다")
    void latestIsAnAlias() {
        JdbcTemplate jdbc = jdbc();
        jdbc.update("UPDATE doc_version SET name = '9.0' WHERE is_default = 1");
        DocumentVersions v = load(jdbc);
        for (String raw : Arrays.asList(null, "", "  ", "latest", "Latest", " LATEST ")) {
            assertThat(v.resolve(raw)).as("'%s'", raw).isEqualTo("9.0");
        }
        assertThat(v.resolve(" 10.0 ")).isEqualTo("10.0");
        assertThat(v.names()).containsExactly("9.0");
        // 이미 푼 이름을 다시 풀어도 같다 — 진입점 여럿이 겹쳐 불러도 된다
        assertThat(v.resolve(v.resolve("latest"))).isEqualTo("9.0");
    }

    @Test
    @DisplayName("쓸 수 없는 이름은 거절 — 다만 이미 있는 버전의 이름은 옛 규칙의 것이라도 받는다")
    void rejectsBadNamesButKeepsExistingOnes() {
        JdbcTemplate jdbc = jdbc();
        document(jdbc, "a.md_1", "v1/beta");
        DocumentVersions v = load(jdbc);
        assertThat(v.resolve("v1/beta")).isEqualTo("v1/beta");
        assertThatThrownBy(() -> v.resolve("v2/beta")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> v.resolve("curated")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("문서에만 있는 버전은 기동 때 목록에 든다 — 큐레이션 예약어는 들지 않는다")
    void adoptsVersionsFoundOnDocuments() {
        JdbcTemplate jdbc = jdbc();
        document(jdbc, "a.md_1", "8.0");
        document(jdbc, "b.md_1", "8.0");
        document(jdbc, "c.md_1", "curated");
        DocumentVersions v = load(jdbc);
        assertThat(v.names()).containsExactly("latest", "8.0");
        assertThat(v.multiple()).isTrue();
        assertThat(v.labelOf("8.0")).isEqualTo("8.0");
    }

    @Test
    @DisplayName("register — 한 번만 만들고 곧바로 보인다")
    void registerAddsOnce() {
        JdbcTemplate jdbc = jdbc();
        DocumentVersions v = load(jdbc);
        v.register("10.0");
        v.register("10.0");
        assertThat(v.names()).containsExactly("latest", "10.0");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM doc_version", Integer.class)).isEqualTo(2);
        assertThat(load(jdbc).names()).containsExactly("latest", "10.0");
    }

    @Test
    @DisplayName("기본 버전은 DB 에서도 하나뿐이다")
    void onlyOneDefault() {
        JdbcTemplate jdbc = jdbc();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO doc_version(name, is_default) VALUES ('9.0', 1)"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("적용 버전 — 비면 모든 버전, 쉼표가 든 이름도 둘로 갈라지지 않는다")
    void scope() {
        DocumentVersions v = load(jdbc());
        v.register("9.0, 패치");
        assertThat(v.toScope(null)).isNull();
        assertThat(v.toScope(List.of("", " "))).isNull();
        String stored = v.toScope(List.of("latest", "9.0, 패치", "latest"));
        assertThat(DocumentVersion.parseScope(stored)).containsExactly("latest", "9.0, 패치");
        assertThat(DocumentVersion.scopeCovers(stored, "9.0, 패치")).isTrue();
        assertThat(DocumentVersion.scopeCovers(stored, "9.0")).isFalse();
        assertThat(DocumentVersion.scopeCovers(null, "아무거나")).isTrue();
        // 없는 버전은 받지 않는다 — 어느 검색에도 나오지 않는 항목이 된다
        assertThatThrownBy(() -> v.toScope(List.of("7.0"))).isInstanceOf(IllegalArgumentException.class);
    }
}
