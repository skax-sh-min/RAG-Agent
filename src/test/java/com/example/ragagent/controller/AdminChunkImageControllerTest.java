package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.service.ChunkImageService;
import com.example.ragagent.service.DocumentImageOverwriteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 청크 편집 그림 API의 요청·응답 모양 — 로직은 ChunkImageEditorTest / ChunkImageServiceTest 가 지킨다. */
class AdminChunkImageControllerTest {

    private ChunkImageService service;
    private DocumentImageOverwriteService overwrite;
    private AuditLogger audit;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ChunkImageService.class);
        overwrite = mock(DocumentImageOverwriteService.class);
        audit = mock(AuditLogger.class);
        mvc = MockMvcBuilders.standaloneSetup(new AdminChunkImageController(service, overwrite, audit)).build();
    }

    @Test
    @DisplayName("업로드: 저장 경로와 썸네일 URL 을 돌려준다")
    void uploadReturnsPathAndUrl() throws Exception {
        when(service.upload(any())).thenReturn("images/chunks/abcd.png");

        mvc.perform(multipart("/admin/chunk-images")
                        .file(new MockMultipartFile("file", "a.png", "image/png", new byte[]{1})))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value("images/chunks/abcd.png"))
                .andExpect(jsonPath("$.url").value("/api/v1/images/chunks/abcd.png"));
    }

    @Test
    @DisplayName("편집: JSON 요청을 서비스에 그대로 넘기고 바뀐 본문과 마커 목록을 돌려준다")
    void editPassesTheRequestThrough() throws Exception {
        when(service.edit(any())).thenReturn(new ChunkImageService.EditResult("바뀐 본문",
                List.of(new ChunkImageService.MarkerView(0, "images/chunks/abcd.png", "/api/v1/images/chunks/abcd.png",
                        true, false, true, "표: 값", false)), "경고"));

        mvc.perform(post("/admin/chunk-images/edit").contentType(APPLICATION_JSON)
                        .content("{\"action\":\"insert\",\"text\":\"본문\",\"path\":\"images/chunks/abcd.png\",\"offset\":2,\"describe\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("바뀐 본문"))
                .andExpect(jsonPath("$.warning").value("경고"))
                .andExpect(jsonPath("$.markers[0].description").value("표: 값"));

        verify(service).edit(new ChunkImageService.EditRequest("insert", "본문", null, "images/chunks/abcd.png", 2, true));
    }

    @Test
    @DisplayName("내용 바꾸기 범위: 서비스의 Info 를 그대로 JSON 으로")
    void overwriteInfo() throws Exception {
        when(overwrite.info("images/abcd1234abcd1234/p1.png")).thenReturn(new DocumentImageOverwriteService.Info(
                "images/abcd1234abcd1234/p1.png", "png", List.of("a.docx", "b.docx"), 3, false));

        mvc.perform(get("/admin/chunk-images/overwrite-info").param("path", "images/abcd1234abcd1234/p1.png"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documents.length()").value(2))
                .andExpect(jsonPath("$.answerRefs").value(3))
                .andExpect(jsonPath("$.format").value("png"));
    }

    @Test
    @DisplayName("내용 바꾸기: 붙여넣은 파일 바이트를 넘기고 감사 기록을 남긴다")
    void overwriteStoresAndAudits() throws Exception {
        byte[] pasted = {9, 8, 7};
        when(overwrite.overwrite("images/abcd1234abcd1234/p1.png", pasted)).thenReturn(120);

        mvc.perform(multipart("/admin/chunk-images/overwrite")
                        .file(new MockMultipartFile("file", "image.png", "image/png", pasted))
                        .param("path", "images/abcd1234abcd1234/p1.png"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bytes").value(120))
                .andExpect(jsonPath("$.version").isNumber());

        verify(audit).log(org.mockito.ArgumentMatchers.eq("chunk.image_overwrite"),
                org.mockito.ArgumentMatchers.eq("images/abcd1234abcd1234/p1.png"), any());
    }

    @Test
    @DisplayName("마커 목록: 본문이 없으면 빈 문자열로 본다")
    void markersTreatsMissingTextAsEmpty() throws Exception {
        when(service.markers("")).thenReturn(List.of());

        mvc.perform(post("/admin/chunk-images/markers").contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }
}
