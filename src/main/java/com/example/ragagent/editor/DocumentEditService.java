package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.service.AdminService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 문서 편집 화면(DOCUMENT_EDITOR_DESIGN)의 문서 열기 — 변환 MD 와 저장된 청크를 읽어 줄로 잇는다. 아무것도 쓰지 않는다.
 *
 * <p>고치는 대상은 <b>변환 MD</b> 이고 청크는 거기에 줄로 대응시킨다: 재인덱싱이 청크를 MD 에서 다시 만들므로, 청크만 고치면 다음 재인덱싱이 그 수정을 버린다.
 */
@Service
public class DocumentEditService {

    /** 화면이 연 뒤 문서가 바뀌었다 — 화면은 다시 불러와야 한다. */
    public static final class ChangedException extends RuntimeException {
        public ChangedException() {
            super("문서가 그사이 바뀌었습니다 — 다시 불러와 주세요");
        }
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String docId) {
            super("문서를 찾을 수 없습니다: " + docId);
        }
    }

    private final AdminService adminService;
    private final DocRegistry docRegistry;
    private final AppProperties props;
    /** 최근에 연 문서 — 구간을 나눠 받는 동안과 계획을 다시 세우는 동안 같은 것을 거듭 읽지 않는다. 저장은 이것을 쓰지 않고 새로 읽는다. */
    private final Cache<String, EditorDocument> opened = Caffeine.newBuilder().maximumSize(6).expireAfterAccess(Duration.ofMinutes(30)).build();

    public DocumentEditService(AdminService adminService, DocRegistry docRegistry, AppProperties props) {
        this.adminService = adminService;
        this.docRegistry = docRegistry;
        this.props = props;
    }

    /** 문서를 새로 읽는다. */
    public EditorDocument open(String docId) {
        DocRegistry.DocRegistryEntry entry = docRegistry.findByDocId(docId).orElseThrow(() -> new NotFoundException(docId));
        String filename = DocRegistry.filenameFromDocId(docId);
        List<AdminService.ChunkRow> chunks = adminService.getAllChunks(adminService.collectionFor(entry.version()), docId);
        Path md = markdownPath(docId);
        String text = "";
        if (md != null) {
            try {
                text = Files.readString(md, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("변환 MD 를 읽지 못했습니다: " + md.getFileName(), e);
            }
        }
        List<String> lines = MdLines.split(text);
        DocumentLineMap map = DocumentLineMap.of(lines, chunks.stream().map(AdminService.ChunkRow::fullText).toList());
        EditorDocument.State state = md == null ? EditorDocument.State.NO_MD
                : chunks.isEmpty() ? EditorDocument.State.NO_CHUNKS
                : map.mostlyDiverged() ? EditorDocument.State.DIVERGED : EditorDocument.State.OK;
        StringBuilder all = new StringBuilder(text);
        for (AdminService.ChunkRow c : chunks) all.append('\u0000').append(c.id()).append('\u0000').append(c.fullText());
        EditorDocument d = new EditorDocument(docId, filename, entry.displayName(), entry.version(), md, text.contains("\r\n"), lines,
                MarkdownBlocks.parse(lines), chunks, map, TextHash.sha256(all.toString()), state);
        opened.put(key(docId, d.token()), d);
        return d;
    }

    /** 화면이 연 그 문서 — 메모리에 없으면 다시 읽고, 그때와 달라졌으면 {@link ChangedException}. */
    public EditorDocument opened(String docId, String token) {
        EditorDocument d = token == null ? null : opened.getIfPresent(key(docId, token));
        if (d != null) return d;
        d = open(docId);
        if (token != null && !token.equals(d.token())) throw new ChangedException();
        return d;
    }

    private static String key(String docId, String token) {
        return token + ":" + docId;
    }

    /** 재인덱싱이 읽는 것과 같은 파일 — 교정본 먼저, 없으면 원본 변환본, 둘 다 없으면 {@code null}. */
    private Path markdownPath(String docId) {
        Path dir = Path.of(props.dataDir()).resolve("converted");
        for (String name : List.of(docId + "_corrected.md", docId + ".md")) {
            Path p = dir.resolve(name);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }
}
