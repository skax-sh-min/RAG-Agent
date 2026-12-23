package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DocumentLoaderService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 편집 화면 테스트의 작은 문서 하나 — 절 셋, 청크 셋(둘째·셋째에는 숨은 상위 제목). */
final class EditorFixture {

    static final String DOC = "guide.md_ab12cd34";
    static final String MD = "# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 매일\n\n매일 **확인**합니다.\n\n### 주간\n\n주간 정리를 합니다.\n";
    static final List<String> CHUNKS = List.of("# 안내서\n\n첫 문단입니다.", "## 점검\n\n### 매일\n\n매일 **확인**합니다.", "## 점검\n### 주간\n\n주간 정리를 합니다.");

    private EditorFixture() {}

    static List<AdminService.ChunkRow> rows(List<String> texts) {
        List<AdminService.ChunkRow> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            Map<String, String> meta = new HashMap<>(Map.of(MetaKey.DOC_ID, DOC, MetaKey.FILENAME, "guide.md", MetaKey.VERSION, "latest", MetaKey.CHUNK_INDEX, "" + i));
            out.add(new AdminService.ChunkRow("chunk-" + i, texts.get(i), texts.get(i), meta));
        }
        return out;
    }

    static DocumentEditService service(Path data, String md, List<String> chunks) throws Exception {
        return service(data, md, chunks, 300, 20);
    }

    static DocumentEditService service(Path data, String md, List<String> chunks, int chunkSize, int minSize) throws Exception {
        if (md != null) {
            Files.createDirectories(data.resolve("converted"));
            Files.writeString(data.resolve("converted").resolve(DOC + "_corrected.md"), md);
        }
        AdminService admin = mock(AdminService.class);
        when(admin.collectionFor(any())).thenReturn("latest");
        when(admin.getAllChunks(any(), eq(DOC))).thenReturn(rows(chunks));
        DocRegistry registry = mock(DocRegistry.class);
        when(registry.findByDocId(DOC)).thenReturn(Optional.of(new DocRegistry.DocRegistryEntry("sha", "latest", "2026-12-22T00:00:00Z", chunks.size(),
                List.of(), List.of(), 0, "운영 안내서")));
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        when(props.chunkSizeSafe()).thenReturn(chunkSize);
        when(props.minChunkSizeSafe()).thenReturn(minSize);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        return new DocumentEditService(admin, registry, props, new DocumentLoaderService(null, Optional.empty()), new ChunkSplitter());
    }
}
