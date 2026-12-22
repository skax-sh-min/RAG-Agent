package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.DocumentLineMap;
import com.example.ragagent.editor.EditorDocument;
import com.example.ragagent.editor.MarkdownBlocks;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.AdminService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 문서 편집 화면 — 관리자만 열리고, 본문은 JSON 으로만 나가며, 그사이 바뀐 문서는 409 다. */
@WebMvcTest(value = DocumentEditController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class DocumentEditControllerTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("root", "root@example.com", null, "관리자", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u1", "u1@example.com", null, "사용자", "USER", true, false);
    /** 실제 문서 id 에는 점과 한글이 들어간다. */
    private static final String DOC = "운영 안내.v1.docx_ab12cd34";

    @Autowired MockMvc mvc;

    @MockitoBean DocumentEditService service;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @BeforeEach
    void setUp() {
        List<String> md = List.of("## 점검 <script>x</script>", "", "본문");
        String chunk = String.join("\n", md);
        EditorDocument d = new EditorDocument(DOC, "운영 안내.v1.docx", null, "latest", null, false, md, MarkdownBlocks.parse(md),
                List.of(new AdminService.ChunkRow("c0", chunk, chunk, Map.of())), DocumentLineMap.of(md, List.of(chunk)), "tok", EditorDocument.State.OK);
        when(service.open(DOC)).thenReturn(d);
        when(service.opened(eq(DOC), eq("tok"))).thenReturn(d);
        when(service.opened(eq(DOC), eq("old"))).thenThrow(new DocumentEditService.ChangedException());
    }

    @Test
    @DisplayName("관리자가 아니면 화면도 본문도 받지 못한다")
    void adminOnly() throws Exception {
        for (String path : List.of("/edit", "/edit/outline", "/edit/blocks?token=tok&from=0&to=9")) {
            mvc.perform(get("/admin/documents/{id}" + path, DOC).with(user(USER)).accept("text/html")).andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("화면에는 본문이 없고(JSON 으로 따로 받는다) 문구가 들어 있다")
    void page() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit", DOC).param("chunk", "c0").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-start=\"0\"")))
                .andExpect(content().string(containsString("/js/document-editor")))
                .andExpect(content().string(not(containsString("editor.status.loading??"))))
                .andExpect(content().string(not(containsString("??editor."))))
                .andExpect(content().string(not(containsString("<script>x</script>"))));
    }

    @Test
    @DisplayName("목차와 블록 묶음 — 제목·종류·청크 자리")
    void json() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit/outline", DOC).with(user(ADMIN))).andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("tok")).andExpect(jsonPath("$.headings[0].level").value(2))
                .andExpect(jsonPath("$.chunks[0].line").value(0)).andExpect(jsonPath("$.state").value("OK"));
        mvc.perform(get("/admin/documents/{id}/edit/blocks", DOC).param("token", "tok").param("from", "0").param("to", "50").with(user(ADMIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[1].spans[0].text").value("본문"));
    }

    @Test
    @DisplayName("그사이 바뀐 문서는 409 와 사유, 없는 문서는 404")
    void conflictAndMissing() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit/blocks", DOC).param("token", "old").param("from", "0").param("to", "50").with(user(ADMIN)))
                .andExpect(status().isConflict()).andExpect(content().string(containsString("다시 불러와")));
        when(service.open(any())).thenThrow(new DocumentEditService.NotFoundException("x"));
        mvc.perform(get("/admin/documents/{id}/edit", "x").with(user(ADMIN))).andExpect(status().isNotFound());
    }
}
