package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@code llm_api_key}(V26) — 이름을 붙여 등록한 LLM API 키. 값은 늘 암호문이고, 푸는 곳은 {@code ApiKeyStore} 하나다. */
@Repository
public class ApiKeyRepository {

    private final JdbcTemplate jdbc;

    public ApiKeyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 이름 → 암호문, 이름 순. */
    public Map<String, String> findAll() {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT name, value FROM llm_api_key ORDER BY name", rs -> { out.put(rs.getString(1), rs.getString(2)); });
        return out;
    }

    public void upsert(String name, String cipher, String userId) {
        jdbc.update("""
                INSERT INTO llm_api_key(name, value, updated_at, updated_by) VALUES (?, ?, ?, ?)
                ON CONFLICT(name) DO UPDATE SET value = excluded.value,
                    updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                name, cipher, DbTimestamp.now(), userId);
    }

    public int delete(String name) {
        return jdbc.update("DELETE FROM llm_api_key WHERE name = ?", name);
    }
}
