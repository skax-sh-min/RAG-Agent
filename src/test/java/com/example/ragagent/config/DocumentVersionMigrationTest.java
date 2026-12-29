package com.example.ragagent.config;

import com.example.ragagent.SqliteTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** V22 — 이미 쓰던 DB 의 문서·대화·큐레이션이 어느 버전의 것인지 채워진다 (DOCUMENT_VERSION_DESIGN §9). */
class DocumentVersionMigrationTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("문서의 버전은 목록이 되고, 턴은 대화의 버전을, 좋아요한 큐레이션은 그 답변의 버전을 받는다")
    void backfillsFromExistingRows() {
        Path file = dir.resolve("old.db");
        SqliteTestDatabase.appFlyway(file, "21").migrate();
        JdbcTemplate jdbc = SqliteTestDatabase.jdbc(file);
        for (String[] d : new String[][]{{"a_1", "latest"}, {"b_1", "8.0"}, {"c_1", "8.0"}, {"d_1", "curated"}}) {
            jdbc.update("INSERT INTO doc_registry (doc_id, user_id, sha256, version, indexed_at, chunks, spring_doc_ids, errors) "
                    + "VALUES (?, 'shared', 'sha', ?, 't', 1, '[]', '[]')", d[0], d[1]);
        }
        jdbc.update("INSERT INTO thread_meta (thread_id, version, created_at, updated_at) VALUES ('t8', '8.0', 't', 't')");
        turn(jdbc, 1, "t8");
        turn(jdbc, 2, "대화 행이 없는 REST 대화");
        curated(jdbc, 1, 1L, "8.0");
        curated(jdbc, 2, null, null);

        SqliteTestDatabase.appFlyway(file, "22").migrate();

        assertThat(jdbc.queryForList("SELECT name || ':' || is_default FROM doc_version ORDER BY name", String.class))
                .containsExactly("8.0:0", "latest:1");
        assertThat(jdbc.queryForList("SELECT doc_version FROM conversation_turns ORDER BY id", String.class))
                .containsExactly("8.0", "latest");
        assertThat(jdbc.queryForList("SELECT doc_versions FROM curated_qa ORDER BY id", String.class))
                .containsExactly("8.0", null);
    }

    private static void turn(JdbcTemplate jdbc, long id, String threadId) {
        jdbc.update("INSERT INTO conversation_turns (id, user_id, thread_id, question, answer, created_at) VALUES (?, 'u1', ?, 'q', 'a', 't')",
                id, threadId);
    }

    private static void curated(JdbcTemplate jdbc, long id, Long turnId, String version) {
        jdbc.update("INSERT INTO curated_qa (id, source_turn_id, source_user_id, source_thread_id, question, answer, status, "
                + "source_doc_version, created_at, updated_at) VALUES (?, ?, 'u1', 't8', 'q', 'a', 'active', ?, 't', 't')", id, turnId, version);
    }
}
