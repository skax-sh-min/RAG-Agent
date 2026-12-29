package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.editor.CarryOverService;
import com.example.ragagent.ingestion.CarryOver.Report;
import com.example.ragagent.ingestion.CarryOver.Section;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.StorageQuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 올리기 전에 견주기 — 관리자 전용, 조각 렌더링(실제 템플릿과 번들), 받은 파일을 남기지 않는다. */
@WebMvcTest(value = DocumentCompareController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class DocumentCompareControllerWebMvcTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u2", "user@example.com", null, "User", "USER", true, false);
    private static final MockMultipartFile FILE = new MockMultipartFile("file", "guide.md", "text/markdown", "# 가이드\n\n본문".getBytes(StandardCharsets.UTF_8));

    @TempDir Path dir;
    @Autowired MockMvc mvc;

    @MockitoBean CarryOverService carryOver;
    @MockitoBean RagService rag;
    @MockitoBean DocumentVersions versions;
    @MockitoBean StorageQuotaService quota;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @BeforeEach
    void setUp() throws Exception {
        when(threadContextResolver.supportsParameter(any())).thenAnswer(i ->
                ((org.springframework.core.MethodParameter) i.getArgument(0)).getParameterType() == ThreadContext.class);
        when(threadContextResolver.resolveArgument(any(), any(), any(), any())).thenReturn(new ThreadContext("t", "u1", Locale.KOREAN, true));
        when(versions.resolve(any())).thenReturn("10.0");
        when(rag.userDocumentsDir(any())).thenReturn(dir);
        when(rag.findDocument(any(), any())).thenReturn(Optional.empty());
    }

    private String html(String replaces) throws Exception {
        var request = multipart("/admin/documents/compare").file(FILE).param("version", "10.0").with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN);
        if (replaces != null) request.param("replaces", replaces);
        return mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8).replace("&quot;", "\"");
    }

    private static Section s(int key, String heading) {
        return new Section(key, heading);
    }

    @Test
    @DisplayName("이어받을 문서와 바뀌는 절, 고를 수 있는 절을 보인다 — 제목은 이스케이프한다")
    void showsTheReport() throws Exception {
        Report r = new Report("old", "안내서", "9.0", 97, 40, 10, 5, 2, 120, List.of(s(3, "설정 <b>"), s(4, "")), List.of(s(9, "부록 (+2)")), List.of(s(-1, "옛 절")),
                List.of(s(3, "설정 <b>")), List.of(s(4, "")), List.of(s(-1, "사라진 절")));
        when(carryOver.compare(any(), eq("guide.md"), eq("10.0"), anyBoolean(), isNull(), any()))
                .thenReturn(new CarryOverService.Comparison(new CarryOverService.Match("same.md_1", "10.0", 88), "같은 버전 문서", r));

        String html = html(null);

        assertThat(html).contains("\"안내서\" (9.0) 에서 이어받습니다", "소제목 97% 같음", "그대로 120 · 바뀜 2 · 생김 1 · 없어짐 1", "가져옴 50 · 새로 만듦 5 · 가져오지 않음 2",
                "설정 &lt;b&gt;", "부록 (+2)", "사라진 절", "(첫 제목 앞)", "name=\"keep\" value=\"3\"", "name=\"keep\" value=\"4\"",
                "이 버전의 \"같은 버전 문서\" 과(와) 소제목이 88% 같습니다", "data-doc-id=\"same.md_1\"");
        try (var files = Files.walk(dir)) {
            assertThat(files.filter(Files::isRegularFile)).as("받은 파일").isEmpty();
        }
    }

    @Test
    @DisplayName("이어받을 문서가 없으면 전체를 색인한다고 말하고, 바꿀 문서를 정했으면 그 이름을 보인다")
    void nothingToCarryOver() throws Exception {
        when(carryOver.compare(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(new CarryOverService.Comparison(null, null, null));

        assertThat(html(null)).contains("이어받을 이전 판이 없습니다").doesNotContain("data-carry");
        assertThat(html("guide v1.7.docx_ab12cd34")).contains("\"guide v1.7.docx\" 을(를) 이 파일로 바꿉니다", "data-carry=\"separate\"", "data-replaces=\"guide v1.7.docx_ab12cd34\"");
    }

    @Test
    @DisplayName("관리자가 아니면 견줄 수 없다")
    void adminsOnly() throws Exception {
        mvc.perform(multipart("/admin/documents/compare").file(FILE).with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(carryOver);
    }
}
