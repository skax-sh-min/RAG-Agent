package com.example.ragagent.repository;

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
