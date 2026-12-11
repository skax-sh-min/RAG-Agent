package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * DB 에 둔 문서 이미지({@code document_image}, Flyway V19)의 저장소. 키는 디스크 배치와 같은 ({@code image_dir}, {@code file_name})
 * — {@code images/db/{dir}/{file}} 링크가 이 행을 가리킨다({@code com.example.ragagent.image.ImageRef}).
 *
 * <p>BLOB 은 단건 조회({@link #find})에서만 읽는다 — 목록·합계는 {@code byte_size} 로 한다. 풀이 하나(SQLite)라 큰 결과를 한
 * 번에 읽는 질의를 만들지 않는다.
 */
@Repository
public class DocumentImageRepository {

    private final JdbcTemplate jdbc;

    public DocumentImageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 없을 때만 넣는다 — 내용이 같은 문서는 같은 {@code dir} 을 나눠 쓰므로 남의 그림을 덮지 않는다(디스크의 "있으면 건너뜀"과 같다). */
    public boolean insertIfAbsent(String dir, String file, byte[] content) {
        return jdbc.update("""
                INSERT OR IGNORE INTO document_image(image_dir, file_name, content, byte_size, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, dir, file, content, content.length, DbTimestamp.now()) > 0;
    }

    public Optional<byte[]> find(String dir, String file) {
        List<byte[]> rows = jdbc.query(
                "SELECT content FROM document_image WHERE image_dir = ? AND file_name = ?",
                (rs, i) -> rs.getBytes(1), dir, file);
        return rows.stream().findFirst();
    }

    public boolean exists(String dir, String file) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_image WHERE image_dir = ? AND file_name = ?", Integer.class, dir, file);
        return n != null && n > 0;
    }

    /** 이 {@code dir} 의 파일 이름들(이름순) — 문서 하나의 그림을 옮기거나 지울 때. */
    public List<String> fileNames(String dir) {
        return jdbc.queryForList(
                "SELECT file_name FROM document_image WHERE image_dir = ? ORDER BY file_name", String.class, dir);
    }

    public int deleteDir(String dir) {
        return jdbc.update("DELETE FROM document_image WHERE image_dir = ?", dir);
    }

    public int delete(String dir, String file) {
        return jdbc.update("DELETE FROM document_image WHERE image_dir = ? AND file_name = ?", dir, file);
    }

    /** DB 에 둔 그림 전체의 바이트 수 — 저장 공간 상한이 디스크 폴더와 함께 센다. */
    public long totalBytes() {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(byte_size), 0) FROM document_image", Long.class);
        return n == null ? 0L : n;
    }
}
