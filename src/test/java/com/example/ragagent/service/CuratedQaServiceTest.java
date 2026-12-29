package com.example.ragagent.service;

import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.ThreadMeta;
import com.example.ragagent.repository.CuratedQaRepository;
import com.example.ragagent.repository.MemoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * QA — CuratedQaService (§10.10 in PLAN.md)
 *
 * Covers:
 *  - onLike: turn 없음 → 임베딩/저장 없이 종료
 *  - onLike: 스냅샷을 동기적으로 upsert(호출 즉시, 백그라운드 대기 없이 검증 가능)
 *  - onLike → 디바운스 이후에도 LIKE 유지 → 임베딩 호출(version="curated", 저장 텍스트엔 참고 섹션 유지·
 *    SEARCH_TEXT 오버라이드엔 참고 섹션 제외)
 *  - onLike → 디바운스 중 좋아요 취소 → 임베딩 API 호출 자체를 생략(비용 절감 체크포인트)
 *  - onLike → 임베딩 호출 자체는 성공했지만 그 사이 좋아요가 취소됨 → 보정 삭제(커밋 후 체크포인트)
 *  - onUnlike: 활성 엔트리 존재 → 비활성화 + 벡터 삭제
 *  - onUnlike: 엔트리 없음 / 이미 비활성 → no-op
 *  - onThreadDeleted(§6.25): 대화의 활성 엔트리 전부를 id 기준으로 비활성화 + 벡터 삭제 1회 배치
 *  - onThreadDeleted: 엔트리 없음 → no-op (벡터 호출 자체가 없다)
 *  - onThreadDeleted: chunkCount>1 행의 벡터 id가 전부 포함된다(-1, -2 …)
 *  - embed 임베딩 실패 fallback: 전체 텍스트 실패 시 상세 섹션만으로 재시도 → 성공하면 markEmbedOk,
 *    둘 다 실패하거나 애초에 상세 섹션이 없으면(Direct 모드 등) markEmbedFailed
 *  - updateAnswer 재임베딩도 동일한 fallback/마킹 로직 공유
 */
class CuratedQaServiceTest {

    private static final String UID = "u1";
    private static final String TID = "t1";
    private static final long TURN_ID = 42L;
    private static final long SUBMISSION_ID = 7L;

    private CuratedQaRepository repository;
    private ThreadMetaService threadMetaService;
    private VectorStoreFacade vectorStore;
    private CuratedQaService service;

    @BeforeEach
    void setUp() {
        repository = mock(CuratedQaRepository.class);
        threadMetaService = mock(ThreadMetaService.class);
        vectorStore = mock(VectorStoreFacade.class);
        service = new CuratedQaService(repository, threadMetaService, vectorStore,
                new com.example.ragagent.ingestion.ChunkSplitter(), splitProps(),
                mock(com.example.ragagent.ingestion.KeywordSearchRepository.class));

        when(threadMetaService.findById(UID, TID)).thenReturn(Optional.of(
                new ThreadMeta(TID, UID, "제목", "v1", "2026-01-01", "2026-01-01", "COST_FIRST", "")));
    }

    /**
     * 좋아요 출신 제안의 승인 — §10.11 이후 {@code curated_qa} 에 무언가를 쓰는 두 경로 중 하나.
     *
     * <p>여기 넘기는 텍스트는 임베딩 결과에 영향을 주지 않는다: 승인은 행을 upsert 한 뒤
     * <b>다시 읽어서</b> 임베딩하므로, 실제로 임베딩되는 것은 {@code repository.findById} 로 세운
     * 행이다. 각 테스트가 검증하려는 본문은 그쪽에 둔다.
     */
    private void approve() {
        service.createFromLikedTurn(SUBMISSION_ID, TURN_ID, UID, TID, "질문", "본문", null, null, null, null);
    }

    private static CuratedQaRepository.CuratedQa curatedQa(long id, String status, String question, String answer) {
        return new CuratedQaRepository.CuratedQa(id, TURN_ID, UID, TID, question, answer, status, "v1",
                "2026-01-01", "2026-01-01", "ok", CuratedQaRepository.ORIGIN_LIKE, null, null, 1, null, null);
    }

    @Test
    @DisplayName("승인 — curated 네임스페이스로 임베딩한다 (저장 텍스트에서 '## 참고'는 빠진다)")
    void approve_embedsIntoCuratedNamespace() {
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(
                curatedQa(1L, "active", "질문", "답변\n\n## 참고\n- [파일.docx | p.1] (섹션)")));

        approve();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, timeout(2000)).add(eq("shared"), eq(CuratedQaService.CURATED_VERSION), docsCaptor.capture());

        Document doc = docsCaptor.getValue().get(0);
        // 벡터 텍스트는 '## 참고'를 제거한 뒤의 내용이다 — 분할이 도입되면서 스트립이 자르기 '전'으로
        // 옮겨졌기 때문(인용 목록이 청크 경계를 넘으면 뒤 조각에서 헤딩이 사라져 스트립을 못 한다).
        // 원문 전체는 curated_qa.answer 에 그대로 남아 채팅 버블·관리자 편집기가 보여준다.
        assertThat(doc.getText()).doesNotContain("## 참고", "파일.docx");
        // 임베딩용 SEARCH_TEXT 오버라이드도 동일하게 참고 섹션이 제외된다(질문은 포함).
        String searchText = String.valueOf(doc.getMetadata().get(MetaKey.SEARCH_TEXT));
        assertThat(searchText).contains("질문").doesNotContain("참고", "파일.docx");
    }

    @Test
    @DisplayName("승인 — 임베딩용 SEARCH_TEXT 는 '## 요약'도 제외한다")
    void approve_embedTextExcludesSummaryToo() {
        String fullAnswer = "## 요약\n핵심 한 줄 요약.\n\n## 상세 설명\n자세한 설명입니다.\n\n## 참고\n- [파일.docx | p.1]";
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", fullAnswer)));

        approve();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, timeout(2000)).add(eq("shared"), eq(CuratedQaService.CURATED_VERSION), docsCaptor.capture());

        Document doc = docsCaptor.getValue().get(0);
        // 벡터 텍스트에서 요약·참고 섹션이 모두 빠진다(위 테스트와 같은 이유 — 스트립이 분할보다 앞선다).
        assertThat(doc.getText()).contains("상세 설명", "자세한 설명입니다.")
                .doesNotContain("## 요약", "핵심 한 줄 요약", "## 참고", "파일.docx");
        // 임베딩용 SEARCH_TEXT 오버라이드도 요약·참고 섹션이 제외된다(질문·상세 설명은 포함).
        String searchText = String.valueOf(doc.getMetadata().get(MetaKey.SEARCH_TEXT));
        assertThat(searchText).contains("질문", "상세 설명", "자세한 설명입니다.")
                .doesNotContain("요약", "핵심 한 줄", "참고", "파일.docx");
    }

    @Test
    @DisplayName("onTurnDeleted — 활성 엔트리가 있으면 비활성화하고 벡터를 삭제한다")
    void onTurnDeleted_activeEntry_deactivatesAndDeletesVector() {
        when(repository.findBySourceTurnId(TURN_ID)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", "답변")));

        service.onTurnDeleted(UID, TID, TURN_ID);

        verify(repository, times(1)).deactivate(TURN_ID);
        verify(vectorStore, timeout(2000)).deleteByDocIds("shared", CuratedQaService.CURATED_VERSION, List.of("curated-1"));
    }

    @Test
    @DisplayName("onTurnDeleted — 엔트리가 없으면 아무것도 하지 않는다")
    void onTurnDeleted_noEntry_isNoOp() {
        when(repository.findBySourceTurnId(TURN_ID)).thenReturn(Optional.empty());

        service.onTurnDeleted(UID, TID, TURN_ID);

        verify(repository, never()).deactivate(anyLong());
        verify(vectorStore, never()).deleteByDocIds(any(), any(), any());
    }

    @Test
    @DisplayName("onTurnDeleted — 이미 비활성 상태면 아무것도 하지 않는다(중복 삭제 방지)")
    void onTurnDeleted_alreadyInactive_isNoOp() {
        when(repository.findBySourceTurnId(TURN_ID)).thenReturn(Optional.of(curatedQa(1L, "inactive", "질문", "답변")));

        service.onTurnDeleted(UID, TID, TURN_ID);

        verify(repository, never()).deactivate(anyLong());
        verify(vectorStore, never()).deleteByDocIds(any(), any(), any());
    }

    // ── §6.25 — 대화 통삭제 시 큐레이션 회수 ──────────────────────────────────

    /** {@link #curatedQa}와 달리 id별로 turn/chunkCount를 달리 줄 수 있는 변형. */
    private static CuratedQaRepository.CuratedQa curatedRow(long id, long turnId, int chunkCount) {
        return new CuratedQaRepository.CuratedQa(id, turnId, UID, TID, "질문" + id, "답변" + id,
                "active", "v1", "2026-01-01", "2026-01-01", "ok",
                CuratedQaRepository.ORIGIN_LIKE, null, null, chunkCount, null, null);
    }

    @Test
    @DisplayName("onThreadDeleted — 대화의 활성 엔트리를 전부 비활성화하고 벡터를 한 번에 삭제한다")
    void onThreadDeleted_activeEntries_deactivatesAllAndDeletesVectorsOnce() {
        when(repository.findActiveByThread(UID, TID))
                .thenReturn(List.of(curatedRow(1L, 11L, 1), curatedRow(2L, 12L, 1)));

        int retracted = service.onThreadDeleted(UID, TID);

        assertThat(retracted).isEqualTo(2);
        // turn 기준이 아니라 id 기준으로 내려야 한다 — deactivate(turnId)는 source_turn_id가
        // NULL인 행에 no-op이고, 새 해제 경로는 전부 deactivateById를 써야 한다는 규약.
        verify(repository).deactivateById(1L);
        verify(repository).deactivateById(2L);
        verify(repository, never()).deactivate(anyLong());
        // 행마다 한 번씩이 아니라 한 번의 배치 호출 — 긴 대화에서 스레드/왕복이 행 수만큼 늘지 않는다.
        verify(vectorStore, timeout(2000).times(1)).deleteByDocIds(
                "shared", CuratedQaService.CURATED_VERSION, List.of("curated-1", "curated-2"));
    }

    @Test
    @DisplayName("onThreadDeleted — 회수할 엔트리가 없으면 벡터 스토어를 건드리지 않는다")
    void onThreadDeleted_noEntries_isNoOp() {
        when(repository.findActiveByThread(UID, TID)).thenReturn(List.of());

        assertThat(service.onThreadDeleted(UID, TID)).isZero();

        verify(repository, never()).deactivateById(anyLong());
        verify(vectorStore, never()).deleteByDocIds(any(), any(), any());
    }

    @Test
    @DisplayName("onThreadDeleted — 여러 청크로 임베딩된 행은 모든 청크 벡터 id가 포함된다")
    void onThreadDeleted_multiChunkRow_deletesEveryChunkVector() {
        when(repository.findActiveByThread(UID, TID))
                .thenReturn(List.of(curatedRow(7L, 11L, 3)));

        service.onThreadDeleted(UID, TID);

        // 첫 청크는 하위호환 형식(curated-7), 이후는 접미사 — springDocId 규약 그대로.
        verify(vectorStore, timeout(2000)).deleteByDocIds("shared", CuratedQaService.CURATED_VERSION,
                List.of("curated-7", "curated-7-1", "curated-7-2"));
    }

    // ── §10.10 step ④ — 편집/관리 ────────────────────────────────────────────

    @Test
    @DisplayName("updateAnswer — 빈 답변은 거부한다")
    void updateAnswer_blankAnswer_returnsFalse() {
        boolean result = service.updateAnswer(1L, "   ");

        assertThat(result).isFalse();
        verify(repository, never()).updateAnswer(anyLong(), any());
    }

    @Test
    @DisplayName("forceRemove — 활성 엔트리를 소유자 상태와 무관하게 비활성화·de-index한다")
    void forceRemove_activeEntry_deactivatesAndDeletesVectorRegardlessOfLikeState() {
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", "답변")),
                Optional.of(curatedQa(1L, "inactive", "질문", "답변")));

        boolean result = service.forceRemove(1L);

        assertThat(result).isTrue();
        // id 기준 — 사용자 제안(수동) 행은 source_turn_id 가 NULL 이라 turn 기준으로는 못 지운다.
        verify(repository, times(1)).deactivateById(1L);
        verify(repository, never()).deactivate(anyLong());
        verify(vectorStore, timeout(2000)).deleteByDocIds("shared", CuratedQaService.CURATED_VERSION, List.of("curated-1"));
    }

    @Test
    @DisplayName("임베딩하는 사이에 내린 항목 — 지우기는 그 임베딩이 끝난 뒤에 온다(지운 뒤에 벡터가 들어가 계속 검색되지 않게)")
    void removalWaitsForARunningEmbedding() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> status = new java.util.concurrent.atomic.AtomicReference<>("active");
        when(repository.findById(1L)).thenAnswer(inv -> Optional.of(curatedQa(1L, status.get(), "질문", "답변")));
        org.mockito.Mockito.doAnswer(inv -> { status.set("inactive"); return null; }).when(repository).deactivateById(1L);
        List<String> order = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.CountDownLatch embedding = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            embedding.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            order.add("add");
            return null;
        }).when(vectorStore).add(any(), any(), any());
        org.mockito.Mockito.doAnswer(inv -> { order.add("delete"); return null; }).when(vectorStore).deleteByDocIds(any(), any(), any());

        Thread embed = Thread.ofVirtual().start(() -> service.reembedRow(1L, "test"));
        assertThat(embedding.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        service.forceRemove(1L);
        Thread.sleep(100);
        release.countDown();
        embed.join();

        verify(vectorStore, timeout(2000)).deleteByDocIds("shared", CuratedQaService.CURATED_VERSION, List.of("curated-1"));
        assertThat(order).containsExactly("add", "delete");
        assertThat(service.reembedRow(1L, "test")).as("내린 항목은 다시 임베딩하지 않는다").isFalse();
    }

    @Test
    @DisplayName("forceRemove — 이미 비활성이거나 존재하지 않으면 false")
    void forceRemove_inactiveOrMissing_returnsFalse() {
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "inactive", "질문", "답변")));
        when(repository.findById(2L)).thenReturn(Optional.empty());

        assertThat(service.forceRemove(1L)).isFalse();
        assertThat(service.forceRemove(2L)).isFalse();
        verify(repository, never()).deactivateById(anyLong());
    }

    @Test
    @DisplayName("listActive / findById — repository로 위임한다")
    void readMethods_delegateToRepository() {
        when(repository.findAllActive(50)).thenReturn(List.of(curatedQa(1L, "active", "질문", "답변")));
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", "답변")));

        assertThat(service.listActive(50)).hasSize(1);
        assertThat(service.findById(1L)).isPresent();
    }

    @Test
    @DisplayName("listActive(offset, limit) — repository의 페이지네이션 오버로드로 위임한다")
    void listActive_paginated_delegatesToRepository() {
        when(repository.findAllActive(20, 20)).thenReturn(List.of(curatedQa(2L, "active", "질문2", "답변2")));

        assertThat(service.listActive(20, 20)).hasSize(1);
    }

    // ── §10.10 embedding-fallback (재시도 + embed_status 마킹) ─────────────────

    private static final String RAG_FORMAT_ANSWER = """
            ## 요약
            핵심 요약입니다.

            ## 상세 설명
            자세한 설명 내용입니다.

            ## 참고
            - [파일.docx | p.1] (섹션)""";

    @Test
    @DisplayName("embed — 전체 텍스트 임베딩이 바로 성공하면 재시도 없이 markEmbedOk")
    void embed_fullTextSucceeds_singleCallAndMarksOk() {
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", RAG_FORMAT_ANSWER)));

        approve();

        verify(vectorStore, timeout(2000).times(1)).add(any(), any(), any());
        verify(repository, timeout(2000)).markEmbedOk(1L);
        verify(repository, never()).markEmbedFailed(anyLong());
    }

    @Test
    @DisplayName("embed — 전체 임베딩 실패 시 상세 섹션만으로 재시도해 성공하면 markEmbedOk")
    void embed_fullTextFails_retriesWithCoreSectionsAndSucceeds() {
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", RAG_FORMAT_ANSWER)));
        doThrow(new RuntimeException("input too long")).doNothing()
                .when(vectorStore).add(any(), any(), any());

        approve();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, timeout(2000).times(2)).add(any(), any(), docsCaptor.capture());
        String fallbackSearchText = String.valueOf(
                docsCaptor.getAllValues().get(1).get(0).getMetadata().get(MetaKey.SEARCH_TEXT));
        assertThat(fallbackSearchText).contains("질문", "상세 설명", "자세한 설명 내용").doesNotContain("요약", "참고");
        verify(repository, timeout(2000)).markEmbedOk(1L);
        verify(repository, never()).markEmbedFailed(anyLong());
    }

    @Test
    @DisplayName("embed — 크기 사다리(2×/1.5×/1×)와 핵심 섹션 재시도까지 모두 실패하면 markEmbedFailed")
    void embed_bothAttemptsFail_marksFailed() {
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", RAG_FORMAT_ANSWER)));
        doThrow(new RuntimeException("input too long")).when(vectorStore).add(any(), any(), any());

        approve();

        // 2× → 1.5× → 1× (3회) + 핵심 섹션 폴백 1회 = 4회
        verify(vectorStore, timeout(2000).times(4)).add(any(), any(), any());
        verify(repository, timeout(2000)).markEmbedFailed(1L);
        verify(repository, never()).markEmbedOk(anyLong());
    }

    @Test
    @DisplayName("embed — '## 상세 설명'이 없으면(Direct 모드 등) 크기 사다리만 돌고 핵심 섹션 재시도는 생략")
    void embed_noCoreSectionFallback_failsWithoutRetry() {
        String directAnswer = "안녕하세요! 무엇을 도와드릴까요?";
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", directAnswer)));
        doThrow(new RuntimeException("input too long")).when(vectorStore).add(any(), any(), any());

        approve();

        // 짧은 답변이라 세 배수 모두 같은 1청크지만 크기 사다리는 그대로 3회 시도하고,
        // 핵심 섹션이 없으므로 그 폴백은 시도조차 하지 않는다.
        verify(vectorStore, timeout(2000).times(3)).add(any(), any(), any());
        verify(repository, timeout(2000)).markEmbedFailed(1L);
    }

    @Test
    @DisplayName("updateAnswer — 재임베딩이 전체+재시도 모두 실패하면 markEmbedFailed (DB 저장 자체는 성공)")
    void updateAnswer_reembedFails_marksFailed() {
        when(repository.findById(1L)).thenReturn(Optional.of(curatedQa(1L, "active", "질문", RAG_FORMAT_ANSWER)));
        doThrow(new RuntimeException("too long")).when(vectorStore).add(any(), any(), any());

        boolean result = service.updateAnswer(1L, "새 답변");

        assertThat(result).isTrue();
        verify(repository, timeout(2000)).markEmbedFailed(1L);
    }

    /** 분할 파이프라인이 실제로 도는 최소 설정 — 기본 배포와 같은 1500/500 비율. */
    private static com.example.ragagent.config.AppProperties splitProps() {
        var p = mock(com.example.ragagent.config.AppProperties.class);
        when(p.chunkSizeSafe()).thenReturn(1500);
        when(p.chunkOverlapSafe()).thenReturn(0);
        when(p.minChunkSizeSafe()).thenReturn(500);
        when(p.chunkSplitGranularSafe()).thenReturn(false);
        when(p.embeddingSafe()).thenReturn(new com.example.ragagent.config.AppProperties.EmbeddingConfig(
                null, null, null, null, null, null, false, 0, null, 1));
        return p;
    }

    @Test
    @DisplayName("배경 임베딩은 시작한 순간부터 끝날 때까지 '도는 작업'이다(런처의 정지 확인)")
    void backgroundEmbeddingIsMarkedAsRunningWork() throws Exception {
        RunningWork work = new RunningWork();
        service.setRunningWork(work);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(repository.upsertActive(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1L);
        when(repository.findById(1L)).thenAnswer(inv -> {
            release.await();
            return Optional.empty();
        });

        approve();
        assertThat(work.describe()).contains("지식 항목 색인 중 (1개)");
        release.countDown();
        for (int i = 0; i < 200 && work.describe().isPresent(); i++) Thread.sleep(10);
        assertThat(work.describe()).isEmpty();
    }
}
