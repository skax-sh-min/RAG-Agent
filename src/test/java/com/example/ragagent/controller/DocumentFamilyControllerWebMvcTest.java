package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentFamilyService.Candidate;
import com.example.ragagent.service.DocumentFamilyService.Comparison;
import com.example.ragagent.service.DocumentFamilyService.Doc;
import com.example.ragagent.service.DocumentFamilyService.Linked;
import com.example.ragagent.service.DocumentFamilyService.Pair;
import com.example.ragagent.service.DocumentRenameService;
import com.example.ragagent.service.DocumentVersionService.Why;
import com.example.ragagent.service.DocumentVersions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 「문서 잇기」 다이얼로그 — 관리자 전용, 조각 렌더링(실제 템플릿과 번들), 고른 짝만 잇기. */
@WebMvcTest(value = DocumentFamilyController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class DocumentFamilyControllerWebMvcTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u2", "user@example.com", null, "User", "USER", true, false);

    @Autowired MockMvc mvc;

    @MockitoBean DocumentFamilyService families;
    @MockitoBean DocumentRenameService names;
    @MockitoBean DocumentVersions versions;
    @MockitoBean AuditLogger audit;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @BeforeEach
    void setUp() throws Exception {
        when(threadContextResolver.supportsParameter(any())).thenAnswer(i ->
                ((org.springframework.core.MethodParameter) i.getArgument(0)).getParameterType() == ThreadContext.class);
        when(threadContextResolver.resolveArgument(any(), any(), any(), any())).thenReturn(new ThreadContext("t", "u1", Locale.KOREAN, true));
        when(versions.names()).thenReturn(List.of("9.0", "10.0"));
        when(versions.defaultName()).thenReturn("9.0");
        when(families.compare("9.0", "10.0")).thenReturn(new Comparison("9.0", "10.0",
                List.of(new Pair(doc("linked9", null), doc("linked10", null))),
                List.of(new Candidate(new Pair(doc("a, 9.md_1", "안내 <서>"), doc("a10.md_2", null)), 92, false),
                        new Candidate(new Pair(doc("scan.pdf_3", null), doc("scan.pdf_4", null)), 0, true)),
                List.of(doc("only9", null)), List.of(doc("only10", null))));
    }

    private static Doc doc(String id, String name) {
        return new Doc(id, name == null ? id + ".md" : name, id + ".md", name != null, "9.0", 3, name == null ? List.of() : List.of("batch", "api"));
    }

    private String html(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("관리자가 아니면 보지도 잇지도 못한다")
    void adminOnly() throws Exception {
        mvc.perform(get("/admin/versions/links").param("left", "9.0").param("right", "10.0").with(user(USER))).andExpect(status().isForbidden());
        for (String path : List.of("/admin/versions/links", "/admin/versions/links/remove")) {
            mvc.perform(post(path).with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        }
        verifyNoInteractions(families);
    }

    @Test
    @DisplayName("다이얼로그 — 많이 겹치는 짝만 미리 골라 두고, 무엇을 채우는지와 이은 문서를 보인다")
    void dialog() throws Exception {
        String html = html(get("/admin/versions/links").param("left", "9.0").param("right", "10.0"));
        assertThat(html).contains("같은 문서로 보이는 것 2개").contains("겹침 92%").contains("파일명이 같음").contains("안내 &lt;서&gt;")
                .contains("이름을 채웁니다: 안내 &lt;서&gt;").contains("태그를 채웁니다: batch, api").contains("이은 문서 1개").contains("only9").contains("only10");
        assertThat(html).containsPattern("value=\"a, 9.md_1/a10.md_2\"[^>]*checked").doesNotContainPattern("value=\"scan.pdf_3/scan.pdf_4\"[^>]*checked");
        assertThat(html(get("/admin/versions/links").param("left", "9.0").param("right", "9.0"))).contains("서로 다른 두 버전을 고르세요");
    }

    @Test
    @DisplayName("고른 짝만 잇는다 — 하나만 골라도 쉼표에서 나뉘지 않는다. 목록과 카드를 새로 읽게 하고, 채운 이름의 작업 번호를 알린다")
    void link() throws Exception {
        when(families.linkAll(any(), any(), anyBoolean())).thenReturn(new Linked(1, List.of(new Why("link-taken", List.of("10.0", "가", "나"))), List.of("a10.md_2"), 1, List.of("c.md — 진행 중")));
        when(names.refresh(eq(List.of("a10.md_2")), any())).thenReturn("task-3");
        String html = mvc.perform(post("/admin/versions/links").param("left", "9.0").param("right", "10.0").param("pair", "a, 9.md_1/a10.md_2").param("fill", "true")
                        .with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN)).andExpect(status().isOk())
                .andExpect(header().string("HX-Trigger", "{\"doc-links-changed\":{},\"doc-name-task\":{\"taskId\":\"task-3\"}}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        verify(families).linkAll("u1", List.of(Map.entry("a, 9.md_1", "a10.md_2")), true);
        verify(audit).log(eq("document.link"), eq("a, 9.md_1"), any());
        assertThat(html).contains("1개를 이었습니다").contains("“10.0” 버전에 같은 문서가 둘이 됩니다: 가, 나").contains("c.md — 진행 중");
    }

    @Test
    @DisplayName("직접 고른 두 문서를 잇고, 아무것도 고르지 않으면 그렇게 말한다. 끊으면 다시 그린다")
    void manualAndUnlink() throws Exception {
        when(families.linkAll(any(), any(), anyBoolean())).thenReturn(new Linked(1, List.of(), List.of(), 0, List.of()));
        html(post("/admin/versions/links").param("left", "9.0").param("right", "10.0").param("manualLeft", "only9").param("manualRight", "only10"));
        verify(families).linkAll("u1", List.of(Map.entry("only9", "only10")), false);
        assertThat(html(post("/admin/versions/links").param("left", "9.0").param("right", "10.0"))).contains("이을 문서를 고르세요");
        mvc.perform(post("/admin/versions/links/remove").param("docId", "linked10").param("left", "9.0").param("right", "10.0").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk()).andExpect(header().string("HX-Trigger", "{\"doc-links-changed\":{}}"));
        verify(families).unlink("linked10");
    }

    @Test
    @DisplayName("카드의 후보 수 — 없으면 빈 글자라 배지가 보이지 않는다")
    void count() throws Exception {
        assertThat(html(get("/admin/versions/links/count").param("version", "10.0"))).isEqualTo("후보 2");
        when(families.compare("9.0", "11.0")).thenReturn(new Comparison("9.0", "11.0", List.of(), List.of(), List.of(), List.of()));
        assertThat(html(get("/admin/versions/links/count").param("version", "11.0"))).isEmpty();
    }
}
