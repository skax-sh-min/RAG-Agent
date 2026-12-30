package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.llm.CircuitBreaker;
import com.example.ragagent.llm.BackgroundLlmConcurrencyTracker;
import com.example.ragagent.llm.EmbeddingConcurrencyTracker;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.repository.LlmUsageRepository;
import com.example.ragagent.service.CuratedQaService;
import com.example.ragagent.service.MemoryService;
import com.example.ragagent.service.ThreadMetaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.example.ragagent.llm.LlmProvider;
import com.example.ragagent.llm.ProviderRole;
import com.example.ragagent.llm.TaskType;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * QA — OperationsController LLM/embedding usage reporting (§6.6) + inactive-provider
 * filtering (§6.7) + orphan surfacing/deletion (§6.8)
 *
 * Verifies the embedding pseudo-provider ("embed", no model in the name, type=EMBEDDING) appears
 * alongside chat providers in all three usage surfaces without disturbing the existing
 * chat provider entries, that unconfigured chat providers are hidden unless they have
 * historical usage, and that genuinely orphaned provider names (not in config at all) are
 * surfaced with a delete affordance that only admins can use.
 */
@WebMvcTest(value = OperationsController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@WithMockUser
@ResourceLock("global-state")
class OperationsControllerUsageTest {

    @Autowired MockMvc mvc;
    @Autowired OperationsController controller;

    @MockitoBean ThreadMetaService threadMetaService;
    @MockitoBean MemoryService memoryService;
    @MockitoBean LlmUsageRepository usageRepo;
    @MockitoBean AppProperties props;
    @MockitoBean CircuitBreaker circuitBreaker;
    @MockitoBean ChatModel chatModel;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean AuditLogger auditLogger;
    @MockitoBean CuratedQaService curatedQaService;
    @MockitoBean LlmRouter llmRouter;
    @MockitoBean EmbeddingConcurrencyTracker embeddingConcurrencyTracker;
    @MockitoBean BackgroundLlmConcurrencyTracker backgroundConcurrencyTracker;

    @BeforeEach
    void setUp() {
        var chatProvider = new AppProperties.ProviderConfig(
                "local", "http://localhost:1234/v1", "sk-fake", "gemma", "BOTH", "LOCAL", 0, true, null, null, null);
        when(props.llmSafe()).thenReturn(new AppProperties.LlmConfig(
                List.of(chatProvider), 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1));
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(
                "http://localhost:1234/v1", null, "nomic-embed", 768, 10, 120, true, 0, List.of(), 1));
        when(circuitBreaker.getBlockedProviders()).thenReturn(Map.of());

        var zero = new LlmUsageRepository.PeriodSummary(0, 0, 0);
        when(usageRepo.getDaily(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getWeekly(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getMonthly(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getDailyHistory(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
        // Prefix-based aggregation (BACKGROUND category merging) — same "anyString → zero" default
        // as the exact-name stubs above, so any test whose usedProviders() happens to include a
        // background-prefixed name doesn't NPE rendering a card/row for it.
        when(usageRepo.getDailyByPrefix(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getWeeklyByPrefix(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getMonthlyByPrefix(org.mockito.ArgumentMatchers.anyString())).thenReturn(zero);
        when(usageRepo.getDailyHistoryByPrefix(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("GET /api/v1/llm/usage — 임베딩 행은 이름·집계 키 모두 embed, 모델명은 model 에만")
    void usageReport_includesEmbeddingRow() throws Exception {
        when(usageRepo.getDaily("embed"))
                .thenReturn(new LlmUsageRepository.PeriodSummary(42, 0, 3));

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].provider").value("local"))
                .andExpect(jsonPath("$[1].provider").value("embed"))
                .andExpect(jsonPath("$[1].type").value("EMBEDDING"))
                .andExpect(jsonPath("$[1].model").value("nomic-embed"))
                .andExpect(jsonPath("$[1].daily.inputTokens").value(42))
                .andExpect(jsonPath("$[1].blockedUntil").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — LOCAL priority=1 프로바이더가 있으면 inUse/capacity 를 반환한다")
    void concurrency_available_returnsInUseAndCapacity() throws Exception {
        when(llmRouter.localTier1Concurrency())
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(2, 6)));

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.inUse").value(2))
                .andExpect(jsonPath("$.capacity").value(6))
                .andExpect(jsonPath("$.blockedSeconds").value(0));
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — 닿는 서버만 세고, LLM·임베딩 상태를 함께 낸다")
    void concurrency_countsReachableServersAndCarriesStates() throws Exception {
        var watch = org.mockito.Mockito.mock(com.example.ragagent.llm.ModelServerWatch.class);
        when(watch.localLlm()).thenReturn(com.example.ragagent.llm.ModelServerWatch.State.OK);
        when(watch.embedding()).thenReturn(com.example.ragagent.llm.ModelServerWatch.State.DOWN);
        when(llmRouter.localTier1Concurrency(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(0, 3)));
        controller.setServerWatch(watch);
        try {
            mvc.perform(get("/api/v1/llm/concurrency"))
                    .andExpect(jsonPath("$.capacity").value(3))
                    .andExpect(jsonPath("$.llm").value("OK"))
                    .andExpect(jsonPath("$.embedding").value("DOWN"));
            org.mockito.Mockito.verify(watch).refreshIfStale();
        } finally {
            controller.setServerWatch(null);
        }
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — 서킷 브레이커 차단 잔여 초를 함께 낸다 (헤더 표시기의 '차단 중 4s')")
    void concurrency_carriesBlockedSeconds() throws Exception {
        when(llmRouter.localTier1Concurrency())
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(3, 3, 4)));

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blockedSeconds").value(4));
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — LOCAL priority=1 프로바이더가 없으면 available=false 만 반환한다")
    void concurrency_unavailable_returnsAvailableFalse() throws Exception {
        when(llmRouter.localTier1Concurrency()).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.inUse").doesNotExist())
                .andExpect(jsonPath("$.capacity").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — 임베딩 in-flight 값이 inUse 에 합산된다")
    void concurrency_foldsInEmbeddingActivity() throws Exception {
        when(llmRouter.localTier1Concurrency())
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(1, 6)));
        when(embeddingConcurrencyTracker.get()).thenReturn(2);

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.inUse").value(3)) // 1(chat) + 2(embedding)
                .andExpect(jsonPath("$.capacity").value(6));
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — chat+임베딩 합계가 capacity 를 넘으면 capacity 로 clamp 된다")
    void concurrency_clampsCombinedTotalAtCapacity() throws Exception {
        when(llmRouter.localTier1Concurrency())
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(2, 3)));
        when(embeddingConcurrencyTracker.get()).thenReturn(5); // 2+5=7 > capacity(3)

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.inUse").value(3)) // capacity 로 clamp
                .andExpect(jsonPath("$.capacity").value(3));
    }

    @Test
    @DisplayName("GET /api/v1/llm/concurrency — 인덱싱/백그라운드 LLM in-flight 값도 inUse 에 합산된다")
    void concurrency_foldsInBackgroundLlmActivity() throws Exception {
        when(llmRouter.localTier1Concurrency())
                .thenReturn(Optional.of(new LlmRouter.ConcurrencySnapshot(0, 6)));
        when(backgroundConcurrencyTracker.get()).thenReturn(2); // e.g. keyword+context extraction in flight

        mvc.perform(get("/api/v1/llm/concurrency"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.inUse").value(2)) // 0(chat) + 2(background)
                .andExpect(jsonPath("$.capacity").value(6));
    }

    @Test
    @DisplayName("GET /api/v1/llm/usage/history — 차트 항목 이름은 embed(모델명 없음)")
    void usageHistory_includesEmbeddingKey() throws Exception {
        when(usageRepo.getDailyHistory(eq("embed"), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(new LlmUsageRepository.DailyRow("2026-09-30", 42, 0, 3)));

        mvc.perform(get("/api/v1/llm/usage/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.local").exists())
                .andExpect(jsonPath("$.embed[0].inputTokens").value(42));
    }

    @Test
    @DisplayName("GET /ui/llm-usage/cards — EMBEDDING 카드 제목은 모델명 없이 embed, 모델명은 본문에만")
    void usageCards_rendersEmbeddingCard() throws Exception {
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("embed:nomic-embed"))))
                .andExpect(content().string(containsString(">embed<")))
                .andExpect(content().string(containsString("nomic-embed")))
                .andExpect(content().string(containsString("EMBEDDING")));
    }

    // ── Background/non-chat LLM usage (summarization, keyword extraction, etc.) ───────────────

    @Test
    @DisplayName("summary:/keyword:/title: 등 백그라운드 사용량은 카테고리별로 병합되어 type=BACKGROUND 로 노출(ORPHAN 아님)")
    void backgroundUsage_mergedByCategory_surfacedWithTypeBackground_notOrphan() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(
                Set.of("summary:local", "keyword:local", "title:local", "title:local-fast"));
        when(usageRepo.usedProviderNamesWithPrefix("title:"))
                .thenReturn(Set.of("title:local", "title:local-fast"));

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                // provider is now the bare category label — the local/local-fast split collapses
                // into one "title" row instead of two ("title:local"/"title:local-fast")
                .andExpect(jsonPath("$[*].provider", org.hamcrest.Matchers.hasItems(
                        "summary", "keyword", "title")))
                .andExpect(jsonPath("$[*].provider", not(org.hamcrest.Matchers.hasItem("title:local"))))
                .andExpect(jsonPath("$[?(@.provider=='summary')].type").value("BACKGROUND"))
                .andExpect(jsonPath("$[?(@.provider=='keyword')].type").value("BACKGROUND"))
                .andExpect(jsonPath("$[?(@.provider=='title')].type").value("BACKGROUND"))
                // model slot repurposed to list which underlying LOCAL provider(s) served the category
                .andExpect(jsonPath("$[?(@.provider=='title')].model").value("local, local-fast"));
        mvc.perform(get("/api/v1/llm/usage/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").exists())
                .andExpect(jsonPath("$.title").exists());
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("summary")))
                .andExpect(content().string(containsString("BACKGROUND")))
                .andExpect(content().string(containsString("local, local-fast")));
    }

    @Test
    @DisplayName("백그라운드 사용량은 삭제 버튼 없음(deletable=false), DELETE 시도해도 orphan 아니라 거부")
    void backgroundUsage_notDeletable() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("summary:local"));

        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("/admin/llm-usage/summary:local"))));

        mvc.perform(delete("/admin/llm-usage/summary:local")
                        .with(csrf())
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isBadRequest());
        verify(usageRepo, never()).deleteByProvider(any());
    }

    // ── §6.7 — inactive (unconfigured) provider filtering ────────────────────

    /** apiKey="" → unconfigured; only shown when usedProviders() contains its name. */
    private void withGhostProvider() {
        var local = new AppProperties.ProviderConfig(
                "local", "http://localhost:1234/v1", "sk-fake", "gemma", "BOTH", "LOCAL", 0, true, null, null, null);
        var ghost = new AppProperties.ProviderConfig(
                "ghost", "https://api.example.com", "", "ghost-model", "TEXT", "NORMAL", 1, true, null, null, null);
        when(props.llmSafe()).thenReturn(new AppProperties.LlmConfig(
                List.of(local, ghost), 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1));
    }

    @Test
    @DisplayName("§6.7 — 미설정(apiKey 없음) + 사용 이력 없는 provider는 카드·표·차트 어디에도 안 보임")
    void unconfiguredProviderWithoutHistory_excludedEverywhere() throws Exception {
        withGhostProvider();
        when(usageRepo.usedProviders()).thenReturn(Set.of());

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].provider", not(org.hamcrest.Matchers.hasItem("ghost"))));
        mvc.perform(get("/api/v1/llm/usage/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ghost").doesNotExist());
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("ghost-model"))));
    }

    @Test
    @DisplayName("§6.7 — 미설정이지만 사용 이력 있는 provider는 계속 표시됨(이력 보존)")
    void unconfiguredProviderWithHistory_stillShownEverywhere() throws Exception {
        withGhostProvider();
        when(usageRepo.usedProviders()).thenReturn(Set.of("ghost"));

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].provider", org.hamcrest.Matchers.hasItem("ghost")));
        mvc.perform(get("/api/v1/llm/usage/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ghost").exists());
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ghost-model")));
    }

    @Test
    @DisplayName("§6.7 — 설정된(apiKey 있음) provider는 사용 이력 0이어도 항상 표시(회귀 방지)")
    void configuredProviderWithZeroUsage_alwaysShown() throws Exception {
        withGhostProvider();
        when(usageRepo.usedProviders()).thenReturn(Set.of());

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].provider", org.hamcrest.Matchers.hasItem("local")));
    }

    // ── §6.8 — orphan provider surfacing + admin-only deletion ───────────────

    @Test
    @DisplayName("§6.8 — config에 전혀 없는 이름은 type=ORPHAN 으로 카드·표·차트에 노출된다")
    void orphanChatProviderName_surfacedWithTypeOrphan() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("ancient-model"));

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].provider", org.hamcrest.Matchers.hasItem("ancient-model")))
                .andExpect(jsonPath("$[?(@.provider=='ancient-model')].type").value("ORPHAN"));
        mvc.perform(get("/api/v1/llm/usage/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['ancient-model']").exists());
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ancient-model")))
                .andExpect(content().string(containsString("/admin/llm-usage/ancient-model")));
    }

    @Test
    @DisplayName("§6.8 — 임베딩 이력은 ORPHAN 이 되지 않는다: 모델명이 바뀌어도 같은 embed 한 줄")
    void embeddingUsage_isNeverOrphan_evenAfterModelChange() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("embed"));
        // 이력은 옛 모델 시절에 쌓였고 지금 설정은 다른 모델 — 예전에는 이 차이가 ORPHAN 카드를 만들었다.
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(
                "http://localhost:1234/v1", null, "bge-m3", 1024, 10, 120, true, 0, List.of(), 1));

        mvc.perform(get("/api/v1/llm/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.provider=='embed')].type").value("EMBEDDING"))
                .andExpect(jsonPath("$[?(@.provider=='embed')].model").value("bge-m3"))
                .andExpect(jsonPath("$[?(@.type=='ORPHAN')]").isEmpty());
        mvc.perform(get("/ui/llm-usage/cards"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("ORPHAN"))));
    }

    @Test
    @DisplayName("§6.8 — DELETE 성공: repo 삭제 호출 + AuditLogger 기록 + 카드에서 사라짐")
    void deleteOrphan_success() throws Exception {
        when(usageRepo.usedProviders())
                .thenReturn(Set.of("ancient-model"))  // guard check inside deleteOrphanUsage()
                .thenReturn(Set.of());                // buildProviderReports() rebuild after delete
        when(usageRepo.deleteByProvider("ancient-model")).thenReturn(3);

        mvc.perform(delete("/admin/llm-usage/ancient-model")
                        .with(csrf())
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("ancient-model"))));

        verify(usageRepo).deleteByProvider("ancient-model");
        verify(auditLogger).log(eq("llm-usage.delete-orphan"), eq("ancient-model"), any());
    }

    @Test
    @DisplayName("§6.8 — 아직 config에 있는 provider 는 삭제 거부(400), repo 삭제 미호출")
    void deleteNonOrphan_rejected() throws Exception {
        mvc.perform(delete("/admin/llm-usage/local")
                        .with(csrf())
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isBadRequest());

        verify(usageRepo, never()).deleteByProvider(any());
    }

    @Test
    @DisplayName("§6.8 — 임베딩 이력(embed)은 삭제 거부(400), repo 삭제 미호출")
    void deleteLiveEmbeddingRow_rejected() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("embed"));

        mvc.perform(delete("/admin/llm-usage/embed")
                        .with(csrf())
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isBadRequest());

        verify(usageRepo, never()).deleteByProvider(any());
    }

    @Test
    @DisplayName("§6.8 — ADMIN 권한 없으면 403, repo 삭제 미호출")
    void deleteWithoutAdminRole_forbidden() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("ancient-model"));

        mvc.perform(delete("/admin/llm-usage/ancient-model").with(csrf())) // class-level @WithMockUser = ROLE_USER
                .andExpect(status().isForbidden());

        verify(usageRepo, never()).deleteByProvider(any());
    }

    @Test
    @DisplayName("§6.8 — CSRF 토큰 누락 시 거부(403)")
    void deleteWithoutCsrf_rejected() throws Exception {
        when(usageRepo.usedProviders()).thenReturn(Set.of("ancient-model"));

        mvc.perform(delete("/admin/llm-usage/ancient-model")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());

        verify(usageRepo, never()).deleteByProvider(any());
    }

    // ── GET /api/v1/llm/ping ─────────────────────────────────────────────────────────────

    private HttpServer llmServer;

    @org.junit.jupiter.api.AfterEach
    void stopLlmServer() {
        if (llmServer != null) llmServer.stop(0);
    }

    /** LM Studio 흉내 — /v1/models·/api/v0/models 는 정상, 완성은 인자로 준 상태·본문. */
    private LlmProvider fakeLocalProvider(int completionStatus, String completionBody) throws Exception {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, String> routes = Map.of(
                "/v1/models", "{\"data\":[{\"id\":\"gemma-4-e2b\"}]}",
                "/api/v0/models", "{\"data\":[{\"id\":\"gemma-4-e2b\",\"state\":\"loaded\"}]}",
                "/v1/chat/completions", completionBody);
        llmServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = routes.getOrDefault(path, "{\"error\":\"Unexpected endpoint\"}");
            int status = !routes.containsKey(path) ? 404 : path.endsWith("/chat/completions") ? completionStatus : 200;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        });
        llmServer.start();
        String base = "http://127.0.0.1:" + llmServer.getAddress().getPort() + "/v1";
        return new LlmProvider("local", TaskType.BOTH, ProviderRole.LOCAL, 1, "", base, "gemma-4-e2b", true, chatModel, null);
    }

    @Test
    @DisplayName("GET /api/v1/llm/ping — LOCAL priority=1 프로바이더가 없으면 available=false")
    void ping_unavailable() throws Exception {
        when(llmRouter.localTier1Providers()).thenReturn(List.of());

        mvc.perform(get("/api/v1/llm/ping"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/llm/ping — 정상 서버: 200, 닿음·로드됨, deep 이 아니면 추론은 묻지 않는다; base-url 은 관리자에게만")
    void ping_healthy_shallow() throws Exception {
        LlmProvider p = fakeLocalProvider(200, "{\"choices\":[{\"message\":{\"content\":\"pong\"}}]}");
        when(llmRouter.localTier1Providers()).thenReturn(List.of(p));
        when(circuitBreaker.secondsUntilUnblocked("local")).thenReturn(-1);

        mvc.perform(get("/api/v1/llm/ping"))    // class-level @WithMockUser = ROLE_USER
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.deep").value(false))
                .andExpect(jsonPath("$.providers[0].name").value("local"))
                .andExpect(jsonPath("$.providers[0].reachable").value(true))
                .andExpect(jsonPath("$.providers[0].modelListed").value(true))
                .andExpect(jsonPath("$.providers[0].modelState").value("loaded"))
                .andExpect(jsonPath("$.providers[0].circuitBlockedSeconds").value(0))
                .andExpect(jsonPath("$.providers[0].inference").doesNotExist())
                .andExpect(jsonPath("$.providers[0].baseUrl").doesNotExist());

        mvc.perform(get("/api/v1/llm/ping")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers[0].baseUrl").value(p.baseUrl()));
    }

    /** 그날의 사고 — 서버·모델은 멀쩡해 보이는데 decode 만 500. deep 만 잡고, 스크립트용으로 503 을 낸다. */
    @Test
    @DisplayName("GET /api/v1/llm/ping?deep=true — 엔진만 죽은 서버는 503 + inference.ok=false + 서버가 준 사유")
    void ping_deep_deadEngine() throws Exception {
        LlmProvider p = fakeLocalProvider(500,
                "{\"error\":{\"code\":500,\"message\":\"decode() failed: vk::Queue::submit: ErrorDeviceLost\"}}");
        when(llmRouter.localTier1Providers()).thenReturn(List.of(p));
        when(circuitBreaker.secondsUntilUnblocked("local")).thenReturn(4);

        mvc.perform(get("/api/v1/llm/ping").param("deep", "true"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.deep").value(true))
                .andExpect(jsonPath("$.providers[0].reachable").value(true))
                .andExpect(jsonPath("$.providers[0].modelState").value("loaded"))
                .andExpect(jsonPath("$.providers[0].circuitBlockedSeconds").value(4))
                .andExpect(jsonPath("$.providers[0].inference.ok").value(false))
                .andExpect(jsonPath("$.providers[0].inference.error").value(
                        org.hamcrest.Matchers.containsString("ErrorDeviceLost")));
    }
}
