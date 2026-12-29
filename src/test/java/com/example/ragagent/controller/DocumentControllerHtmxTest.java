package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.service.DocumentExportService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.RagService;
import com.example.ragagent.service.StorageQuotaService;
import com.example.ragagent.exception.StorageQuotaExceededException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * QA — DocumentController HTMX 계약 보호
 *
 * Covers:
 *  - 정상 업로드 → 202 + taskId
 *  - 빈 파일 → 400
 *  - 미지원 확장자 → 422
 *  - 저장 상한 초과 → 413 + RAG-UP-002 (§6.15)
 *  - 문서 삭제 → 200
 *  - 동기화 → 202 + taskId
 */
@WebMvcTest(value = DocumentController.class, properties = "app.auth.enabled=true")
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
// ROLE_ADMIN 인 이유: 문서 관리 쓰기는 모든 인증 모드에서 관리자 전용이다
// (SecurityConfig.gateDocumentManagement). 이 클래스가 보는 것은 그 게이트를 통과한 뒤의
// **컨트롤러 동작**(검증·상한·영구 저장)이므로, 게이트 자체는 여기서 재확인하지 않는다 —
// 인가 경계는 FullAuthAuthorizationTest / ManagementOnlyAuthorizationTest 가 각 모드에서 고정한다.
@WithMockUser(roles = "ADMIN")
@ResourceLock("global-state")
class DocumentControllerHtmxTest {

    @Autowired MockMvc mvc;
    @Autowired DocumentController controller;

    @Test
    @DisplayName("문서 화면 — 업로드 버전은 기본 버전으로 시작하고, 같은 이름 경고가 견줄 버전이 행마다 실린다. version=latest 는 기본 버전이다")
    void documentsPageUsesTheDefaultVersion() throws Exception {
        when(ragService.listDocuments(any())).thenReturn(List.of(
                new DocumentInfo("a.md_1", "a.md", null, "10.0", 1, "2026-01-01T00:00:00Z", "sha", List.of(), List.of())));
        com.example.ragagent.service.DocumentVersions versions = org.mockito.Mockito.mock(com.example.ragagent.service.DocumentVersions.class);
        when(versions.multiple()).thenReturn(true);
        when(versions.names()).thenReturn(List.of("9.0", "10.0"));
        when(versions.defaultName()).thenReturn("9.0");
        when(versions.resolve(any())).thenAnswer(inv -> inv.getArgument(0) == null || "latest".equals(inv.getArgument(0)) ? "9.0" : inv.getArgument(0));
        controller.setDocumentVersions(versions);
        try {
            String html = mvc.perform(get("/documents").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(
                    new com.example.ragagent.security.AppUserDetails("id-1", "admin@local", "", "Admin", "ADMIN", true, false)))).andReturn().getResponse().getContentAsString();
            assertThat(html).containsPattern("<option value=\"9.0\" selected=\"selected\">9.0</option>").contains("DOC_VERSIONS = [\"9.0\",\"10.0\"]")
                    .containsPattern("<tr data-version=\"10.0\"").contains("hx-get=\"/admin/versions\"")
                    .containsPattern("class=\"doc-filename\" data-version=\"10.0\"");

            mvc.perform(delete("/ui/documents/a.md_1").param("version", "latest").with(csrf()));
            verify(ragService).deleteDocument(any(), eq("a.md_1"), eq("9.0"));
        } finally {
            controller.setDocumentVersions(com.example.ragagent.service.DocumentVersions.latestOnly());
        }
    }

    @MockitoBean RagService ragService;
    @MockitoBean com.example.ragagent.repository.CuratedQaRepository curatedQaRepository;
    @MockitoBean IndexingProgressService indexingProgressService;
    @MockitoBean ChatModel chatModel;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean AuditLogger auditLogger;
    @MockitoBean DocumentExportService documentExportService;
        @MockitoBean LlmRouter llmRouter;
    @MockitoBean StorageQuotaService storageQuotaService;
    @MockitoBean com.example.ragagent.image.ImageStorage imageStorage;
    @MockitoBean com.example.ragagent.service.DocumentImageMoveService imageMoveService;
    @MockitoBean com.example.ragagent.service.DocumentRenameService renameService;
    @MockitoBean com.example.ragagent.service.DocumentFamilyService familyService;

    @TempDir Path tempDir;

    @BeforeEach
    void setUpImageDir() {
        when(ragService.userDocumentsDir(any())).thenReturn(tempDir.resolve("documents"));
        when(ragService.userDocumentsDir(any(), any())).thenReturn(tempDir.resolve("documents"));
        doAnswer(inv -> { Thread.startVirtualThread(inv.getArgument(2)); return null; }).when(indexingProgressService).startWorker(any(), any(), any());
    }

    private Path writeImage(String docId, String filename, byte[] content) throws Exception {
        Path dir = tempDir.resolve("images").resolve(docId);
        Files.createDirectories(dir);
        Path file = dir.resolve(filename);
        Files.write(file, content);
        return file;
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 정상 업로드 → 202 + taskId (비동기 인덱싱)")
    void uploadDocument_success_returnsJson() throws Exception {
        when(indexingProgressService.newTaskId()).thenReturn("task-abc");

        MockMultipartFile file = new MockMultipartFile(
                "file", "test.pdf", "application/pdf", "%PDF-1.4 dummy".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("task-abc"));
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 업로드 파일이 documentsDir에 영구 저장됨 (동기화 삭제 오판 회귀 방지)")
    void uploadDocument_persistsFileToDocumentsDir() throws Exception {
        when(indexingProgressService.newTaskId()).thenReturn("task-persist");
        when(ragService.indexUpload(any(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), any(), any())).thenAnswer(invocation -> {
            Path staged = invocation.getArgument(1);
            Path dest = invocation.getArgument(2);
            assertThat(staged.getParent().getFileName().toString()).isEqualTo(".uploads");
            Files.move(staged, dest);
            return new com.example.ragagent.model.DocumentInfo("doc", "keep.pdf", "latest",
                    1, "t", "sha", List.of(), List.of());
        });

        MockMultipartFile file = new MockMultipartFile(
                "file", "keep.pdf", "application/pdf", "%PDF-1.4 dummy".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isAccepted());

        verify(indexingProgressService, timeout(2000)).publish(eq("task-persist"),
                argThat(event -> "done".equals(event.stage())));
        assertThat(tempDir.resolve("documents").resolve("keep.pdf")).exists();
    }

    @Test
    @DisplayName("POST /ui/documents/upload — .md + skipLlmCorrection + 펜스 문제 → 409 사전 점검, 파일은 저장되지 않고 인덱싱도 시작되지 않는다")
    void uploadDocument_skipLlm_fenceProblems_returns409WithoutPersisting() throws Exception {
        when(ragService.checkUploadFenceHealth(any())).thenReturn(List.of(
                new com.example.ragagent.service.MarkdownCorrectionService.FenceProblem(
                        5, "tagged_closer", "닫는 펜스에 언어 태그가 붙어 있습니다")));

        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.md", "text/markdown", "# t\n\n```java\nx\n```java\n".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("skipLlmCorrection", "true")
                        .with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("preflight_warnings"))
                .andExpect(jsonPath("$.problems[0].line").value(5))
                .andExpect(jsonPath("$.problems[0].kind").value("tagged_closer"));

        assertThat(tempDir.resolve("documents").resolve("notes.md")).doesNotExist();
        verify(indexingProgressService, never()).newTaskId();
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 같은 파일에 force=true → 202, skipLlmCorrection 이 인덱서까지 전달된다")
    void uploadDocument_skipLlm_force_proceedsWithFlag() throws Exception {
        when(indexingProgressService.newTaskId()).thenReturn("task-md");
        when(ragService.checkUploadFenceHealth(any())).thenReturn(List.of(
                new com.example.ragagent.service.MarkdownCorrectionService.FenceProblem(
                        5, "tagged_closer", "닫는 펜스에 언어 태그가 붙어 있습니다")));

        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.md", "text/markdown", "# t\n\n```java\nx\n```java\n".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("skipLlmCorrection", "true")
                        .param("force", "true")
                        .with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").value("task-md"));

        // force skips the pre-flight entirely — the operator already saw the list.
        verify(ragService, never()).checkUploadFenceHealth(any());
        verify(ragService, timeout(2000)).indexUpload(any(), any(),
                eq(tempDir.resolve("documents").resolve("notes.md")), any(), any(),
                eq(false), eq(false), eq(true), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST /ui/documents/upload — skipLlmCorrection 은 .md 가 아니면 무시된다(사전 점검 없음, 플래그 false 로 전달)")
    void uploadDocument_skipLlm_nonMarkdown_isIgnored() throws Exception {
        when(indexingProgressService.newTaskId()).thenReturn("task-txt");

        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "plain text".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("skipLlmCorrection", "true")
                        .with(csrf()))
                .andExpect(status().isAccepted());

        verify(ragService, never()).checkUploadFenceHealth(any());
        verify(ragService, timeout(2000)).indexUpload(any(), any(),
                eq(tempDir.resolve("documents").resolve("notes.txt")), any(), any(),
                eq(false), eq(false), eq(false), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST /ui/documents/upload — .md 라도 skipLlmCorrection 이 꺼져 있으면 사전 점검을 하지 않는다")
    void uploadDocument_md_withoutSkipLlm_noPreflight() throws Exception {
        when(indexingProgressService.newTaskId()).thenReturn("task-md2");

        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.md", "text/markdown", "# t\n\n```java\nx\n```java\n".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .with(csrf()))
                .andExpect(status().isAccepted());

        verify(ragService, never()).checkUploadFenceHealth(any());
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 빈 파일 → 400")
    void uploadDocument_emptyFile_returns400() throws Exception {
        MockMultipartFile empty = new MockMultipartFile(
                "file", "empty.pdf", "application/pdf", new byte[0]);

        mvc.perform(multipart("/ui/documents/upload").file(empty)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 미지원 확장자 → 422")
    void uploadDocument_unsupportedExt_returns422() throws Exception {
        MockMultipartFile exe = new MockMultipartFile(
                "file", "malware.exe", "application/octet-stream", "MZ".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(exe)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 쓸 수 없는 버전 이름(앱이 쓰는 이름·따옴표)은 400 과 이유. 아무것도 저장하지 않는다")
    void uploadDocument_badVersionName_returnsTheReason() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "ok.pdf", "application/pdf", "%PDF-1.4 body".getBytes());

        for (String version : java.util.List.of("curated", "1\"0")) {
            mvc.perform(multipart("/ui/documents/upload").file(file).param("version", version).with(csrf()))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("버전")));
        }
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 거부 사유가 본문에 담긴다 (태그 위반이 '파일이 비어 있습니다'로 보이던 문제)")
    void uploadDocument_invalidTag_returnsTheActualReason() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "ok.pdf", "application/pdf", "%PDF-1.4 body".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("version", "latest")
                        .param("tags", "a".repeat(33))     // MAX_TAG_LEN = 32
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("32")));
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 미지원 확장자의 422 도 사유를 함께 준다")
    void uploadDocument_unsupportedExt_returnsTheActualReason() throws Exception {
        MockMultipartFile exe = new MockMultipartFile(
                "file", "malware.exe", "application/octet-stream", "MZ".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(exe)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("malware.exe")));
    }

    @Test
    @DisplayName("POST /ui/documents/upload — 저장 상한 초과 → 413 + RAG-UP-002, 파일은 디스크에 남지 않는다")
    void uploadDocument_overStorageQuota_returns413() throws Exception {
        org.mockito.Mockito.doThrow(new StorageQuotaExceededException(
                        "저장 공간이 부족합니다 — over.pdf 을(를) 받으면 상한 1.0 KB 를 넘습니다.", 900, 1000, 200))
                .when(storageQuotaService).checkCanAccept(org.mockito.ArgumentMatchers.anyLong(), any());

        MockMultipartFile file = new MockMultipartFile(
                "file", "over.pdf", "application/pdf", "%PDF-1.4 body".getBytes());

        mvc.perform(multipart("/ui/documents/upload").file(file)
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.errorCode").value("RAG-UP-002"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("over.pdf")));

        // 검사는 stageToTemp() 앞이라 거부된 업로드는 한 바이트도 쓰지 않는다
        assertThat(tempDir.resolve("documents").resolve("over.pdf")).doesNotExist();
    }

    @Test
    @DisplayName("DELETE /ui/documents/{docId} — 200 OK")
    void deleteDocument_returnsOk() throws Exception {
        mvc.perform(delete("/ui/documents/doc_abc")
                        .param("version", "latest")
                        .with(csrf()))
                .andExpect(status().isOk());
    }

    // ── 내보내기 옵션 기본값 ───────────────────────

    @Test
    @DisplayName("GET /ui/documents/{docId}/export — 옵션을 안 주면 그림 설명 태그를 뺀다(기본 제외)")
    void export_defaultsToExcludingImageDescriptions() throws Exception {
        when(documentExportService.export(any(), any(), any(), any())).thenReturn(
                new DocumentExportService.Result("x".getBytes(), "f.md", "text/markdown"));

        mvc.perform(get("/ui/documents/doc1/export").param("format", "md"))
                .andExpect(status().isOk());

        verify(documentExportService).export(eq("doc1"), eq("latest"),
                eq(com.example.ragagent.export.ExportFormat.MD),
                eq(new DocumentExportService.Options(false, false)));
    }

    @Test
    @DisplayName("GET /ui/documents/{docId}/export — includeImageDescriptions=true 면 그림 설명을 싣는다")
    void export_includesImageDescriptionsWhenAsked() throws Exception {
        when(documentExportService.export(any(), any(), any(), any())).thenReturn(
                new DocumentExportService.Result("x".getBytes(), "f.md", "text/markdown"));

        mvc.perform(get("/ui/documents/doc1/export").param("format", "md")
                        .param("includeImageDescriptions", "true"))
                .andExpect(status().isOk());

        verify(documentExportService).export(eq("doc1"), eq("latest"),
                eq(com.example.ragagent.export.ExportFormat.MD),
                eq(new DocumentExportService.Options(true, false)));
    }

    // ── 태그 편집 (HTMX view/edit toggle) ───────────────────────

    @Test
    @DisplayName("GET /ui/documents/{docId}/tags/edit — 현재 태그가 채워진 편집 폼 반환")
    void editTagsForm_returnsFormPrefilledWithCurrentTags() throws Exception {
        when(ragService.findDocument(any(), eq("doc1"))).thenReturn(Optional.of(
                new DocumentInfo("doc1", "f.pdf", "latest", 3, "t", "sha", List.of("faq", "guide"), List.of())));

        mvc.perform(get("/ui/documents/doc1/tags/edit"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("faq, guide")));
    }

    @Test
    @DisplayName("GET /ui/documents/{docId}/tags/edit — 존재하지 않는 문서 → 400")
    void editTagsForm_missingDoc_returns400() throws Exception {
        when(ragService.findDocument(any(), eq("missing"))).thenReturn(Optional.empty());

        mvc.perform(get("/ui/documents/missing/tags/edit"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("PATCH /ui/documents/{docId}/tags — 갱신된 태그로 뷰 프래그먼트 반환 + 감사 로그")
    void updateTags_success_returnsViewFragment() throws Exception {
        when(ragService.updateDocumentTags(any(), eq("doc1"), any())).thenReturn(
                new DocumentInfo("doc1", "f.pdf", "latest", 3, "t", "sha", List.of("x", "y"), List.of()));

        mvc.perform(patch("/ui/documents/doc1/tags")
                        .param("tags", "x, y")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("x")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("y")));
    }

    // ── 회귀: 추출된 SVG는 inline 렌더 금지 ───────────────────────

    @Test
    @DisplayName("GET /api/v1/images/{docId}/{filename} — .svg는 octet-stream + attachment로 강제 다운로드")
    void getImage_svg_forcesDownloadInsteadOfInlineRender() throws Exception {
        writeImage("doc1", "s1_img1.svg",
                "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes());

        mvc.perform(get("/api/v1/images/doc1/s1_img1.svg"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/octet-stream"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"s1_img1.svg\""))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"));
    }

    @Test
    @DisplayName("GET /api/v1/images/{docId}/{filename} — .png는 기존대로 image/* inline 반환")
    void getImage_png_staysInline() throws Exception {
        writeImage("doc1", "p1_img1.png", new byte[]{(byte) 0x89, 'P', 'N', 'G'});

        mvc.perform(get("/api/v1/images/doc1/p1_img1.png"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"));
    }

    // ── DB 에 둔 그림(images/db/{dir}/{file}) ───────────────────────

    @Test
    @DisplayName("GET /api/v1/images/db/{dir}/{filename} — DB 그림을 image/png inline 으로")
    void getDbImage_png_inline() throws Exception {
        when(imageStorage.read(com.example.ragagent.image.ImageRef.db("abcd1234abcd1234", "p1_1.png")))
                .thenReturn(java.util.Optional.of(new byte[]{(byte) 0x89, 'P', 'N', 'G'}));

        mvc.perform(get("/api/v1/images/db/abcd1234abcd1234/p1_1.png"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"))
                .andExpect(content().bytes(new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
    }

    @Test
    @DisplayName("GET /api/v1/images/db/{dir}/{filename} — .svg 는 디스크 그림과 같이 강제 다운로드")
    void getDbImage_svg_forcesDownload() throws Exception {
        when(imageStorage.read(com.example.ragagent.image.ImageRef.db("abcd1234abcd1234", "s1.svg")))
                .thenReturn(java.util.Optional.of("<svg/>".getBytes()));

        mvc.perform(get("/api/v1/images/db/abcd1234abcd1234/s1.svg"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/octet-stream"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"));
    }

    @Test
    @DisplayName("GET /api/v1/images/db/{dir}/{filename} — 없으면 404, DB 키 모양이 아니면 400")
    void getDbImage_missingOrInvalid() throws Exception {
        when(imageStorage.read(org.mockito.ArgumentMatchers.any(com.example.ragagent.image.ImageRef.class)))
                .thenReturn(java.util.Optional.empty());
        mvc.perform(get("/api/v1/images/db/abcd1234abcd1234/none.png")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/images/db/bad%20dir/x.png")).andExpect(status().isBadRequest());
    }

    // ── 그림 위치 다이얼로그 ─────────────────────────────────────────────

    private static com.example.ragagent.service.DocumentImageMoveService.Status imageStatus(int local, int db) {
        return new com.example.ragagent.service.DocumentImageMoveService.Status(
                "guide.pdf_1", "guide.pdf", "abcd1234abcd1234", local, db, local, db, List.of(), true);
    }

    @Test
    @DisplayName("GET /ui/documents/{id}/images — 각 쪽 개수와 옮기기 버튼(옮길 것이 없는 쪽은 비활성)")
    void imagesPanel_rendersCounts() throws Exception {
        when(imageMoveService.status("guide.pdf_1")).thenReturn(imageStatus(3, 0));

        String html = mvc.perform(get("/ui/documents/guide.pdf_1/images"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("guide.pdf").contains("/ui/documents/guide.pdf_1/images/move?target=db")
                .contains("/ui/documents/guide.pdf_1/images/move?target=local");
        // 디스크로 옮길 것이 없다 → 그 버튼만 disabled
        assertThat(html).containsPattern("disabled=\"disabled\"[^>]*target=local|target=local[^>]*disabled=\"disabled\"");
        assertThat(html).doesNotContainPattern("disabled=\"disabled\"[^>]*target=db|target=db[^>]*disabled=\"disabled\"");
    }

    @Test
    @DisplayName("POST /ui/documents/{id}/images/move — 옮기고 결과를 같은 조각으로, 감사 기록")
    void moveImages_runsAndAudits() throws Exception {
        when(imageMoveService.move("guide.pdf_1", com.example.ragagent.image.ImageLocation.DB))
                .thenReturn(new com.example.ragagent.service.DocumentImageMoveService.Result(
                        com.example.ragagent.image.ImageLocation.DB, 3, 1, 2, 2, true, 0, null));
        when(imageMoveService.status("guide.pdf_1")).thenReturn(imageStatus(0, 3));

        String html = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/ui/documents/guide.pdf_1/images/move").param("target", "db").with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("alert-success");
        verify(auditLogger).log(eq("document.images_move"), eq("guide.pdf_1"), any());
    }

    @Test
    @DisplayName("POST …/images/move — 다른 쓰기 작업 중이면 사유를 다이얼로그에, 잘못된 target 은 400")
    void moveImages_busyAndInvalid() throws Exception {
        when(imageMoveService.move(any(), any())).thenThrow(new IllegalStateException("다른 쓰기 작업이 진행 중"));
        when(imageMoveService.status("guide.pdf_1")).thenReturn(imageStatus(3, 0));

        String html = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/ui/documents/guide.pdf_1/images/move").param("target", "db").with(csrf()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("alert-danger").contains("다른 쓰기 작업이 진행 중");

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/ui/documents/guide.pdf_1/images/move").param("target", "s3").with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/tags — 기본(excludeCommon 없음)은 전체 태그 목록 (업로드 태그 제안용)")
    void listTags_defaultsToFullList() throws Exception {
        when(ragService.listTags("v1")).thenReturn(List.of("billing", "common", "policy"));

        mvc.perform(get("/api/v1/tags").param("version", "v1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", org.hamcrest.Matchers.containsInAnyOrder("billing", "common", "policy")));
    }

    @Test
    @DisplayName("GET /api/v1/tags?excludeCommon=true — 채팅 칩용 공통 태그 제외 목록")
    void listTags_excludeCommon_usesFilteredList() throws Exception {
        when(ragService.listTagsExcludingCommon("v1")).thenReturn(List.of("billing", "policy"));

        mvc.perform(get("/api/v1/tags").param("version", "v1").param("excludeCommon", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", org.hamcrest.Matchers.containsInAnyOrder("billing", "policy")));
    }

    @Test
    @DisplayName("GET /ui/documents/list — 그림이 없는 문서의 「그림」 버튼은 disabled + 흐리게, 인덱싱 시각 칸은 줄바꿈 없음")
    void documentList_disablesImagesButtonWithoutImages() throws Exception {
        when(ragService.listDocuments(any())).thenReturn(List.of(
                new DocumentInfo("with.pdf_1", "with.pdf", "latest", 3, "2026-12-11 01:00:00", "a".repeat(64), List.of(), List.of()),
                new DocumentInfo("plain.md_2", "plain.md", "latest", 1, "2026-12-11 01:00:00", "b".repeat(64), List.of(), List.of())));
        when(imageMoveService.docIdsWithImages(any())).thenReturn(java.util.Set.of("with.pdf_1"));

        String html = mvc.perform(get("/ui/documents/list"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String on = imagesButton(html, "with.pdf_1");
        String off = imagesButton(html, "plain.md_2");
        assertThat(on).doesNotContain("disabled").doesNotContain("opacity-50");
        assertThat(off).contains("disabled=\"disabled\"").contains("opacity-50");
        assertThat(html).containsPattern("<span[^>]*title=\"[^\"]+\"[^>]*>\\s*<button[^>]*data-doc-id=\"plain.md_2\"");
        assertThat(html.split("<td class=\"text-nowrap\"><time", -1)).hasSize(3);
    }

    private static DocumentInfo named(String name, String edition) {
        return new DocumentInfo("guide.md_1", "guide.md", name, edition, "latest", 3, "2026-12-11 01:00:00", "a".repeat(64), List.of(), List.of());
    }

    @Test
    @DisplayName("이름 바꾸기 — 새 이름과 판이 보이고, 검색용 글을 고치는 작업의 번호를 HX-Trigger 로 알린다")
    void renameAnnouncesTheTask() throws Exception {
        when(renameService.rename(any(), eq("guide.md_1"), eq("운영 <안내>"), eq("v1.7"))).thenReturn(named("운영 <안내>", "v1.7"));
        when(renameService.refresh(any(), any())).thenReturn("task-9");
        String html = mvc.perform(patch("/ui/documents/guide.md_1/display-name").param("displayName", "운영 <안내>").param("edition", "v1.7").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(header().string("HX-Trigger", "{\"doc-name-task\":{\"taskId\":\"task-9\"}}"))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("운영 &lt;안내&gt;").contains(">v1.7</span>").contains("class=\"doc-filename d-none\"").doesNotContain("refreshDocNames");
        verify(auditLogger).log(eq("document.rename"), eq("guide.md_1"), any());

        when(renameService.refresh(any(), any())).thenReturn(null);
        mvc.perform(patch("/ui/documents/guide.md_1/display-name").param("displayName", "운영 <안내>").param("edition", "v1.7").with(csrf()))
                .andExpect(header().doesNotExist("HX-Trigger"));
    }

    @Test
    @DisplayName("다른 작업이 쥔 문서의 이름을 바꾸면 409 와 까닭")
    void renameWhileBusy() throws Exception {
        when(renameService.rename(any(), any(), any(), any())).thenThrow(new com.example.ragagent.exception.DocumentBusyException("이 문서에 다른 작업이 진행 중입니다."));
        mvc.perform(patch("/ui/documents/guide.md_1/display-name").param("displayName", "이름").with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("이 문서에 다른 작업이 진행 중입니다."));
    }

    @Test
    @DisplayName("문서 목록 — 검색용 글이 옛 이름인 문서를 표시하고, 여럿이면 [모두 갱신]을 보인다")
    void listMarksOldSearchNames() throws Exception {
        DocumentInfo other = new DocumentInfo("b.md_2", "b.md", "latest", 1_200, "2026-12-11 01:00:00", "b".repeat(64), List.of(), List.of());
        when(ragService.listDocuments(any())).thenReturn(List.of(named("운영 안내", null), other));
        when(renameService.outdated()).thenReturn(java.util.Set.of("guide.md_1"));
        String one = mvc.perform(get("/ui/documents/list")).andReturn().getResponse().getContentAsString();
        assertThat(one).containsOnlyOnce("refreshDocNames(this.dataset.docId)").doesNotContain("refreshDocNames()");
        when(renameService.outdated()).thenReturn(java.util.Set.of("guide.md_1", "b.md_2"));
        String both = mvc.perform(get("/ui/documents/list")).andReturn().getResponse().getContentAsString();
        assertThat(both).containsOnlyOnce("refreshDocNames()").contains("1,203");
    }

    @Test
    @DisplayName("문서 목록 — 다른 버전의 같은 문서와 이은 문서에는 상대가 보인다")
    void listShowsLinkedDocuments() throws Exception {
        when(ragService.listDocuments(any())).thenReturn(List.of(named("운영 안내", null)));
        when(familyService.partners(any())).thenReturn(java.util.Map.of("guide.md_1", List.of("9.0 · 안내", "8.0 · 안내")));
        String html = mvc.perform(get("/ui/documents/list")).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("bi-link-45deg").contains("9.0 · 안내, 8.0 · 안내");
    }

    @Test
    @DisplayName("검색용 글 다시 만들기 — 문서를 고르지 않으면 옛 이름으로 남은 것 전부. 고칠 것이 없으면 작업 번호가 없다")
    void refreshNames() throws Exception {
        when(renameService.outdated()).thenReturn(java.util.Set.of("guide.md_1"));
        when(renameService.refresh(eq(java.util.Set.of("guide.md_1")), any())).thenReturn("task-9");
        mvc.perform(post("/admin/document-names/refresh").with(csrf())).andExpect(jsonPath("$.taskId").value("task-9"));
        mvc.perform(post("/admin/document-names/refresh").param("docIds", "b, c.md_2").with(csrf())).andExpect(status().isOk()).andExpect(jsonPath("$.taskId").doesNotExist());
        verify(renameService).refresh(eq(List.of("b, c.md_2")), any());
        mvc.perform(post("/admin/document-names/refresh").with(csrf()).with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .user("someone").roles("USER"))).andExpect(status().isForbidden());
    }

    /** 행의 「그림」 버튼 태그 하나(내보내기 버튼도 data-doc-id 를 가져서 onclick 으로 고른다). */
    private static String imagesButton(String html, String docId) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<button[^>]*>").matcher(html);
        while (m.find()) {
            String tag = m.group();
            if (tag.contains("openImagesDialog") && tag.contains("data-doc-id=\"" + docId + "\"")) return tag;
        }
        throw new AssertionError("그림 버튼 없음: " + docId);
    }
}
