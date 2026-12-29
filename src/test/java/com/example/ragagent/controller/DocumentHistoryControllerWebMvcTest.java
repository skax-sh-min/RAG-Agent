package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContext;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.editor.DocumentDiffService;
import com.example.ragagent.editor.DocumentDiffService.Diff;
import com.example.ragagent.editor.DocumentDiffService.Section;
import com.example.ragagent.editor.DocumentDiffService.Side;
import com.example.ragagent.editor.DocumentDiffService.VersionDiff;
import com.example.ragagent.repository.DocumentSnapshotRepository.Snapshot;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentSnapshotService;
import com.example.ragagent.service.DocumentSnapshotService.Item;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.IndexingProgressService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 문서 이력과 비교 화면 — 관리자 전용, 실제 템플릿과 번들로 그린다. */
@WebMvcTest(value = DocumentHistoryController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class DocumentHistoryControllerWebMvcTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u2", "user@example.com", null, "User", "USER", true, false);
    private static final String DOC = "안내, 서.md_1";

    @Autowired MockMvc mvc;

    @MockitoBean DocumentSnapshotService snapshots;
    @MockitoBean DocumentDiffService diffs;
    @MockitoBean DocumentVersions versions;
    @MockitoBean IndexingProgressService progress;
    @MockitoBean AuditLogger audit;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    private final Side now = new Side("doc:" + DOC, DOC, "안내 <서>", "10.0", null);
    private final Side old = new Side("snap:7", DOC, "안내 <서>", "10.0", snapshot(7, "auto", "replace", null));

    private static Snapshot snapshot(long id, String kind, String reason, String label) {
        return new Snapshot(id, DOC, DOC, kind, reason, label, label == null ? null : "메모 <i>", "u1", "2026-12-29 01:02:03", "sha", "v1.7", 0, null, 12, "s", "a", "b", "c");
    }

    @BeforeEach
    void setUp() throws Exception {
        when(threadContextResolver.supportsParameter(any())).thenAnswer(i ->
                ((org.springframework.core.MethodParameter) i.getArgument(0)).getParameterType() == ThreadContext.class);
        when(threadContextResolver.resolveArgument(any(), any(), any(), any())).thenReturn(new ThreadContext("t", "u1", Locale.KOREAN, true));
        when(diffs.side("doc:" + DOC)).thenReturn(now);
        when(diffs.side("snap:7")).thenReturn(old);
        when(diffs.choices(DOC)).thenReturn(List.of(now, old, new Side("doc:other", "other", "안내서 9", "9.0", null)));
        when(snapshots.restoreSupported()).thenReturn(true);
        when(snapshots.list(DOC)).thenReturn(List.of(new Item(snapshot(9, "manual", null, "검수본"), true, true), new Item(snapshot(7, "auto", "replace", null), false, true),
                new Item(snapshot(6, "auto", "reindex", null), false, false)));
        when(progress.newTaskId()).thenReturn("task");
        when(versions.multiple()).thenReturn(true);
        when(versions.resolve(any())).thenAnswer(i -> i.getArgument(0));
    }

    private String html(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("이력 창 — 까닭과 이름을 보이고, 지금과 같거나 원본이 없는 것은 되돌릴 수 없다")
    void panel() throws Exception {
        String html = html(get("/admin/documents/{id}/history", DOC));

        assertThat(html).contains("안내 &lt;서&gt;", "검수본", "메모 &lt;i&gt;", "새 판으로 바꾸기 전", "재인덱싱 전", "지금과 같음", "자동", "청크 12개", "v1.7", "datetime=\"2026-12-29T01:02:03Z\"");
        assertThat(html.split("disabled=\"disabled\"", -1)).as("지금과 같은 것 · 원본이 없는 것").hasSize(3);
        assertThat(html).contains("원본 파일이 남아 있지 않아 비교만").contains("left=doc:other");
    }

    @Test
    @DisplayName("찍기 · 이름 고치기 · 지우기 — 끝나면 목록을 다시 그린다")
    void takeDescribeDelete() throws Exception {
        when(snapshots.take(DOC, "이름", "메모", "u1")).thenReturn(snapshot(10, "manual", null, "이름"));
        when(snapshots.require(anyLong())).thenReturn(snapshot(7, "auto", "replace", null));

        assertThat(html(post("/admin/documents/{id}/history", DOC).param("label", "이름").param("note", "메모"))).contains("history-panel");
        html(post("/admin/document-history/7").param("label", "남길 것").param("note", ""));
        html(delete("/admin/document-history/7"));

        verify(snapshots).describe(7, "남길 것", "");
        verify(snapshots).delete(7);
        mvc.perform(post("/admin/document-history/7/restore").with(user(ADMIN)).with(csrf())).andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("비교 화면 — 달라진 줄을 두 칸에 칠하고, 본문을 이스케이프한다")
    void comparison() throws Exception {
        when(diffs.diff(old, now)).thenReturn(new Diff(old, now, 5, List.of(new Section("changed", "설정 <b>", 1, "포트는 8080 이다 <script>", "포트는 9090 이다 <script>", true),
                new Section("added", "부록", 3, "", "표를 싣는다", false), new Section("removed", "", 1, "옛 머리말", "", false), new Section("moved", "끝", 1, "글", "글", false))));

        String html = html(get("/admin/documents/diff").param("left", "snap:7").param("right", "doc:" + DOC));

        assertThat(html).contains("그대로 5", "바뀜 1", "생김 3", "없어짐 1", "옮김 1", "설정 &lt;b&gt;", "원본은 같음", "+2", "(첫 제목 앞)", "rv-l rv-del", "rv-l rv-add", "9090", "8080", "옛 머리말",
                "새 판으로 바꾸기 전 #7", "9.0 · 안내서 9");
        assertThat(html).doesNotContain("이다 <script>");
    }

    @Test
    @DisplayName("버전 비교 — 이은 문서마다 수를 보이고, 한쪽에만 있는 문서를 센다")
    void versionComparison() throws Exception {
        when(diffs.versions("9.0", "10.0")).thenReturn(new VersionDiff("9.0", "10.0", List.of(new Diff(old, now, 5, List.of(new Section("added", "부록", 3, "", "표", false)))),
                List.of(new DocumentFamilyService.Doc("x", "옛 문서", "x.md", false, "9.0", 3, List.of())), List.of()));

        String html = html(get("/admin/versions/diff").param("left", "9.0").param("right", "10.0"));

        assertThat(html).contains("9.0 → 10.0", "안내 &lt;서&gt;", "9.0 에만 있는 문서 1개", "옛 문서", "left=snap:7");
    }

    @Test
    @DisplayName("관리자가 아니면 볼 수 없고, 거절한 까닭은 문장으로 온다")
    void adminsOnlyAndRefusal() throws Exception {
        mvc.perform(get("/admin/documents/{id}/history", DOC).with(user(USER))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/document-history/7/restore").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(snapshots);

        when(snapshots.take(any(), any(), any(), any())).thenThrow(new RefusedException(List.of(refusal())));
        String body = mvc.perform(post("/admin/documents/{id}/history", DOC).with(user(ADMIN)).with(csrf()).locale(Locale.KOREAN)).andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("청크 12개 중 3개만 읽혀");
    }

    private static com.example.ragagent.service.DocumentVersionService.Why refusal() {
        return new com.example.ragagent.service.DocumentVersionService.Why("history-unreadable", List.of(3, 12));
    }
}
