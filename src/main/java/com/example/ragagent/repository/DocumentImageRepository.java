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

    /** 있는 행의 내용만 바꾼다(이름 그대로). 행이 없으면 거짓. */
    public boolean replaceContent(String dir, String file, byte[] content) {
        return jdbc.update("UPDATE document_image SET content = ?, byte_size = ? WHERE image_dir = ? AND file_name = ?",
                content, content.length, dir, file) > 0;
    }

    /** 그림이 하나라도 있는 {@code dir} 들 — 문서 목록이 「그림」 버튼을 켤지 한 번의 조회로 정한다. */
    public java.util.Set<String> dirsWithImages() {
        return new java.util.HashSet<>(jdbc.queryForList("SELECT DISTINCT image_dir FROM document_image", String.class));
    }

    public int deleteDir(String dir) {
        return jdbc.update("DELETE FROM document_image WHERE image_dir = ?", dir);
    }

    public int delete(String dir, String file) {
        return jdbc.update("DELETE FROM document_image WHERE image_dir = ? AND file_name = ?", dir, file);
    }

    // ── 링크 문자열을 든 다른 테이블 — 그림을 옮길 때(DocumentImageMoveService) ─────────────────────

    /**
     * 답변 썸네일({@code turn_image_ref.image_ref})의 링크 중 {@code oldPrefix}(예: {@code images/abc/}) 로 시작하는 것을
     * {@code newPrefix}(예: {@code images/db/abc/}) 로. 앞부분 비교라 다른 문서의 그림은 건드리지 않는다.
     */
    public int relinkTurnImageRefs(String oldPrefix, String newPrefix) {
        return jdbc.update("UPDATE turn_image_ref SET image_ref = ? || substr(image_ref, ?) WHERE substr(image_ref, 1, ?) = ?",
                newPrefix, oldPrefix.length() + 1, oldPrefix.length(), oldPrefix);
    }

    /**
     * 그림 설명 캐시({@code image_descriptions}, 키가 링크)를 새 링크로. 새 링크의 행이 이미 있으면(앞서 옮겼다 되돌린 그림) 그 행을
     * 두고 옛 행을 지운다 — 같은 그림이라 설명도 같다.
     */
    public int relinkDescriptions(String oldPrefix, String newPrefix) {
        int moved = jdbc.update("UPDATE OR IGNORE image_descriptions SET image_path = ? || substr(image_path, ?) "
                        + "WHERE substr(image_path, 1, ?) = ?",
                newPrefix, oldPrefix.length() + 1, oldPrefix.length(), oldPrefix);
        jdbc.update("DELETE FROM image_descriptions WHERE substr(image_path, 1, ?) = ?", oldPrefix.length(), oldPrefix);
        return moved;
    }

    /**
     * 큐레이션 Q&A 본문({@code curated_qa.answer})에 이 링크 앞부분이 들어 있는 행 수 — 그 축은 따로 임베딩되므로 옮기기가 고치지
     * 않는다. 0 이 아니면 옛 쪽 그림을 지우지 않고 남긴다.
     */
    public int countCuratedReferences(String prefix) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM curated_qa WHERE instr(answer, ?) > 0", Integer.class, prefix);
        return n == null ? 0 : n;
    }

    /** 이 링크 하나를 쓰는 답변 썸네일 행 수 — 그림 내용을 바꾸면 그 답변들도 새 그림을 보여 준다. */
    public int countTurnImageRefs(String path) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM turn_image_ref WHERE image_ref = ?", Integer.class, path);
        return n == null ? 0 : n;
    }

    /** 이 링크의 그림 설명 캐시를 지운다 — 내용을 바꾼 그림의 옛 설명이 질문 시점 Vision 에 다시 쓰이지 않게. */
    public int deleteDescription(String path) {
        return jdbc.update("DELETE FROM image_descriptions WHERE image_path = ?", path);
    }

    /** DB 에 둔 그림 전체의 바이트 수 — 저장 공간 상한이 디스크 폴더와 함께 센다. */
    public long totalBytes() {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(byte_size), 0) FROM document_image", Long.class);
        return n == null ? 0L : n;
    }
}
