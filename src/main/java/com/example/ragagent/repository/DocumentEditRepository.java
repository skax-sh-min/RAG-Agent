package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/** 문서 편집의 저장 이력(Flyway V20 {@code document_edit}) — 마지막 저장을 취소할 재료이자, 저장 도중 앱이 죽었을 때 어디까지 갔는지의 기록. */
@Repository
public class DocumentEditRepository {

    public static final String SAVING = "saving";
    public static final String STORED = "stored";
    public static final String APPLIED = "applied";
    /** 취소한 청크는 들어갔고 이전 MD 를 제자리로 옮기는 중. */
    public static final String UNDOING = "undoing";
    public static final String UNDONE = "undone";
    public static final String FAILED = "failed";

    /** 문서마다 남기는 이력 수. */
    static final int KEEP = 10;

    public record Edit(long id, String docId, String editor, String createdAt, String status, String mdFile, String mdHashBefore, String mdHashAfter,
                       String tokenAfter, String backupName, String summaryJson, String beforeJson, String mdBeforeJson) {}

    private static final RowMapper<Edit> ROW = (rs, n) -> new Edit(rs.getLong("id"), rs.getString("doc_id"), rs.getString("editor"), rs.getString("created_at"),
            rs.getString("status"), rs.getString("md_file"), rs.getString("md_hash_before"), rs.getString("md_hash_after"), rs.getString("token_after"),
            rs.getString("backup_name"), rs.getString("summary_json"), rs.getString("before_json"), rs.getString("md_before_json"));

    private final JdbcTemplate jdbc;

    public DocumentEditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(String docId, String editor, String mdFile, String mdHashBefore, String mdHashAfter, String backupName, String summaryJson,
                       String beforeJson, String mdBeforeJson) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO document_edit (doc_id, editor, status, md_file, md_hash_before, md_hash_after, backup_name, summary_json, before_json, md_before_json)
                    VALUES (?, ?, 'saving', ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            Object[] v = {docId, editor, mdFile, mdHashBefore, mdHashAfter, backupName, summaryJson, beforeJson, mdBeforeJson};
            for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
            return ps;
        }, key);
        jdbc.update("DELETE FROM document_edit WHERE doc_id = ? AND id NOT IN (SELECT id FROM document_edit WHERE doc_id = ? ORDER BY id DESC LIMIT ?)", docId, docId, KEEP);
        return key.getKey().longValue();
    }

    public void setStatus(long id, String status) {
        jdbc.update("UPDATE document_edit SET status = ? WHERE id = ?", status, id);
    }

    public void applied(long id, String tokenAfter) {
        jdbc.update("UPDATE document_edit SET status = 'applied', token_after = ? WHERE id = ?", tokenAfter, id);
    }

    /** 지금의 문서가 이 저장 직후 그대로일 때만 — 취소할 수 있는 저장. */
    public Optional<Edit> undoable(String docId, String token) {
        return jdbc.query("SELECT * FROM document_edit WHERE doc_id = ? AND status = 'applied' AND token_after = ? ORDER BY id DESC LIMIT 1", ROW, docId, token)
                .stream().findFirst();
    }

    /** 이력에 적힌 편집자의 이름(표시 이름, 없으면 이메일). 지워진 계정이면 {@code null}. */
    public String editorName(String editor) {
        return jdbc.queryForList("SELECT COALESCE(NULLIF(display_name, ''), email) FROM users WHERE id = ?", String.class, editor).stream().findFirst().orElse(null);
    }

    /** 끝나지 않은 저장(앱이 도중에 멈췄다). */
    public List<Edit> unfinished() {
        return jdbc.query("SELECT * FROM document_edit WHERE status IN ('saving', 'stored', 'undoing') ORDER BY id", ROW);
    }

    /** 이 기능이 마지막으로 쓴 DB 백업의 이름, 없으면 {@code null}. */
    public String lastBackupName() {
        return jdbc.queryForList("SELECT backup_name FROM document_edit WHERE backup_name IS NOT NULL ORDER BY id DESC LIMIT 1", String.class)
                .stream().findFirst().orElse(null);
    }

    /** 이 문서를 고치려고 검토를 기다리는 유지보수 수정안 수 — 청크가 바뀌면 그 수정안은 낡는다. */
    public int pendingProposals(String docId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM change_proposal WHERE doc_id = ? AND status = 'pending'", Integer.class, docId);
        return n == null ? 0 : n;
    }
}
