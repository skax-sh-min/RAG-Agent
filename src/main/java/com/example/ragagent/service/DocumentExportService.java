package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.export.DocxRenderer;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.export.ExportFormat;
import com.example.ragagent.export.ExportPreprocessor;
import com.example.ragagent.export.ExportStamp;
import com.example.ragagent.export.ChunkReassembler;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.export.PlainTextRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Document export (§ 문서 내보내기): rebuilds a readable document from a document's indexed chunks
 * and renders it as MD / TXT / DOCX.
 *
 * <p>Chunks — not the saved {@code data/converted/*.md} — are the source, so the export reflects
 * whatever is actually indexed right now, including edits made in {@code /admin}. That means the
 * search-oriented artifacts have to be undone first; {@link ChunkReassembler} owns that contract.
 *
 * <p>An MD export whose document has images is delivered as a ZIP ({@code document.md} +
 * {@code images/}) so the relative image links resolve after download; without images it is a plain
 * {@code .md} file.
 */
@Service
public class DocumentExportService {

    private static final Logger log = LoggerFactory.getLogger(DocumentExportService.class);

    private final AdminService adminService;
    private final MarkdownCorrectionService correctionService;
    private final DocRegistry docRegistry;
    private final AppProperties props;

    public DocumentExportService(AdminService adminService,
                                 MarkdownCorrectionService correctionService,
                                 DocRegistry docRegistry,
                                 AppProperties props) {
        this.adminService = adminService;
        this.correctionService = correctionService;
        this.docRegistry = docRegistry;
        this.props = props;
    }

    /**
     * 문서의 청크를 이어 붙인 <b>읽을 수 있는 전문</b> — 내보내기와 같은 재조립(overlap 되돌리기)과 결정적 후처리까지만 하고
     * 렌더({@code MD}/{@code TXT}/{@code DOCX})는 하지 않는다. Tool 계층의 {@code getDocument} 가 구간 단위로 읽는다(§3.3).
     *
     * @param version 문서가 있는 벡터 스토어 버전. 큐레이션 네임스페이스는 다른 컬렉션이라 여기서 닿지 않는다
     * @throws IllegalArgumentException 색인된 청크가 없을 때
     */
    public String reassembledText(String docId, String version) {
        List<AdminService.ChunkRow> rows = adminService.getAllChunks(collectionOf(version), docId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("읽을 청크가 없습니다: " + docId);
        }
        String sourceName = rows.get(0).filename();
        boolean pptx = sourceName != null && sourceName.toLowerCase(Locale.ROOT).endsWith(".pptx");
        String rebuilt = ChunkReassembler.reassemble(rows.stream().map(AdminService.ChunkRow::fullText).toList(),
                overlapFor(docId));
        return correctionService.postProcess(rebuilt, pptx);
    }

    /** Export options chosen in the document-list export dialog. */
    public record Options(boolean includeImageDescriptions, boolean addHeadingNumbersAndToc) {}

    /** Rendered payload ready to stream to the browser. */
    public record Result(byte[] content, String filename, String contentType) {}

    /**
     * @param docId   document to export
     * @param version vector-store version/collection the document lives in
     * @throws IllegalArgumentException when the document has no indexed chunks (nothing to export)
     */
    public Result export(String docId, String version, ExportFormat format, Options options) {
        // 내보내기는 문서의 모든 청크 본문을 재조립한다 — 페이지 조회(getChunks)가 아니라
        // 전체 조회다. 상한은 AdminService 의 CHUNK_FETCH_CAP 하나로 모인다.
        List<AdminService.ChunkRow> rows = adminService.getAllChunks(collectionOf(version), docId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("내보낼 청크가 없습니다: " + docId);
        }

        String sourceName = rows.get(0).filename();
        boolean pptx = sourceName != null && sourceName.toLowerCase(Locale.ROOT).endsWith(".pptx");

        List<String> texts = rows.stream().map(AdminService.ChunkRow::fullText).toList();
        String rebuilt = ChunkReassembler.reassemble(texts, overlapFor(docId));
        // Deterministic, no-LLM blank-line/fence/table normalization — the same pass the ↺ re-index
        // path applies, so exported markdown follows the project's usual formatting rules.
        rebuilt = correctionService.postProcess(rebuilt, pptx);

        // PPTX slide titles aren't a chapter hierarchy, so numbering/TOC never applies there —
        // mirrors the upload-time addHeadingNumbers rule (see DocumentIndexer's .pptx branch).
        boolean numbering = options.addHeadingNumbersAndToc() && !pptx;
        String baseName = stripExtension(sourceName == null || sourceName.isBlank() ? docId : sourceName);
        String stamp = stamp(docId, version, baseName);

        // DB 에 둔 그림은 렌더러(ZIP·DOCX)가 파일 경로로 읽도록 임시 사본을 만든다 — 그 사본은 렌더가 끝나면 지운다.
        try (ImageStorage.Materializer images = imageStorage().materializer()) {
            return switch (format) {
                case MD   -> renderMarkdown(rebuilt, options, numbering, baseName, docId, stamp, images);
                case TXT  -> renderText(rebuilt, options, numbering, baseName, stamp);
                case DOCX -> renderDocx(rebuilt, options, numbering, baseName, docId, stamp, images);
            };
        }
    }

    /** 어느 문서의 언제 모습인가 — 문서 이름은 관리자가 붙인 것, 없으면 원본 파일명. */
    private String stamp(String docId, String version, String baseName) {
        String name = docRegistry.findByDocId(docId).map(DocRegistry.DocRegistryEntry::displayName).filter(n -> !n.isBlank()).orElse(baseName);
        return ExportStamp.of(name, versions.labelOf(version), docRegistry.editions().get(docId), LocalDate.now(clock));
    }

    /** 사람이 읽는 날짜라 서버의 시계({@code app.time-zone})를 따른다. */
    private Clock clock = Clock.system(ZoneId.of("Asia/Seoul"));

    @Autowired
    public void setTimeZone(@Value("${app.time-zone:Asia/Seoul}") String timeZone) {
        clock = Clock.system(ZoneId.of(timeZone));
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** 버전이 둘 이상인 배포에서만 이름에 버전을 붙인다 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    /** 그림 저장소 — 세터로 받는다(테스트가 생성자를 직접 부른다). 받지 못하면 디스크 그림만 읽는 예전 동작. */
    private ImageStorage imageStorage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImageStorage(ImageStorage imageStorage) {
        this.imageStorage = imageStorage;
    }

    private ImageStorage imageStorage() {
        if (imageStorage == null) imageStorage = ImageStorage.localOnly(props);
        return imageStorage;
    }

    // ── per-format rendering ─────────────────────────────────────────────────────────────────

    private Result renderMarkdown(String rebuilt, Options options, boolean numbering,
                                  String baseName, String docId, String stamp, ImageStorage.Materializer images) {
        Set<Path> used = new LinkedHashSet<>();
        String md = "> " + stamp + "\n\n" + ExportPreprocessor.preprocess(rebuilt, options.includeImageDescriptions(), numbering,
                (path, spot) -> {
                    // A link to a file that won't be in the ZIP renders as a broken image in every
                    // viewer — name it instead, the same note the DOCX export writes.
                    Path resolved = images.resolve(path);
                    if (resolved == null) {
                        return ExportPreprocessor.ImageReplacement.inline("(이미지 없음: " + fileNameOf(path) + ")");
                    }
                    used.add(resolved);
                    // Inline markdown image syntax is valid mid-line too, so a table cell keeps working.
                    return ExportPreprocessor.ImageReplacement.inline(
                            "![" + fileNameOf(path) + "](images/" + fileNameOf(path) + ")");
                });

        List<Path> files = List.copyOf(used);
        if (files.isEmpty()) {
            return new Result(md.getBytes(StandardCharsets.UTF_8),
                    baseName + ".md", ExportFormat.MD.contentType());
        }
        byte[] zip = zip(baseName + ".md", md, files);
        log.info("[EXPORT] docId={} format=md(zip) images={}", docId, files.size());
        return new Result(zip, baseName + ".zip", ExportFormat.ZIP_CONTENT_TYPE);
    }

    private Result renderText(String rebuilt, Options options, boolean numbering, String baseName, String stamp) {
        String md = ExportPreprocessor.preprocess(rebuilt, options.includeImageDescriptions(), numbering,
                (path, spot) -> ExportPreprocessor.ImageReplacement.inline("(이미지: " + fileNameOf(path) + ")"));
        return new Result((stamp + "\n\n" + PlainTextRenderer.render(md)).getBytes(StandardCharsets.UTF_8),
                baseName + ".txt", ExportFormat.TXT.contentType());
    }

    private Result renderDocx(String rebuilt, Options options, boolean numbering,
                              String baseName, String docId, String stamp, ImageStorage.Materializer images) {
        String md = ExportPreprocessor.preprocess(rebuilt, options.includeImageDescriptions(), numbering, false,
                (path, spot) -> {
                    Path resolved = images.resolve(path);
                    if (resolved == null) {
                        return ExportPreprocessor.ImageReplacement.inline("(이미지 없음: " + fileNameOf(path) + ")");
                    }
                    String token = DocxRenderer.imageToken(resolved.toAbsolutePath().toString());
                    // Inside a table cell the picture is embedded in place (a line break there would
                    // split the row); everywhere else it gets a paragraph of its own, including after
                    // a bullet or mid-sentence — a Word picture run can't share a line with a bullet
                    // and used to degrade to a "(이미지: …)" text note there.
                    return spot == ExportPreprocessor.ImageSpot.TABLE_CELL
                            ? ExportPreprocessor.ImageReplacement.inline(token)
                            : ExportPreprocessor.ImageReplacement.ownLine(token);
                });
        try {
            byte[] bytes = DocxRenderer.render(md, baseName, numbering, stamp);
            return new Result(bytes, baseName + ".docx", ExportFormat.DOCX.contentType());
        } catch (Exception e) {
            log.error("[EXPORT] DOCX 생성 실패 docId={}: {}", docId, e.getMessage());
            throw new IllegalStateException("DOCX 생성에 실패했습니다: " + e.getMessage(), e);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    /**
     * The overlap this document's chunks were actually cut with, recorded in {@code doc_registry}
     * at index time. Falls back to the current setting only when the registry has no row at all
     * (chunks exist without a registry entry) — an existing row is authoritative even at 0, and
     * startup backfill guarantees registered documents have a value.
     *
     * <p>Using the stored value rather than today's setting matters because {@code app.chunk-overlap}
     * is hot-editable: retuning it after indexing would otherwise make {@link ChunkReassembler}
     * hunt for an overlap the chunks don't have, or miss one they do.
     */
    private int overlapFor(String docId) {
        return docRegistry.findByDocId(docId)
                .map(DocRegistry.DocRegistryEntry::chunkOverlap)
                .filter(java.util.Objects::nonNull)
                .orElseGet(props::chunkOverlapSafe);
    }

    /** sqlite-vec identifies a "collection" by the version string; chroma by its collection name.
     *  Owned by {@code AdminService} — this service already reads chunks through it, so the two
     *  must agree on the identifier by construction. */
    private String collectionOf(String version) {
        return adminService.collectionFor(version);
    }

    private static byte[] zip(String mdName, String markdown, List<Path> images) {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream(); ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry(mdName));
            zos.write(markdown.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            // Entries are named by filename only (that's what the links point at), so two images
            // from different subdirectories sharing a name must not open a duplicate entry — that
            // throws and would fail the whole export.
            Set<String> written = new LinkedHashSet<>();
            for (Path img : images) {
                String entry = "images/" + img.getFileName();
                if (!written.add(entry)) continue;
                zos.putNextEntry(new ZipEntry(entry));
                Files.copy(img, zos);
                zos.closeEntry();
            }
            zos.finish();
            return bos.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("ZIP 생성에 실패했습니다: " + e.getMessage(), e);
        }
    }

    private static String fileNameOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        // Windows/browser-safe download filename.
        return base.replaceAll("[\\\\/:*?\"<>|]", "_");
    }
}
