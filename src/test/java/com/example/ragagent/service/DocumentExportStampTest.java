package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.export.ExportFormat;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.TextFiles;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 내보낸 파일에는 어느 문서의 언제 모습인지가 적혀 있다. */
class DocumentExportStampTest {

    private static final DocumentExportService.Options PLAIN = new DocumentExportService.Options(false, false);

    @TempDir Path dir;
    private DocRegistry registry;
    private DocumentExportService service;

    @BeforeEach
    void setUp() {
        AdminService admin = mock(AdminService.class);
        MarkdownCorrectionService correction = mock(MarkdownCorrectionService.class);
        registry = mock(DocRegistry.class);
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dir.toString());
        when(admin.collectionFor("9.0")).thenReturn("9.0");
        when(admin.getAllChunks("9.0", "d1")).thenReturn(List.of(new AdminService.ChunkRow("c0", "", "## 설치\n본문입니다.", Map.of("doc_id", "d1", "filename", "guide_v1.7.md"))));
        when(correction.postProcess(anyString(), anyBoolean())).thenAnswer(inv -> inv.getArgument(0));
        named(null);
        service = new DocumentExportService(admin, correction, registry, props);
        // UTC 로는 아직 28일 — 날짜는 서버의 시계(app.time-zone)를 따른다
        service.setClock(Clock.fixed(Instant.parse("2026-12-28T16:00:00Z"), ZoneId.of("Asia/Seoul")));
    }

    private void named(String displayName) {
        when(registry.findByDocId("d1")).thenReturn(Optional.of(new DocRegistry.DocRegistryEntry("sha", "9.0", "2026-12-01", 1, List.of("c0"), List.of(), 0, displayName)));
    }

    private String export(ExportFormat format) {
        return new String(service.export("d1", "9.0", format, PLAIN).content(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("MD · TXT 는 첫 줄에, DOCX 는 머리글에 적는다 — 이름과 판이 없으면 원본 파일명과 날짜만")
    void everyFormatSaysWhichDocumentAndWhen() throws Exception {
        assertThat(export(ExportFormat.MD)).startsWith("> guide_v1.7 · 2026-12-29 내보냄\n\n## 설치");
        assertThat(export(ExportFormat.TXT)).startsWith("guide_v1.7 · 2026-12-29 내보냄\n\n설치");
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(service.export("d1", "9.0", ExportFormat.DOCX, PLAIN).content()))) {
            assertThat(doc.getHeaderList().getFirst().getText().strip()).isEqualTo("guide_v1.7 · 2026-12-29 내보냄");
        }
    }

    @Test
    @DisplayName("관리자가 정한 이름과 판, 버전이 여럿이면 버전까지")
    void namedDocument() {
        named("개발가이드");
        when(registry.editions()).thenReturn(Map.of("d1", "v1.7"));
        DocumentVersions versions = mock(DocumentVersions.class);
        when(versions.labelOf(any())).thenAnswer(inv -> inv.getArgument(0));
        service.setDocumentVersions(versions);

        assertThat(export(ExportFormat.MD)).startsWith("> 개발가이드 (9.0) · v1.7 · 2026-12-29 내보냄\n\n");
    }

    @Test
    @DisplayName("내보낸 MD · TXT 를 다시 올리면 그 줄은 색인할 글에 들어오지 않는다 — 파일을 그대로 읽는 자리에는 남아 있다")
    void stampIsNotContentWhenUploadedAgain() throws Exception {
        for (ExportFormat format : List.of(ExportFormat.MD, ExportFormat.TXT)) {
            Path file = Files.write(dir.resolve("again." + format.extension()), service.export("d1", "9.0", format, PLAIN).content());
            assertThat(TextFiles.content(file)).doesNotContain("내보냄").contains("설치").contains("본문입니다.");
            assertThat(TextFiles.read(file)).contains("내보냄");
        }
    }
}
