package com.example.ragagent.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * One retrieved chunk as shown in the answer's source list.
 *
 * <p>{@code similarity}/{@code retrievalShare}/{@code axisRanks} are <b>retrieval diagnostics</b>
 * (1단계): they explain why this
 * chunk was retrieved, not how much of the answer came from it. All three are nullable and every
 * consumer must treat {@code null} as "not measured" rather than zero — a chunk that only matched
 * on the BM25/curated axes genuinely has no vector similarity, an answer restored from history or
 * reused from the DB has no fusion state at all, and the expansion-failure fallback path in
 * {@code RetrievalService} skips RRF entirely.
 *
 * <p>The 5-arg constructor exists for exactly those metric-less paths, and the 8-arg one for
 * retrieval time (the answer share is attached later). Jackson always uses the canonical (13-arg)
 * one, so a record persisted before these fields existed deserializes with nulls/false.
 */
public record SourceRef(
        String label,
        String preview,
        @JsonProperty("chunk_id") String chunkId,
        @JsonProperty("doc_id") String docId,
        @JsonProperty("page_or_slide") Object pageOrSlide,
        /** Cosine similarity to the query, {@code 1 - distance}, 0.0~1.0. Null off the vector axes. */
        @JsonProperty("similarity") Double similarity,
        /**
         * This chunk's weighted-RRF score as a fraction of the whole final cut (Σ = 1.0 across the
         * turn's sources). Rank-based, so it is deliberately flat — see {@code axisRanks} for the
         * discriminating detail and {@code similarity} for actual closeness.
         */
        @JsonProperty("retrieval_share") Double retrievalShare,
        /** Pre-formatted per-axis rank, e.g. {@code "vec:2, bm25:5"}. Null when no fusion ran. */
        @JsonProperty("axis_ranks") String axisRanks,
        /**
         * 2단계 — estimated share of the final answer's text attributable to this chunk (0.0~1.0,
         * summing to 1.0 across the chunks that received anything). Unlike the three fields above
         * this is not known at retrieval time; it is filled in after the answer exists. Null means
         * either "not computed for this turn" or "this chunk matched nothing" — see
         * {@code AnswerAttribution}, and note it is an estimate, never a causal measurement.
         */
        @JsonProperty("answer_share") Double answerShare,
        /**
         * 이 출처 청크가 턴이 기록된 뒤 삭제/수정되었는지({@code turn_source_ref.status}).
         * {@code null}/{@code "active"}는 스냅샷 당시와 동일하다는 뜻. 검색 시점에는 정의상 존재할
         * 수 없고, 대화 기록을 다시 열 때만 채워진다 — 그래서 {@code retrieval_metrics} blob에
         * 저장되지 않으며 매번 현재 DB 상태로 새로 계산된다.
         */
        @JsonProperty("stale") String staleStatus,
        /**
         * 이 출처가 검색에는 걸렸지만 <b>컨텍스트 예산 때문에 프롬프트에 실리지 못했는가</b>
         * ({@code AnswerService.fitToBudget()}).
         *
         * <p>출처 목록은 검색된 전부를 보여주므로, 이 표시가 없으면 모델이 읽지 않은 청크가 읽은 것과
         * 똑같이 나열된다. 턴 단위 안내({@code budgetNote})가 "10개 중 6개"라고 개수를 말한다면 이
         * 값은 <b>어느 것인지</b>를 말한다 — 빠진 것이 중요한 문서였는지는 그것을 봐야 판단할 수 있다.
         *
         * <p>{@code answerShare} 가 0/null 인 것과 구별해야 한다: 그쪽은 "모델이 봤지만 답변에 쓰지
         * 않았다"이고 이쪽은 "모델이 보지도 못했다"이다. 앞의 것은 검색이 그럭저럭 맞았다는 뜻이지만
         * 뒤의 것은 <b>답변이 불완전할 수 있다</b>는 뜻이라 성격이 전혀 다르다.
         *
         * <p>{@code boolean} 이라 이 필드가 없던 시절의 blob 은 자연히 {@code false} 로 읽힌다.
         */
        @JsonProperty("prompt_excluded") boolean promptExcluded,
        /**
         * 답변 당시의 자리({@code 2.1.3}, 슬라이드 · 쪽은 {@code p.7}) — <b>지금과 다를 때만</b> 채운다({@link #label} 에는 지금 자리가 있다). 문서가 고쳐져 2.1.3 이 2.1.4 가 되면 과거
         * 답변의 본문이나 그때 받아 둔 문서에는 옛 번호가 남아 있어, 같은 절이라는 것을 알려 준다. {@link #staleStatus} 처럼 대화 기록을 다시 열 때만
         * 계산하고 저장하지 않는다.
         */
        @JsonProperty("position_then") @JsonInclude(JsonInclude.Include.NON_NULL) String positionThen,
        /**
         * 청크 안에서 답변이 쓴 절({@code service.ChunkSections}) — 어림이고, 가리지 못했으면 {@code null} 이다. 있으면 {@link #label} 의 장 번호도 이 절들의
         * 것이다. 원문 보기가 제목으로 그 자리를 찾는다.
         */
        @JsonProperty("sections") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<UsedSection> sections
) {
    public static final String STALE_DELETED = "deleted";
    public static final String STALE_MODIFIED = "modified";

    public SourceRef(String label, String preview, String chunkId, String docId, Object pageOrSlide, Double similarity, Double retrievalShare,
                     String axisRanks, Double answerShare, String staleStatus, boolean promptExcluded) {
        this(label, preview, chunkId, docId, pageOrSlide, similarity, retrievalShare, axisRanks, answerShare, staleStatus, promptExcluded, null, null);
    }

    /** Metric-less sources (DB-reuse, restored history, fallback path). */
    public SourceRef(String label, String preview, String chunkId, String docId, Object pageOrSlide) {
        this(label, preview, chunkId, docId, pageOrSlide, null, null, null, null, null, false);
    }

    /** Retrieval-time construction — the answer share is attached later. */
    public SourceRef(String label, String preview, String chunkId, String docId, Object pageOrSlide,
                     Double similarity, Double retrievalShare, String axisRanks) {
        this(label, preview, chunkId, docId, pageOrSlide, similarity, retrievalShare, axisRanks, null, null, false);
    }

    /** 예산 축소로 프롬프트에서 빠졌다고 표시한 사본. */
    public SourceRef markPromptExcluded() {
        return withPromptExcluded(true);
    }

    /**
     * 표시를 주어진 값으로 맞춘 사본 — 켜기만 하는 {@link #markPromptExcluded} 와 달리 끌 수도 있다. 같은 턴에서 답변이 두 번
     * 이상 만들어지면(검증 실패 재시도·PROGRESSIVE 업그레이드) 마지막 답변의 프롬프트가 표시를 정해야 하는데, 앞 시도에서
     * 빠졌던 출처가 이번에는 실렸을 수 있다.
     */
    public SourceRef withPromptExcluded(boolean excluded) {
        if (excluded == promptExcluded) return this;
        return new SourceRef(label, preview, chunkId, docId, pageOrSlide,
                similarity, retrievalShare, axisRanks, answerShare, staleStatus, excluded, positionThen, sections);
    }

    public SourceRef withPositionThen(String position) {
        return new SourceRef(label, preview, chunkId, docId, pageOrSlide,
                similarity, retrievalShare, axisRanks, answerShare, staleStatus, promptExcluded, position, sections);
    }

    private static final String CHAPTER = " | ch ";

    /** 이름의 장 번호를 답변이 쓴 절들로 바꾼 사본 — {@code 가이드.docx | ch 26.20, 26.21}. 가리지 못했으면 그대로다. */
    public SourceRef withSections(List<UsedSection> used) {
        int at = label == null ? -1 : label.lastIndexOf(CHAPTER);
        if (used == null || used.isEmpty() || at < 0) return this;
        String shown = label.substring(0, at) + CHAPTER + used.stream().map(UsedSection::no).collect(java.util.stream.Collectors.joining(", "));
        return new SourceRef(shown, preview, chunkId, docId, pageOrSlide,
                similarity, retrievalShare, axisRanks, answerShare, staleStatus, promptExcluded, positionThen, List.copyOf(used));
    }

    /** 화면의 {@code data-sections} — 원문 보기가 찾을 제목들, 한 줄에 하나. 없으면 {@code null}. */
    @JsonIgnore
    public String sectionTitles() {
        return sections == null || sections.isEmpty() ? null : sections.stream().map(UsedSection::title).collect(java.util.stream.Collectors.joining("\n"));
    }

    /**
     * 대화 기록에서 이 출처에 "삭제됨/수정됨" 배지를 붙일지, 붙인다면 무슨 문구로.
     *
     * <p><b>수정은 답변에 지분이 있었던 출처에만</b> 표시한다 — topK개가 검색돼도 답변을 실제로
     * 떠받친 건 보통 두세 개이고, 한 글자도 반영되지 않은 청크가 손질됐다는 사실은 이 답변을 다시
     * 읽는 사람에게 아무 의미가 없다. 전부 표시하면 문서를 한 번 손볼 때마다 과거 대화 전체가
     * 배지로 뒤덮여 정작 중요한 경고가 묻힌다.
     *
     * <p><b>삭제는 지분과 무관하게 항상</b> 표시한다 — 근거로 쓰였든 아니든 클릭해도 원문이 없고,
     * 침묵하면 "출처는 있는데 열리지 않는" 상태가 되기 때문이다.
     *
     * @return 배지 문구, 또는 표시하지 않을 때 {@code null}
     */
    public String staleBadge() {
        if (STALE_DELETED.equals(staleStatus)) return "삭제됨";
        if (staleStatus == null || "active".equals(staleStatus)) return null;
        return (answerShare != null && answerShare > 0.0) ? "수정됨" : null;
    }

    /**
     * 출처 목록의 표시 순서 — <b>1순위 응답 참여도, 2순위 유사도</b>, 둘 다 내림차순.
     *
     * <p>검색 순서(RRF 랭킹)가 아니라 이 순서로 보여주는 이유: 답변을 읽는 사람이 "이 문장은
     * 어디서 왔나"를 확인하려고 목록을 여는데, 검색 랭킹 1위가 답변에 한 글자도 기여하지 않은
     * 경우가 흔하기 때문이다. 실제로 답변을 떠받친 청크가 맨 앞에 와야 한다.
     *
     * <p>두 값 모두 nullable이고 {@code null}은 "측정 안 됨"이지 0이 아니지만(§ SourceRef),
     * 정렬에서는 <b>측정된 값이 항상 앞</b>이다 — 숫자를 아는 출처를 모르는 출처 뒤로 보내면
     * 이 정렬이 존재하는 이유가 사라진다. 비교가 완전히 동률이면 원래(검색) 순서를 유지한다
     * ({@link List#sort} 는 안정 정렬).
     */
    public static final Comparator<SourceRef> DISPLAY_ORDER =
            Comparator.<SourceRef, Double>comparing(SourceRef::answerShare,
                            Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(SourceRef::similarity,
                            Comparator.nullsLast(Comparator.reverseOrder()));

    /** {@link #DISPLAY_ORDER} 로 정렬한 새 목록. null/빈 목록은 그대로 돌려준다. */
    public static List<SourceRef> sortedForDisplay(List<SourceRef> sources) {
        if (sources == null || sources.size() < 2) return sources;
        List<SourceRef> out = new ArrayList<>(sources);
        out.sort(DISPLAY_ORDER);
        return List.copyOf(out);
    }
}
