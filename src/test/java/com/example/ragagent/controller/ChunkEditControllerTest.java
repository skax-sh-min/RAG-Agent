package com.example.ragagent.controller;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.editor.ChunkScreenService;
import com.example.ragagent.editor.DocumentEditService;
import com.example.ragagent.editor.DocumentSaveService;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.security.CurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 청크 화면의 저장·삭제 주소 — 화면은 상태로 할 일을 가른다: 202 진행을 본다 · 200 끝났거나 확인받는다 · 422 청크에만 저장할지 묻는다. */
@WebMvcTest(value = ChunkEditController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class ChunkEditControllerTest {

    private static final AppUserDetails ADMIN = new AppUserDetails("root", "root@example.com", null, "관리자", "ADMIN", true, false);
    private static final AppUserDetails USER = new AppUserDetails("u1", "u1@example.com", null, "사용자", "USER", true, false);
    private static final String BODY = "{\"text\":\"고친 글\",\"metadata\":{\"excerpt_keywords\":\"가\"},\"base\":\"h\"}";

    @Autowired MockMvc mvc;

    @MockitoBean ChunkScreenService service;
    @MockitoBean CurrentUser currentUser;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    private org.springframework.test.web.servlet.ResultActions save(String body) throws Exception {
        return mvc.perform(post("/admin/chunks/c1").param("collection", "latest").with(user(ADMIN)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    @DisplayName("MD 와 함께 저장하면 202 와 작업 번호, 청크만 저장하면 200 — 빠진 값은 기본값이다")
    void saves() throws Exception {
        when(currentUser.userId()).thenReturn("root");
        ChunkScreenService.Request req = new ChunkScreenService.Request("고친 글", Map.of("excerpt_keywords", "가"), "h", false, false);
        when(service.save("latest", "c1", req, "root")).thenReturn(new ChunkScreenService.Result(ChunkScreenService.Done.MD, ChunkScreenService.Link.MD, "t1", "d1", 3,
                new DocumentSaveService.Summary(1, 0, 0, 0)));
        save(BODY).andExpect(status().isAccepted()).andExpect(jsonPath("$.taskId").value("t1")).andExpect(jsonPath("$.done").value("MD")).andExpect(jsonPath("$.chunks").value(3));

        when(service.save(any(), any(), any(), any())).thenReturn(new ChunkScreenService.Result(ChunkScreenService.Done.CONFIRM, ChunkScreenService.Link.MD, null, "d1", 3,
                new DocumentSaveService.Summary(1, 0, 0, 7)));
        save(BODY).andExpect(status().isOk()).andExpect(jsonPath("$.done").value("CONFIRM")).andExpect(jsonPath("$.summary.followed").value(7));
    }

    @Test
    @DisplayName("거절은 상태로 가르고 사유를 한글 평문으로 준다")
    void refusals() throws Exception {
        when(service.save(any(), any(), any(), any())).thenThrow(new IllegalArgumentException("여기서 고칠 수 없습니다"))
                .thenThrow(new DocumentEditService.ChangedException()).thenThrow(new DocumentSaveService.BusyException()).thenThrow(new DocumentEditService.NotFoundException("c1"));
        save(BODY).andExpect(status().isUnprocessableEntity()).andExpect(content().contentTypeCompatibleWith("text/plain")).andExpect(content().string("여기서 고칠 수 없습니다"));
        save(BODY).andExpect(status().isConflict()).andExpect(content().string(containsString("그사이 바뀌었습니다")));
        save(BODY).andExpect(status().isLocked()).andExpect(content().string(containsString("진행 중")));
        save(BODY).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("삭제 — 확인 표시가 없으면 무엇이 바뀌는지만 묻는 요청으로 넘긴다")
    void deletes() throws Exception {
        when(service.delete(any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any())).thenReturn(
                new ChunkScreenService.Result(ChunkScreenService.Done.CONFIRM, ChunkScreenService.Link.NO_MD, null, "d1", null, null));
        mvc.perform(delete("/admin/chunks/c1").param("collection", "latest").with(user(ADMIN)).with(csrf())).andExpect(status().isOk()).andExpect(jsonPath("$.link").value("NO_MD"));
        verify(service).delete(eq("latest"), eq("c1"), eq(false), eq(false), eq(false), any());
        mvc.perform(delete("/admin/chunks/c1").param("collection", "latest").param("chunkOnly", "true").param("confirmed", "true").with(user(ADMIN)).with(csrf())).andExpect(status().isOk());
        verify(service).delete(eq("latest"), eq("c1"), eq(true), eq(true), eq(false), any());

        when(service.delete(any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any())).thenReturn(new ChunkScreenService.Result(ChunkScreenService.Done.CONFIRM,
                ChunkScreenService.Link.MD, null, "d1", 5, new DocumentSaveService.Summary(0, 0, 1, 0), new DocumentSaveService.Numbering(2, 2, "1.2.3 월간", "1.2.2 월간")));
        mvc.perform(delete("/admin/chunks/c1").param("collection", "latest").param("renumber", "true").with(user(ADMIN)).with(csrf())).andExpect(status().isOk())
                .andExpect(jsonPath("$.numbering.headings").value(2)).andExpect(jsonPath("$.numbering.to").value("1.2.2 월간"));
        verify(service).delete(eq("latest"), eq("c1"), eq(false), eq(false), eq(true), any());
    }

    @Test
    @DisplayName("관계 조회, 그리고 관리자가 아니거나 CSRF 가 없으면 403")
    void linkAndAccess() throws Exception {
        when(service.link("latest", "c1")).thenReturn(ChunkScreenService.Link.DIVERGED);
        mvc.perform(get("/admin/chunks/c1/link").param("collection", "latest").with(user(ADMIN))).andExpect(status().isOk()).andExpect(jsonPath("$.link").value("DIVERGED"));
        org.mockito.Mockito.clearInvocations(service);
        mvc.perform(get("/admin/chunks/c1/link").param("collection", "latest").with(user(USER))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/chunks/c1").param("collection", "latest").with(user(USER)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isForbidden());
        mvc.perform(delete("/admin/chunks/c1").param("collection", "latest").with(user(ADMIN))).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
}
