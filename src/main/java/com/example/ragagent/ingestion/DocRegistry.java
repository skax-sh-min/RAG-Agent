package com.example.ragagent.ingestion;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.example.ragagent.model.TagUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Registry of indexed documents — persisted in SQLite ({@code doc_registry}; the schema comes from the
 * Flyway migrations). All mutations are immediately durable; save()/saveQuiet() are kept as no-ops for
 * API compatibility.
 *
 * <p><b>{@code tags} — 문서 검색 스코프 태그(CSV)의 권위 있는 출처.</b> 태그는 문서 단위 속성인데 한동안
 * <b>청크마다 복제된</b> {@code chunk_fts.doc_tags} 가 유일한 출처였다. {@code chunk_fts} 는 FTS5 가상 테이블이고
 * 그 컬럼은 {@code UNINDEXED} 라 — FTS5 는 인덱스를 만들 수 없다 — {@code WHERE doc_id IN (...)} 이 <b>코퍼스
 * 전체 스캔</b>이었는데, 그 조회를 {@code RagService.listDocuments()} 가 불러 문서 목록·관리자 화면·
 * {@code /admin/chunks} 페이지 넘김마다 돌았다. 여기서는 문서 수만큼만 읽고 PK 인덱스도 탄다.
 * {@code chunk_fts.doc_tags} 는 검색 결과에 태그를 동행시키는({@code CHUNK_ROW_MAPPER} → {@code MetaKey.TAGS} →
 * {@code filterByTags}) 사본으로 남는다. {@code NULL} 과 빈 문자열은 다르다: {@code NULL} = 아직 백필되지 않음(옛
 * 행), 빈 문자열 = 태그 없음 — {@code DocTagsBackfill} 이 그 구분으로 멱등성을 얻는다({@code chunk_overlap} 과 같은
 * 패턴).
 */
@Component
public class DocRegistry {

    /** Shared owner key used when document isolation per user is not needed. */
    public static final String SHARED = "shared";

    private static final Logger log = LoggerFactory.getLogger(DocRegistry.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public DocRegistry(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Stamps the currently configured overlap onto rows indexed before the column existed. The
     * value is a best guess — the true one wasn't recorded — but it is the only defensible one:
     * these documents were indexed by a build whose overlap came from this same setting. Runs once
     * at startup and never overwrites a known value.
     *
     * @return number of rows backfilled
     */
    public int backfillMissingChunkOverlap(int currentOverlap) {
        int updated = jdbc.update(
                "UPDATE doc_registry SET chunk_overlap = ? WHERE chunk_overlap IS NULL", currentOverlap);
        if (updated > 0) {
            log.info("[REGISTRY] chunk_overlap 미기록 문서 {}건에 현재 설정값({}) 적용", updated, currentOverlap);
        }
        return updated;
    }

    // ── CRUD ──────────────────────────────────────────────────────────────

    public void put(String docId, String userId, DocRegistryEntry entry) {
        jdbc.update("""
                INSERT INTO doc_registry (doc_id, user_id, sha256, version, indexed_at, chunks, spring_doc_ids, errors, chunk_overlap, display_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(doc_id, user_id) DO UPDATE SET
                  sha256=excluded.sha256, version=excluded.version,
                  indexed_at=excluded.indexed_at, chunks=excluded.chunks,
                  spring_doc_ids=excluded.spring_doc_ids, errors=excluded.errors,
                  chunk_overlap=excluded.chunk_overlap, display_name=excluded.display_name
                """,
                docId, userId, entry.sha256(), entry.version(), entry.indexedAt(),
                entry.chunks(), toJson(entry.springDocIds()), toJson(entry.errors()),
                entry.chunkOverlap(), entry.displayName());
    }

    /** Updates only the display-name override, leaving every other column untouched.
     *  @return rows affected (0 = no such document) */
    public int updateDisplayName(String docId, String userId, String displayName) {
        return jdbc.update(
                "UPDATE doc_registry SET display_name = ? WHERE doc_id = ? AND user_id = ?",
                displayName, docId, userId);
    }

    // ── 판과 검색용 글의 이름 (DOCUMENT_VERSION_DESIGN §5) ─ put() 은 둘 다 건드리지 않는다 ─────────

    /** 문서마다의 판({@code v1.7}) — 적은 문서만. */
    public Map<String, String> editions() {
        Map<String, String> out = new HashMap<>();
        jdbc.query("SELECT doc_id, edition FROM doc_registry WHERE edition IS NOT NULL AND edition <> ''",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getString(2)));
        return out;
    }

    /** @param edition {@code null} 이면 지운다 */
    public int updateEdition(String docId, String edition) {
        return jdbc.update("UPDATE doc_registry SET edition = ? WHERE doc_id = ?", edition, docId);
    }

    /** 내용이 바뀌어 새 id 가 된 문서에 앞 문서의 판과 이은 문서를 잇는다 — 앞 문서의 행은 곧 지워진다. */
    public void carryLabels(String fromDocId, String toDocId) {
        jdbc.update("UPDATE doc_registry SET edition = (SELECT edition FROM doc_registry WHERE doc_id = ?) WHERE doc_id = ? AND edition IS NULL",
                fromDocId, toDocId);
        String family = families().get(fromDocId);
        if (family == null) return;
        // 한 버전에 같은 문서는 하나만(유일 색인) — 먼저 놓고 나서 잡는다
        jdbc.update("UPDATE doc_registry SET family_id = NULL WHERE doc_id = ?", fromDocId);
        jdbc.update("UPDATE doc_registry SET family_id = ? WHERE doc_id = ? AND family_id IS NULL", family, toDocId);
    }

    /**
     * 문서의 행을 다른 버전에 하나 더 둔다(버전 복사) — 이름 · 태그 · 판 · 검색용 글의 이름이 같고, 두 문서를 같은 문서로 잇는다. 호출자의 트랜잭션 안에서 부른다.
     *
     * @param springDocIds 사본의 청크 id
     */
    public void copy(String docId, String copyId, String version, List<String> springDocIds) {
        DocRegistryEntry e = findByDocId(docId, SHARED).orElseThrow(() -> new IllegalStateException("없는 문서: " + docId));
        put(copyId, SHARED, new DocRegistryEntry(e.sha256(), version, e.indexedAt(), e.chunks(), springDocIds, e.errors(), e.chunkOverlap(), e.displayName()));
        jdbc.update("UPDATE doc_registry SET family_id = ? WHERE doc_id = ? AND family_id IS NULL", java.util.UUID.randomUUID().toString(), docId);
        jdbc.update("UPDATE doc_registry SET (tags, edition, search_name, family_id) = (SELECT tags, edition, search_name, family_id FROM doc_registry WHERE doc_id = ?) "
                + "WHERE doc_id = ?", docId, copyId);
    }

    /** 새 판으로 바꾼 문서 — 과거 답변의 출처 · 열린 신고 · 수정안이 가리키던 문서 id 를 새 문서로. 청크 id 는 그대로 이어져 있다. */
    public void replaceReferences(String fromDocId, String toDocId) {
        for (String table : List.of("turn_source_ref", "chunk_report", "change_proposal", "doc_snapshot")) {
            jdbc.update("UPDATE " + table + " SET doc_id = ? WHERE doc_id = ?", toDocId, fromDocId);
        }
    }

    /** 내용이 바뀌어 새 id 로 색인한 문서 — 청크 id 가 이어지지 않는 저장소(Chroma)에서는 이력만 따라간다. */
    public void carryHistory(String fromDocId, String toDocId) {
        jdbc.update("UPDATE doc_snapshot SET doc_id = ? WHERE doc_id = ?", toDocId, fromDocId);
    }

    // ── 버전이 다른 같은 문서 (DOCUMENT_VERSION_DESIGN §7.1) ─────────────────────────────────

    /** 문서 id → 묶음. 이은 문서만. */
    public Map<String, String> families() {
        Map<String, String> out = new HashMap<>();
        jdbc.query("SELECT doc_id, family_id FROM doc_registry WHERE family_id IS NOT NULL",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getString(2)));
        return out;
    }

    /**
     * 두 문서를 한 묶음으로. 한 버전에 같은 문서가 둘이 되면 유일 색인이 막는다(확인은 {@code DocumentFamilyService} 가 먼저 한다).
     *
     * @param merged 없어지는 묶음 — 그 문서들도 {@code family} 로 온다. 없으면 {@code null}
     */
    public void link(String family, String docId, String other, String merged) {
        jdbc.update("UPDATE doc_registry SET family_id = ? WHERE doc_id IN (?, ?) OR family_id = ?", family, docId, other, merged);
    }

    public void unlink(String docId) {
        jdbc.update("UPDATE doc_registry SET family_id = NULL WHERE doc_id = ?", docId);
    }

    /** 지금 색인의 검색용 글이 어느 이름으로 만들어졌는가 — {@code null} 이면 원본 파일명. */
    public String searchName(String docId) {
        List<String> found = jdbc.queryForList("SELECT search_name FROM doc_registry WHERE doc_id = ?", String.class, docId);
        return found.isEmpty() ? null : found.getFirst();
    }

    public void markSearchName(String docId, String displayName) {
        jdbc.update("UPDATE doc_registry SET search_name = ? WHERE doc_id = ?",
                displayName == null || displayName.isBlank() ? null : displayName, docId);
    }

    /** 검색용 글이 지금 이름으로 만들어지지 않은 문서. */
    public Set<String> docIdsWithOldSearchName() {
        return new LinkedHashSet<>(jdbc.queryForList("SELECT doc_id FROM doc_registry "
                + "WHERE chunks > 0 AND COALESCE(display_name, '') <> COALESCE(search_name, '') ORDER BY doc_id", String.class));
    }

    /** Updates only the search-scope tags, leaving every other column untouched (same shape as
     *  {@link #updateDisplayName}). {@code tagsCsv} 는 {@code TagUtils.toMetaValue()} 형식이며
     *  빈 문자열은 "태그 없음"이다(NULL 과 다르다 — 클래스 설명 참조).
     *  @return rows affected (0 = no such document) */
    public int updateTags(String docId, String userId, String tagsCsv) {
        return jdbc.update(
                "UPDATE doc_registry SET tags = ? WHERE doc_id = ? AND user_id = ?",
                tagsCsv == null ? "" : tagsCsv, docId, userId);
    }

    /**
     * 문서별 태그 — {@code RagService.listDocuments()} 의 목록 조회용. 한 번의 질의로 끝내며
     * 행 수는 <b>문서 수</b>다(예전 {@code chunk_fts} 경로는 청크 수만큼을 본문까지 읽었다).
     * 태그가 없는 문서는 결과에 없으므로 호출자는 빈 목록으로 떨어지면 된다.
     */
    public Map<String, List<String>> tagsByDocIds(Collection<String> docIds) {
        if (docIds == null || docIds.isEmpty()) return Map.of();
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(docIds));
        String placeholders = ids.stream().map(id -> "?").collect(java.util.stream.Collectors.joining(","));
        List<Object> params = new ArrayList<>(ids.size() + 1);
        params.add(SHARED);
        params.addAll(ids);
        Map<String, List<String>> out = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT doc_id, tags FROM doc_registry WHERE user_id = ? AND doc_id IN (" + placeholders + ")"
                        + " AND tags IS NOT NULL AND tags <> ''", params.toArray())) {
            List<String> tags = TagUtils.parseCsv(String.valueOf(row.get("tags")));
            if (!tags.isEmpty()) out.put(String.valueOf(row.get("doc_id")), tags);
        }
        return out;
    }

    /** 사용 중인 태그 전체(정렬·중복 제거), 선택적으로 버전 스코프. 태그 제안 UI 용. */
    public List<String> distinctTags(String version) {
        return new ArrayList<>(collectTags(version).allTags());
    }

    /**
     * {@link #distinctTags} 에서 <b>스코프 안 모든 문서가 공통으로 가진</b> 태그를 뺀 목록.
     * 그런 태그는 칩으로 골라도 아무것도 걸러내지 못해 잡음이다(태그가 하나도 없는 문서가 하나라도
     * 있으면 교집합이 비므로 아무것도 빠지지 않는다).
     */
    public List<String> distinctTagsExcludingCommon(String version) {
        TagScan scan = collectTags(version);
        TreeSet<String> all = new TreeSet<>(scan.allTags());
        all.removeAll(scan.commonTags());
        return List.copyOf(all);
    }

    /** 이 문서의 태그(CSV) — 태그가 없으면 빈 문자열, 없는 문서이거나 아직 채워지지 않은 행이면 {@code null}. */
    public String tagsCsv(String docId) {
        List<String> found = jdbc.query("SELECT tags FROM doc_registry WHERE user_id = ? AND doc_id = ?", (rs, i) -> rs.getString(1), SHARED, docId);
        return found.isEmpty() ? null : found.get(0);
    }

    /** {@code tags} 가 아직 채워지지 않은(NULL) 문서 id — {@code DocTagsBackfill} 전용. */
    public List<String> docIdsWithoutTags() {
        return jdbc.queryForList(
                "SELECT doc_id FROM doc_registry WHERE user_id = ? AND tags IS NULL", String.class, SHARED);
    }

    private record TagScan(TreeSet<String> allTags, Set<String> commonTags) {}

    /** 한 번의 스캔으로 전체 태그 집합과 모든 문서의 교집합을 함께 만든다. */
    private TagScan collectTags(String version) {
        boolean scoped = version != null && !version.isBlank();
        String sql = "SELECT tags FROM doc_registry WHERE user_id = ?" + (scoped ? " AND version = ?" : "");
        Object[] args = scoped ? new Object[]{SHARED, version} : new Object[]{SHARED};

        TreeSet<String> all = new TreeSet<>();
        Set<String> common = null;
        for (String csv : jdbc.queryForList(sql, String.class, args)) {
            Set<String> tags = new TreeSet<>(TagUtils.parseCsv(csv == null ? "" : csv));
            all.addAll(tags);
            if (common == null) {
                common = new TreeSet<>(tags);
            } else {
                common.retainAll(tags);
            }
        }
        return new TagScan(all, common == null ? Set.of() : common);
    }

    public Optional<DocRegistryEntry> findByDocId(String docId, String userId) {
        List<DocRegistryEntry> rows = jdbc.query(
                "SELECT sha256, version, indexed_at, chunks, spring_doc_ids, errors, chunk_overlap, display_name " +
                "FROM doc_registry WHERE doc_id = ? AND user_id = ?",
                (rs, n) -> new DocRegistryEntry(
                        rs.getString("sha256"),
                        rs.getString("version"),
                        rs.getString("indexed_at"),
                        rs.getInt("chunks"),
                        fromJsonList(rs.getString("spring_doc_ids")),
                        fromJsonList(rs.getString("errors")),
                        nullableInt(rs, "chunk_overlap"),
                        rs.getString("display_name")),
                docId, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * Batch display-name lookup — chat citations (RetrievalService/QuestionReuseService) substitute
     * a document's display name for the real filename in the source label when one is set (§ 표시
     * 이름). One query for a whole turn's retrieved/reused chunks instead of one per chunk. Only
     * docIds with a non-blank override are present in the returned map, so callers can just fall
     * back to the real filename on a missing key.
     */
    public Map<String, String> findDisplayNames(Collection<String> docIds) {
        if (docIds == null || docIds.isEmpty()) return Map.of();
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(docIds));
        String placeholders = ids.stream().map(id -> "?").collect(java.util.stream.Collectors.joining(","));
        List<Object> params = new ArrayList<>(ids.size() + 1);
        params.add(SHARED);
        params.addAll(ids);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT doc_id, display_name FROM doc_registry WHERE user_id = ? AND doc_id IN (" + placeholders + ")",
                params.toArray());
        Map<String, String> out = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Object name = row.get("display_name");
            if (name instanceof String s && !s.isBlank()) {
                out.put(String.valueOf(row.get("doc_id")), s);
            }
        }
        return out;
    }

    /** Finds by docId ignoring owner — for admin/reindex operations. */
    public Optional<DocRegistryEntry> findByDocId(String docId) {
        List<DocRegistryEntry> rows = jdbc.query(
                "SELECT sha256, version, indexed_at, chunks, spring_doc_ids, errors, chunk_overlap, display_name " +
                "FROM doc_registry WHERE doc_id = ? LIMIT 1",
                (rs, n) -> new DocRegistryEntry(
                        rs.getString("sha256"),
                        rs.getString("version"),
                        rs.getString("indexed_at"),
                        rs.getInt("chunks"),
                        fromJsonList(rs.getString("spring_doc_ids")),
                        fromJsonList(rs.getString("errors")),
                        nullableInt(rs, "chunk_overlap"),
                        rs.getString("display_name")),
                docId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 문서를 지운다. 편집 이력({@code document_edit} — 이전 본문을 품고 있다)도 함께 지운다: 문서가 없으면 되돌릴 곳도 없다. */
    public void remove(String docId, String userId) {
        jdbc.update("DELETE FROM doc_registry WHERE doc_id = ? AND user_id = ?", docId, userId);
        jdbc.update("DELETE FROM document_edit WHERE doc_id = ?", docId);
    }

    /** 이 버전에 문서가 하나라도 있는가. */
    public boolean hasDocuments(String version) {
        return !jdbc.queryForList("SELECT 1 FROM doc_registry WHERE user_id = ? AND version = ? LIMIT 1",
                Integer.class, SHARED, version).isEmpty();
    }

    public Set<String> docIds(String userId) {
        return new HashSet<>(jdbc.query(
                "SELECT doc_id FROM doc_registry WHERE user_id = ?",
                (rs, n) -> rs.getString("doc_id"),
                userId));
    }

    public Collection<DocRegistryEntry> values(String userId) {
        return jdbc.query(
                "SELECT sha256, version, indexed_at, chunks, spring_doc_ids, errors, chunk_overlap, display_name " +
                "FROM doc_registry WHERE user_id = ?",
                (rs, n) -> new DocRegistryEntry(
                        rs.getString("sha256"), rs.getString("version"),
                        rs.getString("indexed_at"), rs.getInt("chunks"),
                        fromJsonList(rs.getString("spring_doc_ids")),
                        fromJsonList(rs.getString("errors")),
                        nullableInt(rs, "chunk_overlap"),
                        rs.getString("display_name")),
                userId);
    }

    public Set<Map.Entry<String, DocRegistryEntry>> entries(String userId) {
        Map<String, DocRegistryEntry> map = new LinkedHashMap<>();
        jdbc.query(
                "SELECT doc_id, sha256, version, indexed_at, chunks, spring_doc_ids, errors, chunk_overlap, display_name " +
                "FROM doc_registry WHERE user_id = ? ORDER BY indexed_at DESC",
                rs -> {
                    map.put(rs.getString("doc_id"), new DocRegistryEntry(
                            rs.getString("sha256"), rs.getString("version"),
                            rs.getString("indexed_at"), rs.getInt("chunks"),
                            fromJsonList(rs.getString("spring_doc_ids")),
                            fromJsonList(rs.getString("errors")),
                            nullableInt(rs, "chunk_overlap"),
                            rs.getString("display_name")));
                },
                userId);
        return map.entrySet();
    }

    // ── Query helpers ──────────────────────────────────────────────────────

    /**
     * {@code chunks > 0} excludes a partial row left behind by {@code DocumentIndexer.index()}
     * when MD conversion/correction succeeded but chunking/embedding failed afterward — otherwise
     * {@code syncDirectory()}'s detection step would treat that unfinished document as already
     * indexed (matching sha256+version) and skip it on every future sync, forever.
     */
    public boolean existsBySha256AndVersion(String sha256, String version, String userId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM doc_registry WHERE sha256 = ? AND version = ? AND user_id = ? AND chunks > 0",
                Integer.class, sha256, version, userId);
        return count != null && count > 0;
    }

    /**
     * True if some other doc_id (any user/version) shares this sha256 — the images directory is
     * keyed by content hash, so a delete must not remove it out from under a content-identical
     * duplicate document that is still live.
     */
    public boolean existsOtherBySha256(String sha256, String excludeDocId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM doc_registry WHERE sha256 = ? AND doc_id <> ?",
                Integer.class, sha256, excludeDocId);
        return count != null && count > 0;
    }

    /**
     * 이 sha256 의 모든 doc_id(사용자·버전 무관, 이름순) — 내용이 같은 문서는 그림 {@code dir} 하나를 나눠 쓰므로, 그림을 옮길 때는
     * 이들의 링크를 함께 바꾼다({@code DocumentImageMoveService}).
     */
    public List<String> docIdsBySha256(String sha256) {
        return jdbc.queryForList(
                "SELECT doc_id FROM doc_registry WHERE sha256 = ? ORDER BY doc_id", String.class, sha256);
    }

    /** 그림 {@code dir}({@code imageId} — sha256 앞부분)을 쓰는 doc_id 들(이름순). 내용이 같은 문서는 여럿이다. */
    public List<String> docIdsByImageId(String imageId) {
        return jdbc.queryForList(
                "SELECT doc_id FROM doc_registry WHERE substr(sha256, 1, ?) = ? ORDER BY doc_id",
                String.class, imageId.length(), imageId);
    }

    /**
     * 이 버전에 <b>같은 파일</b>(원본 이름과 내용)로 등록된 문서. id 는 만들 때의 버전을 담고 있어 문서를 다른 버전으로 옮기면 id 로는 알아볼 수
     * 없다 — 색인이 끝난 행을 먼저 고른다.
     */
    public Optional<String> findDocIdOfFile(String filename, String sha256, String version) {
        return jdbc.queryForList("SELECT doc_id FROM doc_registry WHERE sha256 = ? AND version = ? AND user_id = ? "
                        + "ORDER BY chunks > 0 DESC, doc_id", String.class, sha256, version, SHARED)
                .stream().filter(id -> filenameFromDocId(id).equals(filename)).findFirst();
    }

    public Optional<String> findStaleDocId(String filename, String newDocId, String version, String userId) {
        return jdbc.query(
                "SELECT doc_id FROM doc_registry WHERE version = ? AND user_id = ?",
                (rs, n) -> rs.getString("doc_id"),
                version, userId)
                .stream()
                .filter(id -> filenameFromDocId(id).equals(filename) && !id.equals(newDocId))
                .findFirst();
    }

    // ── Persistence (no-ops — SQLite persists immediately) ────────────────

    public void save() {}

    public void saveQuiet() {}

    // ── Static utility ─────────────────────────────────────────────────────

    public static String filenameFromDocId(String docId) {
        int idx = docId.lastIndexOf('_');
        return idx > 0 ? docId.substring(0, idx) : docId;
    }

    // ── Private helpers ────────────────────────────────────────────────────

    private String toJson(List<String> list) {
        try {
            return mapper.writeValueAsString(list);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return mapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    /** {@code getInt()} maps SQL NULL to 0, which is a valid overlap — read it as null instead. */
    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    // ── Registry entry ─────────────────────────────────────────────────────

    public record DocRegistryEntry(
            String sha256,
            String version,
            String indexedAt,
            int chunks,
            List<String> springDocIds,
            List<String> errors,
            /**
             * {@code app.chunk-overlap} this document was actually indexed with. Document export
             * needs the value in force when the chunks were cut, not today's setting — the two
             * differ whenever the operator retunes chunking after indexing, and feeding the wrong
             * one to {@code ChunkReassembler} makes its overlap-removal step look for text that
             * isn't there (or miss text that is). {@code null} only for a row written before this
             * column existed and not yet backfilled ({@link #backfillMissingChunkOverlap}).
             */
            Integer chunkOverlap,
            /**
             * Operator-set cosmetic alias shown instead of the (often long) real filename in the
             * document list and admin registry view. {@code null}/blank = no override, fall back
             * to the filename. Never touched by indexing/re-indexing except to carry it forward
             * onto the new row — the underlying {@code docId}, vector-store ids, and converted MD
             * file paths are entirely unaffected, so setting or clearing it is always safe and
             * instantly reversible.
             */
            String displayName
    ) {
        /** Legacy 7-arg form — display name unknown/unset. Kept so existing call sites and older
         *  fixtures don't have to state a value most rows never had. */
        public DocRegistryEntry(String sha256, String version, String indexedAt, int chunks,
                                List<String> springDocIds, List<String> errors, Integer chunkOverlap) {
            this(sha256, version, indexedAt, chunks, springDocIds, errors, chunkOverlap, null);
        }

        /** Legacy 6-arg form — overlap and display name unknown. Kept so existing call sites and
         *  older fixtures don't have to state values they never had. */
        public DocRegistryEntry(String sha256, String version, String indexedAt, int chunks,
                                List<String> springDocIds, List<String> errors) {
            this(sha256, version, indexedAt, chunks, springDocIds, errors, null, null);
        }
    }
}
