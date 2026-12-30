package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.model.ChatResponse;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.model.ThreadMeta;
import com.example.ragagent.model.VerificationSnapshot;
import com.example.ragagent.repository.DbTimestamp;
import com.example.ragagent.repository.MemoryRepository;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.AgentService;
import com.example.ragagent.service.ChatImageAnalysisSkipRegistry;
import com.example.ragagent.service.ConversationSummarizerService;
import com.example.ragagent.service.CuratedQaService;
import com.example.ragagent.service.MemoryService;
import com.example.ragagent.service.RetrievalMetricsService;
import com.example.ragagent.service.SettingsService;
import com.example.ragagent.service.StreamingAgentService;
import com.example.ragagent.service.ThreadMetaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

/**
 * QA — ChatController HTMX 계약 보호
 *
 * Covers (per refactoring/01-test-safety-net.md):
 *  - POST /ui/chat 가 정상 응답 시 'fragments/message-assistant :: message' 반환
 *  - 빈 질문 → 'fragments/message-error :: message'
 *  - 서비스 예외 → 'fragments/message-error :: message'
 *  - directMode 누락 시 400 방지
 */
@WebMvcTest(value = ChatController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@WithMockUser
@ResourceLock("global-state")
class ChatControllerHtmxTest {

    @Autowired MockMvc mvc;
    @Autowired ChatController controller;
    @Autowired GlobalModelAdvice advice;

    @MockitoBean AgentService agentService;
    @MockitoBean StreamingAgentService streamingAgentService;
    @MockitoBean ThreadMetaService threadMetaService;
    @MockitoBean MemoryService memoryService;
    @MockitoBean ConversationSummarizerService summarizerService;
    @MockitoBean CuratedQaService curatedQaService;
    @MockitoBean AppProperties props;
    @MockitoBean LlmRouter llmRouter;
        @MockitoBean SettingsService settingsService;
    @MockitoBean RetrievalMetricsService retrievalMetricsService;
    @MockitoBean ChatModel chatModel;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean ChatImageAnalysisSkipRegistry imageSkipRegistry;
    /** 컨트롤러는 ObjectProvider 로 받으므로 이 빈이 있어야 재사용 경로가 폴백이 아니라 실제로 돈다. */
    @MockitoBean com.example.ragagent.service.QuestionReuseService questionReuseService;

    /**
     * 모킹된 {@code SettingsService} 는 boolean 에 false, 객체에 null 을 준다 — 그대로 두면 C 모드가
     * 꺼진 배포처럼 굴고(버튼 미렌더) 응답 모드 정규화가 null 을 {@code .name()} 해 터진다. 실제 빈의
     * 기본값(C 열림 · 요청한 모드가 곧 유효 모드)을 되돌려 준다. 끄는 쪽 동작은 개별 테스트가
     * 이 스텁을 덮어써서 확인한다.
     */
    @org.junit.jupiter.api.BeforeEach
    void openCreativeModeByDefault() {
        when(settingsService.creativeModeEnabled()).thenReturn(true);
        when(settingsService.effectiveResponseMode(any())).thenAnswer(inv -> inv.getArgument(0));
        // /chat/{threadId} 는 턴마다 출처를 Collectors.toMap 으로 모은다 — 목의 기본값 null 은 거기서
        // NPE 가 되므로, 실제 빈처럼 빈 목록을 돌려준다.
        when(questionReuseService.sourceRefsForTurn(org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of());
    }

    private ChatResponse sampleResponse() {
        return new ChatResponse(
                "## 요약\n핵심 답변",
                "manual",
                List.of(new SourceRef("doc.pdf | v1 | p.3", "snippet preview", "chunk-1", "doc_abc", 3)),
                List.of(),
                120, 80, 2, 0.42,
                null, "gemini-flash", 1L,
                true, null, null, null,    // 검증 통과 → 사유·환경 안내·축소 안내 모두 없음
                false, java.util.List.of(), // 생성 모드 아님 → 발명된 심볼도 없음
                null,                       // 짧은 후속 질문이 아니었다 → 검색어 재작성 없음
                "N");
    }

    @Test
    @DisplayName("GET / — 응답 모드 토글은 S/N/C 세 개이고 기본 선택은 N (PLAN §6.24 Step 4-a)")
    void chatPage_rendersAllThreeResponseModes() throws Exception {
        // base.html 이 principal.displayName 을 읽으므로 @WithMockUser 기본 principal 로는 렌더되지 않는다.
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);

        String html = mvc.perform(get("/").with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(view().name("chat"))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"response-mode-s\"", "id=\"response-mode-n\"",
                                  "id=\"response-mode-c\"");
        assertThat(html).contains("name=\"responseMode\" value=\"N\"");
        // L/M 버튼의 잔재가 남아 있으면 사용자가 서버에 존재하지 않는 모드를 고를 수 있게 된다.
        assertThat(html).doesNotContain("response-mode-l", "response-mode-m");
        // 메시지 번들 키를 못 찾으면 Thymeleaf 는 ??key_locale?? 를 그대로 찍는다 — 모드를 추가하면서
        // chat.response.* 키를 빠뜨리는 것이 이 화면의 대표적인 실수다.
        assertThat(html).doesNotContain("??chat.response");
        // 없는 요소를 참조하는 JS 가 남으면 getElementById 가 null 을 주고, 그걸 건드리는 순간
        // TypeError 로 DOMContentLoaded 블록 전체(라우팅 모드 동기화·툴팁·태그 입력)가 죽는다.
        // HTML 은 멀쩡해 보이므로 위 단언들로는 절대 잡히지 않는다 — 제거된 L 참조가 그 사례였다.
        assertThat(html).doesNotContain("responseModeLRadio");
        // 반대로 C 는 스크립트가 참조하는 것과 버튼이 반드시 짝이어야 한다(Direct 배타 비활성화 대상).
        assertThat(html).contains("responseModeCRadio", "updateResponseModeAvailability");
    }

    @Test
    @DisplayName("GET / — 운영자가 C를 끄면 버튼이 아예 렌더되지 않고 S/N은 그대로 남는다")
    void chatPage_omitsCreativeButton_whenOperatorDisabledIt() throws Exception {
        when(settingsService.creativeModeEnabled()).thenReturn(false);
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);

        String html = mvc.perform(get("/").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).doesNotContain("id=\"response-mode-c\"");
        assertThat(html).contains("id=\"response-mode-s\"", "id=\"response-mode-n\"");
        // 버튼이 없으면 화이트리스트에서도 빠져야 한다 — 남아 있으면 localStorage 의 'C' 가 되살아나
        // 어느 라디오도 체크되지 않은 입력창이 만들어진다.
        assertThat(html).contains("CREATIVE_MODE_ENABLED = false");
    }

    @Test
    @DisplayName("POST /ui/chat — 운영자가 끈 모드는 진입점에서 강등된다 (저장되는 값까지 N)")
    void postChat_downgradesOperatorDisabledMode() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());
        when(settingsService.effectiveResponseMode(com.example.ragagent.model.ResponseMode.C))
                .thenReturn(com.example.ragagent.model.ResponseMode.N);

        mvc.perform(post("/ui/chat")
                        .param("question", "테스트 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .param("responseMode", "C")
                        .with(csrf()))
                .andExpect(status().isOk());

        verify(agentService).chat(any(),
                argThat(req -> req.responseMode() == com.example.ragagent.model.ResponseMode.N));
    }

    @Test
    @DisplayName("POST /api/v1/chat — 화면을 거치지 않는 REST 요청도 같은 스위치를 지난다")
    void chatApi_downgradesOperatorDisabledMode() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());
        when(settingsService.effectiveResponseMode(com.example.ragagent.model.ResponseMode.C))
                .thenReturn(com.example.ragagent.model.ResponseMode.N);

        mvc.perform(post("/api/v1/chat")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"테스트\",\"thread_id\":\"t1\",\"response_mode\":\"C\"}")
                        .with(csrf()))
                .andExpect(status().isOk());

        verify(agentService).chat(any(),
                argThat(req -> req.responseMode() == com.example.ragagent.model.ResponseMode.N));
    }

    @Test
    @DisplayName("POST /ui/chat — 정상 응답 시 message-assistant fragment 반환")
    void postChat_returnsAssistantFragment() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());

        mvc.perform(post("/ui/chat")
                        .param("question", "테스트 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .param("routingMode", "COST_FIRST")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("fragments/message-assistant :: message"));
    }

    /**
     * 출처 배지가 <b>원문 보기 모달을 열 수 있는 형태</b>로 렌더되는지. 모달을 여는 클릭 위임은
     * {@code badge.dataset.chunkId} 가 없으면 그대로 빠져나가므로, 이 프래그먼트에만
     * {@code data-chunk-id} 가 빠져 있던 동안 논스트리밍 폴백 경로에서는 출처를 눌러도 아무 일도
     * 일어나지 않았다(§10.14 0단계). 제거·신고 버튼도 전부 그 모달 안에 있다.
     */
    @Test
    @DisplayName("POST /ui/chat — 출처가 .source-item + data-chunk-id/turn-id 로 렌더된다 (렌더러 넷 통일)")
    void postChat_sourcesCarryModalAttributes() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());

        String html = mvc.perform(post("/ui/chat")
                        .param("question", "테스트 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("source-item");
        assertThat(html).contains("data-chunk-id=\"chunk-1\"");
        assertThat(html).contains("data-turn-id=");
    }

    /**
     * 논스트리밍 폴백 경로의 답변 버블만 서버가 수신 시각을 {@code HH:mm} 으로 찍었다 — JVM 기본 시간대라 TZ 설정 없는
     * 컨테이너(UTC)에서는 이 버블만 9시간 이른 시각이었다. 이제 다른 버블처럼 UTC 스탬프를 싣고 화면이 바꾼다.
     */
    @Test
    @DisplayName("POST /ui/chat — 수신 시각은 UTC 스탬프(data-utc-time)로 나가고 화면(applyMsgTimes)이 바꾼다")
    void postChat_receivedAtTravelsAsUtc() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());

        String html = mvc.perform(post("/ui/chat")
                        .param("question", "테스트 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Matcher m = Pattern.compile("<span class=\"msg-time\"[^>]*data-utc-time=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("수신 시각 칸이 없다:%n%s", html).isTrue();
        LocalDateTime stamp = LocalDateTime.parse(m.group(1), DbTimestamp.FORMAT);
        assertThat(Duration.between(stamp, LocalDateTime.now(ZoneOffset.UTC)).abs()).isLessThan(Duration.ofMinutes(1));
    }

    @Test
    @DisplayName("POST /ui/chat — 빈 질문 → message-error fragment")
    void postChat_blankQuestion_returnsErrorFragment() throws Exception {
        mvc.perform(post("/ui/chat")
                        .param("question", "")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("fragments/message-error :: message"));
    }

    @Test
    @DisplayName("POST /ui/chat — 컨텍스트 초과는 '프로바이더 없음'이 아니라 프롬프트 크기 문제로 안내한다")
    void postChat_contextOverflowGetsItsOwnMessage() throws Exception {
        when(agentService.chat(any(), any())).thenThrow(
                new com.example.ragagent.exception.LlmContextOverflowException(
                        "lm", new RuntimeException("Context size has been exceeded.")));

        String html = mvc.perform(post("/ui/chat")
                        .param("question", "긴 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("fragments/message-error :: message"))
                .andReturn().getResponse().getContentAsString();

        // 하위 타입 catch 가 소진 catch 보다 앞에 있어야만 이 문구가 나온다 — 순서가 바뀌면
        // 조용히 예전 문구("모든 AI 프로바이더를 사용할 수 없는 상태")로 되돌아간다.
        assertThat(html).contains("search-top-k");
        assertThat(html).doesNotContain("프로바이더를 사용할 수 없는");
    }

    @Test
    @DisplayName("POST /ui/chat — 서버가 잠시 꽉 찬 것은 오류가 아니라 '몰려 있다'고 안내한다")
    void postChat_backpressureGetsItsOwnMessage() throws Exception {
        when(agentService.chat(any(), any())).thenThrow(new com.example.ragagent.exception.LlmBackpressureException("full", 1));

        String html = mvc.perform(post("/ui/chat").param("question", "질문").param("threadId", "t1").param("version", "latest").with(csrf()))
                .andExpect(view().name("fragments/message-error :: message")).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("몰려");
    }

    @Test
    @DisplayName("POST /ui/chat — 제안할 수 있는지는 요청이 아니라 실제로 답한 모드로 정한다(검색 0건이면 S)")
    void postChat_proposableFollowsTheAnsweredMode() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(new ChatResponse(
                "문서를 찾지 못했습니다", "manual", List.of(), List.of(),
                0, 0, 0, 0.1, null, null, 1L,
                false, null, null, null,
                false, List.of(), null, "S"));

        mvc.perform(post("/ui/chat").param("question", "질문").param("threadId", "t1").param("version", "latest").param("responseMode", "N").with(csrf()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("proposable", false));
    }

    @Test
    @DisplayName("POST /ui/chat — 진짜 소진은 종전 문구 그대로다 (구분이 한쪽만 바꿨는지 확인)")
    void postChat_plainExhaustedKeepsItsOwnMessage() throws Exception {
        when(agentService.chat(any(), any())).thenThrow(
                new com.example.ragagent.exception.LlmProviderExhaustedException("all down"));

        String html = mvc.perform(post("/ui/chat")
                        .param("question", "질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("fragments/message-error :: message"))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).doesNotContain("search-top-k");
    }

    @Test
    @DisplayName("POST /ui/chat — 서비스 예외 → message-error fragment")
    void postChat_serviceException_returnsErrorFragment() throws Exception {
        when(agentService.chat(any(), any())).thenThrow(new RuntimeException("LLM down"));

        mvc.perform(post("/ui/chat")
                        .param("question", "q")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(view().name("fragments/message-error :: message"));
    }

    // ── 회귀: directMode 파라미터 누락 시 400 방지 ────────────────────────

    @Test
    @DisplayName("POST /ui/chat — directMode 누락 시 400 아닌 정상 응답")
    void postChat_missingDirectMode_doesNotReturn400() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());

        mvc.perform(post("/ui/chat")
                        .param("question", "테스트")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("fragments/message-assistant :: message"));
    }

    @Test
    @DisplayName("POST /ui/chat/stream — directMode 누락 시 SSE 정상 시작")
    void streamChat_missingDirectMode_doesNotReturn400() throws Exception {
        when(props.sseTimeoutMs()).thenReturn(300_000L);
        mvc.perform(post("/ui/chat/stream")
                        .param("question", "테스트")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted());
    }

    @Test
    @DisplayName("POST /ui/chat/stream — 10,000자를 넘는 질문은 SSE error 이벤트로 거절하고 스레드를 만들지 않는다")
    void streamChat_overlongQuestion_rejectedWithoutCreatingThread() throws Exception {
        when(props.sseTimeoutMs()).thenReturn(300_000L);
        org.springframework.test.web.servlet.MvcResult result = mvc.perform(post("/ui/chat/stream")
                        .param("question", "a".repeat(com.example.ragagent.security.PromptInjectionGuard.MAX_CHAT_QUESTION_LEN + 1))
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(request().asyncStarted())
                .andReturn();

        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("event:error", "질문이 너무 깁니다");
        org.mockito.Mockito.verify(threadMetaService, org.mockito.Mockito.never()).getOrCreate(any(), any(), any());
        org.mockito.Mockito.verify(streamingAgentService, org.mockito.Mockito.never()).run(any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    @DisplayName("§6.10 — POST /ui/chat/summary/precompute → 202 Accepted (백그라운드 발화 후 즉시 응답)")
    void precomputeSummary_returnsAccepted() throws Exception {
        mvc.perform(post("/ui/chat/summary/precompute")
                        .param("threadId", "t1")
                        .with(csrf()))
                .andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("POST /ui/chat — 전송된 태그 선택을 스레드에 스냅샷 저장 (사이드바 목록용)")
    void postChat_snapshotsSelectedTagsOntoThread() throws Exception {
        when(agentService.chat(any(), any())).thenReturn(sampleResponse());

        mvc.perform(post("/ui/chat")
                        .param("question", "테스트 질문")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .param("tags", "billing, policy")
                        .with(csrf()))
                .andExpect(status().isOk());

        org.mockito.Mockito.verify(threadMetaService)
                .updateTags(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("t1"),
                        org.mockito.ArgumentMatchers.eq(List.of("billing", "policy")));
    }

        @Test
        @DisplayName("POST /ui/chat — response-mode-radio=S 이면 hidden 값과 무관하게 ResponseMode.S 전달")
        void postChat_responseModeRadioOverridesHiddenMode() throws Exception {
                when(agentService.chat(any(), any())).thenReturn(sampleResponse());

                mvc.perform(post("/ui/chat")
                                                .param("question", "테스트 질문")
                                                .param("threadId", "t1")
                                                .param("version", "latest")
                                                .param("responseMode", "N")
                                                .param("response-mode-radio", "S")
                                                .with(csrf()))
                                .andExpect(status().isOk())
                                .andExpect(view().name("fragments/message-assistant :: message"));

                verify(agentService).chat(any(), argThat(req -> req.responseMode() == com.example.ragagent.model.ResponseMode.S));
        }

    @Test
    @DisplayName("POST /ui/chat/stream — 전송된 태그 선택을 스레드에 스냅샷 저장 (사이드바 목록용)")
    void streamChat_snapshotsSelectedTagsOntoThread() throws Exception {
        when(props.sseTimeoutMs()).thenReturn(300_000L);

        mvc.perform(post("/ui/chat/stream")
                        .param("question", "테스트")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .param("tags", "onboarding")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted());

        org.mockito.Mockito.verify(threadMetaService)
                .updateTags(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("t1"),
                        org.mockito.ArgumentMatchers.eq(List.of("onboarding")));
    }

    @Test
    @DisplayName("POST /ui/chat/stream — response-mode-radio=S 이면 StreamingAgentService에 S가 전달")
    void streamChat_responseModeRadioPropagatesToStreamingService() throws Exception {
        when(props.sseTimeoutMs()).thenReturn(300_000L);

        mvc.perform(post("/ui/chat/stream")
                        .param("question", "테스트")
                        .param("threadId", "t1")
                        .param("version", "latest")
                        .param("responseMode", "N")
                        .param("response-mode-radio", "S")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted());

        verify(streamingAgentService,
                org.mockito.Mockito.timeout((int) TimeUnit.SECONDS.toMillis(1)))
                .run(any(), org.mockito.ArgumentMatchers.anyBoolean(), any(),
                        argThat(form -> form.responseModeOrDefault() == com.example.ragagent.model.ResponseMode.S), any());
    }

    @Test
    @DisplayName("§6.33 4b — 스트리밍 워커에는 SecurityContext 가 없으므로 요청 스레드에서 구한 관리자 여부(ctx.admin)를 인자로 넘긴다")
    void streamChat_passesTheAdminFlagFromTheRequestThread() throws Exception {
        when(props.sseTimeoutMs()).thenReturn(300_000L);
        // 이 슬라이스는 ThreadContextResolver 를 등록하지 않아 ThreadContext 가 요청 파라미터로 바인딩된다 — 운영에서는 리졸버가 SecurityContext 에서
        // 만든다(ThreadContextResolverTest). 여기서 확인하는 것은 컨트롤러가 ctx.admin() 을 워커로 그대로 넘긴다는 것이다.
        mvc.perform(post("/ui/chat/stream").param("question", "테스트").param("threadId", "t1").param("version", "latest")
                        .param("userId", "root").param("admin", "true").with(csrf()))
                .andExpect(request().asyncStarted());
        verify(streamingAgentService, org.mockito.Mockito.timeout((int) TimeUnit.SECONDS.toMillis(1)))
                .run(org.mockito.ArgumentMatchers.eq("root"), org.mockito.ArgumentMatchers.eq(true), any(), any(), any());

        mvc.perform(post("/ui/chat/stream").param("question", "테스트").param("threadId", "t1").param("version", "latest")
                        .param("userId", "guest").with(csrf()))
                .andExpect(request().asyncStarted());
        verify(streamingAgentService, org.mockito.Mockito.timeout((int) TimeUnit.SECONDS.toMillis(1)))
                .run(org.mockito.ArgumentMatchers.eq("guest"), org.mockito.ArgumentMatchers.eq(false), any(), any(), any());
    }

    /**
     * 회귀 — 8자보다 짧은 thread id 로 채팅 페이지가 500 이 되던 사고.
     *
     * <p>사이드바가 id 를 8자로 줄여 보여주는데, 그 자르기를 템플릿이
     * {@code #strings.substring(meta.threadId, 0, 8)} 으로 직접 하고 있었다. 스레드 id 는 보통
     * UUID 지만 전부 그렇지는 않아서, 실배포에 있던 레거시 스레드 {@code "default"}(7자)를 열면
     * {@code StringIndexOutOfBoundsException} 이 나고 페이지 전체가 죽었다.
     *
     * <p>단위 테스트({@code ThreadMetaTest.shortThreadId_*})만으로는 이 사고를 잡을 수 없다 —
     * 터진 곳이 템플릿이었기 때문에, 실제로 렌더까지 가는 이 테스트가 함께 있어야 한다.
     */
    @Test
    @DisplayName("GET /chat/{threadId} — id가 8자보다 짧아도 페이지가 렌더된다 (500 회귀)")
    void chat_shortThreadId_rendersWithoutError() throws Exception {
        when(threadMetaService.findById(any(), eq("default"))).thenReturn(Optional.of(
                new ThreadMeta("default", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("default"))).thenReturn(List.of());

        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);

        mvc.perform(get("/chat/default").with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(view().name("chat"))
                .andExpect(content().string(containsString("default")));
    }

    @Test
    @DisplayName("다시 연 대화의 출처 — 문서가 고쳐져 장 번호가 바뀌었으면 답변 당시의 번호를 덧붙이고, 그대로면 붙이지 않는다")
    void reopenedChat_showsTheChapterNumberAtAnswerTime() throws Exception {
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "질문", "## 요약\n답변", null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        SourceRef moved = new SourceRef("가이드.docx | ch 2.1.4", "본문", "c1", "d1", null).withPositionThen("2.1.3");
        SourceRef same = new SourceRef("가이드.docx | ch 3.1", "본문", "c2", "d1", null);
        SourceRef used = new SourceRef("util.md | ch 26.20", "본문", "c3", "d2", null).withSections(List.of(
                new com.example.ragagent.model.UsedSection("26.20", "메서드: a(\"x\")"), new com.example.ragagent.model.UsedSection("26.21", "메서드: b")));
        when(retrievalMetricsService.enrich(any())).thenReturn(java.util.Map.of(1L, List.of(moved, same, used)));
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);

        String ko = mvc.perform(get("/chat/thread-01").with(user(principal)).locale(java.util.Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(ko).contains(">가이드.docx | ch 2.1.4 (답변 당시 2.1.3)</a>").contains(">가이드.docx | ch 3.1</a>");
        assertThat(ko).as("쓴 절의 제목은 원문 보기가 자리를 찾는 데 쓴다").contains(">util.md | ch 26.20, 26.21</a>").contains("data-sections=\"메서드: a(&quot;x&quot;)\n메서드: b\"");
        assertThat(ko.split("data-sections=\"", -1)).as("절을 가리지 못한 출처에는 없다").hasSizeLessThan(5);
        assertThat(ko).as("화면 스크립트가 쓰는 문구 — 자리표시자가 그대로 나간다").containsPattern("SOURCE_POSITION_THEN = \"\\([^\"]* \\{0}\\)\";");
    }

    /** C(응용) 턴 — 검증 통과(생성) + 발명된 이름 하나. */
    private ChatResponse creativeResponse() {
        return new ChatResponse(
                "## 구현\n생성된 코드", "manual",
                List.of(), List.of(),
                120, 80, 2, 0.42,
                null, "local", 1L,
                true, null, "포트는 환경마다 다릅니다", null,
                true, List.of("parseDateEx"), null, "C");
    }

    @Test
    @DisplayName("축소 안내는 새로고침 전후가 같다 — 출처 목록은 줄지 않으므로 이 줄이 유일한 단서다")
    void budgetNote_survivesPageReload() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        String note = "컨텍스트 한도로 검색된 문서 10개 중 6개만 사용했습니다.";

        // ① 방금 보낸 메시지 (HTMX 폴백 프래그먼트)
        when(agentService.chat(any(), any())).thenReturn(new ChatResponse(
                "## 요약\n답변", "manual", List.of(), List.of(),
                120, 80, 2, 0.42, null, "local", 1L,
                true, null, null, note,
                false, List.of(), null, "N"));
        String justSent = mvc.perform(post("/ui/chat")
                        .param("question", "질문")
                        .param("threadId", "thread-01")
                        .param("version", "latest")
                        .with(user(principal)).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // ② 새로고침 후 (chat.html 의 기록 루프 — 저장해 둔 스냅샷으로 되살린다)
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "질문", "## 요약\n답변",
                        null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        when(memoryService.getVerifications(List.of(1L))).thenReturn(java.util.Map.of(
                1L, new VerificationSnapshot(true, false, null, null, List.of(), note)));
        String afterReload = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(justSent).as("방금 보낸 응답에 축소 안내가 없다").contains(note);
        assertThat(afterReload).as("새로고침 후 축소 안내가 사라졌다").contains(note);
    }

    @Test
    @DisplayName("검색어 재작성 안내는 새로고침 전후가 같다 — 질문 버블에는 원문이 그대로 남는다 (§10.12)")
    void condensedQuestion_survivesPageReload() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        String condensed = "SSE 타임아웃 설정은 어디에 있어?";

        // ① 방금 보낸 메시지 (HTMX 폴백 프래그먼트)
        when(agentService.chat(any(), any())).thenReturn(new ChatResponse(
                "## 요약\n답변", "usage", List.of(), List.of(),
                120, 80, 2, 0.42, null, "local", 1L,
                true, null, null, null,
                false, List.of(), condensed, "N"));
        String justSent = mvc.perform(post("/ui/chat")
                        .param("question", "그거 어디야?")
                        .param("threadId", "thread-01")
                        .param("version", "latest")
                        .with(user(principal)).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // ② 새로고침 후 (chat.html 의 기록 루프 — 저장해 둔 스냅샷으로 되살린다)
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "그거 어디야?", "## 요약\n답변",
                        null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        when(memoryService.getVerifications(List.of(1L))).thenReturn(java.util.Map.of(
                1L, new VerificationSnapshot(true, false, null, null, List.of(), null, condensed)));
        String afterReload = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 잘못된 재작성은 화면에 "나쁜 검색어"가 아니라 "엉뚱한 답변"으로만 보인다 — 이 줄이
        // 사라지면 새로고침 뒤에는 원인을 짚을 방법이 아예 없다.
        assertThat(justSent).as("방금 보낸 응답에 재작성된 검색어가 없다").contains(condensed);
        assertThat(afterReload).as("새로고침 후 재작성된 검색어가 사라졌다").contains(condensed);
        // 진단 설정(ui.retrieval-metrics-enabled)과 무관하게 항상 보인다 — 숨김 클래스가 붙지 않는다.
        assertThat(justSent).contains("condensed-question small text-muted mt-2\"").doesNotContain("condensed-question small text-muted mt-2 d-none");
        assertThat(afterReload).contains("condensed-question small text-muted mt-2\"").doesNotContain("condensed-question small text-muted mt-2 d-none");
    }

    @Test
    @DisplayName("배지는 새로고침 전후가 같다 — 방금 보낸 응답과 되살린 기록이 같은 문구를 낸다 (§6.24 Step 4-b)")
    void verificationBadges_survivePageReload() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);

        // ① 방금 보낸 메시지 (HTMX 폴백 프래그먼트)
        when(agentService.chat(any(), any())).thenReturn(creativeResponse());
        String justSent = mvc.perform(post("/ui/chat")
                        .param("question", "날짜 함수로 예제 만들어줘")
                        .param("threadId", "thread-01")
                        .param("version", "latest")
                        .param("routingMode", "COST_FIRST")
                        .param("responseMode", "C")
                        .with(user(principal)).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // ② 새로고침 후 (chat.html 의 기록 루프 — 저장해 둔 검증 결과로 되살린다)
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "날짜 함수로 예제 만들어줘", "## 구현\n생성된 코드",
                        null, null, 0, 0, 0, "local", 1, null, "C", null, false)));
        when(memoryService.getVerifications(List.of(1L))).thenReturn(java.util.Map.of(
                1L, new VerificationSnapshot(true, true, null, "포트는 환경마다 다릅니다",
                        List.of("parseDateEx"), null)));
        String afterReload = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 세 신호가 양쪽에 모두 있어야 한다. 예전에는 기록 쪽이 검증 배지를 아예 렌더하지 않아
        // 새로고침 한 번으로 "문서 밖 이름" 경고가 사라졌다 — C 에서 그것은 안전 신호다.
        // 렌더된 마크업만 겨냥한다 — 두 템플릿 모두 HTML 주석에 배지 문구를 설명으로 적어 두고
        // 있어서, 평문으로 대조하면 주석이 걸려 통과해 버린다(실제로 그렇게 한 번 새 통과했다).
        for (String signal : new String[]{">생성<", "문서 밖 이름", "parseDateEx", "포트는 환경마다 다릅니다"}) {
            assertThat(justSent).as("방금 보낸 응답에 '%s' 가 없다", signal).contains(signal);
            assertThat(afterReload).as("새로고침 후 '%s' 가 사라졌다", signal).contains(signal);
        }
        // 생성 배지는 초록 '검증됨' 이 아니라 파랑이다 — 통과한 검증의 질문 자체가 다르기 때문이다.
        // 부정 신호도 렌더된 배지 문구로 잡는다: bg-success 는 페이지 전체(사이드바 등)에서도 쓰이고,
        // 평문 '검증됨' 은 템플릿 주석에도 있어 둘 다 이 대조에는 쓸 수 없다.
        assertThat(justSent).contains("bg-primary").doesNotContain(">검증됨<");
        assertThat(afterReload).contains("bg-primary").doesNotContain(">검증됨<");
        // 메타데이터 줄도 같은 클래스 하나로 그린다(스트리밍 경로 chat-stream.js 도 같은 클래스) — 예전엔 두
        // 템플릿이 인라인 style 로 0.72rem/0.68rem 을 따로 달아 같은 줄이 새로고침 전후로 크기가 달랐다.
        assertThat(justSent).contains("class=\"text-muted bubble-meta\"");
        assertThat(afterReload).contains("class=\"text-muted bubble-meta\"");
    }

    @Test
    @DisplayName("검증 기록이 없는 턴은 기록에서 배지를 띄우지 않는다 (구 데이터 하위호환)")
    void turnsWithoutVerification_renderNoBadge() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "q", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        when(memoryService.getVerifications(List.of(1L))).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 이 컬럼이 생기기 전의 모든 턴이 이 상태다 — 배지가 없는 예전 화면 그대로여야 한다.
        // (평문 '검증됨' 은 주석에도 있으므로 렌더된 배지 마크업으로 대조한다.)
        assertThat(html).doesNotContain(">검증됨<", ">생성<", ">미검증<", "문서 밖 이름");
    }

    @Test
    @DisplayName("대화 기록의 질문 앞에 '[RS] 질문' 두 글자 표기가 붙는다 — 앞이 검색 축, 뒤가 성격")
    void historyQuestionsCarryTheResponseModePrefix() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "요약 질문", "a", null, null, 0, 0, 0, "local", 1, null, "S", null, false),
                new MemoryRepository.Turn(2L, "응용 질문", "a", null, null, 0, 0, 0, "local", 1, null, "C", null, false),
                new MemoryRepository.Turn(3L, "옛 기록 질문", "a", null, null, 0, 0, 0, "local", 1, null, "M", null, false),
                new MemoryRepository.Turn(4L, "모드 없는 질문", "a", null, null, 0, 0, 0, "local", 1, null, null, null, false),
                // Direct 로 물은 턴 — 예전 표기로는 RAG 와 구별할 수단이 화면 어디에도 없었다.
                new MemoryRepository.Turn(5L, "직답 질문", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, true),
                new MemoryRepository.Turn(6L, "직답 요약 질문", "a", null, null, 0, 0, 0, "local", 1, null, "S", null, true)));
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("[RS] ", "[RC] ", "[DN] ", "[DS] ");
        // 구 M/L 과 NULL 은 ResponseMode.parse 를 거쳐 N 으로 읽힌다 — 표기가 저장값이 아니라
        // '그 턴이 실제로 답한 방식'을 가리켜야 하므로 화면에도 N 으로 나와야 한다.
        assertThat(html).as("구 M 기록이 그대로 노출되면 안 된다")
                .doesNotContain("[M] ", "[L] ", "[null] ", "[RM] ", "[RL] ", "[Rnull] ");
        // 한 글자 표기가 남아 있으면 검색 축을 잃은 것이다 — 렌더러가 넷이라 하나만 빠지기 쉽다.
        assertThat(html).doesNotContain("[S] ", "[N] ", "[C] ");
        assertThat(html).contains("data-response-mode=\"RN\"", "data-response-mode=\"DS\"");

        // 질문 원본에는 표기가 섞이지 않는다 — data-question 은 추천/재사용이 쓰는 값이라,
        // 여기에 대괄호가 끼면 그 소비자들에게 그대로 딸려간다.
        assertThat(html).contains("data-question=\"요약 질문\"");
    }

    @Test
    @DisplayName("좋아요가 무동작인 모드(S)에서는 대화 기록의 👍가 비활성으로, 사유와 함께 그려진다")
    void likeButtonIsDisabledWithReason_whenModeIsNotProposable() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "q", "a", null, null, 0, 0, 0, "local", 1, null, "S", null, false),
                new MemoryRepository.Turn(2L, "q2", "a2", null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 사유 문구가 실제로 해석돼야 한다 — 템플릿이 #{${turn.submissionBlockedMessageKey}} 로
        // 키를 변수에서 읽으므로, 이 표기가 깨지면 예외가 아니라 ??key_ko?? 가 화면에 찍힌다.
        assertThat(html).contains("지식 제안으로 등록할 수 없습니다");
        assertThat(html).doesNotContain("??feedback.like.disabled");
        // S 턴의 👍 는 disabled 로, N 턴의 👍 는 평소대로.
        assertThat(html).contains("feedback-btn opacity-50");
        assertThat(html).contains("data-feedback=\"LIKE\"");
        // 싫어요는 모드와 무관하게 살아 있어야 한다 — 이 수정이 건드리는 것은 좋아요뿐이다.
        assertThat(html).contains("data-feedback=\"DISLIKE\"");
    }

    @Test
    @DisplayName("§10.11 — 채팅에는 큐레이션 상태가 없다(연필·임베딩 실패 배지 제거), 대신 등록 확인 문구가 실린다")
    void chatShowsNoCurationState_andCarriesTheProposeConfirm() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "q", "a", null, null, 0, 0, 0, "local", 1, "LIKE", "N", null, false)));
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 등록·수정·철회는 전부 지식 제안 페이지에서 일어난다 — 좋아요한 턴에도 연필이 없다.
        assertThat(html).doesNotContain("curated-edit-btn");
        assertThat(html).doesNotContain("curatedEditOffcanvas");
        // 좋아요 클릭이 먼저 묻는 문구가 I18N 으로 실렸는지. base.html 의 JS 인라이닝이 죽으면
        // (th:inline 누락 등) 예외가 아니라 하드코딩된 영어 기본값이 조용히 그대로 남는다 —
        // 그래서 "번역이 들어왔다"가 아니라 "기본값이 치환됐다"를 본다(CLAUDE.md 의 그 함정).
        assertThat(html).contains("proposeConfirm:");
        assertThat(html).doesNotContain("Submit this answer as a knowledge proposal?");
        assertThat(html).doesNotContain("??confirm.propose");
    }

    /**
     * LaTeX 기호 확장(static/js/markdown-tex-symbols.js)은 전역 marked 에 자신을 등록하므로 marked 보다 뒤에
     * 실려야 한다 — 앞에 오면 marked 가 없어 조용히 아무 일도 하지 않고, 답변에는 다시 $\rightarrow$ 가
     * 글자 그대로 나온다. 그 확장은 base.html 에서만 실리므로 base.html 을 decorate 하는 채팅 페이지로 본다.
     */
    @Test
    @DisplayName("채팅 페이지는 LaTeX 기호 확장을 marked 보다 뒤에 싣는다")
    void chatPageLoadsTexSymbolExtensionAfterMarked() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of());
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        java.util.regex.Matcher marked = java.util.regex.Pattern.compile("<script[^>]+lib/marked\\.umd\\.js").matcher(html);
        java.util.regex.Matcher tex = java.util.regex.Pattern.compile("<script[^>]+markdown-tex-symbols").matcher(html);
        assertThat(marked.find()).as("marked 를 싣는 script 태그").isTrue();
        assertThat(tex.find()).as("LaTeX 기호 확장을 싣는 script 태그").isTrue();
        assertThat(tex.start()).as("확장은 marked 보다 뒤에 실려야 한다").isGreaterThan(marked.start());
        // 질문 추천이 URL 에 싣는 입력 길이 상한 — 서버 상수가 인라이닝됐는지(주석 안에 갇힌 기본값이 아니라).
        assertThat(html).contains("const SUGGEST_MAX_QUERY_CHARS = "
                + com.example.ragagent.service.QuestionReuseService.SUGGEST_MAX_QUERY_CHARS + ";");
    }

    /**
     * 재사용 턴이 새 대화의 첫 메시지일 때의 회귀. 예전에는 thread_meta 행 없이 턴만 저장해서 —
     * HTMX/SSE 경로와 달리 getOrCreate 를 부르지 않았다 — 사이드바에 안 뜨고 새로고침하면
     * 대화가 비어 보였다(일반 메시지를 한 번 보내야 나타났다).
     */
    @Test
    @DisplayName("POST /api/v1/questions/reuse — 턴을 저장하기 전에 thread_meta 를 먼저 보장한다")
    void reuse_createsThreadMetaBeforeSavingTurn() throws Exception {
        when(questionReuseService.reuseLookup(eq(42L), any()))
                .thenReturn(new com.example.ragagent.service.QuestionReuseService.ReuseLookup(
                        true, null, 42L, "sqlite 연결 설정 방법", "## 요약\n답변", "t-old", List.of("c1"),
                        "N", false, ""));
        when(memoryService.addTurn(any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any(), org.mockito.ArgumentMatchers.anyInt(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(99L);

        mvc.perform(post("/api/v1/questions/reuse")
                        .param("turnId", "42")
                        .param("threadId", "t-new")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"reused\":true")));

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(threadMetaService, memoryService);
        inOrder.verify(threadMetaService).getOrCreate(any(), eq("t-new"), eq("latest"));
        inOrder.verify(memoryService).addTurn(any(), eq("t-new"), eq("sqlite 연결 설정 방법"), eq(""), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), eq("db-reuse"), org.mockito.ArgumentMatchers.anyInt(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), eq(42L));
        verify(threadMetaService).generateTitleAsync(any(), eq("t-new"), eq("latest"), eq("sqlite 연결 설정 방법"));
        // 재사용 턴의 질문은 이미 다듬은 문장이다 — 사본을 한 번 더 저장하지 않고 "시도함" 표시만 남긴다.
        verify(memoryService).markClarifiedQuestionTried(99L);
    }

    @Test
    @DisplayName("문서 버전 칸 — 새 대화는 열려 있고(링크가 고른 버전으로 시작), 메시지가 있는 대화는 잠기며 다른 버전으로 새 대화를 연다")
    void versionSelectLocksAfterTheFirstMessage() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("t9"))).thenReturn(Optional.of(
                new ThreadMeta("t9", "u", "제목", "9.0", "now", "now", "COST_FIRST", "")));
        String single = mvc.perform(get("/").with(user(principal))).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(single).doesNotContain("id=\"version-new-chat\"")
                .contains("name=\"version\" value=\"latest\"");

        com.example.ragagent.service.DocumentVersions versions = org.mockito.Mockito.mock(com.example.ragagent.service.DocumentVersions.class);
        when(versions.multiple()).thenReturn(true);
        when(versions.names()).thenReturn(List.of("9.0", "10.0"));
        when(versions.defaultName()).thenReturn("9.0");
        when(versions.resolve(any())).thenAnswer(inv -> inv.getArgument(0) == null ? "9.0" : inv.getArgument(0));
        controller.setDocumentVersions(versions);
        advice.setDocumentVersions(versions);
        try {
            String fresh = mvc.perform(get("/").with(user(principal)).param("version", "10.0")).andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(fresh).contains("name=\"version\" value=\"10.0\"")
                    .doesNotContainPattern("id=\"version-input\"[^>]*disabled")
                    .containsPattern("class=\"dropdown d-none\" id=\"version-new-chat\"");
            org.assertj.core.api.Assertions.assertThat(mvc.perform(get("/").with(user(principal)).param("version", "없는 버전")).andReturn().getResponse().getContentAsString())
                    .contains("name=\"version\" value=\"9.0\"");

            String open = mvc.perform(get("/chat/t9").with(user(principal))).andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(open).containsPattern("id=\"version-input\"[^>]*disabled")
                    .containsPattern("class=\"dropdown\" id=\"version-new-chat\"")
                    .contains("href=\"/?version=10.0\"")
                    .containsPattern("<li class=\"d-none\">\\s*<a[^>]*data-version=\"9.0\"");
        } finally {
            controller.setDocumentVersions(com.example.ragagent.service.DocumentVersions.latestOnly());
            advice.setDocumentVersions(null);
        }
    }

    @Test
    @DisplayName("대화 하나에 버전 하나 — 폼이 다른 버전을 보내도 저장된 대화의 버전으로 묻고 재사용한다")
    void conversationVersionBeatsTheForm() throws Exception {
        when(threadMetaService.findById(any(), eq("t9"))).thenReturn(Optional.of(
                new ThreadMeta("t9", "u", "제목", "9.0", "now", "now", "COST_FIRST", "")));
        when(questionReuseService.reuseLookup(eq(42L), any())).thenReturn(
                new com.example.ragagent.service.QuestionReuseService.ReuseLookup(false, "x", null, "q", null, null, List.of(), null, false, ""));

        mvc.perform(post("/ui/chat").param("question", "포트는?").param("threadId", "t9").param("version", "10.0").with(csrf()));
        org.mockito.ArgumentCaptor<com.example.ragagent.model.ChatRequest> asked =
                org.mockito.ArgumentCaptor.forClass(com.example.ragagent.model.ChatRequest.class);
        verify(agentService).chat(any(), asked.capture());
        org.assertj.core.api.Assertions.assertThat(asked.getValue().version()).isEqualTo("9.0");
        verify(threadMetaService).getOrCreate(any(), eq("t9"), eq("9.0"));

        mvc.perform(post("/api/v1/questions/reuse").param("turnId", "42").param("threadId", "t9").param("version", "10.0").with(csrf()));
        verify(questionReuseService).reuseLookup(42L, "9.0");
        mvc.perform(get("/api/v1/questions/suggest").param("q", "포트").param("threadId", "새 대화").param("version", "10.0"));
        verify(questionReuseService).suggest(any(), eq("새 대화"), eq("10.0"), eq("포트"), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("§6.31 — 원본이 이력 제외로 답했으면 재사용 턴에도 그 표시를 복사하고 응답에 싣는다")
    void reuse_copiesTheHistoryExclusion() throws Exception {
        when(questionReuseService.reuseLookup(eq(42L), any()))
                .thenReturn(new com.example.ragagent.service.QuestionReuseService.ReuseLookup(
                        true, null, 42L, "sqlite 연결 설정 방법", "## 요약\n답변", "t-old", List.of("c1"),
                        "N", false, "", true));
        when(memoryService.addTurn(any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any(), org.mockito.ArgumentMatchers.anyInt(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(99L);

        mvc.perform(post("/api/v1/questions/reuse")
                        .param("turnId", "42").param("threadId", "t-new").param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"excludeHistory\":true")));

        verify(memoryService).markHistoryExcluded(99L);
    }

    @Test
    @DisplayName("§6.31 — 이력 제외로 답한 턴의 질문 버블에만 표시가 붙고, 두 글자 표기·data-question 에는 섞이지 않는다")
    void historyExcludedTurnCarriesItsOwnMark() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "평소 질문", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, false),
                new MemoryRepository.Turn(2L, "이력 뺀 질문", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, false, true)));
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 입력줄의 체크박스와 숨은 필드 — 기본 꺼짐
        assertThat(html).contains("id=\"exclude-history-toggle\"", "name=\"excludeHistory\" value=\"false\"");
        // 기록 루프의 표시는 켠 턴 하나에만
        assertThat(html.split("<span class=\"bubble-user-flag\"", -1)).as("표시가 정확히 하나").hasSize(2);
        assertThat(html).contains("data-question=\"이력 뺀 질문\"", "data-response-mode=\"RN\"");
    }

    /**
     * 답변 뒤에 다듬은 질문은 원문과 다를 때만 원문 아래 괄호 줄로 보이고, 질문 내비게이션이 읽을
     * data-clarified-question 도 그때만 심긴다(같은지 판정은 컨트롤러 한 곳 — PostAnswerService.differs).
     */
    @Test
    @DisplayName("대화 기록 — 다듬은 질문이 원문과 다른 턴에만 '(다듬은 질문)' 줄과 data-clarified-question 이 붙는다")
    void chatPageShowsTheClarifiedQuestionOnlyWhenItDiffers() throws Exception {
        AppUserDetails principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        when(threadMetaService.findById(any(), eq("thread-01"))).thenReturn(Optional.of(
                new ThreadMeta("thread-01", "user", "제목", "latest", "now", "now", "COST_FIRST", "")));
        when(memoryService.getTurns(any(), eq("thread-01"))).thenReturn(List.of(
                new MemoryRepository.Turn(1L, "그거 어떻게 설정해?", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, false),
                new MemoryRepository.Turn(2L, "SSE 타임아웃?", "a", null, null, 0, 0, 0, "local", 1, null, "N", null, false)));
        when(memoryService.getVerifications(any())).thenReturn(java.util.Map.of());
        when(memoryService.getClarifiedQuestions(any())).thenReturn(java.util.Map.of(
                1L, "MCI 연동 타임아웃은 어떻게 설정하나요?",
                2L, "SSE 타임아웃"));   // 끝 문장부호만 다르다 — 같은 질문

        String html = mvc.perform(get("/chat/thread-01").with(user(principal)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("data-clarified-question=\"MCI 연동 타임아웃은 어떻게 설정하나요?\"");
        assertThat(html).contains("(MCI 연동 타임아웃은 어떻게 설정하나요?)");
        assertThat(html).doesNotContain("data-clarified-question=\"SSE 타임아웃\"");
        assertThat(html).doesNotContain("(SSE 타임아웃)");
        // 원문은 그대로 — data-question 에는 다듬은 질문을 섞지 않는다.
        assertThat(html).contains("data-question=\"그거 어떻게 설정해?\"");
    }

    /**
     * 재사용 턴의 모양은 원본 답변의 모양이다. 예전에는 자리표시자('M', direct 0, 태그 없음)를
     * 저장해서 — 5섹션 N 답변을 S 로 골라 둔 채 재사용하면 새로고침 뒤 [RS] 로 찍혔고, 그 턴의
     * 좋아요→지식 제안 프리필은 태그 스코프를 잃었다. 응답에도 같은 값이 실려야 화면이 폼 값 대신
     * 그것으로 그린다(새로고침 전후 표기 일치). 컨트롤러는 서비스가 준 값을 그대로 복사할 뿐이라
     * directMode=true 도 전달 여부만 본다 — 실제로는 리포지토리가 Direct 턴을 후보로 내지 않는다.
     */
    @Test
    @DisplayName("POST /api/v1/questions/reuse — 원본 턴의 응답 모드·Direct 여부·태그 스코프를 복사해 저장하고 응답에도 싣는다")
    void reuse_copiesTheSourceTurnsAnswerShape() throws Exception {
        when(questionReuseService.reuseLookup(eq(7L), any()))
                .thenReturn(new com.example.ragagent.service.QuestionReuseService.ReuseLookup(
                        true, null, 7L, "VPN 접속 방법", "학습 지식으로 쓴 답변", "t-old", List.of(),
                        "N", true, "policy,billing"));
        when(memoryService.addTurn(any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any(), org.mockito.ArgumentMatchers.anyInt(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(100L);

        mvc.perform(post("/api/v1/questions/reuse")
                        .param("turnId", "7")
                        .param("threadId", "t-new")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"responseMode\":\"N\"")))
                .andExpect(content().string(containsString("\"directMode\":true")));

        verify(memoryService).addTurn(any(), eq("t-new"), eq("VPN 접속 방법"), eq(""), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), eq("db-reuse"), org.mockito.ArgumentMatchers.anyInt(),
                eq("N"), eq("policy,billing"), eq(true), eq(7L));
    }

    /** 원본이 구 'M'/'L'·NULL 모드라도 저장은 화면이 읽는 이름(N)으로 — 저장 문자열을 그대로 복사하면 자리표시자가 다시 산다. */
    @Test
    @DisplayName("POST /api/v1/questions/reuse — 원본의 옛 모드 값은 ResponseMode.parse() 를 거쳐 N 으로 저장된다")
    void reuse_normalizesLegacyModeThroughParse() throws Exception {
        when(questionReuseService.reuseLookup(eq(8L), any()))
                .thenReturn(new com.example.ragagent.service.QuestionReuseService.ReuseLookup(
                        true, null, 8L, "질문", "답변", "t-old", List.of(), "M", false, ""));
        when(memoryService.addTurn(any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any(), org.mockito.ArgumentMatchers.anyInt(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(101L);

        mvc.perform(post("/api/v1/questions/reuse")
                        .param("turnId", "8")
                        .param("threadId", "t-new")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"responseMode\":\"N\"")))
                .andExpect(content().string(containsString("\"directMode\":false")));

        verify(memoryService).addTurn(any(), eq("t-new"), eq("질문"), eq(""), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), eq("db-reuse"), org.mockito.ArgumentMatchers.anyInt(),
                eq("N"), eq(""), eq(false), eq(8L));
    }

    @Test
    @DisplayName("POST /ui/chat/stream/skip-images — authenticated owner and turn token")
    void skipImageAnalysis_forwardsOwnerAndTurnToken() throws Exception {
        var resolver = new ThreadContextResolver(new com.example.ragagent.security.SessionCurrentUser());
        when(threadContextResolver.supportsParameter(any())).thenAnswer(call ->
                resolver.supportsParameter(call.getArgument(0)));
        when(threadContextResolver.resolveArgument(any(), any(), any(), any())).thenAnswer(call ->
                resolver.resolveArgument(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3)));
        var principal = new AppUserDetails("id-1", "user@local", "", "User", "USER", true, false);
        mvc.perform(post("/ui/chat/stream/skip-images")
                        .param("skipToken", "turn-token")
                        .param("userId", "not-the-owner")
                        .with(user(principal))
                        .with(csrf()))
                .andExpect(status().isNoContent());

        verify(imageSkipRegistry).requestSkip("id-1", "turn-token");
    }

    @Test
    @DisplayName("POST /ui/chat — 고른 답변 전략을 대화에 남긴다. 비었거나 모르는 값이면 배포의 기본값")
    void postChat_remembersTheRoutingMode() throws Exception {
        when(agentService.chat(any(), any())).thenThrow(new IllegalStateException("여기까지만 본다"));
        when(llmRouter.getDefaultMode()).thenReturn(com.example.ragagent.llm.RoutingMode.QUALITY_FIRST);
        for (String[] c : new String[][] {{"LOCAL_ONLY", "LOCAL_ONLY"}, {"", "QUALITY_FIRST"}, {"nope", "QUALITY_FIRST"}}) {
            org.mockito.Mockito.clearInvocations(threadMetaService);
            mvc.perform(post("/ui/chat").param("question", "포트?").param("threadId", "t-new").param("version", "latest").param("routingMode", c[0]).with(csrf()));
            verify(threadMetaService).rememberRoutingMode(any(), eq("t-new"), eq(com.example.ragagent.llm.RoutingMode.valueOf(c[1])));
        }
    }

    @Test
    @DisplayName("POST /api/v1/chat — routing_mode 를 비우면 배포의 기본값(LLM_ROUTING_MODE)으로 묻는다")
    void chatApi_usesTheDeploymentDefaultMode() throws Exception {
        when(llmRouter.getDefaultMode()).thenReturn(com.example.ragagent.llm.RoutingMode.QUALITY_FIRST);
        mvc.perform(post("/api/v1/chat").contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"question\":\"포트?\"}").with(csrf()));
        verify(agentService).chat(any(), org.mockito.ArgumentMatchers.argThat(r -> r.routingMode() == com.example.ragagent.llm.RoutingMode.QUALITY_FIRST));
    }

    @Test
    @DisplayName("POST /ui/chat/stream — 보는 사람의 언어를 요청 스레드에서 읽어 워커에 넘긴다 (워커에서 읽으면 서버 컴퓨터의 언어다)")
    void streamChat_passesTheViewersLanguage() throws Exception {
        mvc.perform(post("/ui/chat/stream").param("question", "port?").param("threadId", "t1").param("version", "latest").param("locale", "en").with(csrf()));
        verify(streamingAgentService, org.mockito.Mockito.timeout(1000)).run(any(), org.mockito.ArgumentMatchers.anyBoolean(),
                eq(java.util.Locale.ENGLISH), any(), any());

        org.springframework.context.i18n.LocaleContextHolder.setLocale(java.util.Locale.ENGLISH);
        try {
            assertThat(new com.example.ragagent.security.SessionCurrentUser().locale()).isEqualTo(java.util.Locale.ENGLISH);
        } finally {
            org.springframework.context.i18n.LocaleContextHolder.resetLocaleContext();
        }
    }
}
