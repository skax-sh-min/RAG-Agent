package com.example.ragagent.repository;

import com.example.ragagent.model.ResponseMode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 질문 재사용 — 추천 후보 조회, 재사용 검증 재료, 그리고 턴마다 출처 청크를 떠 두는 {@code turn_source_ref}.
 *
 * <p>{@code turn_source_ref} 컬럼 중 둘은 코드만 봐서는 이유가 보이지 않는다:
 * <ul>
 *   <li>{@code invalidated_at} — 배지에는 쓰지 않지만 "언제부터 이 답변이 낡았나"는 사후 조사에서 가장 먼저
 *       묻는 값이고, 상태가 바뀌는 순간에만 알 수 있어 그때 남기지 않으면 복구할 수 없다.</li>
 *   <li>{@code hidden_at} 이 {@code status} 와 따로인 이유 — {@code status}(active/deleted/modified)는
 *       "청크가 그 뒤 바뀌었나"라는 사실 관측이고 재사용 검증이 그 값에 의존한다. "현재 대화에서 이 청크 제거"는
 *       표시 취향이라, 같은 컬럼에 섞으면 화면에서 치웠다는 이유만으로 재사용 판정이 달라진다.</li>
 * </ul>
 * 위치 스냅샷({@code filename}/{@code page_or_slide}/{@code chapter_no})과 {@code answer_share} 의 규칙은 그
 * 값을 읽는 {@link #findSourcePreviewRows} 와 {@code QuestionReuseService.validateTurn()} 에 있다.
 */
@Repository
public class QuestionReuseRepository {

    private static final String DELETED_REFERENCE_TEXT = "참조 원문 삭제됨";

    /**
     * 재사용 턴의 답변을 원본에서 가져오는 조인 — 추천 후보와 재사용 조회가 공유한다.
     * <b>사용자 조건 없이</b> id 로만 조인한다: 이유는 {@code SqliteMemoryRepository.REUSE_SOURCE_JOIN}
     * 과 같다(원본이 다른 사용자의 턴인 것이 shared 추천의 정상 경로이고, 예전의
     * {@code src.user_id = t.user_id} 는 그 경우 답변을 "참조 원문 삭제됨" 으로 만들었다). 여기서는
     * 더 나빴다 — 그런 턴이 다시 추천에 올라 재사용되면 {@code /reuse} 가 그 문구를 <em>답변으로</em>
     * 내줬다.
     */
    private static final String REUSE_SOURCE_JOIN =
            "LEFT JOIN conversation_turns src ON src.id = t.reused_from_turn_id ";

    /**
     * 후보 답변이 <b>어떻게 만들어졌는가</b> — 응답 모드·검색 축(Direct 여부)·태그 스코프. 답변
     * 텍스트를 {@code src} 에서 가져오는 것과 같은 이유로 셋도 {@code src} 를 먼저 본다: 후보가
     * 스스로 재사용 턴이면 그 답변을 실제로 만든 행은 원본이고, 세 값이 답변과 다른 행에서 오면
     * "이 답변이 왜 이런 모양인가"를 설명하지 못한다. 원본이 없으면 자기 행이다.
     *
     * <p>재사용 턴이 원본 값을 복사해 저장하기 전에 만들어진 행은 자리표시자({@code 'M'}·0·빈
     * 태그)를 들고 있다 — 이 COALESCE 가 그 행들에도 원본의 값을 되돌려 주므로 백필이 필요 없다.
     */
    private static final String ANSWER_SHAPE_COLUMNS =
            "COALESCE(NULLIF(src.response_mode, ''), t.response_mode) AS response_mode, " +
            "COALESCE(src.direct_mode, t.direct_mode, 0) AS direct_mode, " +
            "COALESCE(src.selected_tags, t.selected_tags, '') AS selected_tags, " +
            "COALESCE(src.exclude_history, t.exclude_history, 0) AS exclude_history";

    /**
     * 답변 뒤에 다듬은 질문(V6, {@code PostAnswerService}). 후보가 스스로 재사용 턴이면 그 행에 없을 수
     * 있어(이 기능 이전에 만들어진 재사용 턴) 원본의 값으로 떨어진다 — 답변을 {@code src} 에서 가져오는
     * 것과 같은 이유다. 추천 매칭은 원문과 이 값을 <b>함께</b> 본다: 다듬은 질문은 지시어를 푼 이름을
     * 담고, 원문은 사용자가 실제로 쓴 표현을 담는다.
     */
    private static final String CLARIFIED_COLUMN =
            "COALESCE(NULLIF(t.clarified_question, ''), NULLIF(src.clarified_question, '')) AS clarified_question";

    private static final String MATCHED_TEXT =
            "lower(t.question || ' ' || COALESCE(NULLIF(t.clarified_question, ''), src.clarified_question, ''))";

    private static final RowMapper<CandidateTurn> CANDIDATE_MAPPER = (rs, n) -> new CandidateTurn(
            rs.getLong("id"),
            rs.getString("user_id"),
            rs.getString("thread_id"),
            rs.getString("question"),
            rs.getString("answer"),
            rs.getString("created_at"),
            rs.getString("response_mode"),
            rs.getInt("direct_mode") != 0,
            rs.getString("selected_tags"),
            rs.getString("clarified_question"),
            rs.getInt("exclude_history") != 0,
            rs.getString("doc_version"));

    /**
     * 재사용 후보에서 제외할 응답 모드를 거르는 WHERE 술어 (§6.24 Step 3-b).
     *
     * <p>예전에는 {@code COALESCE(NULLIF(TRIM(t.response_mode), ''), 'M') <> 'S'} 라는 리터럴이
     * 두 쿼리에 각각 박혀 있었다. 값 비교가 SQL 문자열 안에 있으면 두 가지가 동시에 깨진다 —
     * 모드를 하나 추가할 때 여기를 고쳐야 한다는 사실이 어디에도 드러나지 않고, 운영 코드의
     * 모드 값 비교를 잡아내는 {@code ResponseModeBranchConventionTest} 도 SQL 문자열 안까지는
     * 보지 못한다. 이제 목록을 {@link ResponseMode#allowsReuse()} 에서
     * 만들어 두 쿼리가 공유한다.
     *
     * <p><b>{@code ResponseMode.parse()} 와 판정이 일치해야 한다.</b> 그래서 컬럼을
     * {@code TRIM(UPPER(...))} 로 정규화한 뒤 <b>제외 목록에 대한 NOT IN</b> 으로 거른다 —
     * 허용 목록에 대한 IN 이 아니다. 그래야 {@code parse()} 의 관대함과 같은 방향으로 떨어진다:
     * NULL·공백·옛 {@code 'M'}/{@code 'L'}·알 수 없는 값은 모두 {@code parse()} 에서 N(재사용 가능)
     * 으로 흡수되고, 여기서도 목록에 없으므로 포함된다. 허용 목록 방식이었다면 같은 행들이
     * 조용히 후보에서 빠졌을 것이다.
     *
     * <p>enum 상수 이름만 들어가므로 SQL 인젝션 여지가 없다(따옴표를 담을 수 없는 식별자다).
     */
    private static final String REUSABLE_MODE_PREDICATE = buildReusableModePredicate();

    /**
     * Direct 답변은 추천·재사용 후보가 아니다. 재사용의 유효성 판정({@code QuestionReuseService.validateTurn})은
     * 그 답변이 근거로 삼은 청크가 지금도 같은 내용인지를 대조하는 것인데, Direct 턴은 검색을 돌리지
     * 않아 {@code turn_source_ref} 가 0건이라 대조할 것이 없다 — 판정은 언제나 "출처 청크가 없어
     * 재사용할 수 없습니다" 다.
     *
     * <p>예전에는 {@code (direct_mode = 0 OR feedback = 'LIKE')} 로 <b>좋아요한</b> Direct 턴을 후보에
     * 올렸다 — 문서 근거가 없으니 좋아요를 "누군가 맞다고 본 증거"로 삼자는 뜻이었다. 그런데 그
     * 조건은 후보 목록만 통과시킬 뿐 위 판정을 바꾸지 않아, 사용자에게는 "재사용할 수 있는
     * 답변"으로 떴다가 누르면 경고 토스트와 함께 일반 질의로 떨어지는 헛클릭이었다. 게다가 §10.11
     * 이후 좋아요는 <b>지식 제안 폼을 여는 신호</b>이지 재사용 자격이 아니다 — 근거 없는 답변을
     * 공유 지식으로 만드는 문은 관리자 승인 하나뿐이고, 재사용 경로가 그 옆에 두 번째 문을 내면
     * 안 된다. 그래서 좋아요 여부와 무관하게 뺀다.
     *
     * <p>판정 기준은 {@code t} 가 아니라 <b>답변 텍스트와 같은 행</b>이다({@link #ANSWER_SHAPE_COLUMNS} 와
     * 같은 COALESCE): 후보가 재사용 턴이면 Direct 여부도 원본이 정한다. 원본 값을 복사하기 전에
     * 저장된 재사용 행은 {@code direct_mode=0} 을 들고 있어, {@code t} 만 보면 그 행이 다시 후보에
     * 올라 같은 헛클릭이 된다.
     */
    private static final String NOT_DIRECT_PREDICATE =
            "AND COALESCE(src.direct_mode, t.direct_mode, 0) = 0 ";

    /**
     * 활성 출처가 하나도 없는 턴을 추천 후보에서 미리 뺀다 — <b>추천 쿼리 전용</b>.
     *
     * <p>{@code QuestionReuseService.validateTurn()} 이 보는 사실 가운데 이 테이블에 이미 있는 것은
     * 둘이다: 출처 행이 아예 없다(검색을 돌리지 않은 턴, 기능 이전 턴), 그리고 통지 경로가
     * {@code status} 를 이미 {@code deleted}/{@code modified} 로 찍어 둔 행(문서 삭제·재인덱싱, 청크
     * 삭제·편집). 둘 다 영구적이고 저장된 사실인데, 예전에는 SQL 이 그 행을 후보로 내고 서비스가
     * 키 입력마다 행당 쿼리 둘로 다시 확인해 버렸다. 비용보다 나쁜 것은 <b>창</b>이다 — 후보는
     * {@code LIMIT} 하나로 잘리므로, 실패할 게 정해진 행이 창을 채우면 그 뒤의 유효한 질문은
     * 목록에 오르지 못한다.
     *
     * <p>{@code validateTurn()} 보다 절대 엄격하지 않다: 활성 행이 하나도 없으면 검증 범위가 참여
     * 청크든 NULL 폴백이든 첫 루프에서 반드시 실패한다. 반대는 성립하지 않는다(활성 행 옆에 낡은
     * 참여 행이 있는 턴은 여기를 통과하고 서비스에서 떨어진다) — 해시 대조는 다른 파일
     * ({@code chunk_fts_key}, vectorJdbc)이라 SQL 로 내릴 수 없고, 그쪽 실패는 서비스의 부정 캐시가
     * 맡는다. 레거시 {@code 'inactive'} 행은 {@code = 'active'} 비교라 자동으로 "없음" 쪽이다.
     *
     * <p>{@link #findTurnForReuse} 에는 걸지 않는다 — 그 조회는 행 하나이고 뒤에 {@code validateTurn()}
     * 이 어차피 돌며, 그 판정의 <b>사유</b>("출처 청크가 없어…"/"삭제 또는 재인덱싱되어…")가 폴백
     * 토스트로 사용자에게 나간다. 여기서 먼저 걸러 버리면 그 자리가 "선택한 항목을 찾을 수 없거나
     * 접근 권한이 없습니다" 로 뭉개진다. 현재 대화 항목(이동 대상)도 예외 그대로다.
     */
    private static final String HAS_ACTIVE_SOURCE_PREDICATE =
            "AND EXISTS (SELECT 1 FROM turn_source_ref r WHERE r.turn_id = t.id AND r.status = 'active') ";

    private static String buildReusableModePredicate() {
        String excluded = java.util.Arrays.stream(ResponseMode.values())
                .filter(m -> !m.allowsReuse())
                .map(m -> "'" + m.name() + "'")
                .collect(Collectors.joining(", "));
        if (excluded.isEmpty()) return "1 = 1";
        return "TRIM(UPPER(COALESCE(t.response_mode, ''))) NOT IN (" + excluded + ") ";
    }

    private final JdbcTemplate jdbc;
    private final JdbcTemplate vectorJdbc;

    public QuestionReuseRepository(JdbcTemplate jdbc,
                                   @Qualifier("vectorJdbcTemplate") JdbcTemplate vectorJdbc) {
        this.jdbc = jdbc;
        this.vectorJdbc = vectorJdbc;
    }

    public void saveTurnSourceRefs(long turnId, String userId, String threadId, List<SourceSnapshot> refs) {
        if (refs == null || refs.isEmpty()) return;
        jdbc.batchUpdate(
                "INSERT INTO turn_source_ref (turn_id, user_id, thread_id, chunk_id, doc_id, chunk_hash, status, "
                + "answer_share, filename, page_or_slide, chapter_no) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                refs,
                refs.size(),
                (ps, ref) -> {
                    ps.setLong(1, turnId);
                    ps.setString(2, userId);
                    ps.setString(3, threadId);
                    ps.setString(4, ref.chunkId());
                    ps.setString(5, ref.docId());
                    ps.setString(6, ref.chunkHash());
                    ps.setString(7, "active");
                    if (ref.answerShare() == null) {
                        ps.setNull(8, java.sql.Types.REAL);
                    } else {
                        ps.setDouble(8, ref.answerShare());
                    }
                    // 위치 스냅샷 — 청크가 지워진 뒤에도 "어느 문서 몇 쪽이었나"를 답할 수 있게.
                    ps.setString(9, ref.filename());
                    ps.setString(10, ref.pageOrSlide());
                    ps.setString(11, ref.chapterNo());
                }
        );
    }

    public void cloneTurnSourceRefs(long fromTurnId, long toTurnId, String userId, String threadId) {
        // 위치 셋도 함께 복사한다 — 재사용 턴의 출처 미리보기는 원본 턴을 기준으로 그려지므로
        // 여기서 빠뜨리면 재사용한 답변만 삭제된 청크의 위치를 잃는다.
        jdbc.update("""
                INSERT INTO turn_source_ref (turn_id, user_id, thread_id, chunk_id, doc_id, chunk_hash, status,
                                             answer_share, filename, page_or_slide, chapter_no)
                SELECT ?, ?, ?, chunk_id, doc_id, chunk_hash, status,
                       answer_share, filename, page_or_slide, chapter_no
                FROM turn_source_ref
                WHERE turn_id = ?
                """, toTurnId, userId, threadId, fromTurnId);
    }

    /**
     * 입력 중인 질문에 대한 추천 후보.
     *
     * <p><b>현재 대화({@code threadId})의 턴은 재사용 술어를 타지 않는다.</b> 그 항목의 클릭은
     * 답변 재사용이 아니라 "이 대화에서 이미 물었던 자리로 이동"이라, 싫어요·응답 모드·Direct
     * 제외·활성 출처 유무 같은 <em>재사용</em> 자격 조건과 무관하다 — 같은 대화에 같은 답변을 한 번 더 붙이는
     * 것보다 그 자리를 보여주는 편이 항상 낫고, 그 조건으로 걸러 버리면 "방금 여기서 물었는데
     * 왜 목록에 없지"가 된다. 실제 재사용 조회({@link #findTurnForReuse})는 술어를 그대로 두므로,
     * 클라이언트가 현재 대화의 턴 id 로 재사용을 부르더라도 엄격한 쪽이 이긴다.
     *
     * <p>정렬은 <b>현재 대화 → 내 다른 대화 → 그 외</b>, 그 안에서 최신순이다. 앞 두 키가 필요한
     * 이유는 표시만이 아니다 — 후보는 {@code LIMIT} 창 하나로 잘리므로, 최신순만으로는 공유
     * 코퍼스에서 같은 질문이 많이 오갔을 때 <em>이 대화</em>의 그 질문이 창 밖으로 밀려 이동
     * 대상 자체가 사라진다. {@code threadId} 가 없으면(REST 호출) 첫 키는 아무 행도 고르지 않는다.
     *
     * <p>질문 매칭은 {@code keywords} <b>전부</b>(AND)를 각각 대소문자 무시 부분 일치로 건다 —
     * 키워드는 {@code QuestionKeywords.extract()} 가 뽑고, 아무것도 안 남으면 서비스가 입력 전체를
     * 키워드 하나로 넘긴다(예전의 통째 부분 일치와 같다). {@code %}·{@code _} 는 {@code ESCAPE} 로
     * 문자 그대로 대조한다 — {@code max_tokens} 의 {@code _} 가 한 글자 와일드카드로 풀리면
     * {@code maxxtokens} 도 맞는다.
     *
     * @param keywords 비어 있으면 빈 목록을 돌려준다(아무 행도 맞히지 않는 술어 대신)
     * @param version  이 문서 버전으로 답한 턴만 — 다른 버전의 답변은 지금 버전에서 틀릴 수 있다. 현재 대화의 턴은 예외다(재사용이 아니라 이동)
     */
    public List<CandidateTurn> findSuggestionCandidates(List<String> keywords, String userId,
                                                        String threadId, String version, int limit) {
        if (keywords == null || keywords.isEmpty()) return List.of();
        String resolvedAnswerExpr = "COALESCE(NULLIF(src.answer, ''), NULLIF(t.answer, ''), '" +
                DELETED_REFERENCE_TEXT + "') AS answer";
        String currentThread = threadId == null ? "" : threadId;
        String questionMatch = keywords.stream()
                .map(k -> MATCHED_TEXT + " LIKE lower(?) ESCAPE '\\' ")
                .collect(Collectors.joining("AND "));
        String sql = "SELECT t.id, t.user_id, t.thread_id, t.question, " + resolvedAnswerExpr + ", t.created_at, t.doc_version, " +
            ANSWER_SHAPE_COLUMNS + ", " + CLARIFIED_COLUMN + " " +
            "FROM conversation_turns t " +
            REUSE_SOURCE_JOIN +
            "WHERE " + questionMatch +
            "AND ( (t.thread_id = ? AND t.user_id = ?) " +
            "   OR ( t.doc_version = ? AND (t.feedback IS NULL OR t.feedback <> 'DISLIKE') " +
            "        AND " + REUSABLE_MODE_PREDICATE +
            NOT_DIRECT_PREDICATE +
            HAS_ACTIVE_SOURCE_PREDICATE + ") ) " +
            "ORDER BY CASE WHEN t.thread_id = ? AND t.user_id = ? THEN 0 ELSE 1 END, " +
            "         CASE WHEN t.user_id = ? THEN 0 ELSE 1 END, " +
            "         t.id DESC " +
            "LIMIT ?";

        List<Object> args = new ArrayList<>();
        for (String k : keywords) args.add("%" + escapeLike(k) + "%");
        args.add(currentThread);
        args.add(userId);
        args.add(version);
        args.add(currentThread);
        args.add(userId);
        args.add(userId);
        args.add(Math.max(1, limit));
        return jdbc.query(sql, CANDIDATE_MAPPER, args.toArray());
    }

    /** {@code LIKE ... ESCAPE '\'} 용 — 백슬래시·{@code %}·{@code _} 를 문자 그대로. */
    static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 재사용할 턴 하나 — 추천과 같은 재사용 술어를 그대로 건다(누구의 턴이든; 범위는 언제나 공유). */
    public CandidateTurn findTurnForReuse(long turnId) {
        String resolvedAnswerExpr = "COALESCE(NULLIF(src.answer, ''), NULLIF(t.answer, ''), '" +
                DELETED_REFERENCE_TEXT + "') AS answer";
        String sql = "SELECT t.id, t.user_id, t.thread_id, t.question, " + resolvedAnswerExpr + ", t.created_at, t.doc_version, " +
            ANSWER_SHAPE_COLUMNS + ", " + CLARIFIED_COLUMN + " " +
            "FROM conversation_turns t " +
            REUSE_SOURCE_JOIN +
            "WHERE t.id = ? " +
            "AND (t.feedback IS NULL OR t.feedback <> 'DISLIKE') " +
            "AND " + REUSABLE_MODE_PREDICATE +
            NOT_DIRECT_PREDICATE +
            "LIMIT 1";
        List<CandidateTurn> rows = jdbc.query(sql, CANDIDATE_MAPPER, turnId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<SourceSnapshot> findSourceRefs(long turnId) {
        return jdbc.query(
                "SELECT chunk_id, doc_id, chunk_hash, answer_share FROM turn_source_ref WHERE turn_id = ? AND status = 'active'",
                SNAPSHOT_MAPPER,
                turnId);
    }

    /**
     * Every recorded source for a turn, <b>including</b> ones already marked inactive.
     *
     * <p>{@link #findSourceRefs} can't back reuse validation on its own: invalidating a chunk that
     * never contributed to the answer would silently shrink that list, and an emptied list reads as
     * "출처 없음 → 재사용 불가" — i.e. exactly the block the answer-share scope exists to avoid.
     * Validation therefore reads all rows and decides scope itself.
     */
    public List<SourceSnapshot> findAllSourceRefs(long turnId) {
        return jdbc.query(
                "SELECT chunk_id, doc_id, chunk_hash, answer_share, status FROM turn_source_ref WHERE turn_id = ?",
                (rs, n) -> {
                    double share = rs.getDouble("answer_share");
                    return new SourceSnapshot(
                            rs.getString("chunk_id"),
                            rs.getString("doc_id"),
                            rs.getString("chunk_hash"),
                            rs.wasNull() ? null : share,
                            rs.getString("status"));
                },
                turnId);
    }

    private static final org.springframework.jdbc.core.RowMapper<SourceSnapshot> SNAPSHOT_MAPPER = (rs, n) -> {
        double share = rs.getDouble("answer_share");
        return new SourceSnapshot(
                rs.getString("chunk_id"),
                rs.getString("doc_id"),
                rs.getString("chunk_hash"),
                rs.wasNull() ? null : share,
                "active");
    };

    /**
     * 청크 위치·본문은 {@code chunk_fts_key}(id 로 찾는 유일한 길 — {@code KeywordSearchRepository}
     * 클래스 주석)를 먼저 타고, FTS 행은 그 {@code fts_rowid} 로만 조인한다. 예전의
     * {@code LEFT JOIN chunk_fts f ON f.spring_doc_id = r.chunk_id} 는 대화를 열 때 <b>턴마다</b>
     * 코퍼스 전체를 훑었다.
     *
     * <p>{@code vec_document_chunks} 는 sqlite-vec 배포에만 있다 — Chroma 배포에서 그 테이블을
     * 조인하면 "no such table" 로 대화 열기 자체가 실패하므로, 없을 때는 같은 컬럼 모양의 빈
     * 파생 테이블을 대신 조인한다({@link #vecChunkJoin}).
     */
    public List<SourcePreviewRow> findSourcePreviewRows(long turnId) {
        return vectorJdbc.query(("""
                SELECT r.chunk_id,
                       r.doc_id,
                       r.status,
                  -- 라이브 조인 → 그 다음이 턴 저장 시점의 위치 스냅샷(r.*). 순서가 중요하다:
                  -- 청크가 살아 있는데 재인덱싱으로 페이지가 바뀌었다면 **지금** 위치가 사실이고,
                  -- 스냅샷은 청크가 사라져 조인이 비었을 때만 쓰이는 폴백이다. 구 행은 스냅샷이
                  -- NULL 이라 예전과 똑같이 동작한다(그 경우 파일명은 서비스가 doc_id 에서 꺼낸다 —
                  -- QuestionReuseService.toSourceRef()).
                  COALESCE(NULLIF(TRIM(k.filename), ''), NULLIF(TRIM(json_extract(c.metadata, '$.filename')), ''),
                           NULLIF(TRIM(r.filename), '')) AS filename,
                  COALESCE(NULLIF(TRIM(k.page), ''), NULLIF(TRIM(json_extract(c.metadata, '$.page_or_slide')), ''),
                           NULLIF(TRIM(r.page_or_slide), '')) AS page,
                      COALESCE(
                          NULLIF(NULLIF(NULLIF(TRIM(json_extract(c.metadata, '$.chapter_no')), ''), '0'), '0.0'),
                          NULLIF(NULLIF(NULLIF(TRIM(k.chapter), ''), '0'), '0.0'),
                          NULLIF(NULLIF(NULLIF(TRIM(r.chapter_no), ''), '0'), '0.0')
                      ) AS chapter,
                  -- 답변 당시의 장 번호와 쪽 — 청크가 살아 있어 위의 chapter·page 가 지금 것일 때 둘을 견준다.
                  NULLIF(NULLIF(NULLIF(TRIM(r.chapter_no), ''), '0'), '0.0') AS chapter_then,
                  NULLIF(TRIM(r.page_or_slide), '') AS page_then,
                  r.answer_share AS answer_share,
                  -- c.content (vec_document_chunks, sqlite-vec only) is the untouched stored chunk
                  -- text — the same thing the live/in-session preview shows via Document.getText().
                  -- f.content (chunk_fts) is the derived embedding/FTS search text (§10.1 Contextual
                  -- Retrieval: CHUNK_CONTEXT prefix + normalized/noise-stripped body), populated for
                  -- both vector-store backends but NOT what a user was shown live. Preferring f over
                  -- c (as before) made the reload preview differ from the live one whenever c.content
                  -- existed (sqlite-vec mode); c must win, with f only as the Chroma-mode fallback
                  -- (vec_document_chunks does not exist there).
                  COALESCE(NULLIF(c.content, ''), f.content) AS content,
                  -- 청크의 지금 버전, 청크가 사라졌으면 이 답변을 만든 버전.
                  COALESCE(NULLIF(TRIM(k.version), ''), t.doc_version) AS doc_version
                FROM turn_source_ref r
                                JOIN conversation_turns t ON t.id = r.turn_id AND t.user_id = r.user_id
                LEFT JOIN chunk_fts_key k ON k.spring_doc_id = r.chunk_id
                LEFT JOIN chunk_fts f ON f.rowid = k.fts_rowid
                %s
                -- 무효화된 출처를 status 만으로 걸러내지는 않는다: 답변을 떠받친 청크가 배지가
                -- 아니라 출처 자체로 사라지면(§2번 표시 요구) "원래 없었던 것"처럼 보인다.
                -- 예외가 하나 있다 — **삭제됐고 답변에 한 글자도 기여하지 않은** 청크. 그건
                -- 근거가 아니라 top-k 에 우연히 들어온 검색 잡음이라, 사라져도 감출 근거가 없고
                -- 남으면 읽는 사람에게는 소음이다(지울 수도 없다: 이미 없는 청크다).
                -- COALESCE(..., -1) 이 필요한 이유: answer_share 는 NULL 일 수 있고(참여도 계산이
                -- 실패해 degrade 됐거나 컬럼 추가 이전 턴), SQL 에서 `NULL = 0` 은 FALSE 가 아니라
                -- NULL 이라 그대로 쓰면 NOT(...) 도 NULL 이 되어 **그 행까지 함께 빠진다**.
                -- 가르려는 것은 "측정해서 0" 과 "측정 못 함" 이고, 후자는 남겨야 한다.
                -- hidden_at 은 반대로 언제나 걸러낸다 — 사라지는 것이 사용자가 직접 요청한 결과다.
                WHERE r.turn_id = ? AND r.hidden_at IS NULL
                  AND NOT (r.status = 'deleted' AND COALESCE(r.answer_share, -1) = 0)
                """).formatted(vecChunkJoin("r.chunk_id")),
                (rs, n) -> new SourcePreviewRow(
                        rs.getString("chunk_id"),
                        rs.getString("doc_id"),
                        rs.getString("filename"),
                        rs.getString("page"),
                        rs.getString("chapter"),
                        rs.getString("content"),
                        rs.getString("status"),
                        rs.getString("doc_version"),
                        rs.getString("chapter_then"),
                        rs.getString("page_then"),
                        rs.getDouble("answer_share") > 0),
                turnId);
    }

    /** 그 턴의 답변 — 턴이 없으면 {@code null}. */
    public String findAnswer(long turnId) {
        return vectorJdbc.query("SELECT answer FROM conversation_turns WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, turnId);
    }

    /**
     * 대화 기록의 한 턴에서 출처 청크 하나를 숨긴다 (§ 현재 대화에서 이 청크 제거).
     *
     * <p><b>표시 전용이며 재사용 검증에는 영향이 없다</b> — {@link #findSourceRefs}/
     * {@link #findAllSourceRefs}는 이 컬럼을 보지 않는다. 답변은 그 청크를 근거로 만들어진
     * 사실이 그대로이므로, 사용자가 목록에서 치웠다고 해서 그 답변의 유효성 판정 기준까지
     * 바뀌면 안 된다.
     *
     * <p>소유권은 {@code user_id}/{@code thread_id}까지 WHERE에 넣어 SQL 자체로 강제한다
     * ({@code excludeTurnImageRef}와 같은 방식) — 컨트롤러의 확인과 이중이지만, 이 메서드를
     * 나중에 다른 경로에서 부를 때 조용히 남의 대화를 건드리는 일이 없도록.
     *
     * @return 실제로 숨겨진 행 수 (0 = 없는 청크이거나 이미 숨김)
     */
    public int hideSourceRef(long turnId, String userId, String threadId, String chunkId) {
        if (turnId <= 0 || chunkId == null || chunkId.isBlank()) return 0;
        return jdbc.update(
                "UPDATE turn_source_ref SET hidden_at = datetime('now') " +
                "WHERE turn_id = ? AND user_id = ? AND thread_id = ? AND chunk_id = ? AND hidden_at IS NULL",
                turnId, userId, threadId, chunkId.strip());
    }

    /**
     * Full untruncated stored text for one chunk, keyed by id alone — no {@code turn_source_ref}
     * join, unlike {@link #findSourcePreviewRows}, since the chat "원문 보기" click-to-expand modal
     * only ever has the badge's {@code chunk_id} to go on. Same backend-priority rule as the
     * preview query: {@code vec_document_chunks.content} (raw stored text, sqlite-vec only) wins
     * over {@code chunk_fts.content} (derived embedding/FTS text, populated for both backends) —
     * a plain LEFT JOIN can't express that without a driving row to join from, so this unions the
     * two single-table lookups and keeps the higher-priority match. Returns {@code null} when the
     * chunk no longer exists in either table (deleted/re-indexed since the turn was recorded).
     */
    public String findChunkFullText(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) return null;
        // FTS 행은 chunk_fts_key 의 rowid 로만 찾는다 — spring_doc_id 직접 조회는 전체 스캔이다.
        String ftsArm = """
                SELECT f.content AS content, 1 AS priority
                FROM chunk_fts_key k JOIN chunk_fts f ON f.rowid = k.fts_rowid
                WHERE k.spring_doc_id = ?
                """;
        String sql = hasVecChunkTable()
                ? """
                  SELECT content FROM (
                      SELECT c.content AS content, 0 AS priority
                      FROM vec_document_chunks c WHERE c.spring_doc_id = ?
                      UNION ALL
                  """ + ftsArm + ") ORDER BY priority LIMIT 1"
                : "SELECT content FROM (" + ftsArm + ") LIMIT 1";
        Object[] args = hasVecChunkTable() ? new Object[]{chunkId, chunkId} : new Object[]{chunkId};
        List<String> rows = vectorJdbc.query(sql, (rs, n) -> rs.getString("content"), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * {@code vec_document_chunks} 조인 절 — 테이블이 있으면 실제 조인, 없으면(Chroma 배포) 같은
     * 컬럼 이름을 가진 빈 파생 테이블을 대신 붙여 위쪽 SELECT 의 {@code c.*} 참조가 그대로 컴파일되게
     * 한다({@code json_extract(NULL, ...)} 은 NULL 이다).
     */
    private String vecChunkJoin(String chunkIdColumn) {
        return hasVecChunkTable()
                ? "LEFT JOIN vec_document_chunks c ON c.spring_doc_id = " + chunkIdColumn
                : "LEFT JOIN (SELECT NULL AS spring_doc_id, NULL AS content, NULL AS metadata) c ON 0";
    }

    /** 한 번 있으면 계속 있다(스키마는 기동 시 만들어진다). 없으면 매번 다시 본다 — 생성이
     *  {@code ApplicationReadyEvent} 라 이 빈의 초기화보다 늦을 수 있다. */
    private volatile boolean vecChunkTableSeen;

    private boolean hasVecChunkTable() {
        if (vecChunkTableSeen) return true;
        try {
            Integer n = vectorJdbc.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'vec_document_chunks'",
                    Integer.class);
            if (n != null && n > 0) vecChunkTableSeen = true;
        } catch (Exception ignored) {
            // treated as absent
        }
        return vecChunkTableSeen;
    }

    public Long findReusedFromTurnId(long turnId) {
        List<Long> rows = jdbc.query(
                "SELECT reused_from_turn_id FROM conversation_turns WHERE id = ? LIMIT 1",
                (rs, n) -> {
                    long value = rs.getLong("reused_from_turn_id");
                    return rs.wasNull() ? null : value;
                },
                turnId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean existsTurn(long turnId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM conversation_turns WHERE id = ?",
                Integer.class,
                turnId);
        return count != null && count > 0;
    }

    /**
     * Current chunk-text hash per chunk id. If a chunk is deleted/replaced, it simply won't be present.
     *
     * <p>Reads the hash {@code KeywordSearchRepository.indexChunks()} stored alongside the FTS row
     * ({@code chunk_fts_key.content_hash} = {@code KeywordSearchRepository.contentHash(search text)})
     * instead of re-reading and re-hashing {@code chunk_fts.content} — the same value, but a PK
     * lookup rather than a full FTS scan on every turn save and every reuse validation.
     */
    public Map<String, String> currentChunkHashes(Set<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) return Map.of();
        List<String> ids = new ArrayList<>(chunkIds);
        String placeholders = ids.stream().map(v -> "?").collect(Collectors.joining(","));
        Map<String, String> out = new HashMap<>();
        vectorJdbc.query(
                "SELECT spring_doc_id, content_hash FROM chunk_fts_key WHERE spring_doc_id IN (" + placeholders + ")",
                rs -> { out.put(rs.getString("spring_doc_id"), rs.getString("content_hash")); },
                ids.toArray());
        return out;
    }

    /** 청크가 지금 들어 있는 버전(큐레이션 청크는 {@code curated}) — 없는 청크는 빠진다. */
    public Map<String, String> currentChunkVersions(Set<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) return Map.of();
        String placeholders = chunkIds.stream().map(v -> "?").collect(Collectors.joining(","));
        Map<String, String> out = new HashMap<>();
        vectorJdbc.query(
                "SELECT spring_doc_id, version FROM chunk_fts_key WHERE spring_doc_id IN (" + placeholders + ")",
                rs -> { out.put(rs.getString("spring_doc_id"), rs.getString("version")); },
                chunkIds.toArray());
        return out;
    }

    /**
     * 재사용 스냅샷의 청크 해시를 옛 값에서 새 값으로 — 내용이 그대로인데 검색 텍스트만 바뀐 경우(그림 링크의 위치 조각) 전용이다.
     * 옛 해시와 같았던 스냅샷만 바꾸므로 이미 낡은 스냅샷은 낡은 채로 남는다.
     */
    public int replaceChunkHash(String chunkId, String oldHash, String newHash) {
        return jdbc.update("UPDATE turn_source_ref SET chunk_hash = ? WHERE chunk_id = ? AND chunk_hash = ?",
                newHash, chunkId, oldHash);
    }

    /** Snapshot helper for current retrieval results when turn is being saved. */
    public Map<String, String> currentChunkHashesByDocs(List<org.springframework.ai.document.Document> docs) {
        if (docs == null || docs.isEmpty()) return Map.of();
        Set<String> ids = docs.stream().map(org.springframework.ai.document.Document::getId)
                .filter(v -> v != null && !v.isBlank()).collect(Collectors.toSet());
        return currentChunkHashes(ids);
    }

    /**
     * 스냅샷 이후 청크가 바뀌었음을 표시한다.
     *
     * <p>예전 이름은 {@code markSourceRefsInactiveByChunkIds} 였다 — 그 시절에는 이 컬럼에
     * 실제로 {@code 'inactive'} 를 썼기 때문이다. 지금 쓰는 값은 {@code deleted}/{@code modified}
     * 둘뿐이라 이름이 값과 어긋나 있었고, 코드에 없는 상태가 있는 것처럼 읽혔다. 레거시
     * {@code 'inactive'} 행을 읽는 코드는 남아 있지 않다(상태 판정은 모두 {@code = 'active'}
     * 비교라, 옛 값은 자동으로 "무효화됨" 쪽으로 떨어진다).
     *
     * @param status {@code SourceRef.STALE_DELETED} 또는 {@code STALE_MODIFIED} — 재사용 차단에는
     *        둘 다 똑같이 작용하지만 대화 기록의 배지 규칙이 다르다(삭제는 항상, 수정은 응답 지분이
     *        있는 출처만). 이미 무효화된 행은 건드리지 않는다: 수정된 뒤 삭제되면 최종 상태는
     *        삭제여야 하므로 {@code deleted}만 덮어쓰기를 허용한다.
     */
    public void markSourceRefsStaleByChunkIds(List<String> chunkIds, String status) {
        if (chunkIds == null || chunkIds.isEmpty()) return;
        String placeholders = chunkIds.stream().map(v -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(status);
        args.addAll(chunkIds);
        String guard = "deleted".equals(status) ? "" : " AND status = 'active'";
        jdbc.update("UPDATE turn_source_ref SET status = ?, invalidated_at = datetime('now') " +
                    "WHERE chunk_id IN (" + placeholders + ")" + guard,
                args.toArray());
    }


    /**
     * 되돌린 문서의 청크 — 그때의 글이 다시 있으면 그 글을 근거로 한 답변도 다시 유효하다. 답변이 읽은 글(해시)과 지금 글이 같은 행만 살린다.
     */
    public void reviveSourceRefs(List<String> chunkIds) {
        jdbc.batchUpdate("UPDATE turn_source_ref SET status = 'active', invalidated_at = NULL WHERE chunk_id = ? AND status <> 'active' "
                + "AND chunk_hash = (SELECT content_hash FROM chunk_fts_key WHERE spring_doc_id = ?)", chunkIds.stream().map(id -> new Object[] {id, id}).toList());
    }

    /**
     * @param answerShare 이 청크가 답변에서 차지한 글자수 비율(§2단계 응답 참여도). {@code null}은
     *        "측정 안 됨"이지 0이 아니다 — 컬럼 추가 이전에 기록된 행, 그리고 귀속 계산이
     *        {@code Method.NONE}으로 끝난 턴이 여기에 해당한다.
     * @param status 스냅샷 시점 이후 이 청크가 삭제/변경 처리되었는지. {@code findSourceRefs}가
     *        돌려주는 행은 정의상 항상 {@code active}다.
     */
    /**
     * 한 턴이 참조한 출처 1건.
     *
     * <p>뒤의 <b>위치 셋</b>({@code filename}/{@code pageOrSlide}/{@code chapterNo})은 <b>쓰기 전용</b>
     * 이다 — 턴을 저장할 때 청크 메타데이터에서 그대로 떠 두고, 청크가 지워진 뒤 대화를 다시 열면
     * 라이브 조인이 비어 오므로 그 자리를 메운다. 재사용 판정({@code validateTurn})은 위치를 보지
     * 않으므로 읽기 매퍼는 채우지 않고 {@code null}로 둔다. {@code SourceRef}가 컴포넌트마다
     * "측정 안 됨"을 {@code null}로 표현하고 부분 생성자를 두는 것과 같은 규약이다.
     */
    public record SourceSnapshot(String chunkId, String docId, String chunkHash,
                                 Double answerShare, String status,
                                 String filename, String pageOrSlide, String chapterNo) {

        /** 하위 호환 — 응답 참여도를 모르는 호출부(테스트, 구 경로)용. */
        public SourceSnapshot(String chunkId, String docId, String chunkHash) {
            this(chunkId, docId, chunkHash, null, "active", null, null, null);
        }

        /** 위치를 모르거나 쓸 일이 없는 호출부용 — 읽기 매퍼(검증 경로)와 기존 테스트가 쓴다. */
        public SourceSnapshot(String chunkId, String docId, String chunkHash,
                              Double answerShare, String status) {
            this(chunkId, docId, chunkHash, answerShare, status, null, null, null);
        }

        /** 답변에 실제로 지분이 있었던 출처인가. */
        public boolean contributed() {
            return answerShare != null && answerShare > 0.0;
        }

        /** 스냅샷 이후 청크가 삭제·수정됐는가({@code status != 'active'}). "active 가 아니다" 로
         *  판정하므로 레거시 {@code 'inactive'} 행도 그대로 무효로 읽힌다. */
        public boolean stale() {
            return status != null && !"active".equals(status);
        }
    }

    public record SourcePreviewRow(String chunkId, String docId, String filename,
                                   String pageOrSlide, String chapterNo, String content,
                                   String status, String docVersion, String chapterThen, String pageThen,
                                   boolean contributed) {

        /** 답변 당시의 자리를 모르는 행 — 테스트 편의용. */
        public SourcePreviewRow(String chunkId, String docId, String filename, String pageOrSlide, String chapterNo, String content,
                                String status, String docVersion) {
            this(chunkId, docId, filename, pageOrSlide, chapterNo, content, status, docVersion, null, null, false);
        }

        public SourcePreviewRow(String chunkId, String docId, String filename,
                                String pageOrSlide, String chapterNo, String content) {
            this(chunkId, docId, filename, pageOrSlide, chapterNo, content, "active");
        }

        /** 버전을 모르는 행 — 테스트 편의용. */
        public SourcePreviewRow(String chunkId, String docId, String filename,
                                String pageOrSlide, String chapterNo, String content, String status) {
            this(chunkId, docId, filename, pageOrSlide, chapterNo, content, status, null);
        }
    }

    /**
     * 추천·재사용 후보 한 건. {@code responseMode}·{@code directMode}·{@code selectedTags}·{@code excludeHistory}(§6.31)는
     * 그 답변이 만들어진 모양이다({@link #ANSWER_SHAPE_COLUMNS}) — 재사용 턴을 저장할 때 원본에서
     * 그대로 복사해, 재사용한 답변의 두 글자 표기·이력 렌더·좋아요 프리필의 태그 스코프가 원본과
     * 같아지게 한다.
     */
    public record CandidateTurn(long turnId, String userId, String threadId,
                                String question, String answer, String createdAt,
                                String responseMode, boolean directMode, String selectedTags,
                                String clarifiedQuestion, boolean excludeHistory, String docVersion) {
        /** 문서 버전(V22) 이전의 모양 — 버전을 모르는 후보. 테스트 편의용. */
        public CandidateTurn(long turnId, String userId, String threadId,
                             String question, String answer, String createdAt,
                             String responseMode, boolean directMode, String selectedTags,
                             String clarifiedQuestion, boolean excludeHistory) {
            this(turnId, userId, threadId, question, answer, createdAt, responseMode, directMode, selectedTags,
                    clarifiedQuestion, excludeHistory, null);
        }

        /** §6.31 이전의 모양 — 이력 제외 없음. */
        public CandidateTurn(long turnId, String userId, String threadId,
                             String question, String answer, String createdAt,
                             String responseMode, boolean directMode, String selectedTags,
                             String clarifiedQuestion) {
            this(turnId, userId, threadId, question, answer, createdAt, responseMode, directMode, selectedTags,
                    clarifiedQuestion, false);
        }

        /** 답변 모양을 모르는 후보 — 옛 행과 같은 기본값(모드 미상 → N, RAG, 태그 없음). 테스트 편의용. */
        public CandidateTurn(long turnId, String userId, String threadId,
                             String question, String answer, String createdAt) {
            this(turnId, userId, threadId, question, answer, createdAt, null, false, "", null);
        }

        /** 다듬은 질문이 없는 후보(V6 이전의 행) — 테스트 편의용. */
        public CandidateTurn(long turnId, String userId, String threadId,
                             String question, String answer, String createdAt,
                             String responseMode, boolean directMode, String selectedTags) {
            this(turnId, userId, threadId, question, answer, createdAt, responseMode, directMode, selectedTags, null);
        }

        /** 추천 목록에 보이고 재사용 때 새 턴의 질문이 되는 문장 — 다듬은 질문이 있으면 그것, 없으면 원문. */
        public String displayQuestion() {
            return clarifiedQuestion != null && !clarifiedQuestion.isBlank() ? clarifiedQuestion : question;
        }
    }

    /** 다듬은 질문 백필 대상 한 건 — 다듬기에 필요한 것만(이전 질문은 다듬는 쪽이 그 턴 시점으로 다시 읽는다). */
}
