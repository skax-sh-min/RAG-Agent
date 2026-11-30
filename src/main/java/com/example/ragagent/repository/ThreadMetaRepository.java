package com.example.ragagent.repository;

import com.example.ragagent.model.ThreadMeta;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class ThreadMetaRepository {

    private final JdbcTemplate jdbc;

    public ThreadMetaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static ThreadMeta mapRow(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new ThreadMeta(
                rs.getString("thread_id"),
                rs.getString("user_id"),
                rs.getString("title"),
                rs.getString("version"),
                rs.getString("created_at"),
                rs.getString("updated_at"),
                rs.getString("routing_mode"),
                rs.getString("tags"));
    }

    public Optional<ThreadMeta> findById(String userId, String threadId) {
        List<ThreadMeta> rows = jdbc.query(
                "SELECT thread_id, user_id, title, version, created_at, updated_at, routing_mode, tags " +
                "FROM thread_meta WHERE thread_id = ? AND user_id = ?",
                ThreadMetaRepository::mapRow,
                threadId, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<ThreadMeta> findAllRecent(String userId, int limit) {
        return jdbc.query(
                "SELECT thread_id, user_id, title, version, created_at, updated_at, routing_mode, tags " +
                "FROM thread_meta WHERE user_id = ? ORDER BY updated_at DESC LIMIT ?",
                ThreadMetaRepository::mapRow,
                userId, limit);
    }

    public void save(ThreadMeta meta) {
        int written = jdbc.update("""
                INSERT INTO thread_meta (thread_id, user_id, title, version, created_at, updated_at, routing_mode, tags)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(thread_id) DO UPDATE SET
                    title        = excluded.title,
                    version      = excluded.version,
                    updated_at   = excluded.updated_at,
                    routing_mode = excluded.routing_mode,
                    tags         = excluded.tags
                WHERE thread_meta.user_id = excluded.user_id
                """,
                meta.threadId(), meta.userId(), meta.title(), meta.version(),
                meta.createdAt(), meta.updatedAt(), meta.routingMode(), meta.tags());
        if (written == 0) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "Conversation not found");
        }
    }

    public void updateTitle(String userId, String threadId, String title) {
        jdbc.update(
                "UPDATE thread_meta SET title = ?, updated_at = ? WHERE thread_id = ? AND user_id = ?",
                title, now(), threadId, userId);
    }

    public void updateRoutingMode(String userId, String threadId, String routingMode) {
        jdbc.update(
                "UPDATE thread_meta SET routing_mode = ? WHERE thread_id = ? AND user_id = ?",
                routingMode, threadId, userId);
    }

    /** Snapshots the tag selection used for the most recent message sent in this thread. */
    public void updateTags(String userId, String threadId, String tagsCsv) {
        jdbc.update(
                "UPDATE thread_meta SET tags = ? WHERE thread_id = ? AND user_id = ?",
                tagsCsv, threadId, userId);
    }

    public void delete(String userId, String threadId) {
        jdbc.update("DELETE FROM thread_meta WHERE thread_id = ? AND user_id = ?", threadId, userId);
    }

    public int countTurns(String userId, String threadId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM conversation_turns WHERE user_id = ? AND thread_id = ?",
                Integer.class, userId, threadId);
        return count != null ? count : 0;
    }

    /** UTC — {@link DbTimestamp}. */
    public static String now() {
        return DbTimestamp.now();
    }
}
