package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.DocumentLineMap;
import com.example.ragagent.editor.DocumentSaveService;
import com.example.ragagent.editor.EditorDocument;
import com.example.ragagent.editor.MarkdownBlocks;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.security.CurrentUser;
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
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
    @MockitoBean DocumentSaveService saves;
    @MockitoBean com.example.ragagent.service.ChunkReportService reports;
    @MockitoBean CurrentUser currentUser;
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
        when(service.misnumbered(d, md)).thenReturn(3);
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
        when(currentUser.userId()).thenReturn("root");
        mvc.perform(get("/admin/documents/{id}/edit", DOC).param("chunk", "c0").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-start=\"0\"")))
                .andExpect(content().string(containsString("data-chunk=\"c0\"")))
                .andExpect(content().string(containsString("data-max-caption=\"300\"")))
                // 브라우저에 남기는 초안은 사용자별로 갈리고, 로그아웃 단추가 같은 이름으로 그것을 지운다
                .andExpect(content().string(matchesPattern("(?s).*id=\"doc-editor\"[^>]*data-user=\"root\".*")))
                .andExpect(content().string(matchesPattern("(?s).*id=\"logout-form\"[^>]*data-user=\"root\"[^>]*data-drafts=\"[^\"?]+.*")))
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
                .andExpect(jsonPath("$.chunks[0].line").value(0)).andExpect(jsonPath("$.state").value("OK"))
                .andExpect(jsonPath("$.misnumbered").value(3));
        mvc.perform(get("/admin/documents/{id}/edit/blocks", DOC).param("token", "tok").param("from", "0").param("to", "50").with(user(ADMIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[1].spans[0].text").value("본문"));
    }

    @Test
    @DisplayName("목차에 이 문서의 열린 신고가 자리와 함께 실린다")
    void reports() throws Exception {
        when(reports.openForDocument(DOC)).thenReturn(List.of(new com.example.ragagent.service.ChunkReportService.ReportView(
                new com.example.ragagent.repository.ChunkReportRepository.Report(1L, "c0", DOC, "latest", "x", "u1", "t1", null, null, "OUTDATED", "작년 기준입니다", "h", "본문", "open",
                        null, null, "2026-12-20 01:02:03", null), true)));
        mvc.perform(get("/admin/documents/{id}/edit/outline", DOC).with(user(ADMIN)).locale(java.util.Locale.KOREAN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.reports[0].chunkId").value("c0")).andExpect(jsonPath("$.reports[0].no").value(1)).andExpect(jsonPath("$.reports[0].block").value(0))
                .andExpect(jsonPath("$.reports[0].reports[0].reason").value("오래됨 · 업데이트 필요")).andExpect(jsonPath("$.reports[0].reports[0].comment").value("작년 기준입니다"))
                .andExpect(jsonPath("$.reports[0].reports[0].changed").value(true));
    }

    @Test
    @DisplayName("없는 구간의 차이를 물으면 422, 관리자가 아니면 403")
    void region() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit/region", DOC).param("token", "tok").param("index", "0").with(user(ADMIN)))
                .andExpect(status().isUnprocessableEntity()).andExpect(content().string(containsString("구간")));
        mvc.perform(get("/admin/documents/{id}/edit/region", DOC).param("token", "tok").param("index", "0").with(user(USER)).accept("text/html")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("거절한 까닭은 보는 사람의 언어로 나간다")
    void reasonsFollowTheLanguage() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit/region", DOC).param("token", "tok").param("index", "7").param("lang", "en").with(user(ADMIN)))
                .andExpect(status().isUnprocessableEntity()).andExpect(content().string("There is no such part: 7"));
        mvc.perform(get("/admin/documents/{id}/edit/blocks", DOC).param("token", "old").param("from", "0").param("to", "9").param("lang", "en").with(user(ADMIN)))
                .andExpect(status().isConflict()).andExpect(content().string("The document has changed since — reload it"));
        mvc.perform(get("/admin/documents/{id}/edit/region", DOC).param("token", "tok").param("index", "7").param("lang", "ko").with(user(ADMIN)))
                .andExpect(content().string("없는 구간입니다: 7"));
    }

    @Test
    @DisplayName("그사이 바뀐 문서는 409 와 사유, 없는 문서는 404")
    void conflictAndMissing() throws Exception {
        mvc.perform(get("/admin/documents/{id}/edit/blocks", DOC).param("token", "old").param("from", "0").param("to", "50").with(user(ADMIN)))
                .andExpect(status().isConflict()).andExpect(content().string(containsString("다시 불러와")));
        when(service.open(any())).thenThrow(new DocumentEditService.NotFoundException("x"));
        mvc.perform(get("/admin/documents/{id}/edit", "x").with(user(ADMIN))).andExpect(status().isNotFound());
    }

    private static final String BODY = """
            {"draft":{"token":"tok","touches":[{"block":2,"action":"set","content":{"type":"PARAGRAPH","spans":[{"text":"새 글","b":true}]}}],"choices":{}},"digest":"d","keywords":true}""";

    @Test
    @DisplayName("저장 — 관리자와 CSRF 가 있어야 하고, 화면이 보낸 수정이 그대로 전달된다")
    void saves() throws Exception {
        when(currentUser.userId()).thenReturn("root");
        when(saves.save(eq(DOC), any(), eq("d"), eq(true), eq("root"))).thenReturn("task-1");
        mvc.perform(post("/admin/documents/{id}/edit/save", DOC).contentType("application/json").content(BODY).with(user(ADMIN))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/documents/{id}/edit/save", DOC).contentType("application/json").content(BODY).with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/documents/{id}/edit/save", DOC).contentType("application/json").content(BODY).with(user(ADMIN)).with(csrf()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.taskId").value("task-1"));
        var draft = org.mockito.ArgumentCaptor.forClass(DocumentEditService.Draft.class);
        org.mockito.Mockito.verify(saves).save(any(), draft.capture(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
        var span = draft.getValue().touches().get(0).content().spans().get(0);
        org.assertj.core.api.Assertions.assertThat(span.text()).isEqualTo("새 글");
        org.assertj.core.api.Assertions.assertThat(span.b()).isTrue();
        org.assertj.core.api.Assertions.assertThat(span.i()).isFalse();
    }

    @Test
    @DisplayName("고치던 블록의 MD 글자 — 표의 칸 목록이 그대로 전달된다")
    void markdown() throws Exception {
        String body = """
                {"token":"tok","block":2,"content":{"type":"TABLE","level":0,"rows":[[{"row":0,"col":0,"spans":null,"images":null},{"row":-1,"col":0,"spans":[{"text":"새"}]}]],"cols":[0,-1]}}""";
        when(service.markdown(any(), eq(2), any())).thenReturn("| 가 | 새 |");
        mvc.perform(post("/admin/documents/{id}/edit/markdown", DOC).contentType("application/json").content(body).with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/documents/{id}/edit/markdown", DOC).contentType("application/json").content(body).with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.raw").value("| 가 | 새 |"));
        var content = org.mockito.ArgumentCaptor.forClass(com.example.ragagent.editor.BlockEdits.Content.class);
        org.mockito.Mockito.verify(service).markdown(any(), any(), content.capture());
        org.assertj.core.api.Assertions.assertThat(content.getValue().cols()).containsExactly(0, -1);
        org.assertj.core.api.Assertions.assertThat(content.getValue().from()).isNull();
        org.assertj.core.api.Assertions.assertThat(content.getValue().rows().get(0).get(0).spans()).isNull();
        org.assertj.core.api.Assertions.assertThat(content.getValue().rows().get(0).get(1).spans().get(0).text()).isEqualTo("새");
    }

    @Test
    @DisplayName("저장 거절 — 바뀐 문서 409, 다른 작업 중 423, 쓸 수 없는 내용 422. 모두 사유가 그대로 나간다")
    void refusals() throws Exception {
        for (var x : List.of(java.util.Map.entry(new DocumentEditService.ChangedException(), 409), java.util.Map.entry(new DocumentSaveService.BusyException(), 423),
                java.util.Map.entry(new IllegalArgumentException("이유"), 422))) {
            org.mockito.Mockito.doThrow(x.getKey()).when(saves).save(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
            mvc.perform(post("/admin/documents/{id}/edit/save", DOC).contentType("application/json").content(BODY).with(user(ADMIN)).with(csrf()))
                    .andExpect(status().is(x.getValue())).andExpect(content().string(x.getKey().getMessage()));
        }
    }
}
