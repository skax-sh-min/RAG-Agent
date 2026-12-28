package com.example.ragagent.launcher;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.applauncher.spring.AppLauncherAutoConfiguration;
import com.applauncher.spring.LauncherShutdown;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.llm.BackgroundLlmConcurrencyTracker;
import com.example.ragagent.llm.EmbeddingConcurrencyTracker;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RunningWork;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * app-launcher 스타터가 이 앱의 보안 설정(full-auth — CSRF·세션·로그인이 켜진 가장 엄한 모드) 아래에서도 동작하는가, 그리고 이 앱의
 * {@code StopGuard} 들이 정지 확인에 실리는가. 엔드포인트의 확인 규칙(루프백·프록시·토큰) 자체는 스타터의 테스트가 본다.
 */
// 컨트롤러를 하나로 묶는다(비우면 모든 컨트롤러를 올린다) — 런처 엔드포인트는 스타터가 @Bean 으로 등록한다
@WebMvcTest(controllers = com.example.ragagent.controller.UpdateController.class, properties = {"app.auth.enabled=true", "app-launcher.url=http://127.0.0.1:7070",
        "app-launcher.token=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "app-launcher.app-id=rag-agent"})
@ImportAutoConfiguration(AppLauncherAutoConfiguration.class)
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class, LauncherIntegration.class,
        RunningWork.class, BackgroundLlmConcurrencyTracker.class, EmbeddingConcurrencyTracker.class})
@ResourceLock("global-state")
class LauncherIntegrationWebMvcTest {

    private static final String TOKEN = "a".repeat(64);

    @Autowired MockMvc mvc;
    @Autowired RunningWork runningWork;
    @Autowired BackgroundLlmConcurrencyTracker llmCalls;
    @Autowired EmbeddingConcurrencyTracker embeddingCalls;

    @MockitoBean IndexingProgressService indexing;
    @MockitoBean LauncherShutdown shutdown;               // 진짜 종료(System.exit)를 하지 않게
    @MockitoBean AuditLogger auditLogger;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @Test
    @DisplayName("정지 확인 — 로그인·CSRF 없이 토큰만으로 닿고, 인덱싱 중이면 ready:false + 사유")
    void stopCheckReportsIndexing() throws Exception {
        when(indexing.activeWorkerCount()).thenReturn(0);
        mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(content().json("{\"ready\":true}"));

        when(indexing.activeWorkerCount()).thenReturn(2);
        mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(content().json("{\"ready\":false,\"reason\":\"문서 인덱싱 중 (작업 2개)\"}"));
    }

    @Test
    @DisplayName("정지 확인 — 채팅 답변·장부의 작업·한 번짜리 LLM·임베딩 호출도 ready:false, 끝나면 ready:true. 사유는 작업 이름이 호출보다 먼저다")
    void stopCheckReportsChatAndOtherWork() throws Exception {
        embeddingCalls.increment();
        expectBusy("임베딩 호출 중 (1개)");
        llmCalls.increment();
        expectBusy("LLM 호출 중 (1개)");
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.CHAT)) {
            expectBusy("채팅 답변 생성 중 (1개)");
            when(indexing.activeWorkerCount()).thenReturn(1);
            expectBusy("문서 인덱싱 중 (작업 1개)");
            when(indexing.activeWorkerCount()).thenReturn(0);
        }
        llmCalls.decrement();
        embeddingCalls.decrement();
        mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(content().json("{\"ready\":true}"));
    }

    private void expectBusy(String reason) throws Exception {
        mvc.perform(get("/internal/launcher/stop-check").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(content().json("{\"ready\":false,\"reason\":\"" + reason + "\"}"));
    }

    @Test
    @DisplayName("상태 확인(자동 등록한 앱의 health.url) — 로그인도 토큰도 없이 200, 프록시를 거친 요청은 403")
    void healthNeedsNoToken() throws Exception {
        mvc.perform(get("/internal/launcher/health"))
                .andExpect(status().isOk()).andExpect(content().json("{\"status\":\"UP\"}"));
        mvc.perform(get("/internal/launcher/health").header("X-Forwarded-For", "203.0.113.9")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("정상 종료 — 202, 종료를 예약하고 감사 로그를 남긴다. 토큰이 틀리면 403 이고 아무것도 하지 않는다")
    void shutdownIsAuditedAndGuarded() throws Exception {
        mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", "b".repeat(64))).andExpect(status().isForbidden());
        verify(shutdown, never()).exitLater(anyString());

        mvc.perform(post("/internal/launcher/shutdown").header("X-Launcher-Token", TOKEN)).andExpect(status().isAccepted());
        verify(shutdown).exitLater(anyString());
        verify(auditLogger).log(eq("launcher.shutdown"), eq("-"), anyMap());
    }
}
