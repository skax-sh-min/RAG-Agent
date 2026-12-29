package com.example.ragagent.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * 청크 추가 게시판 — user-submitted chunks awaiting an admin's "임베딩 실행" or "거부".
 *
 * <p>Deliberately a separate table from {@code curated_qa} rather than an extra status there:
 * {@code curated_qa.status='active'} means "currently contributing to search", an invariant the
 * retrieval/moderation code already relies on, and a pending submission is by definition not that.
 * Approval copies the (possibly admin-edited) text into a real {@code curated_qa} row and links it
 * back via {@link #markApproved}.
 */
@Repository
public class CuratedSubmissionRepository {

    public static final String STATUS_PENDING   = "pending";
    public static final String STATUS_APPROVED  = "approved";
    public static final String STATUS_REJECTED  = "rejected";
    public static final String STATUS_WITHDRAWN = "withdrawn";

    /**
     * Not a stored status — derived at read time from the linked {@code curated_qa} row (see
     * {@link Submission#displayStatus()}). An admin removing an approved entry from the curated
     * panel deactivates the vector row; deriving "revoked" from that avoids a write-side hook back
     * into this repository (and the service cycle that would come with it).
     */
    public static final String STATUS_REVOKED = "revoked";

    /**
     * The linked curated rows' aggregate state travels with every read, so the caller can show
     * "검색에 반영됨" / "임베딩 실패" / "회수됨" without a second query.
     *
     * <p>A submission maps to <b>N</b> curated rows, not one — an over-long body is split into
     * chunks at approval time ({@code CuratedSubmissionService.approve}). So the join is a
     * correlated aggregate over {@code source_submission_id} rather than a lookup of the single
     * {@code curated_qa_id} FK (which is kept only as the "first chunk" pointer for the admin
     * edit panel). Counting active/failed rows separately is what lets
     * {@link Submission#displayStatus()} enforce the 전부/전무 rule.
     */
    private static final String SELECT_BASE = """
            SELECT s.id, s.author_user_id, s.title, s.body, s.status, s.reviewer_user_id,
                   s.review_note, s.curated_qa_id, s.created_at, s.updated_at, s.reviewed_at,
                   s.author_read_at, s.tags, s.source_turn_id, s.source_thread_id,
                   s.summary, s.keywords, s.doc_versions,
                   (SELECT COUNT(*) FROM curated_qa c
                     WHERE c.source_submission_id = s.id) AS curated_total,
                   (SELECT COALESCE(SUM(c.chunk_count), 0) FROM curated_qa c
                     WHERE c.source_submission_id = s.id) AS curated_chunks,
                   (SELECT COUNT(*) FROM curated_qa c
                     WHERE c.source_submission_id = s.id AND c.status = 'active') AS curated_active,
                   (SELECT COUNT(*) FROM curated_qa c
                     WHERE c.source_submission_id = s.id AND c.status = 'active'
                       AND c.embed_status = 'failed') AS curated_failed
              FROM curated_submission s
            """;

    private final JdbcTemplate jdbc;

    private static final RowMapper<Submission> ROW_MAPPER = (rs, n) -> {
        long curatedId = rs.getLong("curated_qa_id");
        Long curatedQaId = rs.wasNull() ? null : curatedId;
        long turnId = rs.getLong("source_turn_id");
        Long sourceTurnId = rs.wasNull() ? null : turnId;
        return new Submission(
                rs.getLong("id"),
                rs.getString("author_user_id"),
                rs.getString("title"),
                rs.getString("body"),
                rs.getString("status"),
                rs.getString("reviewer_user_id"),
                rs.getString("review_note"),
                curatedQaId,
                rs.getString("created_at"),
                rs.getString("updated_at"),
                rs.getString("reviewed_at"),
                rs.getString("author_read_at"),
                rs.getString("tags"),
                sourceTurnId,
                rs.getString("source_thread_id"),
                rs.getString("summary"),
                rs.getString("keywords"),
                rs.getInt("curated_total"),
                rs.getInt("curated_chunks"),
                rs.getInt("curated_active"),
                rs.getInt("curated_failed"),
                rs.getString("doc_versions"));
    };

    public CuratedSubmissionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Hand-written proposal — no originating chat turn. See {@link #insert(String, String,
     *  String, String, Long, String)}. */
    public long insert(String authorUserId, String title, String body, String tags) {
        return insert(authorUserId, title, body, tags, null, null, null, null);
    }

    /**
     * Returns the new submission id. Always starts {@code pending}. {@code tags} is the
     * comma-joined search scope the author picked (nullable).
     *
     * <p>{@code sourceTurnId}/{@code sourceThreadId} are set only for a 좋아요 출신 제안 (§10.11) —
     * they are what lets the admin review screen show the {@code [RN]}/{@code [DN]} label and a link
     * back to the conversation, and what {@link #findLiveByTurn} reads to keep one turn from being
     * proposed twice.
     */
    public long insert(String authorUserId, String title, String body, String tags,
                       Long sourceTurnId, String sourceThreadId,
                       String summary, String keywords) {
        String now = now();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO curated_submission (author_user_id, title, body, status, " +
                    "created_at, updated_at, tags, source_turn_id, source_thread_id, " +
                    "summary, keywords) " +
                    "VALUES (?, ?, ?, '" + STATUS_PENDING + "', ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, authorUserId);
            ps.setString(2, title);
            ps.setString(3, body);
            ps.setString(4, now);
            ps.setString(5, now);
            ps.setString(6, tags);
            if (sourceTurnId == null) {
                ps.setNull(7, java.sql.Types.INTEGER);
            } else {
                ps.setLong(7, sourceTurnId);
            }
            ps.setString(8, sourceThreadId);
            ps.setString(9, summary);
            ps.setString(10, keywords);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : -1L;
    }

    /**
     * §10.11 중복 제안 방지 — the still-live proposal already made for this chat turn, if any.
     * "Live" is {@code pending} or {@code approved}: a rejected or withdrawn proposal is precisely
     * the case where the user should be able to try again.
     *
     * <p>Enforced here rather than by a UNIQUE index because the constraint is on a <em>subset</em>
     * of statuses and rows move between them; {@code curated_qa}'s {@code UNIQUE(source_turn_id)}
     * only starts guarding after approval, which is one step too late.
     */
    public Optional<Submission> findLiveByTurn(long turnId) {
        List<Submission> rows = jdbc.query(
                SELECT_BASE + " WHERE s.source_turn_id = ? AND s.status IN (?, ?) ORDER BY s.id DESC",
                ROW_MAPPER, turnId, STATUS_PENDING, STATUS_APPROVED);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Optional<Submission> findById(long id) {
        List<Submission> rows = jdbc.query(SELECT_BASE + " WHERE s.id = ?", ROW_MAPPER, id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** Admin listing. {@code status} null/blank = every status. */
    public List<Submission> findByStatus(String status, int offset, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query(SELECT_BASE + " ORDER BY s.id DESC LIMIT ? OFFSET ?",
                    ROW_MAPPER, limit, offset);
        }
        return jdbc.query(SELECT_BASE + " WHERE s.status = ? ORDER BY s.id DESC LIMIT ? OFFSET ?",
                ROW_MAPPER, status, limit, offset);
    }

    /** "내 제안" listing — every status, since the author needs to see rejections too. */
    public List<Submission> findByAuthor(String authorUserId, int offset, int limit) {
        return findByAuthor(authorUserId, null, offset, limit);
    }

    /**
     * "내 제안" listing, optionally narrowed to one stored status ({@code null}/blank = every one).
     *
     * <p>Filters on the <b>stored</b> status, not {@link Submission#displayStatus()}: 회수됨 is
     * derived from the curated rows at read time and has no rows of its own to select on. Picking
     * 등록 완료 therefore also lists the entries an admin has since taken down, each showing its
     * own derived badge — which is the honest answer to "what did I get approved?".
     */
    public List<Submission> findByAuthor(String authorUserId, String status, int offset, int limit) {
        if (status == null || status.isBlank()) {
            return jdbc.query(
                    SELECT_BASE + " WHERE s.author_user_id = ? ORDER BY s.id DESC LIMIT ? OFFSET ?",
                    ROW_MAPPER, authorUserId, limit, offset);
        }
        return jdbc.query(
                SELECT_BASE + " WHERE s.author_user_id = ? AND s.status = ? ORDER BY s.id DESC LIMIT ? OFFSET ?",
                ROW_MAPPER, authorUserId, status, limit, offset);
    }

    /** Drives the admin header badge. */
    public int countPending() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM curated_submission WHERE status = ?", Integer.class, STATUS_PENDING);
        return n != null ? n : 0;
    }

    /**
     * Drives the author's header badge: submissions this user has had reviewed (either way) but
     * hasn't opened the list since. Cleared by {@link #markAllReadForAuthor}.
     */
    public int countUnreviewedNotificationsForAuthor(String authorUserId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM curated_submission WHERE author_user_id = ? " +
                "AND status IN (?, ?) AND author_read_at IS NULL",
                Integer.class, authorUserId, STATUS_APPROVED, STATUS_REJECTED);
        return n != null ? n : 0;
    }

    /** Stamped when the author opens "내 제안" — only touches rows that were actually reviewed. */
    public void markAllReadForAuthor(String authorUserId) {
        jdbc.update("UPDATE curated_submission SET author_read_at = ? " +
                    "WHERE author_user_id = ? AND status IN (?, ?) AND author_read_at IS NULL",
                now(), authorUserId, STATUS_APPROVED, STATUS_REJECTED);
    }

    /**
     * pending → approved, linking the created curated row. {@code author_read_at} is left NULL so
     * the author's badge lights up. The {@code status = 'pending'} guard makes this a compare-and-set:
     * two admins clicking 임베딩 실행 at once produce one approval, not two curated rows (the loser
     * gets {@code false} back and its already-created curated row is rolled back by the caller).
     */
    public boolean markApproved(long id, String reviewerUserId, String title, String body,
                                String tags, long firstCuratedQaId, String summary, String keywords) {
        String now = now();
        return jdbc.update(
                "UPDATE curated_submission SET status = ?, reviewer_user_id = ?, title = ?, body = ?, " +
                "tags = ?, summary = ?, keywords = ?, curated_qa_id = ?, reviewed_at = ?, " +
                "updated_at = ?, author_read_at = NULL " +
                "WHERE id = ? AND status = ?",
                STATUS_APPROVED, reviewerUserId, title, body, tags, summary, keywords,
                firstCuratedQaId, now, now,
                id, STATUS_PENDING) > 0;
    }

    /** 이 제안을 쓰는 문서 버전({@code null} = 모든 버전) — 승인할 때 큐레이션 항목으로 옮겨 적는다. */
    public void updateScope(long id, String docVersions) {
        jdbc.update("UPDATE curated_submission SET doc_versions = ? WHERE id = ?", docVersions, id);
    }

    /** pending → rejected. Same compare-and-set guard as {@link #markApproved}. */
    public boolean markRejected(long id, String reviewerUserId, String reviewNote) {
        String now = now();
        return jdbc.update(
                "UPDATE curated_submission SET status = ?, reviewer_user_id = ?, review_note = ?, " +
                "reviewed_at = ?, updated_at = ?, author_read_at = NULL WHERE id = ? AND status = ?",
                STATUS_REJECTED, reviewerUserId, reviewNote, now, now, id, STATUS_PENDING) > 0;
    }

    /**
     * pending/approved → withdrawn, scoped to the author so one user can't withdraw another's
     * submission.
     *
     * <p>§10.11 — <b>approved is included on purpose.</b> Withdrawal used to be pending-only, which
     * meant an author had no way at all to take back knowledge they had contributed: once it was
     * indexed, only an admin could remove it. Now that 좋아요 flows through this board, that gap
     * would cover every promoted answer. The caller is responsible for retracting the curated rows
     * when the previous status was approved — this method only moves the board row.
     */
    public boolean markWithdrawn(long id, String authorUserId) {
        return jdbc.update(
                "UPDATE curated_submission SET status = ?, updated_at = ? " +
                "WHERE id = ? AND author_user_id = ? AND status IN (?, ?)",
                STATUS_WITHDRAWN, now(), id, authorUserId, STATUS_PENDING, STATUS_APPROVED) > 0;
    }

    /**
     * §10.11 저자 수정 — the author rewrites their own proposal. Always lands in {@code pending}:
     * an edit is new text that nobody has reviewed, whichever status it came from.
     *
     * <p><b>The curated rows are deliberately left alone</b> (정책 3). An approved proposal that is
     * being edited keeps its knowledge in search until the admin approves the new text, which then
     * replaces it — losing a whole entry for the days it takes to review a typo fix would be a
     * worse trade than briefly serving the previous wording. No new column and no new status are
     * needed for that: {@code displayStatus()} derives 회수됨 from "approved with no active rows",
     * so "pending with active rows" simply reads as pending, and the list says the currently
     * indexed version is still in use.
     *
     * <p>Reviewer fields are cleared so the next reviewer isn't shown a verdict on text that no
     * longer exists. {@code curated_qa_id} is kept — it still points at what is live right now.
     */
    public boolean updateByAuthor(long id, String authorUserId, String title, String body, String tags,
                                  String summary, String keywords) {
        String now = now();
        return jdbc.update(
                "UPDATE curated_submission SET title = ?, body = ?, tags = ?, summary = ?, keywords = ?, " +
                "status = ?, " +
                "reviewer_user_id = NULL, review_note = NULL, reviewed_at = NULL, updated_at = ? " +
                "WHERE id = ? AND author_user_id = ? AND status IN (?, ?)",
                title, body, tags, summary, keywords, STATUS_PENDING, now,
                id, authorUserId, STATUS_PENDING, STATUS_APPROVED) > 0;
    }

    /**
     * Bodies that still lay claim to a 지식 제안 본문 이미지 — drives {@code CuratedImageStore}'s
     * "is this file still referenced?" check. Rejected/withdrawn rows are excluded: their images
     * are precisely what the cleanup is releasing. The {@code LIKE} is a cheap pre-filter; the
     * caller re-scans each body with the real path pattern.
     */
    public List<String> liveBodiesWithImages() {
        return jdbc.queryForList(
                "SELECT body FROM curated_submission WHERE status IN (?, ?) " +
                "AND body LIKE '%images/submissions/%'",
                String.class, STATUS_PENDING, STATUS_APPROVED);
    }

    /** Anti-flood guard — see {@code CuratedSubmissionService.MAX_PENDING_PER_USER}. */
    public int countPendingByAuthor(String authorUserId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM curated_submission WHERE author_user_id = ? AND status = ?",
                Integer.class, authorUserId, STATUS_PENDING);
        return n != null ? n : 0;
    }

    private static String now() {
        return DbTimestamp.now();
    }

    /**
     * @param curatedQaId    first chunk's curated row id — the admin edit panel's entry point.
     *                       Prefer the counts below for status; this is a pointer, not the whole set.
     * @param sourceTurnId   originating chat turn for a 좋아요 출신 제안, null for a hand-written one
     * @param sourceThreadId that turn's conversation — only meaningful together with the turn id
     * @param curatedTotal   curated rows created for this submission, 0 until approved — the
     *                       전부/전무 unit, <b>not</b> the chunk count
     * @param curatedChunks  vectors those rows hold. Equal to {@code curatedTotal} for a
     *                       hand-written proposal (pre-split, one vector per row) but not for a
     *                       좋아요 출신 one, which is one row split at embed time (§10.11 함정 ①)
     * @param curatedActive  how many rows are still contributing to search
     * @param curatedFailed  how many active ones are stuck in {@code embed_status='failed'}
     */
    public record Submission(long id, String authorUserId, String title, String body,
                             String status, String reviewerUserId, String reviewNote,
                             Long curatedQaId, String createdAt, String updatedAt,
                             String reviewedAt, String authorReadAt, String tags,
                             Long sourceTurnId, String sourceThreadId,
                             String summary, String keywords,
                             int curatedTotal, int curatedChunks,
                             int curatedActive, int curatedFailed, String docVersions) {

        /** 적용 버전(V22) 이전의 모양 — 모든 버전에 쓰는 제안. 테스트 편의용. */
        public Submission(long id, String authorUserId, String title, String body,
                          String status, String reviewerUserId, String reviewNote,
                          Long curatedQaId, String createdAt, String updatedAt,
                          String reviewedAt, String authorReadAt, String tags,
                          Long sourceTurnId, String sourceThreadId,
                          String summary, String keywords,
                          int curatedTotal, int curatedChunks,
                          int curatedActive, int curatedFailed) {
            this(id, authorUserId, title, body, status, reviewerUserId, reviewNote, curatedQaId, createdAt, updatedAt,
                    reviewedAt, authorReadAt, tags, sourceTurnId, sourceThreadId, summary, keywords,
                    curatedTotal, curatedChunks, curatedActive, curatedFailed, null);
        }

        /** 이 제안을 쓰는 문서 버전 — 비었으면 모든 버전. */
        public java.util.List<String> docVersionList() {
            return com.example.ragagent.model.DocumentVersion.parseScope(docVersions);
        }

        /**
         * The status to show. Everything is the stored value except an approved submission whose
         * curated rows are no longer active — an admin removed it from the curated panel afterwards,
         * which the author should see as 회수됨 rather than as a still-live 등록 완료.
         *
         * <p><b>전부/전무</b>: an approved submission is 등록 완료 while <em>any</em> of its chunks is
         * still active, and 회수됨 once none are. There is deliberately no "N개 중 M개" partial state
         * — {@code CuratedQaService.forceRemove} takes down every chunk of a submission together, so
         * a partial set can only arise from direct DB surgery, and reporting a half-registered
         * proposal to its author would be more confusing than useful.
         */
        public String displayStatus() {
            if (STATUS_APPROVED.equals(status) && curatedTotal > 0 && curatedActive == 0) {
                return STATUS_REVOKED;
            }
            return status;
        }

        /** Approved and indexed, but at least one chunk's embedding failed — needs a retry. */
        public boolean embedFailed() {
            return STATUS_APPROVED.equals(displayStatus()) && curatedFailed > 0;
        }

        /** How many search vectors this submission became (0 until approved). */
        public int chunkCount() {
            return curatedChunks;
        }

        public boolean isPending()  { return STATUS_PENDING.equals(status); }

        /**
         * §10.11 — came from a 좋아요 on a chat answer rather than the write form. Drives the
         * admin review screen's mode label + conversation link, and the pending-cap exemption
         * (a 좋아요 is one button press with nowhere to show a "20건 초과" form error).
         */
        public boolean fromChatTurn() { return sourceTurnId != null; }

        /** Short one-line preview for list views. */
        public String bodyPreview() {
            if (body == null) return "";
            String flat = body.replaceAll("\\s+", " ").trim();
            return flat.length() <= 120 ? flat : flat.substring(0, 120) + "…";
        }
    }
}
