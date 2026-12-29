package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * §10.10/§10.11 — Q&A snapshot for an admin-approved 지식 제안 (either hand-written or opened from a
 * 👍한 답변). Independent of {@code conversation_turns}:
 * it keeps its own {@code question}/{@code answer} copy, so edits never mutate the original turn
 * (the audit record stays immutable) and a row outlives its turn structurally.
 *
 * <p>That independence is <b>not</b> a retention policy. The original §10.10 rule was that a
 * curated row survives thread deletion; §6.25 reversed it — deleting a conversation now retracts
 * the rows it promoted ({@code CuratedQaService.onThreadDeleted}), because an answer still being
 * used as search evidence after its conversation is gone proved more confusing than the shared-
 * knowledge loss the old rule protected, and because turn-level deletion had always retracted
 * (the retraction {@code onTurnDeleted} now performs), leaving the two paths inconsistent. Copies
 * still matter: they are what let the row be edited and re-embedded independently of the turn.
 */
@Repository
public class CuratedQaRepository {

    /** {@code origin} value for a row whose proposal came from a 👍한 채팅 답변 (§10.11). */
    public static final String ORIGIN_LIKE = "like";
    /** {@code origin} value for a row whose proposal was written by hand in the 지식 제안 form. */
    public static final String ORIGIN_MANUAL = "manual";

    private static final String COLUMNS =
            "id, source_turn_id, source_user_id, source_thread_id, question, answer, " +
            "status, source_doc_version, created_at, updated_at, embed_status, " +
            "origin, source_submission_id, tags, chunk_count, summary, keywords, doc_versions ";

    private final JdbcTemplate jdbc;

    private static final RowMapper<CuratedQa> ROW_MAPPER = (rs, n) -> {
        long turnId = rs.getLong("source_turn_id");
        Long sourceTurnId = rs.wasNull() ? null : turnId;
        long submissionId = rs.getLong("source_submission_id");
        Long sourceSubmissionId = rs.wasNull() ? null : submissionId;
        return new CuratedQa(
                rs.getLong("id"),
                sourceTurnId,
                rs.getString("source_user_id"),
                rs.getString("source_thread_id"),
                rs.getString("question"),
                rs.getString("answer"),
                rs.getString("status"),
                rs.getString("source_doc_version"),
                rs.getString("created_at"),
                rs.getString("updated_at"),
                rs.getString("embed_status"),
                rs.getString("origin"),
                sourceSubmissionId,
                rs.getString("tags"),
                rs.getInt("chunk_count"),
                rs.getString("summary"),
                rs.getString("keywords"),
                rs.getString("doc_versions"));
    };

    public CuratedQaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Upserts an active row keyed by {@code source_turn_id} — approving the same turn twice (or
     * re-approving an edited proposal) refreshes the existing row instead of accumulating duplicate
     * rows/vectors, and the vector store's {@code spring_doc_id} is derived from this row's id, so
     * reusing the row keeps re-embedding idempotent. Returns the row id.
     *
     * <p>{@code sourceSubmissionId} <b>must</b> be set for a 좋아요 출신 제안 (§10.11 함정 ②).
     * A submission's whole state — chunk count, 등록 완료 vs 회수됨, embed-failure badge — is
     * counted through that column alone, so a NULL there silently decouples the proposal from the
     * knowledge it created: it reports 청크 0개 while being live, and keeps reporting 등록 완료
     * after an admin takes that knowledge down. Nothing fails and nothing is logged. It is left
     * NULL only for a row that no submission owns.
     */
    public long upsertActive(long turnId, String userId, String threadId,
                             String question, String answer, String sourceDocVersion, String tags,
                             Long sourceSubmissionId, String summary, String keywords) {
        String now = now();
        int updated = jdbc.update(
                "UPDATE curated_qa SET status='active', question=?, answer=?, " +
                "source_doc_version=?, tags=?, source_submission_id=?, summary=?, keywords=?, " +
                "updated_at=? WHERE source_turn_id=?",
                question, answer, sourceDocVersion, tags, sourceSubmissionId,
                summary, keywords, now, turnId);
        if (updated > 0) {
            return jdbc.queryForObject(
                    "SELECT id FROM curated_qa WHERE source_turn_id=?", Long.class, turnId);
        }

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO curated_qa (source_turn_id, source_user_id, source_thread_id, " +
                    "question, answer, status, source_doc_version, created_at, updated_at, tags, " +
                    "source_submission_id, summary, keywords) " +
                    "VALUES (?, ?, ?, ?, ?, 'active', ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, turnId);
            ps.setString(2, userId);
            ps.setString(3, threadId);
            ps.setString(4, question);
            ps.setString(5, answer);
            ps.setString(6, sourceDocVersion);
            ps.setString(7, now);
            ps.setString(8, now);
            ps.setString(9, tags);
            if (sourceSubmissionId == null) {
                ps.setNull(10, java.sql.Types.INTEGER);
            } else {
                ps.setLong(10, sourceSubmissionId);
            }
            ps.setString(11, summary);
            ps.setString(12, keywords);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : -1L;
    }

    /**
     * Inserts a row for an admin-approved user submission — no originating chat turn, so
     * {@code source_turn_id} stays NULL (the partial UNIQUE index tolerates any number of these)
     * and {@code source_thread_id} is an empty string rather than a fake id. Always an INSERT,
     * never an upsert: {@link CuratedSubmissionRepository} only lets a {@code pending} submission
     * be approved, so a second row for the same submission can't be created by the normal flow.
     * Returns the new row id.
     */
    public long insertManual(long submissionId, String authorUserId, String question, String answer,
                             String tags, String summary, String keywords) {
        String now = now();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO curated_qa (source_turn_id, source_user_id, source_thread_id, " +
                    "question, answer, status, source_doc_version, created_at, updated_at, " +
                    "origin, source_submission_id, tags, summary, keywords) " +
                    "VALUES (NULL, ?, '', ?, ?, 'active', NULL, ?, ?, '" + ORIGIN_MANUAL + "', ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, authorUserId);
            ps.setString(2, question);
            ps.setString(3, answer);
            ps.setString(4, now);
            ps.setString(5, now);
            ps.setLong(6, submissionId);
            ps.setString(7, tags);
            ps.setString(8, summary);
            ps.setString(9, keywords);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : -1L;
    }

    /** No-op if no row exists for this turn (never embedded — nothing to deactivate). */
    public void deactivate(long turnId) {
        jdbc.update("UPDATE curated_qa SET status='inactive', updated_at=? WHERE source_turn_id=?",
                now(), turnId);
    }

    /**
     * Deactivates by the curated row's own id — the only form that works for a manual row, whose
     * {@code source_turn_id} is NULL (a {@code WHERE source_turn_id = NULL} match is never true, so
     * {@link #deactivate(long)} would silently no-op on those).
     */
    public void deactivateById(long id) {
        jdbc.update("UPDATE curated_qa SET status='inactive', updated_at=? WHERE id=?", now(), id);
    }

    public Optional<CuratedQa> findBySourceTurnId(long turnId) {
        List<CuratedQa> rows = jdbc.query(
                "SELECT " + COLUMNS + "FROM curated_qa WHERE source_turn_id = ?", ROW_MAPPER, turnId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * Every still-active 좋아요 출신 row of one chat thread, in creation order — the unit
     * {@code CuratedQaService.onThreadDeleted} takes down when a whole conversation is deleted
     * (§6.25).
     *
     * <p>{@code source_turn_id IS NOT NULL} excludes 청크 추가 (manual) rows <b>structurally</b>.
     * Those currently carry {@code source_thread_id = ''} (see {@link #insertManual}), so a real
     * thread id can never match one today — but a submission is a 전부/전무 unit owned by
     * {@code forceRemoveBySubmission}, and deleting a conversation must never take half of one
     * down. The guard keeps that true even if manual rows ever gain a real thread id.
     *
     * <p>Scoped by {@code source_user_id} as well as the thread: every other delete path in the
     * app is (userId, threadId)-scoped, and matching on the thread alone would make this the one
     * query that could reach across owners if two threads ever shared an id.
     */
    public List<CuratedQa> findActiveByThread(String userId, String threadId) {
        return jdbc.query("SELECT " + COLUMNS +
                        "FROM curated_qa WHERE source_user_id = ? AND source_thread_id = ? " +
                        "AND source_turn_id IS NOT NULL AND status = 'active' ORDER BY id",
                ROW_MAPPER, userId, threadId);
    }

    /** Every still-active chunk of one submission, in creation order — the 전부/전무 unit for
     *  {@code CuratedQaService.forceRemoveBySubmission}. */
    public List<CuratedQa> findActiveBySubmissionId(long submissionId) {
        return jdbc.query("SELECT " + COLUMNS +
                        "FROM curated_qa WHERE source_submission_id = ? AND status = 'active' ORDER BY id",
                ROW_MAPPER, submissionId);
    }

    public Optional<CuratedQa> findById(long id) {
        List<CuratedQa> rows = jdbc.query(
                "SELECT " + COLUMNS + "FROM curated_qa WHERE id = ?", ROW_MAPPER, id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** §10.10 step ④ — updates the answer text only (question/status/version untouched). No-op
     *  if the row doesn't exist. Callers re-embed separately (this is a pure storage write). */
    public void updateAnswer(long id, String answer) {
        jdbc.update("UPDATE curated_qa SET answer=?, updated_at=? WHERE id=?", answer, now(), id);
    }

    /**
     * 요약·키워드 갱신 — {@code null} 인 쪽은 건드리지 않고, 빈 문자열은 "비우기"로 저장한다
     * (그 구분이 필요해서 {@code Optional} 이 아니라 nullable 을 받는다: 화면이 한 칸만 보낼 수도
     * 있고, 관리자가 일부러 지운 것과 안 보낸 것은 다른 일이다).
     */
    public void updateEnrichment(long id, String summary, String keywords) {
        if (summary == null && keywords == null) return;
        StringBuilder sql = new StringBuilder("UPDATE curated_qa SET updated_at=?");
        List<Object> args = new java.util.ArrayList<>();
        args.add(now());
        if (summary != null)  { sql.append(", summary=?");  args.add(summary.isBlank() ? null : summary.strip()); }
        if (keywords != null) { sql.append(", keywords=?"); args.add(keywords.isBlank() ? null : keywords.strip()); }
        sql.append(" WHERE id=?");
        args.add(id);
        jdbc.update(sql.toString(), args.toArray());
    }

    /**
     * 질문 문장만 갱신한다. 답변과 나누어 두는 이유는 둘의 수정 이유가 다르기 때문이다 — 답변은
     * 내용이 틀렸을 때, 질문은 <b>검색에 걸리지 않을 때</b> 고친다.
     *
     * <p>질문은 {@code CuratedQaService.defaultSearchText()} 의 앞부분이자 모든 청크에 반복
     * 부여되는 값이라, 이 한 줄을 바꾸면 그 항목이 어떤 질의에 걸리는지가 통째로 달라진다 —
     * 호출부는 반드시 재임베딩해야 한다(이 메서드는 저장만 한다).
     */
    public void updateQuestion(long id, String question) {
        jdbc.update("UPDATE curated_qa SET question=?, updated_at=? WHERE id=?", question, now(), id);
    }

    /**
     * 활성 행의 id 전부. 유령 FTS 행 청소가 "지금 이 축의 주인이 누구인가"를 알기 위해 쓴다 —
     * 행 전체를 읽을 이유가 없어 id 만 가져온다.
     */
    public java.util.Set<Long> activeIds() {
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT id FROM curated_qa WHERE status = 'active'", Long.class));
    }

    /** Same as {@link #findAllActive(int, int)} with {@code offset=0}. */
    public List<CuratedQa> findAllActive(int limit) {
        return findAllActive(0, limit);
    }

    /** §10.10 step ④ — admin curated-Q&A browser listing, most recently created first, paginated.
     *  Only {@code active} rows (the ones actually contributing to search) — a deactivated entry is
     *  already out of the index and not actionable from this view. {@code id DESC} as a tiebreaker
     *  since {@code created_at} only has second-level precision (two rows upserted within the same
     *  second would otherwise tie). */
    public List<CuratedQa> findAllActive(int offset, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + "FROM curated_qa WHERE status = 'active' " +
                "ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                ROW_MAPPER, limit, offset);
    }

    /**
     * 이 항목을 쓰는 문서 버전을 바꾼다({@code null} = 모든 버전). 검색이 이 표를 읽으므로 다시 임베딩하지 않는다.
     */
    public void updateScope(long id, String docVersions) {
        jdbc.update("UPDATE curated_qa SET doc_versions = ?, updated_at = ? WHERE id = ?", docVersions, now(), id);
    }

    /** 제안 하나에서 나온 항목 전부의 적용 버전 — 제안 하나는 한 스코프다(태그와 같다). */
    public void updateScopeBySubmission(long submissionId, String docVersions) {
        jdbc.update("UPDATE curated_qa SET doc_versions = ?, updated_at = ? WHERE source_submission_id = ?",
                docVersions, now(), submissionId);
    }

    /**
     * 적용 버전이 정해진 항목만 — id → 저장된 값({@code DocumentVersion.parseScope}). 여기 없는 항목은 모든 버전에 쓴다.
     */
    public java.util.Map<Long, String> scopesOf(java.util.Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return java.util.Map.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        java.util.Map<Long, String> out = new java.util.HashMap<>();
        jdbc.query("SELECT id, doc_versions FROM curated_qa WHERE doc_versions IS NOT NULL AND id IN (" + placeholders + ")",
                rs -> { out.put(rs.getLong("id"), rs.getString("doc_versions")); }, ids.toArray());
        return out;
    }

    /** §10.10 embedding-fallback — marks a row's last embed attempt as failed (both the full-text
     *  and core-sections-only attempts errored out). Surfaced as a badge in chat.html (owner) and
     *  the /admin curated panel. */
    public void markEmbedFailed(long id) {
        jdbc.update("UPDATE curated_qa SET embed_status='failed', updated_at=? WHERE id=?", now(), id);
    }

    /** How many vectors this row currently owns in the store — the ids are
     *  {@code curated-<id>} (first) plus {@code curated-<id>-<i>} for the rest, so the count is what
     *  lets de-index/re-embed find every one of them. */
    public void updateChunkCount(long id, int chunkCount) {
        jdbc.update("UPDATE curated_qa SET chunk_count=? WHERE id=?", Math.max(1, chunkCount), id);
    }

    /** Clears the failed badge after a (re-)embed attempt succeeds. */
    public void markEmbedOk(long id) {
        jdbc.update("UPDATE curated_qa SET embed_status='ok', updated_at=? WHERE id=?", now(), id);
    }


    /**
     * Distinct tags used by active curated rows (comma-joined column → flattened, lowercased).
     * Unioned into the tag-suggestion list because curated entries are <b>not</b> indexed into
     * {@code chunk_fts} (they live on the vector axis only), so a tag that only ever appeared on a
     * user submission would otherwise be invisible to the next author and the vocabulary would split.
     */
    public List<String> distinctActiveTags() {
        List<String> rows = jdbc.queryForList(
                "SELECT DISTINCT tags FROM curated_qa WHERE status='active' AND tags IS NOT NULL AND tags <> ''",
                String.class);
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String row : rows) {
            for (String t : row.split(",")) {
                String s = t.strip().toLowerCase(java.util.Locale.ROOT);
                if (!s.isEmpty()) out.add(s);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Answers of active rows that still reference a 지식 제안 본문 이미지 — the curated half of
     * {@code CuratedImageStore}'s reference check (an approved submission's text lives here, not
     * only on the submission row). The {@code LIKE} is a pre-filter; the caller re-scans with the
     * real path pattern.
     */
    public List<String> activeAnswersWithImages() {
        return jdbc.queryForList(
                "SELECT answer FROM curated_qa WHERE status = 'active' " +
                "AND answer LIKE '%images/submissions/%'",
                String.class);
    }

    private static String now() {
        return DbTimestamp.now();
    }

    /**
     * {@code sourceTurnId} is set only for a 좋아요 출신 row; {@code sourceSubmissionId} is set for
     * any row an approved 제안 owns, which since §10.11 is both kinds — so a 좋아요 출신 row carries
     * both, and only a pre-§10.11 row carries a turn id alone. {@code origin} says which kind it is
     * ({@link #ORIGIN_LIKE} / {@link #ORIGIN_MANUAL}).
     */
    public record CuratedQa(long id, Long sourceTurnId, String sourceUserId, String sourceThreadId,
                            String question, String answer, String status, String sourceDocVersion,
                            String createdAt, String updatedAt, String embedStatus,
                            String origin, Long sourceSubmissionId, String tags, int chunkCount,
                            String summary, String keywords, String docVersions) {

        /** 적용 버전(V22) 이전의 모양 — 모든 버전에 쓰는 항목. 테스트 편의용. */
        public CuratedQa(long id, Long sourceTurnId, String sourceUserId, String sourceThreadId,
                         String question, String answer, String status, String sourceDocVersion,
                         String createdAt, String updatedAt, String embedStatus,
                         String origin, Long sourceSubmissionId, String tags, int chunkCount,
                         String summary, String keywords) {
            this(id, sourceTurnId, sourceUserId, sourceThreadId, question, answer, status, sourceDocVersion, createdAt, updatedAt,
                    embedStatus, origin, sourceSubmissionId, tags, chunkCount, summary, keywords, null);
        }

        /** 이 항목을 쓰는 문서 버전 — 비었으면 모든 버전. */
        public java.util.List<String> docVersionList() {
            return com.example.ragagent.model.DocumentVersion.parseScope(docVersions);
        }

        public boolean isManual() { return ORIGIN_MANUAL.equals(origin); }
    }
}
