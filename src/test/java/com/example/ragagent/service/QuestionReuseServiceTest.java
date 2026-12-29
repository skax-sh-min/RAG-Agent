package com.example.ragagent.service;

import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.repository.QuestionReuseRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QuestionReuseServiceTest {

    @Test
    @DisplayName("지시어만 있는 질문은 추천 제외 대상이다")
    void directiveOnlyQuestion_excluded() {
        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("이거 어떻게 해?"))
                .isTrue();
        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("그거 알려줘"))
                .isTrue();
    }

    @Test
    @DisplayName("지시어가 있어도 구체 신호가 있으면 제외하지 않는다")
    void directiveWithConcreteSignal_notExcluded() {
        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("이거 오류코드 404는 뭐야?"))
                .isFalse();
        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("그거 application.properties 설정값 알려줘"))
                .isFalse();
    }

    @Test
    @DisplayName("지시어 없는 일반 질문은 추천 대상이다")
    void normalQuestion_notExcluded() {
        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("Spring Boot에서 sqlite 연결 방법"))
                .isFalse();
    }

    @Test
    @DisplayName("응답 참여도가 없는 청크가 바뀌어도 재사용은 막히지 않는다")
    void validateTurn_ignoresNonContributingChunks() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        // c1만 답변에 지분이 있었고, c2는 검색만 되고 한 글자도 안 쓰였다.
        when(repo.findAllSourceRefs(7L)).thenReturn(List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1", 0.31, "active"),
                new QuestionReuseRepository.SourceSnapshot("c2", "d1", "h2", 0.0, "inactive")));
        // c2는 이미 수정되어 해시가 바뀌었지만 검증 대상이 아니다.
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "h1"));

        assertThat(service.validateTurn(7L, "latest").reusable()).isTrue();
    }

    @Test
    @DisplayName("근거 청크가 지금 그 버전에 없으면 재사용하지 않는다 — 문서를 옮겼거나 큐레이션의 적용 버전을 바꾼 경우")
    void validateTurn_blocksWhenEvidenceLeftTheVersion() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        com.example.ragagent.repository.CuratedQaRepository curated = mock(com.example.ragagent.repository.CuratedQaRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        service.setCuratedRepository(curated);
        when(repo.findAllSourceRefs(7L)).thenReturn(List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1"),
                new QuestionReuseRepository.SourceSnapshot("curated-3", "curated:3", "h3")));
        when(repo.currentChunkHashes(java.util.Set.of("c1", "curated-3"))).thenReturn(java.util.Map.of("c1", "h1", "curated-3", "h3"));
        when(repo.currentChunkVersions(java.util.Set.of("c1", "curated-3")))
                .thenReturn(java.util.Map.of("c1", "9.0", "curated-3", "curated"));

        assertThat(service.validateTurn(7L, "9.0").reusable()).isTrue();     // 적용 버전이 없는 큐레이션 = 모든 버전
        assertThat(service.validateTurn(7L, "10.0").reusable()).isFalse();

        when(curated.scopesOf(java.util.Set.of(3L))).thenReturn(java.util.Map.of(3L, "10.0"));
        assertThat(service.validateTurn(7L, "9.0").reusable()).isFalse();
    }

    @Test
    @DisplayName("누를 때 다른 버전의 턴이면 재사용하지 않는다 — 목록을 본 뒤 버전이 달라졌을 수 있다")
    void reuseLookup_rejectsAnotherVersion() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        when(repo.findTurnForReuse(5L)).thenReturn(new QuestionReuseRepository.CandidateTurn(
                5L, "u2", "t2", "sqlite 연결 설정 방법", "a", "2026-09-19 10:00:00", "N", false, "", null, false, "9.0"));

        QuestionReuseService.ReuseLookup out = service.reuseLookup(5L, "10.0");

        assertThat(out.reusable()).isFalse();
        assertThat(out.reason()).contains("다른 버전");
        assertThat(out.question()).isEqualTo("sqlite 연결 설정 방법");   // 일반 질의로 이어진다
    }

    @Test
    @DisplayName("응답 참여도가 있는 청크가 바뀌면 재사용이 막힌다")
    void validateTurn_blocksWhenContributingChunkChanged() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findAllSourceRefs(8L)).thenReturn(List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1", 0.31, "active"),
                new QuestionReuseRepository.SourceSnapshot("c2", "d1", "h2", 0.0, "active")));
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "CHANGED"));

        assertThat(service.validateTurn(8L, "latest").reusable()).isFalse();
    }

    @Test
    @DisplayName("응답 참여도가 기록되지 않은 구 데이터는 예전처럼 전체 출처를 검증한다")
    void validateTurn_legacyRowsFallBackToAllSources() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findAllSourceRefs(9L)).thenReturn(List.of(
                new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1"),
                new QuestionReuseRepository.SourceSnapshot("c2", "d1", "h2")));
        when(repo.currentChunkHashes(java.util.Set.of("c1", "c2")))
                .thenReturn(java.util.Map.of("c1", "h1", "c2", "CHANGED"));

        assertThat(service.validateTurn(9L, "latest").reusable()).isFalse();
    }

    @Test
    @DisplayName("추천 목록은 질문 텍스트 중복을 제거한다")
    void suggest_deduplicatesQuestions() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(
                        new QuestionReuseRepository.CandidateTurn(12L, "u1", "t1", "Spring Boot 설정 방법", "a1", "2026-08-05 10:00:00"),
                        new QuestionReuseRepository.CandidateTurn(11L, "u1", "t2", "spring   boot   설정 방법", "a2", "2026-08-05 09:00:00"),
                        new QuestionReuseRepository.CandidateTurn(10L, "u1", "t3", "다른 질문", "a3", "2026-08-05 08:00:00")
                ));
        when(repo.findSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("u1", null, "latest", "spring", 10);

        assertThat(suggestions).hasSize(2);
        assertThat(suggestions.get(0).question()).isEqualTo("Spring Boot 설정 방법");
        assertThat(suggestions.get(1).question()).isEqualTo("다른 질문");
        // 화면이 보는 사람의 시간대로 날짜를 내도록 UTC 순간으로 싣는다(created_at 은 시간대 표시 없는 UTC 문자열)
        assertThat(suggestions.get(0).askedAt()).isEqualTo("2026-08-05T10:00:00Z");
    }

    @Test
    @DisplayName("추천 목록에는 100자를 초과하는 질문이 포함되지 않는다")
    void suggest_excludesQuestionsOver100Chars() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        String longQuestion = "Spring Boot에서 보안 설정을 운영 환경에서 단계별로 점검하는 상세 절차를 알려주세요 — "
                + "특히 인증서 갱신, 비밀값 교체, 감사 로그 보존 기간까지 운영자가 매달 확인해야 할 항목을 빠짐없이 정리해 주세요";
        assertThat(longQuestion.length()).isGreaterThan(QuestionReuseService.MAX_SUGGESTION_QUESTION_LENGTH);

        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(
                        new QuestionReuseRepository.CandidateTurn(20L, "u1", "t1", longQuestion, "a1", "2026-08-05 10:00:00"),
                        new QuestionReuseRepository.CandidateTurn(19L, "u1", "t2", "로그인 오류 401 원인", "a2", "2026-08-05 09:00:00")
                ));
        when(repo.findSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("u1", null, "latest", "로그인", 10);

        assertThat(suggestions).hasSize(1);
        assertThat(suggestions.get(0).question()).isEqualTo("로그인 오류 401 원인");
    }

    /** 다듬은 질문은 지시어를 풀어 길어지는 것이 정상이라 상한을 50자에서 100자로 올렸다 — 그 사이가 이제 뜬다. */
    @Test
    @DisplayName("50자를 넘어도 100자 이내면 추천에 뜬다")
    void suggest_admitsQuestionsBetween51And100Chars() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        String question = "Spring Boot에서 보안 설정을 운영 환경에서 단계별로 점검하는 상세 절차와 확인 항목을 알려주세요";
        assertThat(question.length()).isBetween(51, 100);
        stubReusable(repo, 21L);
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(new QuestionReuseRepository.CandidateTurn(
                        21L, "u1", "t1", question, "a1", "2026-08-05 10:00:00")));

        assertThat(service.suggest("u1", null, "latest", "보안 설정", 10))
                .extracting(QuestionReuseService.Suggestion::question).containsExactly(question);
    }

    /**
     * 추천 목록이 보여주는 문장은 다듬은 질문이다 — 지시어뿐이라 원문으로는 빠지던 질문도 다듬은 질문으로는
     * 뜬다(이 기능을 만든 이유). 같은지 판정·길이 판정도 그 문장 기준이다.
     */
    @Test
    @DisplayName("추천은 다듬은 질문을 보여주고, 지시어뿐이라 빠지던 원문도 다듬은 질문으로 뜬다")
    void suggest_showsTheClarifiedQuestion() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        stubReusable(repo, 22L);
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(new QuestionReuseRepository.CandidateTurn(
                        22L, "u1", "t1", "그거 왜 안 돼?", "a1", "2026-08-05 10:00:00",
                        "N", false, "", "MCI 연동 타임아웃 오류는 왜 발생하나요?")));

        assertThat(QuestionReuseService.isDirectiveOnlyQuestion("그거 왜 안 돼?"))
                .as("원문만으로는 지시어뿐이라 추천에서 빠지던 질문").isTrue();
        assertThat(service.suggest("u1", null, "latest", "타임아웃", 10))
                .extracting(QuestionReuseService.Suggestion::question)
                .containsExactly("MCI 연동 타임아웃 오류는 왜 발생하나요?");
    }

    /** 화면은 입력창 내용을 GET ?q= 로 보낸다 — 긴 붙여넣기는 앞부분만 검색에 쓴다(요청 줄 8KB 한도와 같은 이유). */
    @Test
    @DisplayName("추천 검색은 입력의 앞부분(SUGGEST_MAX_QUERY_CHARS)만 쓴다")
    void suggest_usesOnlyTheHeadOfALongInput() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt())).thenReturn(List.of());

        String longInput = "?".repeat(17_500);   // 내용어가 없어 입력 전체가 키워드 하나로 간다
        service.suggest("u1", null, "latest", longInput, 10);

        org.mockito.ArgumentCaptor<List<String>> keywords = org.mockito.ArgumentCaptor.captor();
        org.mockito.Mockito.verify(repo).findSuggestionCandidates(keywords.capture(), anyString(), any(), any(), anyInt());
        assertThat(keywords.getValue()).allSatisfy(k ->
                assertThat(k.length()).isLessThanOrEqualTo(QuestionReuseService.SUGGEST_MAX_QUERY_CHARS));
    }

    /** 재사용된 새 턴의 질문은 다듬은 질문이다 — 원문 "그거 …"는 다른 대화에서 지시 대상이 없다. */
    @Test
    @DisplayName("재사용 조회는 다듬은 질문을 새 턴의 질문으로 돌려준다")
    void reuseLookup_returnsTheClarifiedQuestion() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        stubReusable(repo, 23L);
        when(repo.findTurnForReuse(23L)).thenReturn(new QuestionReuseRepository.CandidateTurn(
                23L, "u1", "t1", "그거 어떻게 설정해?", "답변", "2026-08-05 10:00:00",
                "N", false, "", "MCI 연동 타임아웃은 어떻게 설정하나요?"));

        QuestionReuseService.ReuseLookup lookup = service.reuseLookup(23L, "latest");

        assertThat(lookup.reusable()).isTrue();
        assertThat(lookup.question()).isEqualTo("MCI 연동 타임아웃은 어떻게 설정하나요?");
    }

    private static void stubReusable(QuestionReuseRepository repo, long turnId) {
        when(repo.findSourceRefs(turnId))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(turnId))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "h1"));
    }

    @Test
    @DisplayName("shared 추천은 db-reuse turn도 포함한다")
    void suggest_sharedIncludesDbReuseTurns() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(
                        new QuestionReuseRepository.CandidateTurn(30L, "u1", "t1", "캐시 설정 방법", "원본 답변", "2026-08-06 10:00:00")
                ));
        when(repo.findSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("admin", null, "latest", "캐시", 8);

        assertThat(suggestions).hasSize(1);
        assertThat(suggestions.get(0).question()).isEqualTo("캐시 설정 방법");
    }

    @Test
    @DisplayName("재사용 조회는 source turn 답변을 그대로 사용한다")
    void reuseLookup_usesResolvedAnswerFromRepository() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findTurnForReuse(55L))
                .thenReturn(new QuestionReuseRepository.CandidateTurn(
                        55L, "u1", "t9", "배포 절차", "원본 turn 답변", "2026-08-06 10:00:00"));
        when(repo.findSourceRefs(55L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(55L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        QuestionReuseService.ReuseLookup lookup =
                service.reuseLookup(55L, "latest");

        assertThat(lookup.reusable()).isTrue();
        assertThat(lookup.answer()).isEqualTo("원본 turn 답변");
    }

    /**
     * 재사용 판정은 답변 텍스트만이 아니라 그 답변이 만들어진 모양(응답 모드·Direct 여부·태그
     * 스코프)도 원본에서 그대로 실어야 한다 — 컨트롤러가 새 턴을 저장할 때 복사하는 값이라,
     * 여기서 떨어지면 저장은 조용히 자리표시자로 돌아간다. (리포지토리는 Direct 턴을 후보로
     * 내지 않으므로 directMode=true 는 실제로는 오지 않는 값이다 — 여기서는 전달 여부만 본다.)
     */
    @Test
    @DisplayName("재사용 조회는 원본 답변의 모양(모드·Direct·태그)을 함께 싣는다")
    void reuseLookup_carriesTheSourceTurnsAnswerShape() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findTurnForReuse(56L))
                .thenReturn(new QuestionReuseRepository.CandidateTurn(
                        56L, "u1", "t9", "VPN 접속 방법", "답변", "2026-08-06 10:00:00",
                        "N", true, "policy,billing"));
        when(repo.findSourceRefs(56L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findAllSourceRefs(56L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        QuestionReuseService.ReuseLookup lookup =
                service.reuseLookup(56L, "latest");

        assertThat(lookup.reusable()).isTrue();
        assertThat(lookup.responseMode()).isEqualTo("N");
        assertThat(lookup.directMode()).isTrue();
        assertThat(lookup.selectedTags()).isEqualTo("policy,billing");

        // 재사용 불가 결과는 모양을 모른다 — 컨트롤러가 그 값을 저장할 일도 없다.
        assertThat(QuestionReuseService.ReuseLookup.notReusable("x", "q").selectedTags()).isEmpty();
    }

        @Test
        @DisplayName("이전 대화 출처 라벨은 챕터/페이지 규칙을 동일하게 따른다")
        void sourceRefsForTurn_formatsLabelWithChapterRule() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                        when(repo.findReusedFromTurnId(7L)).thenReturn(null);
                when(repo.findSourcePreviewRows(7L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "d1", "manual.docx", "12", "1.2", "docx chunk"),
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c2", "d2", "slides.pptx", "3", "0", "pptx chunk")
                ));

                var refs = service.sourceRefsForTurn(7L);

                assertThat(refs).hasSize(2);
                assertThat(refs.get(0).label()).isEqualTo("manual.docx | ch 1.2");
                assertThat(refs.get(1).label()).isEqualTo("slides.pptx | p.3");
        }

        @Test
        @DisplayName("출처 라벨 변환은 chapter가 null이어도 예외 없이 동작한다")
        void sourceRefsForTurn_handlesNullChapterSafely() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                        when(repo.findReusedFromTurnId(8L)).thenReturn(null);
                when(repo.findSourcePreviewRows(8L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "d1", "manual.docx", "12", null, "docx chunk")
                ));

                var refs = service.sourceRefsForTurn(8L);

                assertThat(refs).hasSize(1);
                assertThat(refs.get(0).label()).isEqualTo("manual.docx");
        }

        @Test
        @DisplayName("삭제된 청크(스냅샷 없는 구 턴): 파일명은 docId 에서 꺼내고 페이지 자리는 비운다")
        void sourceRefsForTurn_deletedChunk_recoversFilenameAndDropsThePagePlaceholder() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                when(repo.findReusedFromTurnId(9L)).thenReturn(null);
                // 청크가 지워지면 chunk_fts_key/vec_document_chunks 조인이 비고, 위치 스냅샷 이전에 저장된
                // 턴이면 스냅샷도 없어 파일명·페이지가 null 로 온다.
                when(repo.findSourcePreviewRows(9L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "설계문서.pdf_ab12cd34", null, null, null, "", "deleted")));

                var refs = service.sourceRefsForTurn(9L);

                assertThat(refs).hasSize(1);
                // 예전에는 "설계문서.pdf_ab12cd34 | p.?" 였다 — 해시가 붙은 docId 와, 더는 존재하지 않는
                // 페이지를 가리키는 물음표.
                assertThat(refs.get(0).label()).isEqualTo("설계문서.pdf");
                assertThat(refs.get(0).staleBadge()).isEqualTo("삭제됨");
        }

        @Test
        @DisplayName("docId 에 파일명 부분이 없으면 docId 그대로, 'p.?' 는 붙지 않는다")
        void sourceRefsForTurn_docIdWithoutFilenamePart_fallsBackToDocIdWithoutPagePlaceholder() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                when(repo.findReusedFromTurnId(10L)).thenReturn(null);
                when(repo.findSourcePreviewRows(10L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "d1", null, null, null, "", "deleted")));

                var refs = service.sourceRefsForTurn(10L);

                assertThat(refs.get(0).label()).isEqualTo("d1");
        }

        @Test
        @DisplayName("청크가 지워진 턴도 doc_registry 는 표시 이름 한 번만 읽는다 (턴마다 도는 경로, pool=1)")
        void sourceRefsForTurn_deletedChunk_readsTheRegistryOnlyForDisplayNames() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                DocRegistry registry = mock(DocRegistry.class);
                QuestionReuseService service = new QuestionReuseService(repo, registry);

                when(repo.findReusedFromTurnId(11L)).thenReturn(null);
                when(repo.findSourcePreviewRows(11L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "manual.docx_0badc0de", null, null, null, "", "deleted"),
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c2", "manual.docx_0badc0de", "manual.docx", "12", "1.2", "chunk")));

                service.sourceRefsForTurn(11L);

                org.mockito.Mockito.verify(registry).findDisplayNames(anyList());
                org.mockito.Mockito.verifyNoMoreInteractions(registry);
        }

        @Test
        @DisplayName("db-reuse turn의 출처 미리보기는 원본 turn 기준으로 조회한다")
        void sourceRefsForTurn_dbReuseUsesOriginalTurn() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                when(repo.findReusedFromTurnId(90L)).thenReturn(12L);
                when(repo.findSourcePreviewRows(12L)).thenReturn(List.of(
                                new QuestionReuseRepository.SourcePreviewRow(
                                                "c1", "d1", "manual.docx", "12", "1.2", "docx chunk")
                ));

                var refs = service.sourceRefsForTurn(90L);

                assertThat(refs).hasSize(1);
                assertThat(refs.get(0).label()).isEqualTo("manual.docx | ch 1.2");
        }

        @Test
        @DisplayName("db-reuse 원본 turn이 삭제되면 안내 문구를 표시한다")
        void sourceRefsForTurn_deletedOriginalShowsFallbackMessage() {
                QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
                QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

                when(repo.findReusedFromTurnId(91L)).thenReturn(13L);
                when(repo.findSourcePreviewRows(13L)).thenReturn(List.of());
                when(repo.existsTurn(13L)).thenReturn(false);

                var refs = service.sourceRefsForTurn(91L);

                assertThat(refs).hasSize(1);
                assertThat(refs.get(0).label()).isEqualTo("참조 원문 삭제됨");
                assertThat(refs.get(0).preview()).contains("원본 대화가 삭제되어 출처 미리보기를 표시할 수 없습니다");
        }

    @Test
    @DisplayName("origin — 현재 대화 / 내 대화 / 다른 사용자로 갈린다")
    void originOf_distinguishesThreadMineOthers() {
        var mine    = new QuestionReuseRepository.CandidateTurn(1L, "u1", "t-other", "q", "a", "2026-09-19");
        var here    = new QuestionReuseRepository.CandidateTurn(2L, "u1", "t-here",  "q", "a", "2026-09-19");
        var someone = new QuestionReuseRepository.CandidateTurn(3L, "u2", "t-x",     "q", "a", "2026-09-19");

        assertThat(QuestionReuseService.originOf(here,    "u1", "t-here")).isEqualTo(QuestionReuseService.Origin.THREAD);
        assertThat(QuestionReuseService.originOf(mine,    "u1", "t-here")).isEqualTo(QuestionReuseService.Origin.MINE);
        assertThat(QuestionReuseService.originOf(someone, "u1", "t-here")).isEqualTo(QuestionReuseService.Origin.OTHERS);
        // 대화 id 없이 부르면(REST) 현재 대화는 없다 — 같은 대화의 턴도 "내 대화"다.
        assertThat(QuestionReuseService.originOf(here,    "u1", null)).isEqualTo(QuestionReuseService.Origin.MINE);
        assertThat(QuestionReuseService.originOf(here,    "u1", " ")).isEqualTo(QuestionReuseService.Origin.MINE);
    }

    @Test
    @DisplayName("origin — 공유 게스트 id 로는 내 것/남의 것을 가를 수 없어 '다른 대화'로 접힌다 (현재 대화는 여전히 가려낸다)")
    void originOf_sharedGuestCannotTellMineFromOthers() {
        String shared = com.example.ragagent.security.GuestIdentityResolver.SHARED_ID;
        var here      = new QuestionReuseRepository.CandidateTurn(1L, shared, "t-here",  "q", "a", "2026-09-19");
        var elsewhere = new QuestionReuseRepository.CandidateTurn(2L, shared, "t-other", "q", "a", "2026-09-19");

        assertThat(QuestionReuseService.originOf(here,      shared, "t-here")).isEqualTo(QuestionReuseService.Origin.THREAD);
        // 같은 id 라고 "내 대화"로 표시하면 남이 물은 질문까지 전부 내 것으로 뜬다.
        assertThat(QuestionReuseService.originOf(elsewhere, shared, "t-here")).isEqualTo(QuestionReuseService.Origin.ELSEWHERE);
    }

    @Test
    @DisplayName("현재 대화의 항목은 재사용 검증을 거치지 않고, 나머지는 여전히 거친다")
    void suggest_currentThreadItemsSkipReuseValidation() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(
                        // 현재 대화 — 출처 행이 하나도 없다(Direct 턴). 재사용이라면 탈락할 자리.
                        new QuestionReuseRepository.CandidateTurn(40L, "u1", "t-here",  "포트 설정 방법", "a1", "2026-09-19 10:00:00"),
                        // 다른 대화 — 마찬가지로 출처가 없으므로 재사용 검증에서 탈락해야 한다.
                        new QuestionReuseRepository.CandidateTurn(39L, "u1", "t-other", "포트 변경 방법", "a2", "2026-09-19 09:00:00")
                ));
        when(repo.findAllSourceRefs(anyLong())).thenReturn(List.of());

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("u1", "t-here", "latest", "포트", 10);

        assertThat(suggestions).hasSize(1);
        assertThat(suggestions.get(0).turnId()).isEqualTo(40L);
        assertThat(suggestions.get(0).origin()).isEqualTo(QuestionReuseService.Origin.THREAD);
        // 현재 대화 항목에 대해서는 출처 조회 자체가 없다 — 검증을 건너뛴다는 뜻.
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.never()).findAllSourceRefs(40L);
        org.mockito.Mockito.verify(repo).findAllSourceRefs(39L);
    }

    @Test
    @DisplayName("같은 질문이 현재 대화와 다른 대화에 다 있으면 이동 항목(현재 대화)이 남는다")
    void suggest_dedupKeepsTheCurrentThreadItem() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        // 리포지토리는 현재 대화를 먼저 준다(ORDER BY) — 서비스의 중복 제거는 그 순서를 믿는다.
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(
                        new QuestionReuseRepository.CandidateTurn(50L, "u1", "t-here",  "캐시 설정 방법", "a1", "2026-09-19 09:00:00"),
                        new QuestionReuseRepository.CandidateTurn(51L, "u2", "t-x",     "캐시  설정 방법", "a2", "2026-09-19 10:00:00")
                ));
        when(repo.findAllSourceRefs(anyLong()))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "h1"));

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("u1", "t-here", "latest", "캐시", 10);

        assertThat(suggestions).hasSize(1);
        assertThat(suggestions.get(0).turnId()).isEqualTo(50L);
        assertThat(suggestions.get(0).origin()).isEqualTo(QuestionReuseService.Origin.THREAD);
    }

    // ── 부정 캐시 — 검증에 떨어진 턴은 TTL 동안 다시 확인하지 않는다 ─────────────────────────

    /** 다른 대화의 후보 하나: 출처 c1 이 스냅샷 h1 에서 바뀌었다(통지 없이 — 해시 대조에서만 드러나는 실패). */
    private static QuestionReuseRepository stubChangedChunkCandidate(long turnId) {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(new QuestionReuseRepository.CandidateTurn(
                        turnId, "u2", "t-other", "sqlite 연결 설정 방법", "a1", "2026-09-19 10:00:00")));
        when(repo.findAllSourceRefs(turnId))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1")))
                .thenReturn(java.util.Map.of("c1", "CHANGED"));
        return repo;
    }

    @Test
    @DisplayName("검증에 떨어진 후보는 다음 추천에서 검증 없이 건너뛴다 — 키 입력마다 같은 행을 다시 확인하지 않는다")
    void suggest_rememberedFailure_isSkippedWithoutRevalidation() {
        QuestionReuseRepository repo = stubChangedChunkCandidate(60L);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));

        assertThat(service.suggest("u1", "t-here", "latest", "sqlite", 10)).isEmpty();
        assertThat(service.isRecentlyInvalid(60L)).isTrue();

        // 두 번째·세 번째 입력 — 결과는 같고, 출처 조회는 처음 한 번뿐이다.
        assertThat(service.suggest("u1", "t-here", "latest", "sqlite 연", 10)).isEmpty();
        assertThat(service.suggest("u1", "t-here", "latest", "sqlite 연결", 10)).isEmpty();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1)).findAllSourceRefs(60L);
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1)).currentChunkHashes(java.util.Set.of("c1"));
    }

    /**
     * 영구 표시가 아니라 TTL 인 이유 — "부재"는 되돌아올 수 있다(큐레이션 청크 id 는 결정적이라
     * 비활성화 → 재승인이면 같은 해시가 돌아온다). TTL 이 지나면 다시 확인하고, 되살아났으면 다시 뜬다.
     */
    @Test
    @DisplayName("부정 캐시는 TTL 뒤 만료된다 — 청크가 되돌아왔으면 그 뒤 추천에 다시 오른다")
    void suggest_negativeCacheExpires_andARestoredChunkComesBack() {
        java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong();
        QuestionReuseRepository repo = stubChangedChunkCandidate(61L);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class), nanos::get);

        assertThat(service.suggest("u1", "t-here", "latest", "sqlite", 10)).isEmpty();

        // 청크가 원래 내용으로 돌아왔다 — TTL 안에서는 캐시가 그걸 아직 모른다.
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "h1"));
        nanos.addAndGet(QuestionReuseService.INVALID_TURN_TTL.minusSeconds(1).toNanos());
        assertThat(service.suggest("u1", "t-here", "latest", "sqlite", 10)).isEmpty();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1)).findAllSourceRefs(61L);

        // TTL 을 넘기면 다시 확인한다 — 이제 통과하므로 추천에 오른다.
        nanos.addAndGet(java.time.Duration.ofSeconds(2).toNanos());
        List<QuestionReuseService.Suggestion> back =
                service.suggest("u1", "t-here", "latest", "sqlite", 10);
        assertThat(back).extracting(QuestionReuseService.Suggestion::turnId).containsExactly(61L);
        assertThat(service.isRecentlyInvalid(61L)).isFalse();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(2)).findAllSourceRefs(61L);
    }

    @Test
    @DisplayName("재사용 조회는 캐시를 읽지 않고 늘 새로 판정한다 — 실패는 캐시를 채우고 성공은 지운다")
    void reuseLookup_neverReadsTheCache_fillsOnFailure_clearsOnSuccess() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        when(repo.findTurnForReuse(62L)).thenReturn(new QuestionReuseRepository.CandidateTurn(
                62L, "u2", "t-other", "sqlite 연결 설정 방법", "a1", "2026-09-19 10:00:00"));
        when(repo.findAllSourceRefs(62L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.findSourceRefs(62L))
                .thenReturn(List.of(new QuestionReuseRepository.SourceSnapshot("c1", "d1", "h1")));
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "CHANGED"));

        // 클릭 → 실패: 사유는 그대로 전달되고 캐시에 남는다.
        QuestionReuseService.ReuseLookup failed = service.reuseLookup(62L, "latest");
        assertThat(failed.reusable()).isFalse();
        assertThat(failed.reason()).contains("청크 내용이 변경");
        assertThat(service.isRecentlyInvalid(62L)).isTrue();

        // 청크가 되돌아온 직후의 클릭 — 캐시가 아니라 저장소를 본다(최종 관문). 성공은 캐시를 지운다.
        when(repo.currentChunkHashes(java.util.Set.of("c1"))).thenReturn(java.util.Map.of("c1", "h1"));
        QuestionReuseService.ReuseLookup ok = service.reuseLookup(62L, "latest");
        assertThat(ok.reusable()).isTrue();
        assertThat(service.isRecentlyInvalid(62L)).isFalse();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(2)).findAllSourceRefs(62L);
    }

    @Test
    @DisplayName("현재 대화의 항목은 캐시에 있어도 뜬다 — 검증을 안 하므로 캐시도 보지 않는다")
    void suggest_currentThreadItems_ignoreTheNegativeCache() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        QuestionReuseRepository.CandidateTurn here = new QuestionReuseRepository.CandidateTurn(
                63L, "u1", "t-here", "sqlite 연결 설정 방법", "a1", "2026-09-19 10:00:00");
        when(repo.findTurnForReuse(63L)).thenReturn(here);
        when(repo.findAllSourceRefs(63L)).thenReturn(List.of());   // 출처 없음 → 재사용 불가
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(here));

        assertThat(service.reuseLookup(63L, "latest").reusable()).isFalse();
        assertThat(service.isRecentlyInvalid(63L)).isTrue();

        List<QuestionReuseService.Suggestion> suggestions =
                service.suggest("u1", "t-here", "latest", "sqlite", 10);
        assertThat(suggestions).extracting(QuestionReuseService.Suggestion::turnId).containsExactly(63L);
        assertThat(suggestions.get(0).origin()).isEqualTo(QuestionReuseService.Origin.THREAD);
    }

    // ── 키워드 매칭 — 입력 문장이 아니라 내용어로 후보를 찾는다 ───────────────────────────────

    @Test
    @DisplayName("추천은 입력 문장에서 뽑은 내용어를 리포지토리에 넘긴다 — 의문·기능어·조사·어미는 빠진다")
    void suggest_passesExtractedKeywordsToTheRepository() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of());

        service.suggest("u1", null, "latest", "sqlite 연결은 어떻게 설정하나요?", 10);

        org.mockito.Mockito.verify(repo).findSuggestionCandidates(
                org.mockito.ArgumentMatchers.eq(List.of("sqlite", "연결", "설정")),
                anyString(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("내용어가 하나도 안 남으면 입력 전체를 키워드 하나로 — 예전의 통째 부분 일치")
    void suggest_fallsBackToTheWholeInputWhenNoKeywordSurvives() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        when(repo.findSuggestionCandidates(anyList(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of());

        service.suggest("u1", null, "latest", "이거 왜 안 돼요", 10);

        org.mockito.Mockito.verify(repo).findSuggestionCandidates(
                org.mockito.ArgumentMatchers.eq(List.of("이거 왜 안 돼요")),
                anyString(), any(), any(), anyInt());
    }
}
