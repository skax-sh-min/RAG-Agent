package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentVersionService;
import com.example.ragagent.service.DocumentVersionService.Action;
import com.example.ragagent.service.DocumentVersionService.Plan;
import com.example.ragagent.service.DocumentVersionService.Result;
import com.example.ragagent.service.DocumentVersionService.Row;
import com.example.ragagent.service.DocumentVersionService.Step;
import com.example.ragagent.service.DocumentVersionService.Why;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 「버전」 카드의 엔드포인트 — 관리자 전용, 조각 렌더링(실제 템플릿과 번들), 거절의 까닭, 진행과 감사. */
@WebMvcTest(value = DocumentVersionController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class DocumentVersionControllerWebMvcTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u2", "user@example.com", null, "User", "USER", true, false);

    @Autowired MockMvc mvc;

    @MockitoBean DocumentVersionService service;
    @MockitoBean DocumentVersions versions;
    @MockitoBean RagService ragService;
    @MockitoBean IndexingProgressService progress;
    @MockitoBean AuditLogger audit;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @BeforeEach
    void setUp() throws Exception {
        when(threadContextResolver.supportsParameter(any())).thenAnswer(i ->
                ((org.springframework.core.MethodParameter) i.getArgument(0)).getParameterType() == ThreadContext.class);
        when(threadContextResolver.resolveArgument(any(), any(), any(), any())).thenReturn(new ThreadContext("t", "u1", Locale.KOREAN, true));
        when(service.supported()).thenReturn(true);
        when(versions.names()).thenReturn(List.of("9.0", "10.0 #1"));
        when(versions.defaultName()).thenReturn("9.0");
        when(progress.newTaskId()).thenReturn("task-1");
    }

    private static Plan plan(boolean rename, List<String> missing, Why... blockers) {
        return new Plan(rename ? Action.RENAME : Action.MOVE, "latest", "9.0", !rename, List.of("a", "b"), 2388, 7, missing, 4, 0, List.of(blockers));
    }

    private String html(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("관리자가 아니면 보기도 바꾸기도 못 한다")
    void adminOnly() throws Exception {
        mvc.perform(get("/admin/versions").with(user(USER))).andExpect(status().isForbidden());
        for (String path : List.of("plan", "rename", "move", "copy", "default", "delete")) {
            mvc.perform(post("/admin/versions/" + path).param("name", "9.0").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        }
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("카드 — 기본 버전에는 [기본으로]·[지우기]가 없고, 이름은 값으로만 실린다")
    void card() throws Exception {
        when(service.overview()).thenReturn(List.of(new Row("9.0", true, 23, 2388, 12, false), new Row("10.0 #1\"><b>", false, 0, 0, 0, true)));
        String html = html(get("/admin/versions"));
        assertThat(html).contains("2,388").contains("data-version=\"9.0\"").contains("value=\"10.0 #1&quot;&gt;&lt;b&gt;\"").doesNotContain("\"><b>")
                .doesNotContain("지금 문서는 어느 버전인가요?");
        assertThat(Pattern.compile("openVersionCheck\\(this.dataset.version\\)").matcher(html).results().count()).isEqualTo(1);
        assertThat(html).as("문서가 없는 버전은 이을 것이 없다").doesNotContain("openLinkDialog");
        assertThat(Pattern.compile("hx-post=\"/admin/versions/delete\"").matcher(html).results().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("버전을 나눈 적이 없으면 지금 문서의 버전부터 묻는다 — Chroma 면 묻지 않고 까닭을 보인다")
    void firstSplit() throws Exception {
        when(service.overview()).thenReturn(List.of(new Row("latest", true, 23, 2388, 12, false)));
        assertThat(html(get("/admin/versions"))).contains("지금 문서는 어느 버전인가요?");
        when(service.supported()).thenReturn(false);
        assertThat(html(get("/admin/versions"))).doesNotContain("지금 문서는 어느 버전인가요?").contains("sqlite-vec 에서만 됩니다").contains("disabled");
    }

    @Test
    @DisplayName("다이얼로그 — 옮기기는 그 버전의 문서만 고르게 하고, 이름 바꾸기는 문서를 묻지 않는다")
    void dialog() throws Exception {
        when(ragService.listDocuments(any())).thenReturn(List.of(
                new DocumentInfo("id-a", "a.md", "설치 안내", "9.0", 1, "t", "s", List.of(), List.of()),
                new DocumentInfo("id-b", "b.md", null, "10.0 #1", 1, "t", "s", List.of(), List.of())));
        String move = html(get("/admin/versions/dialog").param("action", "move").param("from", "9.0"));
        assertThat(move).contains("value=\"id-a\"").contains("설치 안내").contains(">a.md</span>").doesNotContain("id-b").contains("<option value=\"10.0 #1\">");
        String rename = html(get("/admin/versions/dialog").param("action", "rename").param("from", "latest"));
        assertThat(rename).contains("“latest” 의 이름 바꾸기").doesNotContain("docIds").doesNotContain("startVersionTask");
        when(service.planRename("latest", "9.0")).thenReturn(plan(true, List.of()));
        assertThat(html(get("/admin/versions/dialog").param("action", "rename").param("from", "latest").param("to", "9.0")))
                .as("이름을 이미 받았으면 미리보기까지").containsPattern("name=\"to\"[^>]*value=\"9.0\"").contains("startVersionTask(this.form)");
        mvc.perform(get("/admin/versions/dialog").param("action", "drop").param("from", "9.0").with(user(ADMIN))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("미리보기 — 무엇이 바뀌는지, 할 수 없으면 까닭만 보이고 시작 버튼이 없다")
    void planFragment() throws Exception {
        when(service.planRename("latest", "9.0")).thenReturn(plan(true, List.of("c.docx")));
        String ok = html(post("/admin/versions/plan").param("action", "rename").param("from", "latest").param("to", "9.0"));
        assertThat(ok).contains("latest → 9.0").contains("문서 2개, 청크 2,388개").contains("대화 7개").contains("4초쯤").contains("c.docx")
                .contains("startVersionTask(this.form)");

        when(service.planMove(List.of("a", "b"), "10.0")).thenReturn(plan(false, List.of(), new Why("file-exists", List.of("a.md", "10.0")), new Why("work-running", List.of())));
        String blocked = html(post("/admin/versions/plan").param("action", "move").param("from", "latest").param("to", "10.0").param("docIds", "a", "b"));
        assertThat(blocked).contains("“10.0” 버전에 같은 이름의 파일이 있습니다: a.md").contains("영향도 분석이 진행 중").doesNotContain("startVersionTask");
    }

    @Test
    @DisplayName("버전 복사 — 이름만 묻고, 무엇을 베끼는지와 더 드는 크기를 보인 뒤 시작한다")
    void copy() throws Exception {
        when(service.overview()).thenReturn(List.of(new Row("latest", true, 23, 2388, 12, false)));
        assertThat(html(get("/admin/versions"))).contains("이 버전 복사").contains("openVersionDialog(&#39;copy&#39;".replace("&#39;", "'"));
        String dialog = html(get("/admin/versions/dialog").param("action", "copy").param("from", "latest"));
        assertThat(dialog).contains("“latest” 복사").contains("name=\"action\" value=\"copy\"").contains("새 이름").doesNotContain("docIds").doesNotContain("version-targets");
        when(service.planCopy("latest", "9.0")).thenReturn(new Plan(Action.COPY, "latest", "9.0", true, List.of("a", "b"), 2388, 0, List.of(), 6, 12_582_912, List.of()));
        String plan = html(post("/admin/versions/plan").param("action", "copy").param("from", "latest").param("to", "9.0"));
        assertThat(plan).contains("LLM 과 임베딩은 쓰지 않습니다").contains("12").contains("대화는 “latest” 에 남습니다").contains("복사하는 동안 6초쯤").contains("복사하기")
                .doesNotContain("출처는 그대로입니다");
        mvc.perform(post("/admin/versions/copy").param("from", "latest").param("to", "9.0").with(user(ADMIN)).with(csrf())).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("task-1"));
    }

    @Test
    @DisplayName("파일명에 쉼표가 든 문서 하나만 골라도 그 문서 하나다 — 스프링은 값이 하나면 쉼표에서 나눈다")
    void commaInADocumentId() throws Exception {
        when(service.planMove(any(), any())).thenReturn(plan(false, List.of()));
        html(post("/admin/versions/plan").param("action", "move").param("from", "latest").param("to", "10.0").param("docIds", "a, b.md_1"));
        verify(service).planMove(List.of("a, b.md_1"), "10.0");
        mvc.perform(post("/admin/versions/move").param("docIds", "c,d.md_2").param("to", "10.0").with(user(ADMIN)).with(csrf())).andExpect(status().isAccepted());
        verify(service).planMove(List.of("c,d.md_2"), "10.0");
    }

    @Test
    @DisplayName("시작 — 할 수 없으면 409 와 까닭, 할 수 있으면 작업 번호. 끝나면 결과를 알리고 감사 기록을 남긴다")
    void start() throws Exception {
        when(service.planRename("latest", "10.0")).thenReturn(plan(true, List.of(), new Why("name-taken", List.of("10.0"))));
        mvc.perform(post("/admin/versions/rename").param("from", "latest").param("to", "10.0").with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("“10.0” 버전이 이미 있습니다. 합치려면 문서 옮기기를 쓰세요."));
        verify(progress, never()).startWorker(any(), any(), any());

        Plan p = plan(true, List.of());
        when(service.planRename("latest", "9.0")).thenReturn(p);
        when(service.apply(eq(p), any(), any())).thenAnswer(i -> {
            Consumer<Step> onStep = i.getArgument(2);
            onStep.accept(Step.BACKUP);
            ((Runnable) i.getArgument(1)).run();
            return new Result(p, 2, List.of("a.md"), "memory-1.db", 3300);
        });
        mvc.perform(post("/admin/versions/rename").param("from", "latest").param("to", "9.0").with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.taskId").value("task-1"));
        ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
        verify(progress).startWorker(eq("task-1"), any(), work.capture());
        work.getValue().run();

        verify(progress).beginUploadCommit("task-1");
        ArgumentCaptor<IndexingProgressEvent> events = ArgumentCaptor.forClass(IndexingProgressEvent.class);
        verify(progress, org.mockito.Mockito.times(2)).publish(eq("task-1"), events.capture());
        assertThat(events.getAllValues()).extracting(IndexingProgressEvent::stage).containsExactly("version", "done");
        assertThat(events.getAllValues().getFirst().message()).isEqualTo("DB 를 백업하는 중");
        assertThat(events.getAllValues().getLast().message()).contains("“latest” 의 이름을 “9.0” (으)로 바꿨습니다. 문서 2개").contains("a.md");
        verify(audit).log(any(), eq("document.version.rename"), eq("latest"), any());
    }

    @Test
    @DisplayName("실패도 반드시 종결 이벤트로 끝난다 — 안 그러면 화면이 끝없이 기다린다")
    void failureEndsTheTask() throws Exception {
        Plan p = plan(false, List.of());
        when(service.planMove(List.of("a"), "9.0")).thenReturn(p);
        when(service.apply(any(), any(), any())).thenThrow(new java.io.IOException("디스크 오류"));
        mvc.perform(post("/admin/versions/move").param("docIds", "a").param("to", "9.0").with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN))
                .andExpect(status().isAccepted());
        ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
        verify(progress).startWorker(any(), any(), work.capture());
        work.getValue().run();
        ArgumentCaptor<IndexingProgressEvent> event = ArgumentCaptor.forClass(IndexingProgressEvent.class);
        verify(progress).publish(eq("task-1"), event.capture());
        assertThat(event.getValue().stage()).isEqualTo("error");
        assertThat(event.getValue().message()).contains("디스크 오류");
        verify(audit, never()).log(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("전환 점검 조각 — 빠지는 것을 보이고, 막는 까닭이 있으면 버튼이 꺼진다")
    void switchCheck() throws Exception {
        DocumentFamilyService.Doc doc = new DocumentFamilyService.Doc("id-a", "빠뜨린 <문서>", "a.md", true, "9.0", 3, List.of());
        when(service.checkDefault("10.0")).thenReturn(new DocumentVersionService.SwitchCheck("9.0", "10.0", 5, List.of(doc), List.of("b.md"), 2, List.of("포트는?"), List.of()));
        String html = html(get("/admin/versions/check").param("name", "10.0"));
        assertThat(html).contains("“9.0” 에만 있는 문서 1개").contains("빠뜨린 &lt;문서&gt;").contains("b.md").contains("2개 있습니다").contains("포트는?")
                .contains("openLinkDialog(this.dataset.left, this.dataset.right)").doesNotContain("disabled").doesNotContain("빠지는 것이 없습니다");

        when(service.checkDefault("10.0")).thenReturn(new DocumentVersionService.SwitchCheck("latest", "10.0", 5, List.of(), List.of(), 0, List.of(), List.of(new Why("latest-has-documents", List.of()))));
        assertThat(html(get("/admin/versions/check").param("name", "10.0"))).contains("latest 의 이름을 바꾸거나").contains("disabled");
        when(service.checkDefault("10.0")).thenReturn(new DocumentVersionService.SwitchCheck("9.0", "10.0", 5, List.of(), List.of(), 0, List.of(), List.of()));
        assertThat(html(get("/admin/versions/check").param("name", "10.0"))).contains("빠지는 것이 없습니다. 문서 5개");
        when(service.checkDefault("10.0")).thenReturn(new DocumentVersionService.SwitchCheck("9.0", "10.0", 0, List.of(), List.of(), 0, List.of(), List.of()));
        assertThat(html(get("/admin/versions/check").param("name", "10.0"))).contains("색인된 문서가 없습니다").doesNotContain("빠지는 것이 없습니다");
    }

    @Test
    @DisplayName("기본 버전 · 지우기 — 끝나면 화면을 새로 그리게 하고 감사 기록을 남긴다")
    void defaultAndDelete() throws Exception {
        mvc.perform(post("/admin/versions/default").param("name", "10.0 #1").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNoContent()).andExpect(header().string("HX-Refresh", "true"));
        verify(service).setDefault("10.0 #1");
        verify(audit).log(eq("document.version.default"), eq("10.0 #1"), any());
        mvc.perform(post("/admin/versions/delete").param("name", "10.0 #1").with(user(ADMIN)).with(csrf())).andExpect(status().isNoContent());
        verify(service).delete("10.0 #1");
        verify(audit).log("document.version.delete", "10.0 #1");
    }

    @Test
    @DisplayName("서비스가 내는 까닭과 단계마다 두 번들에 문구가 있다")
    void everyReasonHasAMessage() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/example/ragagent/service/DocumentVersionService.java"), StandardCharsets.UTF_8);
        List<String> keys = new java.util.ArrayList<>();
        Matcher m = Pattern.compile("\"([a-z]+(?:-[a-z]+)*)\"").matcher(source.substring(source.indexOf("// ── 보기")));
        while (m.find()) if (!m.group(1).equals("pre-version")) keys.add("version.why." + m.group(1));
        for (Step s : Step.values()) keys.add("version.step." + s.name());
        keys.addAll(List.of("version.why.link-same-version", "version.why.link-taken"));        // DocumentFamilyService
        assertThat(keys).hasSizeGreaterThan(20);
        for (String bundle : List.of("messages.properties", "messages_ko.properties")) {
            Properties p = new Properties();
            try (var in = Files.newBufferedReader(Path.of("src/main/resources", bundle), StandardCharsets.UTF_8)) {
                p.load(in);
            }
            assertThat(p.stringPropertyNames()).as(bundle).containsAll(keys);
        }
    }
}
