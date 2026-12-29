package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 찍어 둔 문서의 모습({@code doc_snapshot*}, Flyway V25). 글이 같은 청크와 변환 MD 는 한 벌만 둔다 — 지울 때는 아무 데서도 쓰지 않게 된 것만 함께 지운다.
 */
@Repository
public class DocumentSnapshotRepository {

    public static final String MANUAL = "manual";
    public static final String AUTO = "auto";

    public record Snapshot(long id, String docId, String originId, String kind, String reason, String label, String note, String createdBy, String createdAt,
                           String sha256, String edition, Integer chunkOverlap, String searchName, int chunks, String state, String mdRaw, String mdCurrent,
                           String mdImported) {
        public boolean manual() {
            return MANUAL.equals(kind);
        }
    }

    /** @param body {@link Body#hash} */
    public record Chunk(int seq, String chunkId, String body, String metadata) {}

    /**
     * @param model  벡터를 만든 임베딩 모델과 차원
     * @param vector 저장소가 벡터를 주지 않았으면 {@code null}
     */
    public record Body(String hash, String content, String context, String keywords, String model, float[] vector) {}

    /** 청크 하나와 그 글. */
    public record Stored(Chunk chunk, Body body) {}

    private static final RowMapper<Snapshot> ROW = (rs, n) -> new Snapshot(rs.getLong("id"), rs.getString("doc_id"), rs.getString("origin_id"), rs.getString("kind"),
            rs.getString("reason"), rs.getString("label"), rs.getString("note"), rs.getString("created_by"), rs.getString("created_at"), rs.getString("sha256"),
            rs.getString("edition"), rs.getObject("chunk_overlap") == null ? null : rs.getInt("chunk_overlap"), rs.getString("search_name"), rs.getInt("chunks"),
            rs.getString("state"), rs.getString("md_raw"), rs.getString("md_current"), rs.getString("md_imported"));

    private final JdbcTemplate jdbc;

    public DocumentSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ── 쓰기 — 호출자의 트랜잭션 안에서 ───────────────────────────────────────────

    /** {@code id} 와 {@code createdAt} 은 여기서 정한다. */
    public long insert(Snapshot s) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO doc_snapshot (doc_id, origin_id, kind, reason, label, note, created_by, created_at, sha256, edition, chunk_overlap, search_name, chunks,
                                              state, md_raw, md_current, md_imported)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            Object[] v = {s.docId(), s.originId(), s.kind(), s.reason(), s.label(), s.note(), s.createdBy(), DbTimestamp.now(), s.sha256(), s.edition(),
                    s.chunkOverlap(), s.searchName(), s.chunks(), s.state(), s.mdRaw(), s.mdCurrent(), s.mdImported()};
            for (int i = 0; i < v.length; i++) ps.setObject(i + 1, v[i]);
            return ps;
        }, key);
        return key.getKey().longValue();
    }

    public void insertChunks(long snapshotId, List<Chunk> chunks) {
        jdbc.batchUpdate("INSERT INTO doc_snapshot_chunk (snapshot_id, seq, chunk_id, body, metadata) VALUES (?, ?, ?, ?, ?)",
                chunks.stream().map(c -> new Object[] {snapshotId, c.seq(), c.chunkId(), c.body(), c.metadata()}).toList());
    }

    public void saveBodies(Collection<Body> bodies) {
        jdbc.batchUpdate("INSERT OR IGNORE INTO doc_snapshot_body (hash, content, context, keywords, model, vector) VALUES (?, ?, ?, ?, ?, ?)",
                bodies.stream().map(b -> new Object[] {b.hash(), b.content(), b.context(), b.keywords(), b.model(), blob(b.vector())}).toList());
    }

    public void saveText(String hash, String text) {
        jdbc.update("INSERT OR IGNORE INTO doc_snapshot_text (hash, gz) VALUES (?, ?)", hash, gzip(text));
    }

    public void describe(long id, String label, String note) {
        jdbc.update("UPDATE doc_snapshot SET label = ?, note = ?, kind = '" + MANUAL + "' WHERE id = ?", label, note, id);
    }

    public void delete(Collection<Long> ids) {
        if (ids.isEmpty()) return;
        String in = marks(ids.size());
        jdbc.update("DELETE FROM doc_snapshot_chunk WHERE snapshot_id IN (" + in + ")", ids.toArray());
        jdbc.update("DELETE FROM doc_snapshot WHERE id IN (" + in + ")", ids.toArray());
        jdbc.update("DELETE FROM doc_snapshot_body WHERE NOT EXISTS (SELECT 1 FROM doc_snapshot_chunk c WHERE c.body = doc_snapshot_body.hash)");
        jdbc.update("DELETE FROM doc_snapshot_text WHERE hash NOT IN (SELECT md_raw FROM doc_snapshot WHERE md_raw IS NOT NULL "
                + "UNION SELECT md_current FROM doc_snapshot WHERE md_current IS NOT NULL UNION SELECT md_imported FROM doc_snapshot WHERE md_imported IS NOT NULL)");
    }

    // ── 읽기 ─────────────────────────────────────────────────────────────────

    /** 최근 것부터. */
    public List<Snapshot> findByDoc(String docId) {
        return jdbc.query("SELECT * FROM doc_snapshot WHERE doc_id = ? ORDER BY id DESC", ROW, docId);
    }

    public Optional<Snapshot> find(long id) {
        return jdbc.query("SELECT * FROM doc_snapshot WHERE id = ?", ROW, id).stream().findFirst();
    }

    /** 문서마다 찍은 수 — 찍은 적이 없는 문서는 빠진다. */
    public Map<String, Integer> counts() {
        return jdbc.query("SELECT doc_id, COUNT(*) FROM doc_snapshot GROUP BY doc_id", (rs, n) -> Map.entry(rs.getString(1), rs.getInt(2))).stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public boolean usesSource(String sha256) {
        return !jdbc.queryForList("SELECT 1 FROM doc_snapshot WHERE sha256 = ? LIMIT 1", Integer.class, sha256).isEmpty();
    }

    public List<Stored> chunks(long snapshotId) {
        return jdbc.query("SELECT c.seq, c.chunk_id, c.metadata, b.* FROM doc_snapshot_chunk c JOIN doc_snapshot_body b ON b.hash = c.body WHERE c.snapshot_id = ? ORDER BY c.seq",
                (rs, n) -> new Stored(new Chunk(rs.getInt("seq"), rs.getString("chunk_id"), rs.getString("hash"), rs.getString("metadata")),
                        new Body(rs.getString("hash"), rs.getString("content"), rs.getString("context"), rs.getString("keywords"), rs.getString("model"),
                                floats(rs.getBytes("vector")))), snapshotId);
    }

    /** 없는 hash 나 {@code null} 이면 {@code null}. */
    public String text(String hash) {
        if (hash == null) return null;
        List<byte[]> found = jdbc.query("SELECT gz FROM doc_snapshot_text WHERE hash = ?", (rs, n) -> rs.getBytes(1), hash);
        return found.isEmpty() ? null : gunzip(found.getFirst());
    }

    private static String marks(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    private static byte[] blob(float[] v) {
        if (v == null) return null;
        ByteBuffer b = ByteBuffer.allocate(v.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        b.asFloatBuffer().put(v);
        return b.array();
    }

    private static float[] floats(byte[] b) {
        if (b == null) return null;
        float[] v = new float[b.length / Float.BYTES];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v);
        return v;
    }

    private static byte[] gzip(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static String gunzip(byte[] bytes) {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
