package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.boot.BootConfigRepository;
import com.example.ragagent.config.boot.BootSetting;
import com.example.ragagent.config.boot.BootSettingCatalog;
import com.example.ragagent.config.boot.BootSettingSources;
import com.example.ragagent.config.boot.BootSettingSources.Row;
import com.example.ragagent.config.boot.BootSettingSources.Source;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.restart.AppRestarter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 카드마다 하나씩 놓이는 기동 설정 묶음 — 무엇이 보이고, 언제 감추고, 저장하면 무엇이 바뀌는가. */
@WebMvcTest(value = BootSettingsController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@WithMockUser(roles = "ADMIN")
@ResourceLock("global-state")
class BootSettingsRenderTest {

    @Autowired MockMvc mvc;
    @MockitoBean BootConfigRepository repo;
    @MockitoBean BootSettingSources sources;
    @MockitoBean AppRestarter restarter;
    @MockitoBean AuditLogger audit;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    private final Map<String, Row> rows = new HashMap<>();

    @BeforeEach
    void setUp() {
        when(restarter.available()).thenReturn(AppRestarter.Method.MANUAL);
        when(sources.rows()).thenAnswer(i -> BootSettingCatalog.ALL.stream().map(s -> rows.getOrDefault(s.name(), row(s.name(), "값", Source.DEFAULT, null))).toList());
        when(sources.row(anyString())).thenAnswer(i -> Optional.of(rows.getOrDefault(i.<String>getArgument(0), row(i.getArgument(0), "값", Source.DEFAULT, null))));
        rows.put("VECTORSTORE_TYPE", row("VECTORSTORE_TYPE", "sqlite-vec", Source.DEFAULT, null));
        rows.put("IMAGE_OCR_ENABLED", row("IMAGE_OCR_ENABLED", "false", Source.DEFAULT, null));
    }

    private static Row row(String name, String effective, Source source, String stored) {
        BootSetting s = BootSettingCatalog.find(name).orElseThrow();
        return new Row(s, effective, source, stored, stored != null && source != Source.ENV, source == Source.ENV);
    }

    private String html(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(csrf()).locale(Locale.KOREAN)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String section(String name) throws Exception {
        return html(get("/admin/boot-settings").param("section", name));
    }

    @Test
    @DisplayName("벡터 DB — 기본은 sqlite-vec 이고 그것에 필요한 차원만, Chroma 의 줄은 고른 뒤에만 나온다. pgvector 는 아직 고를 수 없다")
    void vectorStore() throws Exception {
        assertThat(section("vectorstore")).contains("sqlite-vec (앱에 내장, 기본)", "Chroma (별도 서버)", "hx-confirm=\"벡터 DB 를 바꾸면", "boot-row-EMBED_DIMENSIONS").doesNotContain("CHROMA_HOST").doesNotContain("고급").doesNotContain("pg");

        rows.put("VECTORSTORE_TYPE", row("VECTORSTORE_TYPE", "sqlite-vec", Source.DEFAULT, "chroma"));      // 저장했고 재시작을 기다린다
        String chosen = section("vectorstore");
        assertThat(chosen).contains("boot-row-CHROMA_HOST", "boot-row-CHROMA_PORT", "고급 (2)").doesNotContain("EMBED_DIMENSIONS");
        assertThat(chosen.indexOf("<details")).as("시간 제한은 접힌 곳에").isLessThan(chosen.indexOf("CHROMA_READ_TIMEOUT_SECONDS")).isGreaterThan(chosen.indexOf("CHROMA_PORT"));

        rows.put("VECTORSTORE_TYPE", row("VECTORSTORE_TYPE", "sqlite-vec", Source.ENV, "chroma"));
        assertThat(section("vectorstore")).as("환경변수가 이기면 화면 값은 쓰이지 않는다").doesNotContain("boot-row-CHROMA_HOST").doesNotContain("boot-edit-VECTORSTORE_TYPE");
    }

    @Test
    @DisplayName("묶음은 자기 것만 — 임베딩·리랭커 값은 위 표에 있어 되풀이하지 않고, tessdata 는 OCR 을 켰을 때만, 바꿔 둔 줄은 감추지 않는다")
    void sections() throws Exception {
        rows.put("EMBED_BASE_URLS", row("EMBED_BASE_URLS", "http://embed:1/v1", Source.SCREEN, null));
        rows.put("EMBED_READ_TIMEOUT_SECONDS", row("EMBED_READ_TIMEOUT_SECONDS", "119", Source.DEFAULT, null));
        String embedding = section("embedding");
        assertThat(embedding).contains("boot-row-EMBED_BASE_URLS", "119").doesNotContain("AUTH_ENABLED");
        assertThat(embedding.split("http://embed:1/v1", -1)).as("입력칸에만").hasSize(2);
        assertThat(section("conversion")).doesNotContain("TESSDATA");
        rows.put("IMAGE_OCR_TESSDATA_PATH", row("IMAGE_OCR_TESSDATA_PATH", "", Source.DEFAULT, "/data"));
        assertThat(section("conversion")).contains("boot-row-IMAGE_OCR_TESSDATA_PATH");
        mvc.perform(get("/admin/boot-settings").param("section", "없음")).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("저장 — 그 묶음과 화면 위의 재시작 막대가 함께 온다. 틀리면 저장하지 않고 그 줄의 입력칸이 열린 채 까닭을 보인다")
    void save() throws Exception {
        String bad = html(post("/admin/boot-settings/save").param("name", "CHROMA_PORT").param("value", "abc"));
        assertThat(bad).contains("id=\"boot-section-vectorstore\"", "id=\"boot-error\"");
        verify(repo, never()).upsert(any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
        rows.put("LLM_READ_TIMEOUT_SECONDS", row("LLM_READ_TIMEOUT_SECONDS", "180", Source.DEFAULT, null));
        String advanced = html(post("/admin/boot-settings/save").param("name", "LLM_READ_TIMEOUT_SECONDS").param("value", "1"));
        assertThat(advanced).containsPattern("<details[^>]*open").containsPattern("(?s)class=\"col-12 collapse show\" id=\"boot-edit-LLM_READ_TIMEOUT_SECONDS\"");

        rows.put("APP_TIME_ZONE", row("APP_TIME_ZONE", "Asia/Seoul", Source.DEFAULT, "UTC"));
        String ok = html(post("/admin/boot-settings/save").param("name", "APP_TIME_ZONE").param("value", "UTC"));
        verify(repo).upsert(eq("APP_TIME_ZONE"), eq("UTC"), eq(false), any());
        assertThat(ok).contains("id=\"boot-section-operations\"", "재시작 후 반영: UTC", "재시작하면 반영되는 변경 1개").containsPattern("id=\"boot-restart\" hx-swap-oob=\"true\"");
        assertThat(section("operations")).as("묶음만 부를 때는 막대가 없다").doesNotContain("hx-swap-oob");
        assertThat(html(get("/admin/boot-settings/restart-bar"))).contains("재시작하면 반영되는 변경 1개");
    }
}
