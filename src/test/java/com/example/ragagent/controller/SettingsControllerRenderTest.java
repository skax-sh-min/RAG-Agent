package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SettingsKeys;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.llm.ThinkingLevel;
import com.example.ragagent.llm.ThinkingSite;
import com.example.ragagent.model.SettingsView;
import com.example.ragagent.model.SettingsView.ProviderRow;
import com.example.ragagent.model.SettingsView.SettingGroup;
import com.example.ragagent.model.SettingsView.SettingItem;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.SettingsService;
import com.example.ragagent.service.ThinkingPreviewHarness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Renders the {@code fragments/settings-item :: item} template through MockMvc so the
 * novel Thymeleaf bits (i18n message-key preprocessing {@code #{__${item.label}__}}, the number
 * editor, and the HTMX Save/Reset controls) are exercised, not just the controller contract. Uses
 * the fragment endpoint (POST /admin/settings/update), which does not decorate {@code base.html},
 * so it stays free of the layout's principal/requestURI needs.
 */
@WebMvcTest(value = SettingsController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
// §6.19.2 — 이 클래스가 렌더를 확인하는 엔드포인트는 /admin/** 아래이고, 전체 인증 모드에서
// 그 경로는 ROLE_ADMIN 이다. 기본 @WithMockUser(ROLE_USER)로는 프래그먼트에 닿기 전에 403 이다.
@WithMockUser(roles = "ADMIN")
@ResourceLock("global-state")
class SettingsControllerRenderTest {

    @Autowired MockMvc mvc;

    @MockitoBean SettingsService settingsService;
    @MockitoBean com.example.ragagent.service.ThinkingPreviewService thinkingPreview;   // §6.29 — 생각 수준 카드
    @MockitoBean com.example.ragagent.service.ProviderCatalog providerCatalog;          // 프로바이더 편집
    @MockitoBean com.example.ragagent.service.AboutService aboutService;                // 맨 아래 「정보」 카드
    @MockitoBean AppProperties props;               // GlobalModelAdvice + SecurityConfig
    @MockitoBean ThreadContextResolver threadContextResolver; // WebMvcConfig
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel; // WebConfig.chatClient()

    @Test
    @DisplayName("POST /admin/settings/update — 프래그먼트가 i18n·입력·컨트롤을 포함해 렌더된다")
    void updateFragmentRenders() throws Exception {
        SettingItem item = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "70",
                "number", true, true, null, 1.0, 1000.0, 1.0);
        when(settingsService.editableItem(SettingsKeys.SEARCH_RRF_K)).thenReturn(item);

        mvc.perform(post("/admin/settings/update")
                        .param("key", SettingsKeys.SEARCH_RRF_K)
                        .param("value", "70")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("app.search-rrf-k")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("name=\"value\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/admin/settings/reset")));

        verify(settingsService).update(SettingsKeys.SEARCH_RRF_K, "70");
    }

    @Test
    @DisplayName("점(.)이 든 키도 hx-include가 행 전체를 가리켜야 한다 — id 셀렉터면 key/value가 전송되지 않음")
    void dottedKeyRowIncludesWholeRow() throws Exception {
        // llm.direct-temperature / indexing.max-concurrent-* 처럼 키에 점이 있으면
        // '#setting-llm.direct-temperature' 는 "id=setting-llm 이면서 class=direct-temperature"로 파싱돼
        // 아무것도 매치되지 않는다 → hx-include가 비어 key·value 둘 다 누락 → 400/500.
        SettingItem item = new SettingItem(SettingsKeys.LLM_DIRECT_TEMPERATURE, "settings.item.direct-temperature",
                "0.1", "number", true, true, null, 0.0, 1.0, 0.01);
        when(settingsService.editableItem(SettingsKeys.LLM_DIRECT_TEMPERATURE)).thenReturn(item);

        String html = mvc.perform(post("/admin/settings/update")
                        .param("key", SettingsKeys.LLM_DIRECT_TEMPERATURE)
                        .param("value", "0.1")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("hx-include=\"closest .setting-row\"");
        assertThat(html).doesNotContain("hx-include=\"#setting-");   // id 셀렉터로 되돌아가면 실패
        assertThat(html).contains("name=\"key\"").contains("name=\"value\"");
    }

    @Test
    @DisplayName("숫자 편집 칸은 허용 범위를 hover 툴팁으로 안내한다 — 경계는 1.0 이 아니라 1 로")
    void numberEditorCarriesARangeTooltip() throws Exception {
        SettingItem item = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "70",
                "number", true, true, null, 1.0, 1000.0, 1.0);
        when(settingsService.editableItem(SettingsKeys.SEARCH_RRF_K)).thenReturn(item);

        // 200 자체가 SpEL 접근 가능 여부를 증명한다 — item.minLabel 이 없으면 Thymeleaf 가 던진다.
        String html = mvc.perform(post("/admin/settings/update")
                        .param("key", SettingsKeys.SEARCH_RRF_K)
                        .param("value", "70")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("data-bs-toggle=\"tooltip\"");
        // Bootstrap 기본 트리거는 'hover focus' — 값을 고치려고 클릭하면 툴팁이 떠서 남는다.
        assertThat(html).contains("data-bs-trigger=\"hover\"");
        // 문구는 로케일마다 다르지만(ko '~' / en '-') 경계값은 같다. 다듬기가 빠지면 1.0/1000.0 이 된다.
        assertThat(html).containsPattern("1 [~-] 1000");
        assertThat(html).doesNotContain("1.0 ", "??settings.range");
    }

    @Test
    @DisplayName("bool 편집 칸도 같은 자리에 안내를 단다 — 범위가 '두 값 중 하나'일 뿐이다")
    void boolEditorCarriesARangeTooltip() throws Exception {
        SettingItem item = new SettingItem(SettingsKeys.SEARCH_RETRY_ESCALATE, "settings.item.retry-escalate",
                "true", "bool", true, false, null, null, null, null);
        when(settingsService.editableItem(SettingsKeys.SEARCH_RETRY_ESCALATE)).thenReturn(item);

        String html = mvc.perform(post("/admin/settings/update")
                        .param("key", SettingsKeys.SEARCH_RETRY_ESCALATE)
                        .param("value", "true")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<select", "data-bs-toggle=\"tooltip\"", "data-bs-trigger=\"hover\"");
        assertThat(html).doesNotContain("??settings.range");
    }

    @Test
    @DisplayName("POST /admin/settings/provider/toggle — 프로바이더 테이블 프래그먼트가 활성 상태로 렌더된다")
    void toggleProviderFragmentRenders() throws Exception {
        // service reports the provider now disabled → the fragment should show the "enable" control
        when(settingsService.setProviderEnabled("local", false)).thenReturn(
                List.of(new ProviderRow("local", "LOCAL", 1, "qwen", "http://localhost:1234/v1", true, false, null, false, "-")));

        AppUserDetails admin = new AppUserDetails(
                "id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        mvc.perform(post("/admin/settings/provider/toggle")
                        .param("name", "local")
                        .param("enabled", "false")
                        .with(user(admin)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"llm-providers\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/admin/settings/provider/toggle")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("local")));

        verify(settingsService).setProviderEnabled("local", false);
    }

    @Test
    @DisplayName("프로바이더 표 — 우선순위가 첫 열이고, 관리자에게 편집 열과 편집 상태(출처·재기동 대기·기동 검증 실패)가 보인다")
    void providerTableShowsPriorityFirstAndEditState() throws Exception {
        var edited = new SettingsView.ProviderEdit(SettingsView.ProviderEdit.Origin.EDITED,
                SettingsView.ProviderEdit.Pending.CHANGE, List.of("model", "base-url"), "model typo not found", null);
        var added = new SettingsView.ProviderEdit(SettingsView.ProviderEdit.Origin.ADDED,
                SettingsView.ProviderEdit.Pending.ADD, List.of(), null, null);
        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(
                new ProviderRow("local", "LOCAL", 7, "qwen", "http://localhost:1234/v1", true, false, null, true, "-",
                        null, null, edited),
                new ProviderRow("local-3", "LOCAL", 2, "m3", "http://b:1/v1", false, false, null, false, "-",
                        null, SettingsView.ProviderConnection.notConfigured(), added),
                new ProviderRow("local-2", "LOCAL", 1, "m2", "http://c:1/v1", false, false, null, false, "-",
                        null, SettingsView.ProviderConnection.notConfigured(), new SettingsView.ProviderEdit(
                                SettingsView.ProviderEdit.Origin.EDITED, SettingsView.ProviderEdit.Pending.REMOVED, List.of(), null, null))));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String html = mvc.perform(post("/admin/settings/provider/toggle").locale(Locale.KOREAN)
                        .param("name", "local").param("enabled", "true")
                        .with(user(admin)).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<td class=\"ps-3 text-center\">7</td>");
        assertThat(html.indexOf("우선순위")).as("우선순위 머리글이 프로바이더 머리글보다 앞").isLessThan(html.indexOf(">프로바이더<"));
        assertThat(html).contains("/admin/settings/provider/editor?name=local", "/admin/settings/provider/revert",
                "#prov-edit-0", "id=\"provider-editor\"");
        assertThat(html).contains("화면에서 고침", "재기동 후 적용", "모델", "접속 주소", "기동 검증 실패",
                "화면에서 추가", "재기동 후 추가");
        // 아직 돌지 않는 행에는 상태 칸이 없다 — 같은 요소의 th:replace 가 th:unless 보다 먼저 돌아 "미설정" 이 그려지던 자리
        assertThat(html).contains("id=\"prov-status-0\"").doesNotContain("id=\"prov-status-1\"", "id=\"prov-status-2\"");
        // 화면에서 삭제한 로컬 LLM — 줄은 남고, 할 수 있는 것은 되돌리기뿐이다
        String removed = html.substring(html.indexOf("provider-removed"));
        assertThat(removed).contains("local-2", ">삭제됨<", "/admin/settings/provider/revert", "#prov-edit-2")
                .doesNotContain("provider/editor", "화면에서 고침");
    }

    @Test
    @DisplayName("GET /admin/settings/provider/editor — 폼이 현재 값으로 그려지고, 이름은 바꿀 수 없으며 API 키는 이름으로 고른다")
    void providerEditorRenders() throws Exception {
        when(providerCatalog.formFor("local")).thenReturn(new com.example.ragagent.service.ProviderCatalog.Edit(
                "local", "http://x:1/v1", "qwen", "BOTH", "LOCAL", 1, 32_768, false));
        when(providerCatalog.declaredContext("local")).thenReturn(java.util.Optional.of(16_384));
        when(providerCatalog.keyChoices(null)).thenReturn(List.of("MY_KEY", "OPENAI_API_KEY"));
        when(providerCatalog.fileKeyName("local")).thenReturn(java.util.Optional.of("LOCAL_LLM_KEY"));

        String html = mvc.perform(get("/admin/settings/provider/editor").param("name", "local").locale(Locale.KOREAN))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("/admin/settings/provider/save", "value=\"http://x:1/v1\"", "value=\"qwen\"",
                "value=\"32768\"", "16,384 (설정값)", "readonly", "/admin/settings/provider/delete",
                "name=\"apiKeyName\"", "설정 파일 값 그대로 (LOCAL_LLM_KEY)", "<option value=\"MY_KEY\">MY_KEY</option>");
        assertThat(html).doesNotContain("name=\"confirmKeyHost\"", "disabled=\"disabled\">NORMAL");
    }

    @Test
    @DisplayName("POST /admin/settings/provider/save — 검증 실패면 400 이 아니라 사유와 입력값을 담은 폼이 편집 자리로 돌아온다")
    void providerSaveErrorRetargetsTheEditor() throws Exception {
        when(providerCatalog.save(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalArgumentException("서버의 모델 목록에 'typo' 가 없습니다"));

        mvc.perform(post("/admin/settings/provider/save").locale(Locale.KOREAN)
                        .param("name", "local").param("baseUrl", "http://x:1/v1").param("model", "typo")
                        .param("type", "BOTH").param("role", "LOCAL").param("priority", "1").param("create", "false")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("HX-Retarget", "#provider-editor"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("typo")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("value=\"http://x:1/v1\"")));
    }

    @Test
    @DisplayName("POST /admin/settings/provider/save — 성공하면 표 조각과 안내가 오고, 컨텍스트가 바뀌었으면 생각 수준 카드를 다시 부른다")
    void providerSaveSuccessReturnsTheTable() throws Exception {
        when(providerCatalog.save(org.mockito.ArgumentMatchers.any())).thenReturn(
                new com.example.ragagent.service.ProviderCatalog.SaveResult("local",
                        List.of("settings.provider.note.restart", "settings.provider.note.context"), true));
        when(settingsService.providerRows()).thenReturn(
                List.of(new ProviderRow("local", "LOCAL", 1, "qwen", "http://x:1/v1", true, false, null, true, "-")));

        mvc.perform(post("/admin/settings/provider/save").locale(Locale.KOREAN)
                        .param("name", "local").param("baseUrl", "http://x:1/v1").param("model", "qwen")
                        .param("type", "BOTH").param("role", "LOCAL").param("priority", "1").param("contextSize", "32,768")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("HX-Trigger", SettingsController.THINKING_STALE_EVENT + ", " + SettingsController.RESTART_BAR_EVENT))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"llm-providers\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("재기동하면 적용됩니다.")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("컨텍스트는 바로 반영됐습니다.")));

        verify(providerCatalog).save(new com.example.ragagent.service.ProviderCatalog.Edit(
                "local", "http://x:1/v1", "qwen", "BOTH", "LOCAL", 1, 32_768, false));
    }

    @Test
    @DisplayName("키가 새 호스트로 나가는 저장이면 확인 칸이 있는 폼이 돌아온다")
    void keyHostConfirmationIsAskedInTheForm() throws Exception {
        var refused = org.mockito.Mockito.mock(com.example.ragagent.service.ProviderCatalog.KeyHostNotConfirmed.class);
        when(refused.getMessage()).thenReturn("키가 새 호스트로도 전송됩니다");
        when(providerCatalog.save(org.mockito.ArgumentMatchers.any())).thenThrow(refused);

        String html = mvc.perform(post("/admin/settings/provider/save").locale(Locale.KOREAN).param("name", "c").param("baseUrl", "https://x/v1")
                        .param("model", "m").param("type", "TEXT").param("role", "NORMAL").param("priority", "2").param("create", "true")
                        .param("apiKeyName", "MY_KEY").with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("name=\"confirmKeyHost\"", "이 키를 새 호스트로도 보냅니다", "새 호스트로도 전송됩니다", "value=\"c\"");
    }

    @Test
    @DisplayName("API 키 — 저장하면 표와 키 목록이 함께 오고 값은 어디에도 없다. 거절되면 사유만 키 목록 위에")
    void apiKeysRender() throws Exception {
        var State = com.example.ragagent.service.ProviderCatalog.ApiKeyRow.State.class;
        when(settingsService.providerRows()).thenReturn(List.of(new ProviderRow("mini", "NORMAL", 1, "gpt", "https://x/v1", true, false, null, true, "-")));
        when(providerCatalog.apiKeys()).thenReturn(java.util.Arrays.stream(State.getEnumConstants())
                .map(s -> new com.example.ragagent.service.ProviderCatalog.ApiKeyRow("KEY_" + s, s, "sk-•••wxyz",
                        s.name().equals("STORED") ? List.of("mini", "big") : List.of(), s.name().equals("STORED"), s.name().equals("ENV"))).toList());
        for (Locale locale : List.of(Locale.KOREAN, Locale.ENGLISH)) {
            String html = mvc.perform(post("/admin/settings/api-key/save").locale(locale).param("keyName", "KEY_STORED")
                            .param("keyValue", "sk-plain-value-0001").param("create", "true").with(csrf()))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("HX-Trigger", SettingsController.RESTART_BAR_EVENT))
                    .andReturn().getResponse().getContentAsString();
            assertThat(html).contains("id=\"llm-providers\"", "id=\"api-keys\"", "KEY_ENV", "KEY_STORED", "KEY_BROKEN", "KEY_MISSING", "mini, big", "sk-•••wxyz")
                    .doesNotContain("sk-plain-value-0001", "??");
            assertThat(html.split("name=\"keyValue\"")).as("환경변수로 정한 키에는 입력 칸이 없다 — 추가 폼 + 셋").hasSize(5);
        }

        org.mockito.Mockito.doThrow(new IllegalArgumentException("이미 등록된 키 이름입니다: K")).when(providerCatalog)
                .saveKey(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.any());
        mvc.perform(post("/admin/settings/api-key/save").param("keyName", "K").param("keyValue", "sk-plain-value-0001").with(csrf()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("HX-Retarget", "#api-key-message"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("이미 등록된")));
    }

    @Test
    @DisplayName("GET /settings — 전체 페이지(레이아웃+그룹+프로바이더)가 렌더된다")
    void settingsPageRenders() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        SettingsView view = new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot))));
        when(settingsService.buildView()).thenReturn(view);

        // A real AppUserDetails principal (base.html reads principal.displayName).
        AppUserDetails principal = new AppUserDetails(
                "id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        mvc.perform(get("/settings").with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("section=providers")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("app.search-rrf-k")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("local")));
    }

    private SettingsView minimalView() {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        return new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot))));
    }

    @Test
    @DisplayName("GET /settings — 관리자에게는 「앱 관리」 카드(업데이트 확인 · 재시작)와 그 스크립트가 렌더된다(한/영 문구가 모두 풀린다)")
    void settingsPage_appManageCardRendersForAdmins() throws Exception {
        when(settingsService.buildView()).thenReturn(minimalView());
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        for (Locale locale : List.of(Locale.KOREAN, Locale.ENGLISH)) {
            String html = mvc.perform(get("/settings").locale(locale).with(user(admin)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(html).contains("id=\"app-manage-card\"", "id=\"am-check\"", "id=\"am-restart\"",
                    "fetch('/admin/update'", "post('/admin/update/restart')", "post('/admin/update/check')", "/api/v1/health",
                    "id=\"am-connect\"", "fetch('/admin/update/connection'", "post('/admin/update/connect')",
                    "id=\"am-restart-cancel\"", "fetch('/admin/update?fresh=true'", "post('/admin/update/restart/cancel')");
            // formatLocalTime 은 이 카드의 스크립트보다 뒤(base.html)에서 정의된다 — 첫 조회를 바로 시작하면 응답이 먼저 와서
            // 지난 재시작의 시각을 그리다 예외가 나고 카드가 "불러오지 못했습니다" 라 한다(2026-12-29 실측)
            assertThat(html).contains("document.addEventListener('DOMContentLoaded', refresh);");
            // 메시지 키가 빠지면 Thymeleaf 가 ??키_로케일?? 을 그린다 — 카드와 스크립트의 문구가 전부 풀려야 한다
            assertThat(html).doesNotContain("??settings.app-manage");
        }
        String ko = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andReturn().getResponse().getContentAsString();
        assertThat(ko).contains("업데이트 확인", "재시작", "app-api.allow-restart", "런처 접속");
    }

    @Test
    @DisplayName("GET /settings — 정식 인증의 일반 사용자에게는 「앱 관리」 카드가 없다(isAdmin 이 참이어도)")
    void settingsPage_appManageCardHiddenForRegularUsers() throws Exception {
        when(settingsService.buildView()).thenReturn(minimalView());
        AppUserDetails user = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);

        String html = mvc.perform(get("/settings").with(user(user)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).doesNotContain("app-manage-card", "/admin/update/restart", "am-restart");
    }

    @Test
    @DisplayName("GET /settings — 화면 표시(채팅 글자 크기) 카드는 관리자가 아니어도 맨 위에 렌더된다")
    void settingsPage_displayCardRendersForNonAdmins() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)))));
        // 관리자 안내가 실제로 뜨는 유일한 경우 — management-only 모드의 비관리자(GlobalModelAdvice.isAdmin 은 다른
        // 모드에서 늘 참이다). 요청마다 읽는 값이라 컨텍스트가 뜬 뒤에 스텁해도 된다.
        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, true));
        AppUserDetails user = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);

        String html = mvc.perform(get("/settings").with(user(user)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 네 단계 선택지 + 미리보기 말풍선 + 카드 스크립트(content 조각 안에 있어야 레이아웃에 실린다).
        assertThat(html).contains("id=\"display-settings\"",
                "id=\"chat-font-xs\"", "id=\"chat-font-sm\"", "id=\"chat-font-md\"", "id=\"chat-font-lg\"",
                "id=\"chat-font-preview\" class=\"chat-font-scope\"",
                "document.getElementById('display-settings')");
        // 좌우 2단: 설정(언어 + 글자 크기)이 왼쪽, 미리보기가 오른쪽. 언어 전환은 헤더가 아니라 이 카드에 있다.
        assertThat(html).contains("id=\"display-lang-ko\"", "id=\"display-lang-en\"", "?lang=en", "?lang=ko");
        assertThat(html.indexOf("id=\"display-lang-ko\"")).isLessThan(html.indexOf("id=\"chat-font-preview\""));
        assertThat(html.indexOf("id=\"chat-font-xs\"")).isLessThan(html.indexOf("id=\"chat-font-preview\""));
        assertThat(html).contains("col-md-5", "col-md-7");
        assertThat(html).doesNotContain("text-decoration-none\">KO</a>");
        // 관리자 안내("관리자만 값을 변경할 수 있습니다")는 서버 설정에만 해당한다 — 화면 표시 카드보다 앞에 오면
        // 누구나 바꿀 수 있는 글자 크기까지 막힌 것처럼 읽힌다.
        assertThat(html).contains("alert alert-secondary");
        String screen = html.substring(html.indexOf("id=\"pane-screen\""));
        assertThat(screen.indexOf("id=\"display-settings\"")).isPositive().isLessThan(screen.indexOf("alert alert-secondary"));
    }

    @Test
    @DisplayName("GET /settings — LOCAL_ONLY + 관리자여도 'LLM 라우팅' 안내 배너/휘발성 안내 문구는 더 이상 렌더되지 않는다")
    void settingsPage_doesNotRenderRemovedLlmRoutingHints() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        SettingsView view = new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "LOCAL_ONLY", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot))));
        when(settingsService.buildView()).thenReturn(view);

        AppUserDetails principal = new AppUserDetails(
                "id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        mvc.perform(get("/settings").with(user(principal)))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("LOCAL_ONLY")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("NORMAL/PREMIUM"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("re-enables every provider"))));
    }

    // ── §6.29 ⑦ 생각(추론) 수준 카드 ─────────────────────────────────────────────────────────────

    /** 로케일은 계산 시점(서비스의 문구)과 렌더 시점(템플릿의 #{...}) 둘 다 같은 것으로 맞춘다. */
    private static com.example.ragagent.model.ThinkingPreview previewIn(Locale locale) {
        Locale previous = org.springframework.context.i18n.LocaleContextHolder.getLocale();
        org.springframework.context.i18n.LocaleContextHolder.setLocale(locale);
        try {
            return ThinkingPreviewHarness.builder().build().service.preview();
        } finally {
            org.springframework.context.i18n.LocaleContextHolder.setLocale(previous);
        }
    }

    private static int count(String haystack, String regex) {
        Matcher m = Pattern.compile(regex).matcher(haystack);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    @Test
    @DisplayName("GET /admin/settings/thinking — 카드가 모든 호출 지점을 행으로, 편집 컨트롤과 네 수준의 칸을 미리 그려 렌더된다(한국어)")
    void thinkingCardRendersEveryRowInKorean() throws Exception {
        // 다른 목을 부르는 계산은 스텁 바깥에서 — when(...) 이 끝나기 전에 다른 목을 건드리면 Mockito 가 스텁을 놓친다
        com.example.ragagent.model.ThinkingPreview preview = previewIn(Locale.KOREAN);
        when(thinkingPreview.preview()).thenReturn(preview);

        String html = mvc.perform(get("/admin/settings/thinking").locale(Locale.KOREAN))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"thinking-card\"", "hx-get=\"/admin/settings/thinking\"",
                "thinking-preview-stale from:body", "생각(추론) 수준 — 호출 지점별", "관리자 전용");
        int sites = ThinkingSite.values().length;
        assertThat(count(html, "class=\"thinking-row ")).as("사이트마다 한 행").isEqualTo(sites);
        assertThat(count(html, "name=\"key\" value=\"llm\\.thinking\\.")).as("행마다 설정 키가 hidden 으로 간다").isEqualTo(sites);
        for (ThinkingSite site : ThinkingSite.values()) {
            assertThat(html).contains("app.llm.thinking." + site.id(), "id=\"thinking-" + site.id() + "\"");
        }
        // 네 수준이 모두 미리 그려져 있고(드롭다운은 보이기만 한다), 저장된 수준 하나만 숨겨지지 않는다
        assertThat(count(html, "class=\"thinking-pane\" data-pane=\"off\"")).isEqualTo(sites);
        assertThat(count(html, "class=\"thinking-pane\" data-pane=\"(off|low|medium|high)\" hidden"))
                .as("행마다 네 칸 중 셋은 숨겨져 있다").isEqualTo(sites * 3);
        // settings-item 과 같은 컨트롤 모양: 행 전체를 hx-include 로(id 셀렉터가 아니다 — 키에 점이 있다)
        assertThat(html).contains("hx-include=\"closest .thinking-row\"").doesNotContain("hx-include=\"#thinking-");
        assertThat(html).contains("/admin/settings/update").contains("저장 전");
        // 번들에서 빠진 키는 오류 없이 ??key?? 로만 보인다
        assertThat(html).doesNotContain("??");
        // 숫자가 서버에서 계산돼 있다 — 16k 창의 검증 예약 3,072(낮게)와 입력 예산 11,674
        assertThat(html).contains("3,072").contains("11,674");
    }

    @Test
    @DisplayName("GET /admin/settings/thinking — 영어 로케일에서도 키가 빠지지 않고 영어 문구로 나온다")
    void thinkingCardRendersInEnglish() throws Exception {
        com.example.ragagent.model.ThinkingPreview preview = previewIn(Locale.ENGLISH);
        when(thinkingPreview.preview()).thenReturn(preview);

        String html = mvc.perform(get("/admin/settings/thinking").cookie(new jakarta.servlet.http.Cookie("lang", "en")))   // 앱의 로케일은 쿠키로 정한다(WebConfig)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Thinking (reasoning) level per call site", "Admin only", "Output reservation",
                "Input budget", "Chat answers");
        assertThat(html).doesNotContain("??").doesNotContain("생각(추론)");
    }

    @Test
    @DisplayName("POST /admin/settings/update (생각 수준 키) — 그 사이트의 행이 새로 계산돼 돌아오고, 오버라이드면 [기본값] 이 있다")
    void thinkingRowFragmentAfterUpdate() throws Exception {
        ThinkingPreviewHarness h = ThinkingPreviewHarness.builder()
                .file(ThinkingPreviewHarness.levels(ThinkingSite.EVAL, ThinkingLevel.MEDIUM)).build();
        org.mockito.Mockito.when(h.settings.isOverridden("llm.thinking.eval")).thenReturn(true);
        com.example.ragagent.model.ThinkingPreview.Row row = h.row(ThinkingSite.EVAL);
        when(thinkingPreview.row(ThinkingSite.EVAL)).thenReturn(row);

        String html = mvc.perform(post("/admin/settings/update")
                        .param("key", "llm.thinking.eval").param("value", "medium")
                        .locale(Locale.KOREAN).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        verify(settingsService).update("llm.thinking.eval", "medium");
        assertThat(count(html, "class=\"thinking-row ")).as("카드가 아니라 한 행").isEqualTo(1);
        assertThat(html).contains("id=\"thinking-eval\"", "data-saved=\"medium\"", "오버라이드됨",
                "/admin/settings/reset");
        // 라벨 아래에 늘 보이는 기본값 — 누르기 전에 무엇으로 돌아가는지 안다
        assertThat(html).contains("기본값: 중간");
        assertThat(html).contains("app.llm.thinking.eval");
        assertThat(html).doesNotContain("??");
    }

    @Test
    @DisplayName("관측 줄(인자 8개)과 라우팅 모드 줄(인자 6개)이 렌더된다 — #messages.msg 는 인자 3개까지라 #{key(...)} 로 써야 한다")
    void thinkingRowRendersObservationsAndModeLines() throws Exception {
        ThinkingPreviewHarness h = ThinkingPreviewHarness.builder().build();
        h.observations.record(ThinkingSite.EVAL, ThinkingPreviewHarness.PROVIDER, ThinkingLevel.LOW,
                new com.example.ragagent.llm.ThinkingObservations.Sample(com.example.ragagent.llm.ThinkingWire.Sent.ON,
                        1_200, false, 800, true, true, false, 9_000));
        when(h.router.findProviderName(org.mockito.ArgumentMatchers.any(com.example.ragagent.llm.TaskType.class),
                org.mockito.ArgumentMatchers.eq(com.example.ragagent.llm.RoutingMode.QUALITY_FIRST))).thenReturn("remote");
        when(h.router.findNominalProviderName(org.mockito.ArgumentMatchers.any(com.example.ragagent.llm.TaskType.class),
                org.mockito.ArgumentMatchers.eq(com.example.ragagent.llm.RoutingMode.QUALITY_FIRST)))
                .thenReturn(java.util.Optional.of("remote"));
        h.windows.record("remote", 131_072, com.example.ragagent.llm.ProviderContextWindows.Source.CONFIGURED);
        com.example.ragagent.model.ThinkingPreview.Row row = h.row(ThinkingSite.EVAL);
        assertThat(row.modeLines()).isNotEmpty();
        when(thinkingPreview.row(ThinkingSite.EVAL)).thenReturn(row);

        String html = mvc.perform(post("/admin/settings/update")
                        .param("key", "llm.thinking.eval").param("value", "low")
                        .locale(Locale.KOREAN).with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("생각 관측 1/1", "QUALITY_FIRST", "remote");
        assertThat(html).doesNotContain("??");
    }

    @Test
    @DisplayName("GET /settings — 관리자에게만 카드 자리표시자를 그린다(내용은 /admin/settings/thinking 이 채운다)")
    void thinkingPlaceholderIsAdminOnly() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)))));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String forAdmin = mvc.perform(get("/settings").with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forAdmin).contains("id=\"thinking-card\"", "hx-get=\"/admin/settings/thinking\"",
                "hx-trigger=\"load, thinking-preview-stale from:body\"");
        // 자리표시자는 접힌 카드와 같은 한 줄(chevron + 제목)이다 — <details> 는 내용이 도착한 뒤의 카드에만 있다.
        assertThat(forAdmin).contains("thinking-chevron").doesNotContain("<details class=\"thinking-card-details\"");
        // 펴 둔 상태를 이어 주는 스크립트는 카드와 함께 관리자에게만 간다
        assertThat(forAdmin).contains("thinking-card-details");

        // 관리 전용 인증의 비관리자 — 읽기까지 막는다. 화면에 자리표시자조차 없다(서버의 /admin 게이트가 진짜 방어선이다).
        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, true));
        AppUserDetails guest = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);
        String forGuest = mvc.perform(get("/settings").with(user(guest)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forGuest).doesNotContain("thinking-card").doesNotContain("/admin/settings/thinking");
    }

    @Test
    @DisplayName("GET /settings — 인덱싱/청킹 · 문서 변환 · 운영 · 보안·접속은 관리자에게만 (정식 인증의 일반 사용자 · 관리 전용 모드의 게스트는 HTML 에도 없다)")
    void adminOnlyGroupsAreHiddenFromNonAdmins() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)),
                        new SettingGroup("indexing", "settings.group.indexing", List.of(hot)),
                        new SettingGroup("conversion", "settings.group.conversion", List.of(hot)),
                        new SettingGroup("rerank", "settings.group.rerank", List.of(hot)),
                        new SettingGroup("backup", "settings.group.backup", List.of(hot)),
                        new SettingGroup("logging", "settings.group.logging", List.of(hot)),
                        new SettingGroup("launcher", "settings.group.launcher", List.of(hot)),
                        new SettingGroup("security", "settings.group.security", List.of()),
                        new SettingGroup("rate_limit", "settings.group.rate_limit", List.of(hot)))));
        // 그룹 제목 전문으로 본다 — 템플릿 주석에 "인덱싱/청킹" 같은 낱말이 있다
        List<String> adminOnly = List.of("인덱싱/청킹 (다음 인덱싱부터 적용)", "문서 변환 (다음 업로드부터 적용)",
                ">백업<", ">로그<", "app-launcher 연동 (조회 전용)", ">보안·접속<", "요청 제한 (핫 수정 — 다음 요청부터)");

        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);
        String forAdmin = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forAdmin).contains(adminOnly).contains("검색 튜닝", "id=\"vector-db-card\"", "id=\"boot-restart\"");
        for (String section : List.of("providers", "embedding", "vectorstore", "search", "rerank", "conversion", "backup", "logging", "security")) {
            assertThat(forAdmin).as(section).containsOnlyOnce("/admin/boot-settings?section=" + section + "\"");
        }
        assertThat(forAdmin.indexOf(">보안·접속<")).as("요청 제한은 보안·접속 아래").isLessThan(forAdmin.indexOf("요청 제한 (핫 수정"));
        assertThat(forAdmin.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ")).as("임베딩 줄의 기타 칸 — 관리자에게도").contains("임베딩 차원: 1024");
        assertThat(menusOf(forAdmin)).startsWith("status", "llm", "vector", "search", "documents", "security", "operations", "screen");
        assertThat(forAdmin).contains("data-first=\"status\"");
        assertThat(forAdmin).as("프로바이더 표의 API 키 칸은 관리자에게 보인다").contains(">API 키<");

        // 정식 인증(기본 스텁) 의 일반 사용자 — isAdmin 모델 값은 참이지만 실제 역할이 없다
        AppUserDetails user = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);
        String forUser = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(user)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forUser).doesNotContain(adminOnly.toArray(String[]::new)).doesNotContain("/admin/boot-settings", "vector-db-card").contains("검색 튜닝");
        assertThat(menusOf(forUser)).as("볼 것이 없는 메뉴는 나오지 않는다").startsWith("llm", "search", "screen").doesNotContain("status");
        assertThat(forUser).contains("data-first=\"llm\"");
        assertThat(forUser).as("키에 관한 칸은 관리자에게만").doesNotContain(">API 키<");

        // 관리 전용 모드의 비관리자
        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, true));
        String forGuest = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(user)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forGuest).doesNotContain(adminOnly.toArray(String[]::new)).doesNotContain("/admin/boot-settings").contains("검색 튜닝");

        // 평문 no-auth — 단일 운영자 전제라 다 보인다
        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, false));
        String plain = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(user)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(plain).contains(adminOnly);
    }

    /** 메뉴의 이름 — 메뉴마다 칸이 정확히 하나 있어야 한다. */
    private static List<String> menusOf(String html) {
        List<String> links = Pattern.compile("href=\"#pane-(\\w+)\" data-menu").matcher(html).results().map(m -> m.group(1)).toList();
        assertThat(Pattern.compile("<section id=\"pane-(\\w+)\"").matcher(html).results().map(m -> m.group(1)).toList()).isEqualTo(links);
        return links;
    }

    private void stubMinimalView() {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(new ProviderRow("local", "LOCAL", 0, "qwen", "http://localhost:1234/v1", true, false, null, true, "-")),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)))));
    }

    @Test
    @DisplayName("GET /settings — 정보 카드: 버전·빌드 시각·라이선스는 누구나, 실행 환경(Java·Spring Boot)은 관리자에게만")
    void aboutCardShowsVersionToEveryoneAndRuntimeOnlyToAdmins() throws Exception {
        stubMinimalView();
        when(aboutService.info()).thenReturn(new com.example.ragagent.model.AboutInfo("RAG Agent", "0.5.5-SNAPSHOT",
                java.time.Instant.parse("2026-11-12T07:30:00Z"), "Apache License 2.0",
                "https://www.apache.org/licenses/LICENSE-2.0", "https://github.com/skax-sh-min/RAG-Agent", "21.0.5", "4.1.2"));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String forAdmin = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forAdmin).contains("id=\"about-card\"", "0.5.5-SNAPSHOT", "Apache License 2.0",
                "https://www.apache.org/licenses/LICENSE-2.0", "https://github.com/skax-sh-min/RAG-Agent");
        // 빌드 시각은 UTC 순간으로 내보내고 브라우저가 보는 사람의 시간대로 바꾼다(<time class="utc-time">)
        assertThat(forAdmin).contains("datetime=\"2026-11-12T07:30:00Z\"", "utc-time");
        assertThat(forAdmin).contains(">애플리케이션 버전<", ">빌드 일시<", ">라이선스<", ">소스 코드<", "href=\"https://github.com/skax-sh-min/RAG-Agent\"");
        // 애플리케이션 이름과 버전은 한 칸 — 「애플리케이션 버전 : RAG Agent 0.5.5-SNAPSHOT」, 네 항목은 2 x 2(col-md-6)
        assertThat(forAdmin.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ")).contains("애플리케이션 버전 : RAG Agent 0.5.5-SNAPSHOT");
        assertThat(forAdmin.substring(forAdmin.indexOf("id=\"about-card\""), forAdmin.indexOf("</section>", forAdmin.indexOf("id=\"about-card\""))).split("col-md-6", -1).length - 1).isEqualTo(4);
        assertThat(menusOf(forAdmin)).as("정보는 맨 아래 메뉴").endsWith("screen", "info");
        assertThat(forAdmin).contains("Java <span>21.0.5</span>", "Spring Boot <span>4.1.2</span>");

        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, true));
        AppUserDetails guest = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);
        String forGuest = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(guest)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forGuest).contains("0.5.5-SNAPSHOT", "Apache License 2.0");
        assertThat(forGuest).doesNotContain("21.0.5", "4.1.2", ">실행 환경<");
    }

    @Autowired SettingsController controller;

    @Test
    @DisplayName("GET /settings — 정보 카드의 폴더 표는 실제 관리자에게만, 예전 배치면 나누는 방법도 함께")
    void foldersAreShownToAdminsOnly() throws Exception {
        stubMinimalView();
        when(aboutService.info()).thenReturn(new com.example.ragagent.model.AboutInfo("RAG Agent", "1", null, "L", "https://l", "C", "21", "4"));
        java.nio.file.Path root = java.nio.file.Path.of("srv-root");
        controller.setAppPaths(new com.example.ragagent.config.AppPaths(null, root.resolve("data"), root.resolve("backup-db"),
                root.resolve("backup-documents"), root.resolve("logs")));
        try {
            foldersFor();
        } finally {
            controller.setAppPaths(null);   // 컨텍스트는 다른 테스트와 나눠 쓴다
        }
    }

    private void foldersFor() throws Exception {
        String forAdmin = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forAdmin).contains("id=\"app-paths\"", "backup-db", "backup-documents", "지운 문서의 원본", "--move-home");

        String forUser = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(forUser).doesNotContain("srv-root", "--move-home");
    }

    @Test
    @DisplayName("GET /settings — 빌드 정보 없이 뜬 개발 실행은 버전 칸이 비는 대신 '개발 빌드'라고 말한다")
    void aboutCardSaysDevelopmentBuildWithoutBuildInfo() throws Exception {
        stubMinimalView();
        when(aboutService.info()).thenReturn(new com.example.ragagent.model.AboutInfo("RAG Agent", null, null,
                "Apache License 2.0", "https://www.apache.org/licenses/LICENSE-2.0", "https://github.com/skax-sh-min/RAG-Agent",
                "21.0.5", "4.1.2"));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String html = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("개발 빌드 (빌드 정보 없음)").doesNotContain("utc-time\" datetime=\"null");
    }

    @Test
    @DisplayName("창 재탐지 응답은 생각 수준 카드를 다시 불러오라는 이벤트(HX-Trigger)를 싣는다 — 창이 바뀌면 예산 숫자가 전부 바뀐다")
    void reprobeTellsTheThinkingCardToReload() throws Exception {
        when(settingsService.reprobeContextWindows()).thenReturn(
                new SettingsService.ReprobeResult(List.of(), false, ""));
        when(settingsService.providerRows()).thenReturn(List.of());

        mvc.perform(post("/admin/settings/context-window/reprobe").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("HX-Trigger", "thinking-preview-stale"));
    }

    // ── 프로바이더 표: 생각 제어 · 상태 · 열 순서 ─────────────────────────────────────────────────

    private static ProviderRow providerRow(String name, SettingsView.ProviderThinking thinking) {
        return new ProviderRow(name, "LOCAL", 1, "qwen", "http://localhost:1234/v1", true, false, null, true,
                "16,384 (탐지됨)", thinking);
    }

    private static ProviderRow providerRow(String name, boolean configured, boolean blocked,
                                           SettingsView.ProviderConnection connection) {
        return new ProviderRow(name, "LOCAL", 1, "qwen", "http://localhost:1234/v1", configured, blocked,
                blocked ? "2026-10-08T00:00:30Z" : null, true, "-", null, connection);
    }

    private String providersFragment(Locale locale) throws Exception {
        return mvc.perform(post("/admin/settings/provider/toggle")
                        .param("name", "local").param("enabled", "true").locale(locale).with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    @DisplayName("프로바이더 표 — 관리자에게만 '생각 제어' 열이 있고, 값은 사용자 설정 적용 · 서버 설정 사용 · Unknown 셋뿐이다")
    void providerTableShowsTheThinkingControlColumnToAdmins() throws Exception {
        var auto = com.example.ragagent.llm.ThinkingDialect.AUTO;
        var kwargs = com.example.ragagent.llm.ThinkingDialect.TEMPLATE_KWARGS;
        var none = com.example.ragagent.llm.ThinkingDialect.NONE;
        SettingsView.ProviderThinking sends = new SettingsView.ProviderThinking(auto, kwargs,
                com.example.ragagent.llm.ThinkingDialect.Support.ON_OFF, "chat_template_kwargs.enable_thinking", java.util.Set.of());
        SettingsView.ProviderThinking rejected = new SettingsView.ProviderThinking(auto, kwargs,
                com.example.ragagent.llm.ThinkingDialect.Support.ON_OFF, "chat_template_kwargs.enable_thinking",
                java.util.Set.of("chat_template_kwargs"));
        SettingsView.ProviderThinking nothing = new SettingsView.ProviderThinking(auto, none,
                com.example.ragagent.llm.ThinkingDialect.Support.NONE, null, java.util.Set.of());
        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(
                providerRow("sends", sends), providerRow("rejected", rejected), providerRow("nothing", nothing),
                providerRow("unregistered", null)));

        String html = providersFragment(Locale.KOREAN);

        assertThat(html).contains("생각 제어");
        assertThat(count(html, ">사용자 설정 적용<")).as("필드를 싣는 서버").isEqualTo(1);
        assertThat(count(html, ">서버 설정 사용<")).as("거부해서 뺀 서버 + 아무것도 싣지 않는 서버").isEqualTo(2);
        assertThat(count(html, ">Unknown<")).as("등록되지 않아 알 수 없는 서버").isEqualTo(1);
        // 예전에 칸을 채우던 필드 이름·방식은 말풍선(title)으로 내려갔다
        assertThat(html).contains("chat_template_kwargs.enable_thinking", "자동(AUTO → template-kwargs)", "켬/끔");
        assertThat(count(html, "거부됨 · 재시작 시 초기화")).as("거부 표시는 거부한 서버에만").isEqualTo(1);
        assertThat(html).contains("providers[N].thinking-dialect");   // 서버 설정 사용 — 싣게 하는 방법
        assertThat(html).doesNotContain("??");
    }

    @Test
    @DisplayName("프로바이더 표 — 우선순위가 맨 왼쪽, 상태 → 활성화 → 생각 제어 → 편집(관리자)이고, 비관리자에게는 뒤의 둘이 없다")
    void providerTableColumnOrder() throws Exception {
        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(providerRow("local", null)));

        String admin = providersFragment(Locale.KOREAN);

        int priority = admin.indexOf(">우선순위</th>");
        int provider = admin.indexOf(">프로바이더</th>");
        int status = admin.indexOf(">상태</th>");
        int enabled = admin.indexOf(">활성화</th>");
        int thinking = admin.indexOf(">생각 제어</th>");
        int edit = admin.indexOf(">편집</th>");
        assertThat(priority).as("우선순위가 첫 열이다").isPositive().isLessThan(provider);
        assertThat(status).isGreaterThan(provider);
        assertThat(enabled).as("활성화가 생각 제어보다 앞이다").isGreaterThan(status);
        assertThat(thinking).isGreaterThan(enabled);
        assertThat(edit).as("편집이 마지막 열이다").isGreaterThan(thinking);
        // 왼쪽 여백(ps-3)은 첫 열이 된 우선순위가, 오른쪽 여백(pe-3)은 마지막 열이 된 편집이 받는다
        assertThat(admin).contains("<th class=\"ps-3 text-center\">우선순위</th>", "<th class=\"pe-3 text-end\">편집</th>",
                        "<th>생각 제어</th>")
                .doesNotContain("<th class=\"pe-3\">활성화</th>");

        // 비관리자(관리 전용 인증)에게는 생각 제어·편집 열이 없고, 활성화가 마지막 열이라 여백을 받는다
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(providerRow("local", null)),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)))));
        when(props.authSafe()).thenReturn(new AppProperties.AuthConfig(false, true));
        AppUserDetails user = new AppUserDetails("id-2", "user@local", "", "User", "USER", true, false);
        String guest = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(user)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(guest).doesNotContain(">생각 제어<", ">편집</th>", "/admin/settings/provider/editor")
                .contains("<th class=\"pe-3\">활성화</th>");
    }

    @Test
    @DisplayName("프로바이더 표 — 상태 칸은 미설정 · 확인 중 · 접속불가 · 정상이고, 사유는 말풍선에 있으며, 차단 중은 덧붙는 표시다")
    void providerStatusCellShowsTheStates() throws Exception {
        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(
                providerRow("unset", false, false, SettingsView.ProviderConnection.notConfigured()),
                providerRow("checking", true, false, SettingsView.ProviderConnection.pending()),
                providerRow("down", true, true,
                        SettingsView.ProviderConnection.unreachable("models: ConnectException: Connection refused")),
                providerRow("up", true, false, SettingsView.ProviderConnection.reachable(12L, true)),
                providerRow("nomodel", true, false, SettingsView.ProviderConnection.reachable(30L, false))));

        String html = providersFragment(Locale.KOREAN);

        assertThat(count(html, ">미설정<")).isEqualTo(1);
        assertThat(count(html, ">접속불가<")).isEqualTo(1);
        assertThat(count(html, ">정상<")).as("정상 둘 — 모델 목록에 설정한 모델이 없어도 접속은 접속이다").isEqualTo(2);
        assertThat(count(html, ">확인 중<")).isEqualTo(1);
        assertThat(count(html, "class=\"spinner-border ")).as("스피너는 확인 중 칸에만").isEqualTo(1);
        assertThat(count(html, ">차단 중<")).as("접속 여부와 별개로 라우터가 건너뛰는 중이면 덧붙는다").isEqualTo(1);
        assertThat(html).contains("Connection refused", "12ms 만에 응답", "설정한 모델(qwen)이 없습니다");
        for (int i = 0; i < 5; i++) assertThat(html).contains("id=\"prov-status-" + i + "\"");
        assertThat(html).as("표 자체는 out-of-band 교체 속성을 갖지 않는다").doesNotContain("hx-swap-oob");
        assertThat(html).doesNotContain("??");
    }

    @Test
    @DisplayName("프로바이더 표 — 확인 중인 칸이 있을 때만 접속 확인 요청이 붙는다(swap 없이 — 응답이 칸을 직접 바꿔 끼운다)")
    void statusLoaderIsOnlyThereWhileSomethingIsChecking() throws Exception {
        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(
                providerRow("checking", true, false, SettingsView.ProviderConnection.pending())));
        String checking = providersFragment(Locale.KOREAN);
        assertThat(checking).contains("hx-get=\"/settings/llm-status\"", "hx-trigger=\"load\"", "hx-swap=\"none\"");

        when(settingsService.setProviderEnabled("local", true)).thenReturn(List.of(
                providerRow("up", true, false, SettingsView.ProviderConnection.reachable(5L, true)),
                providerRow("unset", false, false, SettingsView.ProviderConnection.notConfigured())));
        String settled = providersFragment(Locale.KOREAN);
        assertThat(settled).doesNotContain("hx-get=\"/settings/llm-status\"");
    }

    @Test
    @DisplayName("GET /settings/llm-status — 상태 칸 조각들이 id 로 칸을 통째로 바꿔 끼우는 형태(out-of-band)로 돌아온다 — 표 전체가 아니다")
    void statusEndpointReturnsOutOfBandCells() throws Exception {
        when(settingsService.refreshProviderConnections()).thenReturn(List.of(
                providerRow("a", true, false, SettingsView.ProviderConnection.reachable(12L, true).withServedModel("model-on-disk.gguf")),
                providerRow("b", true, false,
                        SettingsView.ProviderConnection.unreachable("models: ConnectException: Connection refused"))));

        String html = mvc.perform(get("/settings/llm-status").locale(Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        // 상태 칸 2 + 모델 칸 2(프로바이더) + 임베딩·리랭커 모델 칸 2 — 모델 칸의 풍선이 서버의 실제 모델 id 를 싣는다
        assertThat(count(html, "hx-swap-oob=\"true\"")).isEqualTo(6);
        assertThat(html).contains("id=\"prov-model-0\"", "id=\"prov-model-1\"", "id=\"embed-model\"", "id=\"rerank-model\"",
                "실제 모델명: model-on-disk.gguf");
        assertThat(html).contains("id=\"prov-status-0\"", "id=\"prov-status-1\"", ">정상<", ">접속불가<",
                "Connection refused");
        assertThat(html).doesNotContain("id=\"llm-providers\"", "<table", "hx-get=", "??");
        verify(settingsService).refreshProviderConnections();
    }

    @Test
    @DisplayName("GET /settings — 처음에는 상태 칸이 '확인 중'이고, 접속 확인 요청이 붙는다(페이지는 서버를 기다리지 않는다)")
    void settingsPageStartsWithCheckingCells() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(providerRow("local", true, false, SettingsView.ProviderConnection.pending())),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://localhost:1234/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot)))));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String html = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains(">확인 중<", "hx-get=\"/settings/llm-status\"", "id=\"prov-status-0\"");
    }

    @Test
    @DisplayName("GET /settings — 임베딩·리랭커는 표로, 주소마다 한 줄과 자기 상태 배지가 붙는다(역할 · 모델명 · 주소 · 기타)")
    void embeddingAndRerankerRenderAsATableWithPerAddressStatus() throws Exception {
        SettingItem hot = new SettingItem(SettingsKeys.SEARCH_RRF_K, "settings.item.rrf-k", "60",
                "number", true, false, null, 1.0, 1000.0, 1.0);
        when(settingsService.buildView()).thenReturn(new SettingsView(
                List.of(providerRow("local", true, false, SettingsView.ProviderConnection.pending())),
                "COST_FIRST", "0.0", "6000", "bge-m3", "http://e1:1/v1;http://e2:1/v1", "1024", "chroma",
                List.of(new SettingGroup("search_hot", "settings.group.search_hot", List.of(hot))),
                "bge-reranker-v2-m3", "-",
                List.of(new SettingsView.EndpointRow("http://e1:1/v1", SettingsView.ProviderConnection.pending()),
                        new SettingsView.EndpointRow("http://e2:1/v1", SettingsView.ProviderConnection.pending())),
                List.of(new SettingsView.EndpointRow("-", SettingsView.ProviderConnection.notConfigured()))));
        AppUserDetails admin = new AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false);

        String html = mvc.perform(get("/settings").locale(Locale.KOREAN).with(user(admin)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains(">역할<", ">모델<", ">주소<", ">기타<", ">임베딩<", ">리랭커<",
                "id=\"embed-status-0\"", "id=\"embed-status-1\"", "id=\"rerank-status-0\"", "bge-reranker-v2-m3");
        assertThat(html).contains("http://e1:1/v1", "http://e2:1/v1");
    }

    @Test
    @DisplayName("GET /settings/llm-status — 임베딩·리랭커 주소별 배지도 같은 응답이 id 로 바꿔 끼운다")
    void statusEndpointAlsoCarriesTheAddressBadges() throws Exception {
        when(settingsService.refreshProviderConnections()).thenReturn(List.of(
                providerRow("a", true, false, SettingsView.ProviderConnection.reachable(12L, true))));
        when(settingsService.embeddingEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://e1:1/v1", SettingsView.ProviderConnection.reachable(7L, true)),
                new SettingsView.EndpointRow("http://e2:1/v1", SettingsView.ProviderConnection.unreachable("Connection refused"))));
        when(settingsService.rerankerEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://r1:1", SettingsView.ProviderConnection.reachable(9L, null))));

        String html = mvc.perform(get("/settings/llm-status").locale(Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("id=\"embed-status-0\"", "id=\"embed-status-1\"", "id=\"rerank-status-0\"",
                ">정상<", ">접속불가<", "Connection refused");
    }

    @Test
    @DisplayName("GET /settings/llm-status — 서버는 응답하는데 설정한 모델이 목록에 없으면 정상이 아니라 '모델없음' 배지가 나온다")
    void addressBadgeSaysModelMissingWhenTheModelIsNotListed() throws Exception {
        when(settingsService.refreshProviderConnections()).thenReturn(List.of(
                providerRow("a", true, false, SettingsView.ProviderConnection.reachable(12L, true))));
        when(settingsService.embeddingEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://e1:1/v1", SettingsView.ProviderConnection.reachable(7L, false))));
        when(settingsService.rerankerEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://r1:1", SettingsView.ProviderConnection.reachable(9L, true))));

        String html = mvc.perform(get("/settings/llm-status").locale(Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains(">모델없음<");
        assertThat(count(html, ">모델없음<")).as("모델이 없는 임베딩 한 곳만").isEqualTo(1);
    }

    @Test
    @DisplayName("GET /settings/llm-status — 모델이 있는 주소의 '정상' 배지가 사라지지 않는다(주소마다 자기 배지가 한 개씩)")
    void everyAddressKeepsItsOwnBadge() throws Exception {
        when(settingsService.refreshProviderConnections()).thenReturn(List.of());
        when(settingsService.embeddingEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://e1:1/v1", SettingsView.ProviderConnection.reachable(7L, false)),
                new SettingsView.EndpointRow("http://e2:1/v1", SettingsView.ProviderConnection.unreachable("refused"))));
        when(settingsService.rerankerEndpoints()).thenReturn(List.of(
                new SettingsView.EndpointRow("http://r1:1", SettingsView.ProviderConnection.reachable(9L, true))));

        String html = mvc.perform(get("/settings/llm-status").locale(Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(count(html, ">모델없음<")).isEqualTo(1);
        assertThat(count(html, ">접속불가<")).isEqualTo(1);
        assertThat(count(html, ">정상<")).as("모델이 있는 리랭커 주소의 정상 배지").isEqualTo(1);
    }

    // ── 설정 화면 정리: 재기동 필요 · 임베딩 차원 · 접히는 카드 ────────────────────────────────────

    @Test
    @DisplayName("GET /admin/settings/thinking — 카드는 접힌 채(<details> 에 open 이 없다)로 오고, [다시 계산] 은 접힌 머리말 밖(본문)에 있다")
    void thinkingCardIsCollapsedByDefault() throws Exception {
        com.example.ragagent.model.ThinkingPreview preview = previewIn(Locale.KOREAN);
        when(thinkingPreview.preview()).thenReturn(preview);

        String html = mvc.perform(get("/admin/settings/thinking").locale(Locale.KOREAN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<details class=\"thinking-card-details\">");
        assertThat(html).as("처음에는 접혀 있다").doesNotContain("<details class=\"thinking-card-details\" open");
        int summaryEnd = html.indexOf("</summary>");
        assertThat(summaryEnd).isPositive();
        assertThat(html.substring(0, summaryEnd)).contains("thinking-chevron", "생각(추론) 수준 — 호출 지점별", "관리자 전용")
                .as("머리말 안에는 버튼이 없다 — 누를 때 카드까지 접었다 폈다 하지 않게")
                .doesNotContain("<button");
        assertThat(html.indexOf("hx-target=\"#thinking-card\"")).isGreaterThan(summaryEnd);
        assertThat(html).contains("다시 계산");
    }
}
