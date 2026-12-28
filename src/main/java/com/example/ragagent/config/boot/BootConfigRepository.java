package com.example.ragagent.config.boot;

import com.example.ragagent.repository.DbTimestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@code boot_config}(V21) — 화면에서 저장한 기동 설정. 읽기는 기동 전 {@link BootConfigEnvironmentPostProcessor} 가 따로 한다. */
@Repository
public class BootConfigRepository {

    private final JdbcTemplate jdbc;

    public BootConfigRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 저장된 행 — 키 → 값(비밀 값이면 암호문 그대로). */
    public record Row(String value, boolean secret) {}

    public Map<String, Row> findAll() {
        Map<String, Row> out = new LinkedHashMap<>();
        jdbc.query("SELECT key, value, secret FROM boot_config ORDER BY key",
                rs -> { out.put(rs.getString(1), new Row(rs.getString(2), rs.getInt(3) != 0)); });
        return out;
    }

    public void upsert(String key, String value, boolean secret, String userId) {
        jdbc.update("""
                INSERT INTO boot_config(key, value, secret, updated_at, updated_by) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, secret = excluded.secret,
                    updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                key, value, secret ? 1 : 0, DbTimestamp.now(), userId);
    }

    public void delete(String key) {
        jdbc.update("DELETE FROM boot_config WHERE key = ?", key);
    }
}
