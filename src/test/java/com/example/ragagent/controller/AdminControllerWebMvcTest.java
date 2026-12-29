package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.model.VectorStoreAdminView;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.security.CurrentUser;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.AdminService.CollectionsResult;
import com.example.ragagent.service.CuratedQaService;
import com.example.ragagent.service.CuratedSubmissionService;
import com.example.ragagent.service.RetrievalMetricsService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

/**
 * QA — {@code GET /admin}이 두 백엔드(chroma·sqlite-vec)에서 모델 속성을 채우고
 * {@code admin.html}을 회귀 없이 렌더하는지 검증한다. 서비스 단위(AdminServiceTest)가
 * 못 잡는 컨트롤러 배선 + Thymeleaf 백엔드 조건부 렌더 회귀를 보호한다.
 */
@WebMvcTest(value = AdminController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class,
        com.example.ragagent.service.RunningWork.class})
@ResourceLock("global-state")
class AdminControllerWebMvcTest {

    private static final AppUserDetails ADMIN =
            new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);

    @Autowired MockMvc mvc;

    @Autowired com.example.ragagent.service.RunningWork runningWork;
    @MockitoBean AdminService adminService;
    @MockitoBean RagService ragService;
    @MockitoBean IndexingProgressService progressService;
    @MockitoBean CuratedQaService curatedQaService;
    @MockitoBean CuratedSubmissionService submissionService;
    @MockitoBean RetrievalMetricsService retrievalMetricsService;
    @MockitoBean com.example.ragagent.service.ThreadAdminService threadAdminService;
    @MockitoBean com.example.ragagent.service.CuratedQuestionSuggester questionSuggester;
    @MockitoBean com.example.ragagent.service.ChunkReportService chunkReportService;
    @MockitoBean com.example.ragagent.repository.ChangeJobRepository changeJobs;            // 6d 신고 → 수정안(세터 주입)
    @MockitoBean com.example.ragagent.workflow.KnowledgeEditWorkflow knowledgeEdit;
    @MockitoBean com.example.ragagent.audit.AuditLogger auditLogger;
    @MockitoBean CurrentUser currentUser;             // 승인/거부 시 reviewer id
    @MockitoBean AppProperties props;                 // SecurityConfig 의존
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;  // WebConfig.chatClient 의존

    @BeforeEach
    void setup() throws Exception {
        // 컨트롤러의 ThreadContext 파라미터를 해석하도록 mock resolver 배선
        when(threadContextResolver.supportsParameter(any())).thenReturn(true);
        when(threadContextResolver.resolveArgument(any(), any(), any(), any()))
                .thenReturn(new ThreadContext("t1", "u1", Locale.KOREAN, false));
        when(adminService.listCollections()).thenReturn(new CollectionsResult(List.of(), true));
        when(ragService.listDocuments(anyString())).thenReturn(List.of());
        when(curatedQaService.listActive(anyInt())).thenReturn(List.of());
    }

    @Test
    @DisplayName("GET /admin (chroma): 200 + 모델 속성 + 컬렉션 라벨 렌더")
    void adminPage_chroma() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null,
                        "/data/memory.db"));

        mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(view().name("admin"))
                .andExpect(model().attributeExists("vectorStore", "collections", "chromaAvailable", "documents"))
                .andExpect(content().string(containsString("ChromaDB 컬렉션")))
                .andExpect(content().string(containsString("컬렉션 수")))
                // §6.25 — 대화 목록 카드는 페이지에 있되 펼치기 전에는 조회하지 않는다
                // (아래 doesNotEagerlyLoad… 테스트가 그 지연 로딩을 지킨다)
                .andExpect(content().string(containsString("thread-admin-card")))
                .andExpect(content().string(containsString("대화 목록")));
    }

    @Test
    @DisplayName("GET /admin — 문서 레지스트리에 5/10/20/50 페이지 크기 선택과 이동 컨트롤이 렌더된다")
    void adminPage_registryHasPageSizeControls() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null,
                        "/data/memory.db"));
        when(ragService.listDocuments(anyString())).thenReturn(List.of(
                new com.example.ragagent.model.DocumentInfo(
                        "doc1", "a.md", "latest", 3, "2026-08-31T10:00:00Z", "sha1",
                        List.of(), List.of()),
                new com.example.ragagent.model.DocumentInfo(
                        "doc2", "b.md", "latest", 5, "2026-08-31T09:00:00Z", "sha2",
                        List.of(), List.of())));

        String html = mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 페이징 스크립트가 행을 찾는 앵커 — 이 id 가 빠지면 예외 없이 페이징만 조용히 사라진다.
        org.assertj.core.api.Assertions.assertThat(html).contains("id=\"registry-tbody\"");
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("id=\"registry-page-size\"", "5개씩", "10개씩", "20개씩", "50개씩");
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("id=\"registry-prev\"", "id=\"registry-next\"", "id=\"registry-range\"");
        // 기본 선택은 마크업의 selected 가 아니라 initRegistryPaging() 이 정한다(저장된 값 복원).
        org.assertj.core.api.Assertions.assertThat(html).contains("initRegistryPaging()");
    }

    @Test
    @DisplayName("GET /admin — 문서가 없으면 페이지 크기 컨트롤도 렌더하지 않는다")
    void adminPage_registryControlsAbsentWhenNoDocuments() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null,
                        "/data/memory.db"));
        // setUp() 의 listDocuments = 빈 목록 그대로

        String html = mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(html)
                .contains("인덱싱된 문서가 없습니다")
                .doesNotContain("id=\"registry-page-size\"");
    }

    /** 다른 지연 로딩 패널과 같은 계약 — /admin 로드만으로 전 사용자 대화를 집계하지 않는다. */
    @Test
    @DisplayName("GET /admin — 대화 목록은 펼치기 전까지 조회하지 않는다")
    void adminPage_doesNotEagerlyLoadThreads() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null,
                        "/data/memory.db"));

        mvc.perform(get("/admin").with(user(ADMIN))).andExpect(status().isOk());

        verifyNoInteractions(threadAdminService);
    }

    @Test
    @DisplayName("GET /admin (sqlite-vec): 200 + sqlite 전용 지표(vec_version/버전) 렌더")
    void adminPage_sqliteVec() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("sqlite-vec", true, 5, 42,
                        null, "v0.1.9", 768,
                        "/data/memory.db"));

        mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(view().name("admin"))
                .andExpect(model().attributeExists("vectorStore"))
                .andExpect(content().string(containsString("버전 (sqlite-vec)")))
                .andExpect(content().string(containsString("vec_version")));
    }

    /**
     * DB 파일은 하나다 — 카드가 예전처럼 "운영 DB / 벡터 DB" 두 줄을 그리면 안 된다. 분리 배포에서 그 첫 줄의
     * memory.db 는 아무것도 쌓이지 않는 파일이었고, 카드가 그것을 운영 DB 라고 불렀다.
     */
    @Test
    @DisplayName("GET /admin — DB 파일 카드는 파일 하나(이름 + 경로·내용 팝오버)만 그린다")
    void adminPage_dbFileCardShowsTheOneFile() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("sqlite-vec", true, 5, 42,
                        null, "v0.1.9", 768,
                        "/app/data/memory.db"));

        String html = mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(html)
                .contains("DB 파일", ">memory.db<", "/app/data/memory.db&lt;br&gt;운영 데이터 + 벡터 + 키워드 색인")
                .doesNotContain("운영 DB:", "벡터 DB:", "분리됨");
    }

    // ── 청크 목록 조회 — 페이지당 건수 ────────────────────────────────────────

    @Test
    @DisplayName("GET /admin/chunks — limit 파라미터 생략 시 기본값 20건")
    void chunks_defaultLimitIsTwenty() throws Exception {
        when(adminService.getChunks(anyString(), any(), eq(0), eq(20))).thenReturn(List.of());

        mvc.perform(get("/admin/chunks").with(user(ADMIN)).param("collection", "u_shared_latest"))
                .andExpect(status().isOk());

        verify(adminService).getChunks("u_shared_latest", null, 0, 20);
    }

    @Test
    @DisplayName("GET /admin/chunks — 파일명 칸용 docLabels(doc_id → 레지스트리 표시 이름)를 모델에 싣는다")
    void chunks_exposesRegistryLabels() throws Exception {
        when(adminService.getChunks(anyString(), any(), eq(0), eq(20))).thenReturn(List.of());
        when(ragService.listDocuments(any())).thenReturn(List.of(
                new com.example.ragagent.model.DocumentInfo("a_1", "a.pdf", "설치 가이드", "latest", 3, null, null, List.of(), List.of()),
                new com.example.ragagent.model.DocumentInfo("b_2", "b.pdf", "latest", 1, null, null, List.of(), List.of())));

        mvc.perform(get("/admin/chunks").with(user(ADMIN)).param("collection", "u_shared_latest"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("docLabels", java.util.Map.of("a_1", "설치 가이드", "b_2", "b.pdf")));
    }

    // ── §10.10 step ④ — 큐레이션 Q&A 관리 ────────────────────────────────────

    @Test
    @DisplayName("GET /admin — 큐레이션 패널은 접혀 있고, listActive()는 호출되지 않음 (지연 로딩)")
    void adminPage_doesNotEagerlyLoadCuratedEntries() throws Exception {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null, "/data/memory.db"));

        mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attributeDoesNotExist("curatedEntries"))
                .andExpect(content().string(containsString("펼치면 조회")));

        verifyNoInteractions(curatedQaService);
    }

    @Test
    @DisplayName("GET /admin/curated — curatedEntries 모델 속성과 항목 렌더 (패널 펼침 시 호출되는 지연 로딩 프래그먼트)")
    void curatedPanel_rendersCuratedEntries() throws Exception {
        when(curatedQaService.listActive(anyInt(), anyInt())).thenReturn(List.of(
                new com.example.ragagent.repository.CuratedQaRepository.CuratedQa(
                        1L, 42L, "u1", "t1", "질문입니다", "답변입니다", "active", "latest",
                        "2026-01-01T00:00:00", "2026-01-01T00:00:00", "ok", "like", null, null, 1, null, null)));

        mvc.perform(get("/admin/curated").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attributeExists("curatedEntries"))
                .andExpect(content().string(containsString("질문입니다")));
    }

    // ── 청크 추가 게시판 — 검토 패널 ──────────────────────────────────────────

    @Test
    @DisplayName("GET /admin/submissions — 기본 pending 필터로 조회하고 프래그먼트가 렌더된다")
    void submissionPanel_rendersPendingByDefault() throws Exception {
        when(submissionService.listForAdmin(anyString(), anyInt(), anyInt())).thenReturn(List.of(
                new com.example.ragagent.repository.CuratedSubmissionRepository.Submission(
                        1L, "u1", "제안 제목", "제안 본문", "pending", null, null, null,
                        "2026-01-01", "2026-01-01", null, null, "인프라", null, null, null, null, 0, 0, 0, 0)));

        mvc.perform(get("/admin/submissions").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attributeExists("submissions"))
                .andExpect(content().string(containsString("제안 제목")))
                .andExpect(content().string(containsString("검토 대기")));

        verify(submissionService).listForAdmin("pending", 0, 20);
    }

    @Test
    @DisplayName("GET /admin/submissions/{id}/detail — 좋아요 출신이면 표기와 원 대화를 함께 싣는다")
    void submissionDetail_carriesChatOrigin() throws Exception {
        var row = new com.example.ragagent.repository.CuratedSubmissionRepository.Submission(
                1L, "u1", "제안 제목", "제안 본문", "pending", null, null, null,
                "2026-01-01", "2026-01-01", null, null, "인프라", 42L, "t1", null, null, 0, 0, 0, 0);
        when(submissionService.findById(1L)).thenReturn(Optional.of(row));
        when(submissionService.previewChunkCount(anyString())).thenReturn(1);
        when(submissionService.originOf(row)).thenReturn(Optional.of(
                new CuratedSubmissionService.TurnOrigin("t1", 42L, "DN")));

        // [DN] = 문서를 하나도 읽지 않은 답변. 본문만 봐서는 알 수 없고, 반려 여부를 가르는 정보다.
        mvc.perform(get("/admin/submissions/1/detail").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"modeLabel\":\"DN\",\"sourceThreadId\":\"t1\",\"sourceTurnId\":42}"));
    }

    @Test
    @DisplayName("GET /admin/submissions/{id}/detail — 손으로 쓴 제안에는 출처가 실리지 않는다")
    void submissionDetail_handWritten_hasNoOrigin() throws Exception {
        var row = new com.example.ragagent.repository.CuratedSubmissionRepository.Submission(
                2L, "u1", "제안 제목", "제안 본문", "pending", null, null, null,
                "2026-01-01", "2026-01-01", null, null, null, null, null, null, null, 0, 0, 0, 0);
        when(submissionService.findById(2L)).thenReturn(Optional.of(row));
        when(submissionService.previewChunkCount(anyString())).thenReturn(1);
        when(submissionService.originOf(row)).thenReturn(Optional.empty());

        String json = mvc.perform(get("/admin/submissions/2/detail").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(json).doesNotContain("sourceTurnId").doesNotContain("modeLabel");
    }

    @Test
    @DisplayName("GET /admin/submissions?status=all — 'all'은 필터 없음(null)으로 서비스에 전달된다")
    void submissionPanel_allMapsToNullFilter() throws Exception {
        when(submissionService.listForAdmin(any(), anyInt(), anyInt())).thenReturn(List.of());

        mvc.perform(get("/admin/submissions").param("status", "all").with(user(ADMIN)))
                .andExpect(status().isOk());

        verify(submissionService).listForAdmin(null, 0, 20);
    }

    @Test
    @DisplayName("POST /admin/submissions/{id}/approve — 승인되면 200 + curatedId")
    void approveSubmission_returnsCuratedId() throws Exception {
        when(submissionService.approve(anyLong(), any(), any(), any(), any(), any())).thenReturn(Optional.of(55L));

        mvc.perform(post("/admin/submissions/1/approve").with(csrf()).with(user(ADMIN))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"고친 제목\",\"body\":\"고친 본문\"}"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("55")));

        verify(submissionService).approve(eq(1L), any(), eq("고친 제목"), eq("고친 본문"), any(), any());
    }

    @Test
    @DisplayName("POST /admin/submissions/{id}/approve — 이미 처리된 제안이면 409")
    void approveSubmission_notPending_returns409() throws Exception {
        when(submissionService.approve(anyLong(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        mvc.perform(post("/admin/submissions/1/approve").with(csrf()).with(user(ADMIN))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("POST /admin/submissions/{id}/reject — 사유를 서비스로 전달한다")
    void rejectSubmission_passesReason() throws Exception {
        when(submissionService.reject(anyLong(), any(), anyString())).thenReturn(true);

        mvc.perform(post("/admin/submissions/1/reject").with(csrf()).with(user(ADMIN))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"출처 불명\"}"))
                .andExpect(status().isOk());

        verify(submissionService).reject(eq(1L), any(), eq("출처 불명"));
    }

    @Test
    @DisplayName("GET /admin/submissions/pending-count — 대기 건수를 JSON으로 반환")
    void pendingCount_returnsJson() throws Exception {
        when(submissionService.countPending()).thenReturn(3);

        mvc.perform(get("/admin/submissions/pending-count").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"count\":3}"));
    }

    @Test
    @DisplayName("GET /admin/curated — offset/limit 파라미터 생략 시 기본값 0/20으로 서비스 호출")
    void curatedPanel_defaultsOffsetZeroLimitTwenty() throws Exception {
        when(curatedQaService.listActive(anyInt(), anyInt())).thenReturn(List.of());

        mvc.perform(get("/admin/curated").with(user(ADMIN)))
                .andExpect(status().isOk());

        verify(curatedQaService).listActive(0, 20);
    }

    @Test
    @DisplayName("GET /admin/curated/{id}/detail — 존재하면 200 + question/answer")
    void curatedDetail_found_returnsOk() throws Exception {
        when(curatedQaService.findById(1L)).thenReturn(Optional.of(
                new com.example.ragagent.repository.CuratedQaRepository.CuratedQa(
                        1L, 42L, "u1", "t1", "질문", "답변", "active", "latest",
                        "2026-01-01T00:00:00", "2026-01-01T00:00:00", "ok", "like", null, null, 1, null, null)));

        mvc.perform(get("/admin/curated/1/detail").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"id\":1,\"question\":\"질문\",\"answer\":\"답변\"}"));
    }

    @Test
    @DisplayName("GET /admin/curated/{id}/detail — 없으면 404")
    void curatedDetail_missing_returns404() throws Exception {
        when(curatedQaService.findById(99L)).thenReturn(Optional.empty());

        mvc.perform(get("/admin/curated/99/detail").with(user(ADMIN)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("POST /admin/curated/{id} — 갱신 성공 시 200 (answer 만 보내는 기존 호출 모양)")
    void updateCurated_success_returnsOk() throws Exception {
        when(curatedQaService.updateEntry(anyLong(), any(), anyString(), any(), any())).thenReturn(true);

        mvc.perform(post("/admin/curated/1").with(user(ADMIN)).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"관리자가 수정한 답변\"}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("POST /admin/curated/{id} — 질문과 답변을 함께 보내면 둘 다 서비스로 넘어간다")
    void updateCurated_passesQuestionAndAnswer() throws Exception {
        when(curatedQaService.updateEntry(anyLong(), any(), any(), any(), any())).thenReturn(true);

        mvc.perform(post("/admin/curated/1").with(user(ADMIN)).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"VPN 접속이 안 될 때 확인할 설정은?\",\"answer\":\"본문\"}"))
                .andExpect(status().isOk());

        // 질문과 답변이 같은 검색 텍스트를 이루므로 한 번의 저장이 둘 다 실어야 한다 —
        // 나눠 보내면 같은 항목을 두 번 임베딩하고 그 사이에 반쪽 상태가 남는다.
        verify(curatedQaService).updateEntry(1L, "VPN 접속이 안 될 때 확인할 설정은?", "본문", null, null);
    }

    /**
     * 요약·키워드의 단일 출처가 이 엔드포인트다 — 청크 편집 화면의 같은 이름 칸은 재임베딩마다
     * 이 값으로 다시 쓰이는 사본이라 그쪽에서 고치면 조용히 되돌아간다
     * ({@code AdminService.mergeEditableMeta} 가 서버에서도 막는다).
     */
    @Test
    @DisplayName("POST /admin/curated/{id} — 요약·키워드도 같은 저장으로 넘어간다 (단일 출처)")
    void updateCurated_passesEnrichmentFields() throws Exception {
        when(curatedQaService.updateEntry(anyLong(), any(), any(), any(), any())).thenReturn(true);

        mvc.perform(post("/admin/curated/1").with(user(ADMIN)).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"질문\",\"answer\":\"본문\","
                               + "\"summary\":\"한 줄 요약\",\"keywords\":\"배포, 인프라\"}"))
                .andExpect(status().isOk());

        verify(curatedQaService).updateEntry(1L, "질문", "본문", "한 줄 요약", "배포, 인프라");
    }

    @Test
    @DisplayName("POST /admin/curated/{id} — 존재하지 않으면 404")
    void updateCurated_missing_returns404() throws Exception {
        when(curatedQaService.updateEntry(anyLong(), any(), anyString(), any(), any())).thenReturn(false);

        mvc.perform(post("/admin/curated/99").with(user(ADMIN)).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"x\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("POST /admin/curated/{id}/suggest-question — 제안을 돌려주되 저장하지는 않는다")
    void suggestCuratedQuestion_returnsProposalWithoutSaving() throws Exception {
        when(curatedQaService.findById(1L)).thenReturn(java.util.Optional.of(
                new com.example.ragagent.repository.CuratedQaRepository.CuratedQa(
                        1L, 7L, "u1", "t1", "그거 어떻게 해?", "VPN 프로파일에서 split tunneling 을 끄면 됩니다.",
                        "active", "latest", "2026-01-01", "2026-01-01", "ok", "like", null, null, 1, null, null)));
        when(questionSuggester.suggest(any(), any(), any()))
                .thenReturn(java.util.Optional.of("VPN 접속이 안 될 때 확인할 설정은?"));

        mvc.perform(post("/admin/curated/1/suggest-question").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("VPN 접속이 안 될 때")));

        // 제안은 제안일 뿐이다 — 사람의 검토가 이 축의 유일한 관문이므로 자동 반영하지 않는다.
        verify(curatedQaService, never()).updateEntry(anyLong(), any(), any());
        verify(curatedQaService, never()).updateAnswer(anyLong(), any());
    }

    @Test
    @DisplayName("POST /admin/curated/{id}/suggest-question — 제안할 것이 없으면 204")
    void suggestCuratedQuestion_noProposal_returns204() throws Exception {
        when(curatedQaService.findById(1L)).thenReturn(java.util.Optional.of(
                new com.example.ragagent.repository.CuratedQaRepository.CuratedQa(
                        1L, 7L, "u1", "t1", "이미 충분히 구체적인 질문", "본문",
                        "active", "latest", "2026-01-01", "2026-01-01", "ok", "like", null, null, 1, null, null)));
        when(questionSuggester.suggest(any(), any(), any())).thenReturn(java.util.Optional.empty());

        mvc.perform(post("/admin/curated/1/suggest-question").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("DELETE /admin/curated/{id} — 강제 삭제 성공 시 200, 좋아요 주체와 무관")
    void deleteCurated_success_returnsOk() throws Exception {
        when(curatedQaService.forceRemove(1L)).thenReturn(true);

        mvc.perform(delete("/admin/curated/1").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("DELETE /admin/curated/{id} — 없으면 404")
    void deleteCurated_missing_returns404() throws Exception {
        when(curatedQaService.forceRemove(99L)).thenReturn(false);

        mvc.perform(delete("/admin/curated/99").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    // ── 청크 재인덱싱 (재임베딩 + FTS 재색인) ──────────────────────────────────

    /**
     * 편집 화면이 {@code chunk_context} 를 다시 나누지 않도록 서버가 갈라서 준다. 이 세 필드가
     * 빠지면 화면은 조용히 빈 문자열로 떨어지고 — 편집란이 빈 채로 열려 — 그대로 저장하면
     * 요약이 사라진다. 오류는 어디에도 나지 않는다.
     */
    @Test
    @DisplayName("GET /admin/chunks/{id}/detail — chunk_context 를 위치 표시/요약으로 갈라서 준다")
    void chunkDetail_splitsTheContextForTheEditor() throws Exception {
        when(adminService.getChunk(anyString(), anyString())).thenReturn(
                new AdminService.ChunkRow("c1", "미리보기", "본문", java.util.Map.of(
                        MetaKey.DOC_ID, "doc1",
                        MetaKey.CHUNK_CONTEXT, "manual.md > 3.2 배포\n배포 절차를 설명한다.")));

        mvc.perform(get("/admin/chunks/c1/detail").with(user(ADMIN)).param("collection", "u_shared_latest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contextBreadcrumb").value("manual.md > 3.2 배포"))
                .andExpect(jsonPath("$.contextSummary").value("배포 절차를 설명한다."))
                .andExpect(jsonPath("$.enrichmentEditable").value(true));
    }

    @Test
    @DisplayName("GET /admin/chunks/{id}/detail — 큐레이션 청크는 값 전체가 요약이고 편집 불가로 표시된다")
    void chunkDetail_curatedChunkIsAllSummaryAndLocked() throws Exception {
        when(adminService.getChunk(anyString(), anyString())).thenReturn(
                new AdminService.ChunkRow("curated-7", "미리보기", "본문", java.util.Map.of(
                        MetaKey.DOC_ID, "curated:7",
                        MetaKey.DOC_TYPE, "curated_qa",
                        MetaKey.CHUNK_CONTEXT, "배포는 ArgoCD 가 자동 반영한다.")));

        mvc.perform(get("/admin/chunks/curated-7/detail").with(user(ADMIN)).param("collection", "curated"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contextBreadcrumb").value(""))
                .andExpect(jsonPath("$.contextSummary").value("배포는 ArgoCD 가 자동 반영한다."))
                .andExpect(jsonPath("$.enrichmentEditable").value(false));
    }

    /** 문서 청크 한 줄 — 재인덱싱은 이제 어느 축인지 보고 갈라지므로 조회부터 스텁해야 한다. */
    private static AdminService.ChunkRow documentChunk() {
        return new AdminService.ChunkRow("c1", "본문 미리보기", "본문 전체",
                java.util.Map.of(MetaKey.DOC_ID, "doc-1", MetaKey.FILENAME, "manual.md"));
    }

    /** 큐레이션 청크 한 줄 — {@code doc_id} 가 {@code curated:<id>} 이고 {@code doc_type} 이 표식이다. */
    private static AdminService.ChunkRow curatedChunk() {
        return new AdminService.ChunkRow("curated-7", "제안 미리보기", "제안 본문",
                java.util.Map.of(MetaKey.DOC_ID, "curated:7", MetaKey.DOC_TYPE, "curated_qa",
                        MetaKey.FILENAME, "curated_qa"));
    }

    @Test
    @DisplayName("POST /admin/chunks/{id}/reindex — 본문 없이 호출해도 regenerateKeywords=false로 처리(200)")
    void reindexChunk_noBody_defaultsToKeepKeywords() throws Exception {
        when(adminService.getChunk(anyString(), anyString())).thenReturn(documentChunk());
        when(adminService.reindexChunk(anyString(), anyString(), org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(true);

        mvc.perform(post("/admin/chunks/c1/reindex").with(user(ADMIN)).with(csrf())
                        .param("collection", "u_shared_latest"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("POST /admin/chunks/{id}/reindex — regenerateKeywords=true가 서비스로 그대로 전달됨")
    void reindexChunk_regenerateKeywordsTrue_passedThrough() throws Exception {
        when(adminService.getChunk(anyString(), anyString())).thenReturn(documentChunk());
        when(adminService.reindexChunk(anyString(), anyString(), org.mockito.ArgumentMatchers.eq(true)))
                .thenReturn(true);

        mvc.perform(post("/admin/chunks/c1/reindex").with(user(ADMIN)).with(csrf())
                        .param("collection", "u_shared_latest")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"regenerateKeywords\":true}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("POST /admin/chunks/{id}/reindex — 도는 동안 '도는 작업'으로 적히고(런처의 정지 확인) 실패해도 지워진다")
    void reindexChunk_isMarkedAsRunningWork() throws Exception {
        java.util.List<String> seen = new java.util.ArrayList<>();
        when(adminService.getChunk(anyString(), anyString())).thenReturn(documentChunk());
        when(adminService.reindexChunk(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(inv -> {
            seen.add(runningWork.describe().orElse("-"));
            throw new IllegalStateException("embedding down");
        });

        mvc.perform(post("/admin/chunks/c1/reindex").with(user(ADMIN)).with(csrf()).param("collection", "u_shared_latest"))
                .andExpect(status().isInternalServerError());
        org.assertj.core.api.Assertions.assertThat(seen).containsExactly("청크 재인덱싱 중 (1개)");
        org.assertj.core.api.Assertions.assertThat(runningWork.describe()).isEmpty();
    }

    /**
     * 큐레이션 청크의 재인덱싱은 문서 청크 경로로 가면 안 된다 — 그 경로는
     * {@code chunk_context + 본문}으로 검색 텍스트를 다시 만드는데, 이 축의 검색 텍스트는
     * <b>질문 + 본문</b>이고 질문은 벡터 메타데이터에 없다. 그대로 태우면 그 청크만 조용히
     * 질문을 잃고 질문형 질의와의 매칭이 무너진다.
     */
    @Test
    @DisplayName("POST /admin/chunks/{id}/reindex — 큐레이션 청크는 CuratedQaService 로 간다(문서 경로 미사용)")
    void reindexChunk_curatedChunk_goesThroughCuratedService() throws Exception {
        when(adminService.getChunk(anyString(), anyString())).thenReturn(curatedChunk());
        when(curatedQaService.reembedRow(org.mockito.ArgumentMatchers.eq(7L), anyString())).thenReturn(true);

        mvc.perform(post("/admin/chunks/curated-7/reindex").with(user(ADMIN)).with(csrf())
                        .param("collection", "curated"))
                .andExpect(status().isOk());

        org.mockito.Mockito.verify(curatedQaService).reembedRow(org.mockito.ArgumentMatchers.eq(7L), anyString());
        org.mockito.Mockito.verify(adminService, org.mockito.Mockito.never())
                .reindexChunk(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("POST /admin/chunks/{id}/reindex — 청크가 없거나 재색인 실패 시 404")
    void reindexChunk_failure_returns404() throws Exception {
        when(adminService.reindexChunk(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(false);

        mvc.perform(post("/admin/chunks/missing/reindex").with(user(ADMIN)).with(csrf())
                        .param("collection", "u_shared_latest"))
                .andExpect(status().isNotFound());
    }

    // ── 문서 재인덱싱 — 코드 펜스 사전 점검 ────────────────────────────────────

    @Test
    @DisplayName("POST /admin/documents/{docId}/reindex — 펜스 문제가 있으면 409 + 라인 번호 목록, 작업은 시작하지 않는다")
    void reindexFromMd_fenceProblems_returns409WithLines() throws Exception {
        when(ragService.checkReindexFenceHealth("doc1")).thenReturn(List.of(
                new com.example.ragagent.service.MarkdownCorrectionService.FenceProblem(
                        12, "tagged_closer", "닫는 펜스에 언어 태그가 붙어 있습니다: '```java'"),
                new com.example.ragagent.service.MarkdownCorrectionService.FenceProblem(
                        40, "unclosed", "'```sql' 로 열린 코드 블록이 문서 끝까지 닫히지 않았습니다")));

        mvc.perform(post("/admin/documents/doc1/reindex").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("preflight_warnings")))
                .andExpect(content().string(containsString("\"line\":12")))
                .andExpect(content().string(containsString("\"line\":40")));

        verifyNoInteractions(progressService);   // 아무 작업도 시작되지 않았다
    }

    @Test
    @DisplayName("POST /admin/documents/{docId}/reindex?force=true — 점검을 건너뛰고 바로 시작한다(202)")
    void reindexFromMd_force_skipsCheckAndStarts() throws Exception {
        when(progressService.newTaskId()).thenReturn("task-1");

        mvc.perform(post("/admin/documents/doc1/reindex").with(user(ADMIN)).with(csrf())
                        .param("force", "true"))
                .andExpect(status().isAccepted())
                .andExpect(content().string(containsString("task-1")));

        verify(ragService, org.mockito.Mockito.never()).checkReindexFenceHealth(anyString());
    }

    @Test
    @DisplayName("POST /admin/documents/{docId}/reindex — 펜스 문제가 없으면 기존대로 202 + taskId")
    void reindexFromMd_noProblems_startsNormally() throws Exception {
        when(ragService.checkReindexFenceHealth("doc1")).thenReturn(List.of());
        when(progressService.newTaskId()).thenReturn("task-2");

        mvc.perform(post("/admin/documents/doc1/reindex").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(content().string(containsString("task-2")));
    }

    // ── 문서 재인덱싱 — 편집된 청크 사전 경고 (A안) ─────────────────────────────

    /** 재인덱싱은 MD 파일로 청크를 다시 만들므로 /admin에서 손으로 고친 청크는 사라진다.
     *  펜스가 멀쩡해도 이 사실만으로 사전 확인을 띄워야 한다. */
    @Test
    @DisplayName("POST /admin/documents/{docId}/reindex — 편집된 청크가 있으면 펜스가 멀쩡해도 409, 작업은 시작하지 않는다")
    void reindexFromMd_editedChunks_returns409() throws Exception {
        when(ragService.checkReindexFenceHealth("doc1")).thenReturn(List.of());
        when(ragService.findDocument(anyString(), eq("doc1"))).thenReturn(Optional.of(
                new com.example.ragagent.model.DocumentInfo(
                        "doc1", "a.md", "latest", 3, "2026-01-01T00:00:00Z", "sha", List.of(), List.of())));
        when(adminService.collectionFor("latest")).thenReturn("u_shared_latest");
        when(adminService.countEditedChunks("u_shared_latest", "doc1")).thenReturn(2L);

        mvc.perform(post("/admin/documents/doc1/reindex").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("preflight_warnings")))
                .andExpect(content().string(containsString("\"editedChunks\":2")));

        verifyNoInteractions(progressService);
    }

    /** 레지스트리에 없는 문서는 재인덱싱 호출 자체가 실패로 보고할 일이지,
     *  사전 점검이 헷갈리는 경고로 바꿀 일이 아니다. */
    @Test
    @DisplayName("POST /admin/documents/{docId}/reindex — 레지스트리에 없는 문서는 편집 경고 없이 진행한다(202)")
    void reindexFromMd_unknownDocument_noEditedWarning() throws Exception {
        when(ragService.checkReindexFenceHealth("ghost")).thenReturn(List.of());
        when(ragService.findDocument(anyString(), eq("ghost"))).thenReturn(Optional.empty());
        when(progressService.newTaskId()).thenReturn("task-3");

        mvc.perform(post("/admin/documents/ghost/reindex").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(content().string(containsString("task-3")));
    }

    // ── §6.25 대화 목록 패널 ────────────────────────────────────────────────────

    private static com.example.ragagent.service.ThreadAdminService.ThreadView threadView(
            String threadId, String title, String userId, int turns, int diag,
            int reusedIn, int reusedOut) {
        var row = new com.example.ragagent.repository.ThreadAdminRepository.ThreadRow(
                threadId, userId, title, "", "2026-01-01", "2026-08-27 14:22:00",
                "2026-08-27 05:22:00", turns, reusedIn, reusedOut, diag, 1, 0);
        return new com.example.ragagent.service.ThreadAdminService.ThreadView(row, title);
    }

    private void stubPanel(List<com.example.ragagent.service.ThreadAdminService.ThreadView> rows,
                           boolean visitorSeparationOff) {
        when(threadAdminService.panel(any(), any(), anyInt(), anyInt())).thenReturn(
                new com.example.ragagent.service.ThreadAdminService.PanelView(
                        rows,
                        new com.example.ragagent.repository.ThreadAdminRepository.Summary(
                                rows.size(), 1, 9, 2, 0),
                        List.of("u1"), null,
                        com.example.ragagent.repository.ThreadAdminRepository.Sort.RECENT,
                        0, 20, rows.size(), visitorSeparationOff));
    }

    @Test
    @DisplayName("GET /admin/threads — 두 재사용 카운터를 서로 다른 열로 렌더한다")
    void threadPanel_rendersBothReuseCounters() throws Exception {
        stubPanel(List.of(threadView("t1", "인덱싱 파이프라인 질문",
                "guest-a1b2c3d4e5f6", 15, 4, 11, 3)), false);

        mvc.perform(get("/admin/threads").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("인덱싱 파이프라인 질문")))
                .andExpect(content().string(containsString("재사용함")))
                .andExpect(content().string(containsString("재사용됨")))
                // 소유자는 축약해 보이되 원본이 title 속성으로 남는다
                .andExpect(content().string(containsString("guest-a1b2c3d4e5f6")));
    }

    /** shared 게스트에서 목록이 사용자 한 명으로 뭉치는 것을 "한 명이 썼다"로 읽으면 안 된다. */
    @Test
    @DisplayName("GET /admin/threads — 방문자 분리가 꺼져 있으면 이유를 표시한다")
    void threadPanel_warnsWhenVisitorSeparationIsOff() throws Exception {
        stubPanel(List.of(threadView("t1", "대화", "guest", 3, 3, 0, 0)), true);

        mvc.perform(get("/admin/threads").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("app.auth.guest-identity=shared")));
    }

    @Test
    @DisplayName("GET /admin/threads — 필터/정렬/페이징이 서비스로 그대로 전달된다")
    void threadPanel_passesFiltersThrough() throws Exception {
        stubPanel(List.of(), false);

        mvc.perform(get("/admin/threads")
                        .param("userId", "u1").param("sort", "REUSED")
                        .param("offset", "40").param("limit", "50")
                        .with(user(ADMIN)))
                .andExpect(status().isOk());

        verify(threadAdminService).panel(eq("u1"), eq("REUSED"), eq(40), eq(50));
    }

    /**
     * 드릴다운은 질문·모드·경로까지만 보여주고 답변 전문은 담지 않는다 — {@code TurnRow}에
     * answer 필드가 아예 없다는 구조적 사실(§6.25 결정 3)을 렌더 결과에서도 고정한다.
     */
    @Test
    @DisplayName("GET /admin/threads/{id}/turns — 질문·경로 배지를 렌더한다")
    void threadTurns_showsQuestionsAndPathBadges() throws Exception {
        var row = new com.example.ragagent.repository.ThreadAdminRepository.TurnRow(
                7L, "2026-08-27 05:22:00", "청크 분할 전략이 뭐야", "N", "local",
                "LIKE", true, false, false);
        when(threadAdminService.turns("t1"))
                .thenReturn(List.of(new com.example.ragagent.service.ThreadAdminService.TurnView(row)));

        mvc.perform(get("/admin/threads/t1/turns").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("청크 분할 전략이 뭐야")))
                .andExpect(content().string(containsString("재사용")));
    }

    @Test
    @DisplayName("GET /admin/threads/{id}/turns — 턴이 없으면 빈 상태를 렌더한다(오류 아님)")
    void threadTurns_emptyRendersPlaceholder() throws Exception {
        when(threadAdminService.turns("ghost")).thenReturn(List.of());

        mvc.perform(get("/admin/threads/ghost/turns").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("턴이 없습니다")));
    }

    // ── §6.25 진단 패널 확장 ─────────────────────────────────────────────────────

    private static com.example.ragagent.service.RetrievalMetricsService.TurnMetrics metricTurn(
            long turnId, String mode, String userId, String threadId, String threadTitle) {
        var src = new com.example.ragagent.model.SourceRef(
                "doc.md | 1.2", "미리보기", "c1", "d1", 3, 0.72, 0.18, "vec:2", 0.31, null, false);
        return new com.example.ragagent.service.RetrievalMetricsService.TurnMetrics(
                turnId, "2026-08-27 05:22:00", "청크 분할 전략", mode, "local",
                List.of(src), 0.72, 1, userId, threadId, threadTitle);
    }

    private void stubMetrics(com.example.ragagent.service.RetrievalMetricsService.TurnMetrics... turns) {
        when(retrievalMetricsService.recent(any(), any(), anyInt(), anyInt()))
                .thenReturn(List.of(turns));
        when(retrievalMetricsService.count(any(), any())).thenReturn(turns.length);
        when(retrievalMetricsService.userIds()).thenReturn(List.of("u1"));
    }

    @Test
    @DisplayName("GET /admin/retrieval-metrics — 사용자·대화 열과 공용 출처 표를 렌더한다")
    void metricsPanel_rendersOwnerThreadAndSharedSourceTable() throws Exception {
        stubMetrics(metricTurn(7L, "N", "guest-a1b2c3d4e5f6", "t1", "[latest] 인덱싱 질문"));

        mvc.perform(get("/admin/retrieval-metrics").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("사용자")))
                .andExpect(content().string(containsString("guest-a1b2c3d4e5f6")))
                .andExpect(content().string(containsString("인덱싱 질문")))
                // 공용 프래그먼트가 실제로 끼워졌는지 — 열 이름은 그쪽에만 있다
                .andExpect(content().string(containsString("검색기여")))
                .andExpect(content().string(containsString("축별 순위")));
    }

    /**
     * 한 대화는 소유자가 한 명이므로 두 필터를 동시에 들면 화면 어디에도 원인이 없는 빈 목록에
     * 도달할 수 있다. 서버가 threadId 를 우선하고 사용자 필터를 떨어뜨리는 것을 고정한다.
     */
    @Test
    @DisplayName("GET /admin/retrieval-metrics — threadId 가 오면 userId 는 무시된다(배타)")
    void metricsPanel_threadFilterWinsOverUserFilter() throws Exception {
        stubMetrics();
        when(threadAdminService.deletePreview("t1")).thenReturn(Optional.empty());

        mvc.perform(get("/admin/retrieval-metrics")
                        .param("userId", "u1").param("threadId", "t1")
                        .with(user(ADMIN)))
                .andExpect(status().isOk());

        verify(retrievalMetricsService).recent(isNull(), eq("t1"), eq(0), eq(20));
        verify(retrievalMetricsService).count(isNull(), eq("t1"));
    }

    @Test
    @DisplayName("GET /admin/retrieval-metrics — 사용자만 오면 그대로 전달된다")
    void metricsPanel_userFilterPassesThrough() throws Exception {
        stubMetrics();

        mvc.perform(get("/admin/retrieval-metrics").param("userId", "u1").with(user(ADMIN)))
                .andExpect(status().isOk());

        verify(retrievalMetricsService).recent(eq("u1"), isNull(), eq(0), eq(20));
        verify(retrievalMetricsService).count(eq("u1"), isNull());
    }

    @Test
    @DisplayName("GET .../turns/{turnId}/sources — 대화 패널이 쓰는 공용 출처 표를 낸다")
    void turnSources_rendersSharedFragment() throws Exception {
        when(retrievalMetricsService.sourcesForTurn(7L)).thenReturn(List.of(
                new com.example.ragagent.model.SourceRef(
                        "doc.md | 1.2", "미리보기", "c1", "d1", 3, 0.72, 0.18, "vec:2", 0.31, null, false)));

        mvc.perform(get("/admin/retrieval-metrics/turns/7/sources").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("검색기여")))
                .andExpect(content().string(containsString("doc.md | 1.2")));
    }

    @Test
    @DisplayName("GET .../turns/{turnId}/sources — 출처가 없으면 빈 상태를 렌더한다")
    void turnSources_emptyRendersPlaceholder() throws Exception {
        when(retrievalMetricsService.sourcesForTurn(9L)).thenReturn(List.of());

        mvc.perform(get("/admin/retrieval-metrics/turns/9/sources").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("출처 정보가 없습니다")));
    }

    // ── §6.25 답변 원문 열람 (결정 3) ────────────────────────────────────────────

    @Test
    @DisplayName("GET .../turns/{id}/content — 원문을 내주고 열람을 감사 로그에 남긴다")
    void turnContent_returnsTextAndAuditsTheRead() throws Exception {
        when(threadAdminService.turnContent(7L)).thenReturn(Optional.of(
                new com.example.ragagent.service.ThreadAdminService.TurnContentView(
                        7L, "guest-a1b2c3d4e5f6", "t1", "2026-08-27T03:00:00Z",
                        "청크 분할 전략이 뭐야", "답변 전문입니다", "N")));

        mvc.perform(get("/admin/threads/turns/7/content").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("답변 전문입니다")))
                // 시각은 UTC 순간 그대로 나간다 — 보는 사람의 시간대로 바꾸는 것은 화면(formatLocalTime)이다
                .andExpect(content().string(containsString("\"askedAt\":\"2026-08-27T03:00:00Z\"")));

        verify(auditLogger).log(eq("admin.thread.read"), eq("t1"), argThat(d ->
                Long.valueOf(7L).equals(d.get("turnId"))
                        && "guest-a1b2c3d4e5f6".equals(d.get("owner"))));
    }

    /** 없는 턴은 열람이 아니다 — 404 이고 감사 로그에 "읽었다"가 남으면 안 된다. */
    @Test
    @DisplayName("GET .../turns/{id}/content — 없는 턴은 404이고 열람 기록을 남기지 않는다")
    void turnContent_unknownTurnIs404AndNotAudited() throws Exception {
        when(threadAdminService.turnContent(99L)).thenReturn(Optional.empty());

        mvc.perform(get("/admin/threads/turns/99/content").with(user(ADMIN)))
                .andExpect(status().isNotFound());

        verifyNoInteractions(auditLogger);
    }

    /**
     * 드릴다운 목록에는 답변이 실려서는 안 된다 — {@code TurnRow} 에 필드가 없다는 구조적 사실을
     * 렌더 결과로도 고정한다. 원문은 위 감사되는 엔드포인트로만 나간다(결정 3).
     */
    @Test
    @DisplayName("드릴다운 목록은 답변을 싣지 않고, 원문 버튼만 제공한다")
    void threadTurns_listCarriesNoAnswerOnlyTheButton() throws Exception {
        var row = new com.example.ragagent.repository.ThreadAdminRepository.TurnRow(
                7L, "2026-08-27 03:00:00", "질문 미리보기", "N", "local", null, false, false, true);
        when(threadAdminService.turns("t1"))
                .thenReturn(List.of(new com.example.ragagent.service.ThreadAdminService.TurnView(row)));

        mvc.perform(get("/admin/threads/t1/turns").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("질문 미리보기")))
                .andExpect(content().string(containsString("원문")))
                // 시각은 UTC 순간(<time datetime>)으로 나가고 브라우저가 바꾼다 — JS 가 없으면 'UTC' 를 단 값이 보인다
                .andExpect(content().string(containsString("datetime=\"2026-08-27T03:00:00Z\"")))
                .andExpect(content().string(containsString("class=\"utc-time\"")))
                .andExpect(content().string(containsString(">2026-08-27 03:00:00 UTC</time>")));
    }

    // ── §6.25 대화 삭제 ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET .../delete-preview — 확인 대화상자가 쓰는 다섯 숫자를 모두 돌려준다")
    void deletePreview_returnsEveryNumberTheDialogShows() throws Exception {
        when(threadAdminService.deletePreview("t1")).thenReturn(Optional.of(
                new com.example.ragagent.service.ThreadAdminService.DeletePreview(
                        "t1", "인덱싱 질문", "guest-a1b2c3d4e5f6", 15, 3, 4, 2)));

        mvc.perform(get("/admin/threads/t1/delete-preview").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"turnCount\":15")))
                .andExpect(content().string(containsString("\"reusedOut\":3")))
                .andExpect(content().string(containsString("\"diagCount\":4")))
                .andExpect(content().string(containsString("\"curatedCount\":2")))
                .andExpect(content().string(containsString("guest-a1b2c3d4e5f6")));
    }

    @Test
    @DisplayName("GET .../delete-preview — 없는 대화는 404 (대화상자를 띄우지 않는다)")
    void deletePreview_unknownThreadIs404() throws Exception {
        when(threadAdminService.deletePreview("ghost")).thenReturn(Optional.empty());

        mvc.perform(get("/admin/threads/ghost/delete-preview").with(user(ADMIN)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("DELETE /admin/threads/{id} — 삭제하고 소유자·턴 수·회수 건수를 감사 로그에 남긴다")
    void deleteThread_deletesAndAudits() throws Exception {
        when(threadAdminService.delete("t1")).thenReturn(Optional.of(
                new com.example.ragagent.service.ThreadAdminService.DeleteResult("t1", "u1", 15, 2)));

        mvc.perform(delete("/admin/threads/t1").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"curatedRetracted\":2")));

        verify(auditLogger).log(eq("admin.thread.delete"), eq("t1"), argThat(d ->
                "u1".equals(d.get("owner"))
                        && Integer.valueOf(15).equals(d.get("turnCount"))
                        && Integer.valueOf(2).equals(d.get("curatedRetracted"))));
    }

    /** 이미 없는 대화를 지웠다고 보고하면 운영자가 "지워졌다"고 믿는다 — 감사 로그도 남기지 않는다. */
    @Test
    @DisplayName("DELETE /admin/threads/{id} — 없는 대화는 404이고 감사 로그를 남기지 않는다")
    void deleteThread_unknownThreadIs404AndNotAudited() throws Exception {
        when(threadAdminService.delete("ghost")).thenReturn(Optional.empty());

        mvc.perform(delete("/admin/threads/ghost").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNotFound());

        verifyNoInteractions(auditLogger);
    }

    // ── §10.14 청크 오류 신고 패널 ─────────────────────────────────────────

    /** 목록의 단위가 신고가 아니라 청크라는 것이 이 화면의 규칙이다 — 건수는 배지로만 나온다. */
    @Test
    @DisplayName("GET /admin/chunk-reports — 청크 단위 행 + 신고 건수 배지를 렌더한다")
    void chunkReportPanel_rendersGroupedRows() throws Exception {
        when(chunkReportService.openGroups(0, 20)).thenReturn(List.of(
                new com.example.ragagent.repository.ChunkReportRepository.Group(
                        "chunk-1", "doc-1", "latest", "manual.pdf", 3,
                        "2026-09-04 10:00:00", "2026-09-04 12:00:00")));

        mvc.perform(get("/admin/chunk-reports").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("manual.pdf")))
                .andExpect(content().string(containsString("chunk-1")))
                .andExpect(content().string(containsString(">3<")));
    }

    /**
     * 값이 비어 있는 큐레이션 항목은 대개 <b>이 필드가 생기기 전에 승인된 옛 항목</b>이다 —
     * 그런데 관리자 패널에는 「빈 칸 자동 생성」이 없어서 그걸 채울 방법이 손입력뿐이었다.
     * 헬퍼를 {@code layout/base.html} 로 옮겨 지식 제안 폼과 한 벌을 쓰게 했고, 그래서 이
     * 페이지에서 그 함수가 <b>닿는지</b>까지 확인한다(예전에는 curated-submissions.html 안에
     * 있어서 이 페이지에서는 존재하지도 않았다).
     */
    @Test
    @DisplayName("GET /admin — 큐레이션 편집 패널이 공유 「빈 칸 자동 생성」 버튼을 쓴다")
    void adminPage_curatedPanelUsesTheSharedEnrichButton() throws Exception {
        stubVectorStoreView();

        String html = mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(html)
                .as("헬퍼가 레이아웃에 있어야 이 페이지에서 부를 수 있다")
                .contains("function wireEnrichButton");
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("curated-edit-enrich-btn")
                .contains("wireEnrichButton('curated-edit-enrich-btn'");
    }

    // ── 채팅의 「청크 수정」 딥링크 (/admin?chunk=…) ──────────────────────────
    //
    // 어느 화면을 열지는 **서버가** 정한다 — 채팅은 청크 id 말고는 아무것도 모른다(컬렉션이
    // 무엇인지도, 큐레이션 축인지도). 그래서 이 세 분기가 컨트롤러의 계약이다.

    /** 페이지 렌더에 필요한 최소 스텁 — admin.html 이 vectorStore 를 바로 읽는다. */
    private void stubVectorStoreView() {
        when(adminService.vectorStoreView()).thenReturn(
                new VectorStoreAdminView("chroma", true, -1, 0, 0, null, null,
                        "/data/memory.db"));
    }

    private static com.example.ragagent.repository.ChunkReportRepository.ChunkLocation
            location(String docId, String version) {
        return new com.example.ragagent.repository.ChunkReportRepository.ChunkLocation(
                docId, version, "manual.pdf", "본문",
                com.example.ragagent.repository.ChunkReportRepository.ChunkLocation.SOURCE_ORIGINAL);
    }

    @Test
    @DisplayName("GET /admin?chunk=… — 문서 청크는 컬렉션을 해석해 청크 편집기로 연다")
    void deepLink_documentChunkOpensTheChunkEditor() throws Exception {
        stubVectorStoreView();
        when(chunkReportService.locate("chunk-7")).thenReturn(Optional.of(location("doc-1", "latest")));
        when(adminService.collectionFor("latest")).thenReturn("u_shared_latest");

        String html = mvc.perform(get("/admin").param("chunk", "chunk-7").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("openChunkId", "chunk-7"))
                .andExpect(model().attribute("openChunkCollection", "u_shared_latest"))
                .andExpect(model().attributeDoesNotExist("openCuratedId"))
                .andReturn().getResponse().getContentAsString();

        // 모델에 실렸다고 화면이 그 값을 쓰는 것은 아니다 — 이 상수들은 th:inline="javascript" 가
        // 붙은 블록에 있어야 한다. 없으면 Thymeleaf 가 값을 **주석 안에** 써 넣고 기본값(null)을
        // 그대로 남기며, 문법 오류가 아니라서 딥링크가 조용히 아무 일도 하지 않는다.
        org.assertj.core.api.Assertions.assertThat(html)
                .containsPattern("OPEN_CHUNK_ID\s*=\s*\"chunk-7\";")
                .containsPattern("OPEN_CHUNK_COLLECTION\s*=\s*\"u_shared_latest\";");
    }

    /**
     * 큐레이션 청크를 청크 편집기로 보내면 함정이 된다: 거기서는 요약·키워드가 읽기 전용이고,
     * 본문을 고쳐 저장해도 「이 청크만 재인덱싱」이 {@code reembedRow()} 로 가면서
     * {@code curated_qa} 에서 다시 써 그 편집을 그 자리에서 되돌린다. 고칠 수 있는 자리는
     * 큐레이션 Q&A 패널 하나다.
     */
    @Test
    @DisplayName("GET /admin?chunk=… — 큐레이션 청크는 큐레이션 Q&A 패널로 보낸다 (편집기 아님)")
    void deepLink_curatedChunkOpensTheCuratedPanel() throws Exception {
        stubVectorStoreView();
        when(chunkReportService.locate("curated-1")).thenReturn(Optional.of(
                location("curated:1", com.example.ragagent.service.CuratedQaService.CURATED_VERSION)));

        String html = mvc.perform(get("/admin").param("chunk", "curated-1").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("openCuratedId", 1L))
                .andExpect(model().attributeDoesNotExist("openChunkId"))
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(html)
                .containsPattern("OPEN_CURATED_ID\s*=\s*1;");
    }

    /** 조용히 아무 일도 없는 것이 가장 나쁘다 — 화면이 못 찾았다고 말할 수 있어야 한다. */
    @Test
    @DisplayName("GET /admin?chunk=… — 못 찾으면 페이지는 열리고 그 사실을 모델로 알린다")
    void deepLink_unknownChunkIsReported() throws Exception {
        stubVectorStoreView();
        when(chunkReportService.locate("gone")).thenReturn(Optional.empty());

        mvc.perform(get("/admin").param("chunk", "gone").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("openChunkMissing", "gone"))
                .andExpect(model().attributeDoesNotExist("openChunkId"))
                .andExpect(model().attributeDoesNotExist("openCuratedId"));
    }

    @Test
    @DisplayName("GET /admin — chunk 파라미터가 없으면 아무것도 열지 않는다")
    void plainAdminPageOpensNothing() throws Exception {
        stubVectorStoreView();

        mvc.perform(get("/admin").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(model().attributeDoesNotExist("openChunkId"))
                .andExpect(model().attributeDoesNotExist("openCuratedId"))
                .andExpect(model().attributeDoesNotExist("openChunkMissing"));
    }

    @Test
    @DisplayName("GET /admin/chunk-reports/chunks/{id} — 코멘트 N개를 한 화면에 + 변경 여부 배지")
    void chunkReportDetail_rendersEveryComment() throws Exception {
        var r1 = new com.example.ragagent.repository.ChunkReportRepository.Report(
                1L, "chunk-1", "doc-1", "latest", "manual.pdf", "u1", "t1", 7L,
                "포트가 뭐야?", "WRONG", "8080이 아니라 9090입니다", "h1", "신고 당시 원문",
                "open", null, null, "2026-09-04 10:00:00", null);
        var r2 = new com.example.ragagent.repository.ChunkReportRepository.Report(
                2L, "chunk-1", "doc-1", "latest", "manual.pdf", "u2", "t2", 8L,
                null, "OUTDATED", "작년 기준입니다", "h1", "신고 당시 원문",
                "open", null, null, "2026-09-04 11:00:00", null);
        when(chunkReportService.chunkDetail("chunk-1")).thenReturn(Optional.of(
                new com.example.ragagent.service.ChunkReportService.ChunkReportDetail(
                        "chunk-1", "doc-1", "latest", "manual.pdf", false,
                        List.of(new com.example.ragagent.service.ChunkReportService.ReportView(r1, false),
                                new com.example.ragagent.service.ChunkReportService.ReportView(r2, false)),
                        "신고 당시 원문", "지금 내용", "original",
                        com.example.ragagent.service.ChunkDiff.compare("신고 당시 원문", "지금 내용"),
                        com.example.ragagent.service.ChunkReportService.CHANGE_UNCHANGED,
                        List.of())));
        when(adminService.collectionFor("latest")).thenReturn("u_shared_latest");

        // 문서가 지워졌으면 문서 편집 화면으로 가는 링크가 없다
        mvc.perform(get("/admin/chunk-reports/chunks/chunk-1").with(user(ADMIN))).andExpect(content().string(org.hamcrest.Matchers.not(containsString("문서에서 고치기"))));
        when(ragService.findDocument(any(), eq("doc-1"))).thenReturn(Optional.of(
                new com.example.ragagent.model.DocumentInfo("doc-1", "manual.pdf", "latest", 1, null, null, List.of(), List.of())));

        mvc.perform(get("/admin/chunk-reports/chunks/chunk-1").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/admin/documents/doc-1/edit?chunk=chunk-1")))
                .andExpect(content().string(containsString("8080이 아니라 9090입니다")))
                .andExpect(content().string(containsString("작년 기준입니다")))
                .andExpect(content().string(containsString("신고 이후 변경 없음")))
                // 수정은 기존 청크 편집 경로로 보낸다 — 신고 패널은 자체 편집기를 갖지 않는다.
                .andExpect(content().string(containsString("u_shared_latest")));
    }

    /**
     * 신고 검토의 핵심 질문이 "그대로인가, 아니라면 어디가 달라졌나"라 두 뷰가 <b>같은 응답에</b>
     * 실려야 한다(토글은 보이기만 바꾼다). 편집 버튼이 신고 전용 진입점을 부르는 것도 함께 본다 —
     * openChunkEdit() 을 직접 부르면 편집 패널이 신고 패널 뒤에서 열려 아무 일도 없어 보인다.
     */
    @Test
    @DisplayName("GET /admin/chunk-reports/chunks/{id} — 차이 보기와 나란히 보기를 함께 내려준다")
    void chunkReportDetail_rendersTheDiff() throws Exception {
        var r = new com.example.ragagent.repository.ChunkReportRepository.Report(
                1L, "chunk-9", "doc-1", "latest", "manual.pdf", "u1", "t1", 7L,
                null, "WRONG", "포트가 틀렸습니다", "h1", "기본 포트는 8080입니다",
                "open", null, null, "2026-09-04 10:00:00", null);
        when(chunkReportService.chunkDetail("chunk-9")).thenReturn(Optional.of(
                new com.example.ragagent.service.ChunkReportService.ChunkReportDetail(
                        "chunk-9", "doc-1", "latest", "manual.pdf", false,
                        List.of(new com.example.ragagent.service.ChunkReportService.ReportView(r, true)),
                        "기본 포트는 8080입니다", "기본 포트는 9090입니다", "original",
                        com.example.ragagent.service.ChunkDiff.compare(
                                "기본 포트는 8080입니다", "기본 포트는 9090입니다"),
                        com.example.ragagent.service.ChunkReportService.CHANGE_MODIFIED,
                        List.of())));
        when(adminService.collectionFor("latest")).thenReturn("u_shared_latest");

        mvc.perform(get("/admin/chunk-reports/chunks/chunk-9").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("chunk-report-diff")))
                .andExpect(content().string(containsString("chunk-report-side")))
                .andExpect(content().string(containsString("chunk-diff-ch")))
                .andExpect(content().string(containsString("openChunkEditFromReport")));
    }

    @Test
    @DisplayName("6d — 신고 상세에 '이 신고로 수정안 만들기' 폼(코멘트를 지시문으로 미리 채움)과 이 청크로 만든 작업 링크가 보인다. 큐레이션 청크는 폼 없음")
    void chunkReportDetail_offersAProposalForm() throws Exception {
        var r = new com.example.ragagent.repository.ChunkReportRepository.Report(
                1L, "chunk-5", "doc-1", "latest", "manual.pdf", "u1", "t1", 7L,
                null, "WRONG", "8080이 아니라 9090입니다", "h1", "기본 포트는 8080입니다",
                "open", null, null, "2026-09-04 10:00:00", null);
        java.util.function.BiFunction<String, Boolean, com.example.ragagent.service.ChunkReportService.ChunkReportDetail> detail =
                (id, curated) -> new com.example.ragagent.service.ChunkReportService.ChunkReportDetail(
                        id, "doc-1", curated ? "curated" : "latest", "manual.pdf", curated,
                        List.of(new com.example.ragagent.service.ChunkReportService.ReportView(r, false)),
                        "기본 포트는 8080입니다", "기본 포트는 8080입니다", "original",
                        com.example.ragagent.service.ChunkDiff.compare("기본 포트는 8080입니다", "기본 포트는 8080입니다"),
                        com.example.ragagent.service.ChunkReportService.CHANGE_UNCHANGED, List.of());
        when(chunkReportService.chunkDetail("chunk-5")).thenReturn(Optional.of(detail.apply("chunk-5", false)));
        when(chunkReportService.chunkDetail("q-1")).thenReturn(Optional.of(detail.apply("q-1", true)));
        when(adminService.collectionFor(anyString())).thenReturn("u_shared_latest");
        when(changeJobs.recentForReportChunk("chunk-5", 5)).thenReturn(List.of(new com.example.ragagent.repository.ChangeJobRepository.Job(
                31, "maintenance", "포트", "root", "done", null, null, "t", "t", null, "chunk-5")));

        mvc.perform(get("/admin/chunk-reports/chunks/chunk-5").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/admin/chunk-reports/chunks/chunk-5/propose")))
                .andExpect(content().string(containsString(">8080이 아니라 9090입니다</textarea>")))
                .andExpect(content().string(containsString("/admin/change-jobs/31")));
        mvc.perform(get("/admin/chunk-reports/chunks/q-1").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("/propose"))));
    }

    @Test
    @DisplayName("GET /admin/chunk-reports/chunks/{id} — 그 사이 처리되었으면 빈 안내를 렌더한다")
    void chunkReportDetail_alreadyHandled() throws Exception {
        when(chunkReportService.chunkDetail("gone")).thenReturn(Optional.empty());

        mvc.perform(get("/admin/chunk-reports/chunks/gone").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("열린 신고가 없습니다")));
    }

    /** 배지 값은 신고 건수가 아니라 열린 신고를 가진 청크 수다(관리자가 할 일의 개수). */
    @Test
    @DisplayName("GET /admin/chunk-reports/open-count — 청크 수를 돌려준다")
    void chunkReportOpenCount() throws Exception {
        when(chunkReportService.openChunkCount()).thenReturn(2);

        mvc.perform(get("/admin/chunk-reports/open-count").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"count\":2")));
    }

    @Test
    @DisplayName("POST .../resolve — 그 청크의 열린 신고를 한 번에 닫고 닫힌 건수를 돌려준다")
    void resolveChunkReports() throws Exception {
        // reviewer id 는 CurrentUser 에서 온다(이 테스트에서는 mock 기본값) — 검증 대상이 아니다.
        when(chunkReportService.resolveChunk(eq("chunk-1"), any(), eq("수정 완료"))).thenReturn(3);

        mvc.perform(post("/admin/chunk-reports/chunks/chunk-1/resolve").with(user(ADMIN)).with(csrf())
                        .contentType("application/json")
                        .content("{\"note\":\"수정 완료\"}"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"closed\":3")));
    }

    @Test
    @DisplayName("POST .../resolve — 이미 처리된 청크는 409")
    void resolveAlreadyHandledIsConflict() throws Exception {
        when(chunkReportService.resolveChunk(anyString(), anyString(), any())).thenReturn(0);

        mvc.perform(post("/admin/chunk-reports/chunks/chunk-1/resolve").with(user(ADMIN)).with(csrf())
                        .contentType("application/json").content("{}"))
                .andExpect(status().isConflict());
    }
}
