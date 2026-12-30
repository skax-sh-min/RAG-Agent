package com.example.ragagent.ingestion;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.exception.DocumentIndexingException;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.SyncResult;
import com.example.ragagent.editor.ChunkMatch;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.ImageExtractorService;
import com.example.ragagent.service.MarkdownCorrectionService;
import com.example.ragagent.service.PdfToMarkdownConverter;
import com.example.ragagent.service.PptxToMarkdownConverter;
import com.example.ragagent.service.QuestionReuseService;
import com.example.ragagent.service.TextToMarkdownService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Orchestrates single-document indexing: load → split → tag → enrich → store.
 *
 * <p>Registry writes are durable the moment {@link DocRegistry#put} runs (SQLite); the
 * {@link DocRegistry#save()} calls left in the sync/re-index paths are no-ops kept for API
 * compatibility, not a commit point.
 */
@Component
public class DocumentIndexer {

    private static final Logger log = LoggerFactory.getLogger(DocumentIndexer.class);

    // Matches both [이미지: path] and [이미지(변환불가): path] — see DocumentLoaderService's
    // IMAGE_PATH_MARKER (only the plain form) and DocxToMarkdownConverter/PptxToMarkdownConverter/
    // PdfToMarkdownConverter (marker producers). Used by removeMissingImageMarkers() on re-index.
    private static final Pattern IMAGE_MARKER = Pattern.compile("\\[이미지(?:\\([^)]*\\))?: ([^\\]]+?)]");

    private final DocumentLoaderService loaderService;
    private final MarkdownCorrectionService correctionService;
    private final TextToMarkdownService textToMarkdownService;
    private final PptxToMarkdownConverter pptxConverter;
    private final PdfToMarkdownConverter pdfConverter;
    private final ImageExtractorService imageExtractorService;
    private final VectorStoreFacade vectorStore;
    private final DocRegistry docRegistry;
    private final KeywordSearchRepository keywordRepo;
    private final ChunkSplitter chunkSplitter;
    private final KeywordExtractor keywordExtractor;
    private final AppProperties props;
    private final QuestionReuseService questionReuseService;

    private Path dataDir;

    @Autowired
    public DocumentIndexer(DocumentLoaderService loaderService,
                           MarkdownCorrectionService correctionService,
                           TextToMarkdownService textToMarkdownService,
                           PptxToMarkdownConverter pptxConverter,
                           PdfToMarkdownConverter pdfConverter,
                           ImageExtractorService imageExtractorService,
                           VectorStoreFacade vectorStore,
                           DocRegistry docRegistry,
                           KeywordSearchRepository keywordRepo,
                           ChunkSplitter chunkSplitter,
                           KeywordExtractor keywordExtractor,
                           AppProperties props,
                           QuestionReuseService questionReuseService) {
        this.loaderService = loaderService;
        this.correctionService = correctionService;
        this.textToMarkdownService = textToMarkdownService;
        this.pptxConverter = pptxConverter;
        this.pdfConverter = pdfConverter;
        this.imageExtractorService = imageExtractorService;
        this.vectorStore = vectorStore;
        this.docRegistry = docRegistry;
        this.keywordRepo = keywordRepo;
        this.chunkSplitter = chunkSplitter;
        this.keywordExtractor = keywordExtractor;
        this.props = props;
        this.questionReuseService = questionReuseService;
    }

    // Backward-compatible constructor for tests that build DocumentIndexer directly.
    public DocumentIndexer(DocumentLoaderService loaderService,
                           MarkdownCorrectionService correctionService,
                           TextToMarkdownService textToMarkdownService,
                           PptxToMarkdownConverter pptxConverter,
                           PdfToMarkdownConverter pdfConverter,
                           ImageExtractorService imageExtractorService,
                           VectorStoreFacade vectorStore,
                           DocRegistry docRegistry,
                           KeywordSearchRepository keywordRepo,
                           ChunkSplitter chunkSplitter,
                           KeywordExtractor keywordExtractor,
                           AppProperties props) {
        this(loaderService, correctionService, textToMarkdownService, pptxConverter, pdfConverter,
                imageExtractorService, vectorStore, docRegistry, keywordRepo, chunkSplitter,
                keywordExtractor, props, null);
    }

    @PostConstruct
    void init() {
        dataDir = Path.of(props.dataDir());
        log.info("[CONFIG] indexing.max-concurrent-files={}, indexing.max-concurrent-llm-calls={}",
                props.indexingSafe().maxConcurrentFiles(),
                props.indexingSafe().maxConcurrentLlmCalls());
    }

    // ── Public API ─────────────────────────────────────────────────────────

    /**
     * Indexes one document. Every registry write it makes is already durable (see this class's javadoc).
     */
    public DocumentInfo index(IndexRequest req) throws IOException {
        return index(req, null);
    }

    public DocumentInfo index(IndexRequest req, UploadPublication publication) throws IOException {
        // §10.8.4 — syncDirectory() already hashed this file during detection; reuse it instead
        // of re-reading the whole file. Interactive single-upload requests still compute fresh.
        String sha256 = req.precomputedSha256() != null ? req.precomputedSha256() : computeSha256(req.path());
        String docId = documentId(req.filename(), sha256, req.version());
        String replaces = req.staleDocId() == null || req.staleDocId().equals(docId) ? null : req.staleDocId();
        try (DocumentWriteLocks.Lease lease = writeLocks.tryAcquire(docId); DocumentWriteLocks.Lease old = replaces == null ? null : writeLocks.tryAcquire(replaces)) {
            if (lease == null) throw new IllegalStateException("문서 색인 작업이 이미 진행 중입니다: " + req.filename());
            if (replaces != null && old == null) throw new DocumentBusyException("바꿀 문서에 다른 작업이 진행 중입니다. 끝난 뒤 다시 하세요.");
            Files.createDirectories(dataDir);
            Path stage = Files.createTempDirectory(dataDir, ".indexing-");
            try {
                return index(req, sha256, docId, stage, publication);
            } finally {
                deleteImagesQuietly(stage);
            }
        }
    }

    public interface UploadPublication {
        void beginCommit();
        void publishSource() throws IOException;
    }

    private DocumentInfo index(IndexRequest req, String sha256, String docId, Path stage,
                               UploadPublication publication) throws IOException {
        log.info("[INDEX] 시작: {} (version={})", req.filename(), req.version());
        long t0 = System.currentTimeMillis();
        String legacyId = req.filename() + "_" + sha256.substring(0, 8);
        String staleDocId = req.staleDocId();
        if (staleDocId == null && !docId.equals(legacyId)
                && docRegistry.findByDocId(legacyId, DocRegistry.SHARED)
                        .filter(row -> row.version().equals(req.version()) && row.sha256().equals(sha256)).isPresent()) {
            staleDocId = legacyId;
        }
        String imageId = imageId(sha256);
        String docType = inferDocType(req.filename());
        Path imagesDir = stage.resolve("images").resolve(imageId);
        Path rawMdPath = stage.resolve("converted").resolve(docId + ".md");
        Path correctedMdPath = stage.resolve("converted").resolve(docId + "_corrected.md");
        log.debug("[INDEX] docId={}, imageId={}, type={}, sha256={}", docId, imageId, docType, sha256);

        // Preserve tags on operator re-index / directory sync (those paths carry no tag input):
        // the request has no tags, but they live in doc_registry.tags under the prior docId
        // (staleDocId when content changed, else this docId). Read BEFORE the stale row is
        // removed at the end of this method (deleteArtifacts). Interactive single upload keeps
        // its explicit tags — an empty list there means the user intentionally cleared them, so
        // we do not auto-restore.
        String priorDocId = staleDocId != null ? staleDocId : docId;
        List<String> effectiveTags = req.tags();
        if (effectiveTags.isEmpty() && (req.parallelGate() != null || req.staleDocId() != null)) {
            effectiveTags = restoreTags(priorDocId);
            if (!effectiveTags.isEmpty()) {
                log.debug("[INDEX] {} 태그 복원: {} (prior={})", req.filename(), effectiveTags, priorDocId);
            }
        }

        // Display-name override (§ 표시 이름) is never carried in the request — there is no
        // "user intentionally cleared it via this upload" case to respect like there is for tags
        // above — so it is always carried forward, for both a same-content re-index/resync (docId
        // unchanged) and a content-update (staleDocId points at the row that still has it).
        var existing = docRegistry.findByDocId(docId, DocRegistry.SHARED);
        String preservedDisplayName = docRegistry.findByDocId(priorDocId, DocRegistry.SHARED)
                .map(DocRegistry.DocRegistryEntry::displayName)
                .orElse(null);

        String lower = req.filename().toLowerCase();
        log.debug("[INDEX] {} 문서 로드 중...", req.filename());
        req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "문서 로드 중..."));
        // 그림을 둘 곳(관리자 설정 image-storage — 핫이라 한 번만 읽어 이 인덱싱 전체에 쓴다)
        ImageLocation imageTarget = imageStorage().defaultLocation();
        Path importedMdPath = stage.resolve("converted").resolve(docId + "_imported.md");
        CarryOver.Carried carried = null;
        List<Document> rawDocs;
        if (lower.endsWith(".docx")) {
            req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "DOCX → Markdown 변환 중..."));
            String rawMd = loaderService.convertDocxToMd(req.path(), imageId, imagesDir);
            Files.createDirectories(rawMdPath.getParent());
            Files.writeString(rawMdPath, rawMd);
            carried = carry(req, docId, sha256, docType, staleDocId, preservedDisplayName, effectiveTags, stage, imageId, imageTarget, rawMd);
            rawDocs = carried != null ? List.of() : loaderService.loadFromMarkdown(correctionService.correct(rawMd, docId, correctedMdPath,
                    req.addImageDescriptions(), req.addHeadingNumbers(), false,
                    (done, total) -> req.onProgress().accept(
                            IndexingProgressEvent.of("correcting", done, total, req.filename(),
                                    done + "/" + total + " 섹션 교정 중")),
                    imageDescribeProgress(req)));
        } else if (lower.endsWith(".txt")) {
            // Plain text has no inherent structure → let the LLM impose headings/lists + fix grammar,
            // then run it through the same MD pipeline DOCX uses (format correction → section split).
            // Graceful: convert()/correct() keep the original text if the LLM is unavailable.
            req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "TXT → Markdown 구조화 중..."));
            String plainText = TextFiles.content(req.path());
            String structuredMd = textToMarkdownService.convert(plainText, docId,
                    (done, total) -> req.onProgress().accept(
                            IndexingProgressEvent.of("structuring", done, total, req.filename(),
                                    done + "/" + total + " 블록 구조화 중")));
            Files.createDirectories(rawMdPath.getParent());
            Files.writeString(rawMdPath, structuredMd);
            String sourceMd = correctionService.correct(structuredMd, docId, correctedMdPath,
                    req.addImageDescriptions(), req.addHeadingNumbers(), false,
                    (done, total) -> req.onProgress().accept(
                            IndexingProgressEvent.of("correcting", done, total, req.filename(),
                                    done + "/" + total + " 섹션 교정 중")),
                    imageDescribeProgress(req));
            rawDocs = loaderService.loadFromMarkdown(sourceMd);
        } else if (lower.endsWith(".md")) {
            req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "Markdown 로드 중..."));
            String rawMd = TextFiles.content(req.path());
            Files.createDirectories(rawMdPath.getParent());
            Files.writeString(rawMdPath, rawMd);
            if (req.skipLlmCorrection()) {
                // The LLM pass is the only thing that would rewrite a fence the author got wrong, so
                // without it the defects go straight to the deterministic passes. The operator has
                // already been shown them by the upload pre-flight (DocumentController, same contract
                // as reindexFromMd's checkFenceHealth) and chose to proceed — this log is the record.
                warnFenceProblems("[INDEX]", req.filename(), MarkdownCorrectionService.findFenceProblems(rawMd));
                req.onProgress().accept(IndexingProgressEvent.of("correcting", 0, 0, req.filename(),
                        "LLM 교정 건너뜀 — 서식 정리만 적용"));
            }
            carried = carry(req, docId, sha256, docType, staleDocId, preservedDisplayName, effectiveTags, stage, imageId, imageTarget, rawMd);
            rawDocs = carried != null ? List.of() : loaderService.loadFromMarkdown(correctionService.correct(rawMd, docId, correctedMdPath,
                    req.addImageDescriptions(), req.addHeadingNumbers(), false, req.skipLlmCorrection(),
                    (done, total) -> req.onProgress().accept(
                            IndexingProgressEvent.of("correcting", done, total, req.filename(),
                                    done + "/" + total + " 섹션 교정 중")),
                    imageDescribeProgress(req)));
        } else if (lower.endsWith(".pptx")) {
            // PPTX has unambiguous slide numbers → convert to MD (title-only heading per slide,
            // [페이지: N] marker, inline [이미지: ...] markers like DOCX) and run it through the
            // same correction+section pipeline DOCX uses. loadFromMarkdown() promotes the image
            // markers into image_paths metadata automatically — no separate attach step needed.
            req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "PPTX → Markdown 변환 중..."));
            String rawMd = pptxConverter.convert(req.path(), imageId, imagesDir);
            Files.createDirectories(rawMdPath.getParent());
            Files.writeString(rawMdPath, rawMd);
            // addHeadingNumbers는 체크되어 있어도 항상 무시한다 — PPTX의 ##/### 헤딩은 슬라이드
            // 제목/부제목 라벨(최대 2단계, calibrateHeadingOrder로 슬라이드별 결정)이지 문서
            // 목차 같은 계층 구조가 아니어서, 순차적으로 "1.1"/"1.2" 번호를 매겨도 실제 구조를
            // 반영하지 못하고 이미 있는 [페이지: N] 마커와도 겹쳐 혼란만 준다.
            // groupByPage=true — 슬라이드 하나(## + 있으면 ###)가 [페이지: N] 마커 단위로 하나의
            // 교정 섹션이 되도록 한다. 일반 헤딩 기준 분할(splitBySections)을 쓰면 소제목(###)이
            // 있는 슬라이드가 두 섹션으로 쪼개진다.
            String sourceMd = correctionService.correct(rawMd, docId, correctedMdPath,
                    req.addImageDescriptions(), false, true,
                    (done, total) -> req.onProgress().accept(
                            IndexingProgressEvent.of("correcting", done, total, req.filename(),
                                    done + "/" + total + " 섹션 교정 중")),
                    imageDescribeProgress(req));
            // skipChapterNumbers=true — slide title/subtitle headings aren't chapter structure (see
            // comment above), so every section's MetaKey.CHAPTER_NO stays "0"; only [페이지: N] matters.
            rawDocs = loaderService.loadFromMarkdown(sourceMd, true);
        } else if (lower.endsWith(".pdf")) {
            DocumentLoaderService.PdfPages pdfPages = loaderService.loadPdfPagesForConversion(req.path());
            if (pdfPages.scanned()) {
                // Scanned PDF — unchanged legacy OCR/flat path (no MD conversion).
                rawDocs = loaderService.load(req.path(),
                        (done, total) -> req.onProgress().accept(IndexingProgressEvent.of(
                                "loading", done, total, req.filename(),
                                "OCR 처리 중 (" + done + "/" + total + " 페이지)")));
                req.onProgress().accept(IndexingProgressEvent.of(
                        "loading", 0, 0, req.filename(), "이미지 추출 중..."));
                rawDocs = injectImagePaths(rawDocs, imageExtractorService.extract(
                        req.path(), imageId, imagesDir,
                        (done, total) -> req.onProgress().accept(IndexingProgressEvent.of(
                                "loading", done, total, req.filename(),
                                "이미지 추출 중 (" + done + "/" + total + " 페이지)"))));
            } else {
                // Non-scanned PDF has unambiguous page numbers → convert to MD (a [페이지: N] marker
                // per page — that marker IS the section boundary, no heading is synthesized — plus
                // inline [이미지: ...] markers like DOCX) and run it
                // through the same pipeline DOCX uses. loadFromMarkdown() promotes the image
                // markers into image_paths metadata automatically — no separate attach step needed.
                req.onProgress().accept(IndexingProgressEvent.of("loading", 0, 0, req.filename(), "PDF → Markdown 변환 중..."));
                String rawMd = pdfConverter.convert(pdfPages.pages(), req.path(), imageId, imagesDir,
                        (done, total) -> req.onProgress().accept(IndexingProgressEvent.of(
                                "loading", done, total, req.filename(),
                                "이미지 추출 중 (" + done + "/" + total + " 페이지)")));
                Files.createDirectories(rawMdPath.getParent());
                Files.writeString(rawMdPath, rawMd);
                String sourceMd = correctionService.correct(rawMd, docId, correctedMdPath,
                        req.addImageDescriptions(), req.addHeadingNumbers(), false,
                        (done, total) -> req.onProgress().accept(
                                IndexingProgressEvent.of("correcting", done, total, req.filename(),
                                        done + "/" + total + " 섹션 교정 중")),
                        imageDescribeProgress(req));
                // skipChapterNumbers=true — a plain PDF has no author headings at all (the
                // converter emits only [페이지: N] markers), so whatever "##" survives extraction is
                // incidental text, never a real chapter. Numbering it would re-derive the page count
                // under a different name, and drift from the real page number the first time a page
                // with no text/image is skipped (see PdfToMarkdownConverter).
                rawDocs = loaderService.loadFromMarkdown(sourceMd, true);
            }
        } else {
            throw new IllegalArgumentException("Unsupported file type: " + req.filename());
        }
        log.debug("[INDEX] {} 로드 완료 → 원본 섹션 {}개", req.filename(), rawDocs.size());

        // 추출·교정(그림 설명)은 늘 임시 폴더의 디스크 링크(images/{imageId}/…)로 돌고, DB 에 둘 때는 여기서 — 청크로 나뉘기 전에 —
        // 이 문서 그림의 링크만 images/db/{imageId}/… 로 바꾼다(본문 마커·image_paths·저장할 변환 MD 둘). 바이트는 아래
        // publishConverted 가 옮긴다. 이어받은 청크는 처음부터 그 링크로 만들어져 있다.
        if (imageTarget == ImageLocation.DB && hasStagedImages(imagesDir)) {
            rawDocs = relocateImageRefs(rawDocs, imageId, imageTarget);
            relocateImageRefsInFile(rawMdPath, imageId, imageTarget);
            relocateImageRefsInFile(correctedMdPath, imageId, imageTarget);
            log.debug("[INDEX] {} 그림 링크를 DB 쪽으로 (imageId={})", req.filename(), imageId);
        }

        if (carried != null) {
            Files.writeString(correctedMdPath, carried.markdown());
            Files.writeString(importedMdPath, carried.imported());
        } else if (Files.exists(correctedMdPath)) {
            // 가져온 그대로의 MD — 앱에서 고친 절을 다음 판에서 가린다(DOCUMENT_VERSION_DESIGN §7.3)
            Files.copy(correctedMdPath, importedMdPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }

        // 이미지 분석 + MD 교정까지 끝난 시점에 최소한의 registry row를 먼저 남겨 둔다. 이후
        // 청킹/키워드추출/임베딩 단계에서 실패해도 이 docId가 doc_registry에 남아 있으므로,
        // 관리자 화면의 "재인덱싱"(reindexFromMd)으로 저장된 MD 파일을 그대로 재사용해 재시도할
        // 수 있다 — 비용이 큰 이미지 분석/MD 교정을 다시 거치지 않아도 된다. chunks=0/
        // springDocIds=[]는 "MD는 준비됐지만 색인은 아직 완료되지 않음"을 뜻하며, 청킹이 끝까지
        // 성공하면 아래 최종 docRegistry.put()이 같은 docId를 실제 값으로 덮어쓴다. 스캔 PDF는
        // MD 파일을 만들지 않으므로(reindexFromMd 미지원 대상) 자동으로 제외된다.
        boolean hasSuccessfulIndex = existing.filter(row -> row.chunks() > 0).isPresent()
                || staleDocId != null;
        if (publication == null && !hasSuccessfulIndex
                && (Files.exists(rawMdPath) || Files.exists(correctedMdPath))) {
            publishConverted(imagesDir, imageTarget, rawMdPath, correctedMdPath, importedMdPath);
            docRegistry.put(docId, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry(
                    sha256, req.version(), Instant.now().toString(), 0, List.of(), List.of(),
                    null, preservedDisplayName));
        }

        if (carried != null) {
            CarryOver.Carried c = carried;
            DocRegistry.DocRegistryEntry entry = store(req, docId, sha256, staleDocId, existing.orElse(null),
                    new Generation(c.chunks(), c.vectors(), c.kept(), c.changed(), c.name(), c.tags(), c.overlap(), c.from()), publication,
                    () -> publishConverted(imagesDir, imageTarget, rawMdPath, correctedMdPath, importedMdPath));
            imageStorage().saveOriginals(imageId, c.originals());
            log.info("[INDEX] 완료(이어받음): {} → {}개 청크, {}ms", req.filename(), entry.chunks(), System.currentTimeMillis() - t0);
            req.onProgress().accept(IndexingProgressEvent.of(CARRIED_STAGE, entry.chunks(), entry.chunks(), req.filename(), carriedMessage(c.report())));
            return new DocumentInfo(docId, req.filename(), c.name(), req.version(), entry.chunks(), entry.indexedAt(), sha256, List.copyOf(new LinkedHashSet<>(c.tags())), List.of());
        }

        req.onProgress().accept(IndexingProgressEvent.of("chunking", 0, 0, req.filename(), "청크 분할 중..."));
        // Read once and reuse: chunk-overlap is hot-editable (§6.13), so re-reading it for the
        // registry entry below could record a different value than the one that actually cut these
        // chunks — exactly the mismatch the stored value exists to prevent.
        int usedOverlap = props.chunkOverlapSafe();
        boolean granular = props.chunkSplitGranularSafe();
        List<Document> chunks = chunkSplitter.splitDocuments(
            rawDocs, req.filename(), props.chunkSizeSafe(), usedOverlap, props.minChunkSizeSafe(),
            props.embeddingSafe().maxChunkChars(), granular);
        if (chunks.isEmpty()) throw new DocumentIndexingException("색인할 청크가 없습니다: " + req.filename());
        log.debug("[INDEX] {} 청크 분할 완료 → {}개 (chunkSize={}, overlap={}, minChunkSize={}, granular={})",
            req.filename(), chunks.size(), props.chunkSizeSafe(), usedOverlap, props.minChunkSizeSafe(), granular);
        req.onProgress().accept(IndexingProgressEvent.of("chunking", 0, chunks.size(), req.filename(),
                chunks.size() + "개 청크"));

        List<Document> tagged = tagMetadata(chunks, docId, req.filename(), preservedDisplayName, req.version(), docType, sha256, DocRegistry.SHARED, effectiveTags);

        log.debug("[INDEX] {} 키워드 추출 중 ({}개 청크, 병렬)...", req.filename(), tagged.size());
        Semaphore gate = req.parallelGate() != null
                ? req.parallelGate()
                : new Semaphore(props.indexingSafe().maxConcurrentLlmCalls());
        List<Document> enriched = keywordExtractor.enrichParallel(tagged, gate, req.filename(), req.onProgress());
        // §10.8.5 — compute the embedding/FTS derived text once here instead of once per consumer
        // (vectorStore.add() below + keywordRepo.indexChunks()); both read it back via
        // SearchTextBuilder.build()'s short-circuit and strip it before persisting metadata.
        enriched = enriched.stream().map(SearchTextBuilder::precompute).toList();

        log.debug("[INDEX] {} 벡터 스토어 저장 중 ({}개 청크)...", req.filename(), enriched.size());
        List<String> before = new ArrayList<>(existing.map(DocRegistry.DocRegistryEntry::springDocIds).orElse(List.of()));
        if (staleDocId != null) docRegistry.findByDocId(staleDocId, DocRegistry.SHARED).ifPresent(e -> before.addAll(e.springDocIds()));
        if (!before.isEmpty() && transactions != null && vectorStore.transactional()) {
            // 있던 문서를 바꾸는 색인 — 글이 이어지는 청크는 옛 id 로 덮는다. 그래서 임베딩을 전부 끝낸 뒤 한 트랜잭션으로 바꾼다
            Continued c = continued(req.version(), before, enriched, imageKey(imageId, imagesDir));
            List<float[]> vectors = vectorStore.embed(c.chunks(), (done, total) -> req.onProgress().accept(
                    IndexingProgressEvent.of("storing", done, total, req.filename(), "벡터 DB 저장 중...")));
            DocRegistry.DocRegistryEntry entry = store(req, docId, sha256, staleDocId, existing.orElse(null),
                    new Generation(c.chunks(), vectors, c.kept(), c.changed(), preservedDisplayName, effectiveTags, usedOverlap, null), publication,
                    () -> publishConverted(imagesDir, imageTarget, rawMdPath, correctedMdPath, importedMdPath));
            log.info("[INDEX] 완료: {} → {}개 청크(이전 {}개 가운데 이어짐 {} · 그중 내용이 바뀜 {}), {}ms", req.filename(), entry.chunks(), before.size(), c.kept().size(),
                    c.changed().size(), System.currentTimeMillis() - t0);
            return new DocumentInfo(docId, req.filename(), preservedDisplayName, req.version(), entry.chunks(), entry.indexedAt(), sha256,
                    List.copyOf(new LinkedHashSet<>(effectiveTags)), List.of());
        }

        List<String> docIds = enriched.stream().map(Document::getId).toList();
        keepHistory(docId, staleDocId);
        try {
            vectorStore.add(DocRegistry.SHARED, req.version(), enriched, (done, total) ->
                    req.onProgress().accept(IndexingProgressEvent.of("storing", done, total,
                            req.filename(), "벡터 DB 저장 중...")));
            if (publication != null) publication.beginCommit();
            keywordRepo.indexChunks(enriched);
            publishConverted(imagesDir, imageTarget, rawMdPath, correctedMdPath, importedMdPath);
            if (publication != null) publication.publishSource();
        } catch (IOException | RuntimeException e) {
            cleanupFailedGeneration(req.version(), docIds, e);
            throw e;
        }

        DocRegistry.DocRegistryEntry entry = new DocRegistry.DocRegistryEntry(
                sha256, req.version(), Instant.now().toString(), tagged.size(), docIds, List.of(),
                usedOverlap, preservedDisplayName);
        register(docId, entry, effectiveTags);
        if (!priorDocId.equals(docId)) {
            docRegistry.carryLabels(priorDocId, docId);
            docRegistry.carryHistory(priorDocId, docId);
        }

        existing.ifPresent(row -> deleteChunkGeneration(req.version(), row.springDocIds()));
        if (staleDocId != null) {
            log.debug("[INDEX] {} 구버전 삭제: {}", req.filename(), staleDocId);
            deleteArtifacts(DocRegistry.SHARED, staleDocId, req.version());
        }

        log.info("[INDEX] 완료: {} → {}개 청크, {}ms", req.filename(), tagged.size(), System.currentTimeMillis() - t0);
        return new DocumentInfo(docId, req.filename(), preservedDisplayName, req.version(), tagged.size(),
            entry.indexedAt(), sha256,
            List.copyOf(new LinkedHashSet<>(effectiveTags)),
            List.of());
    }

    // ── 이전 판에서 이어받기 (DOCUMENT_VERSION_DESIGN §7.3) ─────────────────────────────────

    /** 이어받은 결과를 알리는 진행 단계 — 끝({@code done}) 바로 앞에 한 번 온다. */
    public static final String CARRIED_STAGE = "carried";

    /** 필요할 때 찾는다 — 구현({@code CarryOverService})이 색인 쪽 빈들을 다시 물고 있다. 없으면(단위 테스트) 늘 전체를 색인한다. */
    private java.util.function.Supplier<CarryOver> carryOver = () -> null;

    @org.springframework.beans.factory.annotation.Autowired
    public void setCarryOver(org.springframework.beans.factory.ObjectProvider<CarryOver> carryOver) {
        this.carryOver = carryOver::getIfAvailable;
    }

    /** 바꾸기 전에 지금 모습을 남기는 자리 — {@link #carryOver} 와 같은 까닭으로 필요할 때 찾는다. 없으면(단위 테스트) 이력 없이 돈다. */
    private java.util.function.Supplier<DocumentHistory> history = () -> null;

    @org.springframework.beans.factory.annotation.Autowired
    public void setHistory(org.springframework.beans.factory.ObjectProvider<DocumentHistory> history) {
        this.history = history::getIfAvailable;
    }

    /** @param staleDocId 새 문서가 대신할 문서, 없으면 {@code null} */
    private void keepHistory(String docId, String staleDocId) {
        DocumentHistory h = history.get();
        if (h == null) return;
        if (staleDocId != null) h.beforeChange(staleDocId, DocumentHistory.Reason.REPLACE);
        h.beforeChange(docId, DocumentHistory.Reason.REINDEX);
    }

    /** 이어받을 이전 판이 없거나 이어받을 수 없으면 {@code null} — 그때는 전체를 새로 색인한다. */
    private CarryOver.Carried carry(IndexRequest req, String docId, String sha256, String docType, String staleDocId, String name, List<String> tags, Path stage,
                                    String imageId, ImageLocation images, String rawMd) {
        CarryOver service = carryOver.get();
        if (service == null || req.previous().off()) return null;
        Map<String, Object> meta = new HashMap<>(Map.of(MetaKey.DOC_ID, docId, MetaKey.FILENAME, req.filename(), MetaKey.VERSION, req.version(), MetaKey.DOC_TYPE, docType,
                MetaKey.SHA256, sha256, MetaKey.COLLECTED_AT, Instant.now().toString(), MetaKey.OWNER_ID, DocRegistry.SHARED));
        Semaphore gate = req.parallelGate() != null ? req.parallelGate() : new Semaphore(props.indexingSafe().maxConcurrentLlmCalls());
        return service.carry(new CarryOver.Request(docId, req.filename(), req.version(), name, tags, meta, stage, imageId, images, rawMd, req.addImageDescriptions(),
                req.addHeadingNumbers(), req.skipLlmCorrection(), staleDocId, req.previous(), gate, req.onProgress())).orElse(null);
    }

    private interface Publish {
        void run() throws IOException;
    }

    /**
     * 문서를 통째로 바꿀 청크들.
     *
     * @param kept    옛 청크의 id 를 그대로 쓰는 청크
     * @param changed 그 가운데 내용이 바뀐 것
     * @param from    다른 버전의 이 문서에서 이어받았으면 그 문서 — 둘을 같은 문서로 잇는다. 아니면 {@code null}
     */
    private record Generation(List<Document> chunks, List<float[]> vectors, Set<String> kept, Set<String> changed, String name, List<String> tags, Integer overlap,
                              String from) {}

    /**
     * 만들어 둔 청크로 문서를 바꾼다. 같은 버전의 문서를 바꾸는 저장은 같은 id 의 청크를 덮으므로, 벡터 · FTS · 레지스트리를 한 트랜잭션으로 바꾸거나 하나도 바꾸지
     * 않는다. 벡터가 그 트랜잭션에 들지 않는 저장소(Chroma)에서는 새 id 로만 쓰므로 실패하면 새 청크만 걷는다.
     */
    private DocRegistry.DocRegistryEntry store(IndexRequest req, String docId, String sha256, String staleDocId, DocRegistry.DocRegistryEntry existing,
                                               Generation c, UploadPublication publication, Publish publish) throws IOException {
        List<String> ids = c.chunks().stream().map(Document::getId).toList();
        DocRegistry.DocRegistryEntry stale = staleDocId == null ? null : docRegistry.findByDocId(staleDocId, DocRegistry.SHARED).orElse(null);
        DocRegistry.DocRegistryEntry entry = new DocRegistry.DocRegistryEntry(sha256, req.version(), Instant.now().toString(), ids.size(), ids, List.of(),
                c.overlap(), c.name());
        List<String> gone = new ArrayList<>(existing == null ? List.of() : existing.springDocIds());
        if (stale != null) gone.addAll(stale.springDocIds());
        gone.removeAll(new java.util.HashSet<>(ids));
        keepHistory(docId, staleDocId);
        if (publication != null) publication.beginCommit();
        Runnable work = () -> {
            write(req.version(), docId, entry, c.tags(), c.chunks(), c.vectors(), c.kept(), c.changed());
            if (staleDocId != null) docRegistry.carryLabels(staleDocId, docId);
            else if (c.from() != null) linkTo(c.from(), docId, req.version());
            if (stale != null) {
                docRegistry.replaceReferences(staleDocId, docId);
                docRegistry.remove(staleDocId, DocRegistry.SHARED);
            }
            try {
                publish.run();
                if (publication != null) publication.publishSource();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            // 옛 청크는 맨 뒤에 지운다 — 되돌아가지 않는 저장소에서 앞 단계가 실패해도 옛 문서가 남아 있게
            if (!gone.isEmpty()) deleteChunkGeneration(req.version(), gone);
        };
        try {
            if (transactions == null) work.run();
            else transactions.executeWithoutResult(s -> work.run());
        } catch (RuntimeException e) {
            if (!vectorStore.transactional()) cleanupFailedGeneration(req.version(), ids, e);
            throw e;
        }
        if (stale != null) deleteDocFiles(staleDocId, stale);
        return entry;
    }

    /**
     * 만들어 둔 벡터로 문서의 청크를 쓴다 — 벡터 · FTS · 레지스트리와, 그 청크를 출처로 가진 과거 답변의 상태까지. 없어진 청크는 부르는 쪽이 맨 뒤에 지운다.
     *
     * @param kept    옛 청크의 id 를 그대로 쓰는 청크 — 옛 것을 덮는다
     * @param changed 그 가운데 내용이 바뀐 것. 이것만 "수정됨"이고, 번호 · 그림 경로 · 청크의 경계만 바뀐 것은 옛 답변의 근거로 그대로 유효하다
     */
    private void write(String version, String docId, DocRegistry.DocRegistryEntry entry, List<String> tags, List<Document> chunks, List<float[]> vectors,
                       Set<String> kept, Set<String> changed) {
        Map<String, String> hashes = new HashMap<>();
        if (questionReuseService != null) kept.forEach(id -> hashes.put(id, questionReuseService.currentChunkHash(id)));
        vectorStore.write(version, chunks, vectors);
        keywordRepo.deleteBySpringDocIds(List.copyOf(kept));
        keywordRepo.indexChunks(chunks);
        register(docId, entry, tags);
        hashes.forEach((id, was) -> {
            if (changed.contains(id)) questionReuseService.invalidateChunkIfHashChanged(id, was);
            else questionReuseService.carryChunkHash(id, was, questionReuseService.currentChunkHash(id));
        });
    }

    /** @param changed 이어받은 id 가운데 옛 글이 다 남아 있지는 않은 것 */
    private record Continued(List<Document> chunks, Set<String> kept, Set<String> changed) {}

    /**
     * 다시 나눈 청크에 옛 청크의 id 를 잇는다({@link ChunkMatch}) — 과거 답변의 출처 · 신고 · 수정안이 id 로 청크를 가리킨다.
     *
     * @param imageKey 새 파일로 바꾸는 것이면 그림의 내용을 나타내는 값, 같은 변환 MD 에서 다시 만드는 것이면 {@code null}(그림의 경로가 그대로다)
     */
    private Continued continued(String version, List<String> oldIds, List<Document> chunks, java.util.function.UnaryOperator<String> imageKey) {
        Map<String, String> texts = new HashMap<>();
        vectorStore.findByIds(DocRegistry.SHARED, version, oldIds).forEach(d -> texts.put(d.getId(), d.getText()));
        List<String> ids = oldIds.stream().filter(texts::containsKey).toList();
        List<String> was = ids.stream().map(texts::get).toList(), now = chunks.stream().map(Document::getText).toList();
        ChunkMatch.Result match = imageKey == null ? ChunkMatch.pair(was, now) : ChunkMatch.pair(was, now, imageKey);
        List<Document> out = new ArrayList<>(chunks.size());
        Set<String> kept = new LinkedHashSet<>();
        Set<String> changed = new LinkedHashSet<>();
        for (int i = 0; i < chunks.size(); i++) {
            Document d = chunks.get(i);
            if (match.from()[i] < 0) {
                out.add(d);
                continue;
            }
            String id = ids.get(match.from()[i]);
            out.add(new Document(id, d.getText(), d.getMetadata()));
            kept.add(id);
            if (!match.whole()[i]) changed.add(id);
        }
        return new Continued(List.copyOf(out), kept, changed);
    }

    /** 그림 경로 → 내용을 나타내는 값. 새 문서의 그림은 아직 작업 폴더에 있다. 읽지 못하면 파일 이름으로 견준다. */
    private java.util.function.UnaryOperator<String> imageKey(String imageId, Path staged) {
        Map<String, String> known = new HashMap<>();
        return path -> known.computeIfAbsent(path, p -> {
            ImageRef ref = ImageRef.parse(p).orElse(null);
            if (ref == null) return p;
            try {
                Path file = staged.resolve(ref.file());
                byte[] bytes = ref.dir().equals(imageId) && Files.isRegularFile(file) ? Files.readAllBytes(file) : imageStorage().read(ref).orElse(null);
                if (bytes != null) return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
            } catch (IOException | NoSuchAlgorithmException e) {
                log.debug("[INDEX] 그림을 읽지 못해 이름으로 견줍니다: {} — {}", p, e.toString());
            }
            return ref.file();
        });
    }

    /** 앱의 SQLite 트랜잭션 — 세터 주입(없으면, 단위 테스트, 트랜잭션 없이 쓴다). */
    private TransactionTemplate transactions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVectorJdbc(@org.springframework.beans.factory.annotation.Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc) {
        if (jdbc.getDataSource() == null) return;
        transactions = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    private void register(String docId, DocRegistry.DocRegistryEntry entry, List<String> tags) {
        docRegistry.put(docId, DocRegistry.SHARED, entry);
        docRegistry.markSearchName(docId, entry.displayName());
        // put() 의 UPSERT 는 tags 를 건드리지 않는다(재인덱싱이 태그를 보존하는 이유). 그래서 이 문서의 태그는 여기서 명시적으로 기록해야 한다 —
        // 빼먹으면 새 문서의 tags 가 NULL 로 남아 DocTagsBackfill 이 "옛 행"으로 오인한다.
        docRegistry.updateTags(docId, DocRegistry.SHARED, com.example.ragagent.model.TagUtils.toMetaValue(tags));
    }

    /** 이어받은 문서와 같은 문서의 다른 버전으로 잇는다 — 이 버전에 이미 이어진 문서가 있으면 그대로 둔다. */
    private void linkTo(String from, String docId, String version) {
        if (docRegistry.findByDocId(from, DocRegistry.SHARED).filter(e -> !version.equals(e.version())).isEmpty()) return;
        Map<String, String> families = docRegistry.families();
        String family = families.get(from);
        boolean taken = families.containsKey(docId) || family != null && docRegistry.entries(DocRegistry.SHARED).stream()
                .anyMatch(e -> version.equals(e.getValue().version()) && family.equals(families.get(e.getKey())));
        if (!taken) docRegistry.link(family != null ? family : java.util.UUID.randomUUID().toString(), from, docId, null);
    }

    private static String carriedMessage(CarryOver.Report r) {
        StringBuilder sb = new StringBuilder(r.name()).append(" (").append(r.version()).append(") 에서 이어받음 · 청크 ")
                .append(r.same() + r.numbered()).append("개 그대로 · ").append(r.remade()).append("개 새로 만듦");
        if (r.removed() > 0) sb.append(" · ").append(r.removed()).append("개 없어짐");
        List<CarryOver.Section> lost = new ArrayList<>(r.edited());
        lost.addAll(r.dropped());
        if (!lost.isEmpty()) sb.append(" · 앱에서 고쳤던 절 ").append(lost.size()).append("개는 새 원본을 따랐습니다: ").append(names(lost));
        if (!r.unsure().isEmpty()) sb.append(" · 원본이 바뀐 절 가운데 ").append(r.unsure().size()).append("개는 앱에서 고쳤는지 알 수 없어 확인이 필요합니다: ").append(names(r.unsure()));
        return sb.toString();
    }

    private static String names(List<CarryOver.Section> sections) {
        return sections.stream().limit(5).map(CarryOver.Section::heading).collect(java.util.stream.Collectors.joining(", ")) + (sections.size() > 5 ? " …" : "");
    }

    /**
     * Re-indexes from the document's saved Markdown file — every format that produces one (DOCX,
     * TXT, MD, PPTX and non-scanned PDF; a scanned PDF has none and is rejected). Keeps the MD
     * files on disk.
     */
    public void reindexFromMd(String docId) throws IOException {
        reindexFromMd(docId, event -> {});
    }

    /**
     * Read-only pre-flight for {@link #reindexFromMd}: reports code-fence defects in the saved MD
     * ({@link MarkdownCorrectionService#findFenceProblems}) so the operator can decide to proceed or
     * stop before any work starts. Nothing is modified and no LLM/embedding call is made.
     *
     * <p>Needed because this path never re-runs {@code correct()}'s repairing passes
     * ({@code fixClosingFences}/{@code normalizeCodeBlocks} — see {@link #postProcessIfNeeded}), so a
     * broken fence in a hand-edited MD is carried straight into the new chunks instead of being
     * healed. Returns an empty list when the document has no MD file at all or it cannot be read —
     * those are not fence problems, and {@link #reindexFromMd} reports them properly on its own.
     */
    public List<MarkdownCorrectionService.FenceProblem> checkFenceHealth(String docId) {
        Path mdPath = resolveMdPath(docId);
        if (mdPath == null) return List.of();
        try {
            return MarkdownCorrectionService.findFenceProblems(Files.readString(mdPath));
        } catch (IOException e) {
            log.warn("[REINDEX] 펜스 사전 점검용 MD 읽기 실패: docId={}, {}", docId, e.getMessage());
            return List.of();
        }
    }

    /**
     * Read-only pre-flight for a {@code .md} upload that skips the LLM correction pass
     * ({@link IndexRequest#skipLlmCorrection()}) — the upload-time twin of {@link #checkFenceHealth(String)}.
     * Reports the fence defects in the file at {@code mdFile} so the operator can fix the source or
     * proceed before anything is persisted; a file that cannot be read yields an empty list (that is
     * an upload error, not a fence problem). Nothing is modified and no LLM call is made.
     */
    public List<MarkdownCorrectionService.FenceProblem> checkFenceHealth(Path mdFile) {
        try {
            return MarkdownCorrectionService.findFenceProblems(TextFiles.read(mdFile));
        } catch (IOException | UnsupportedFileTypeException e) {
            log.warn("[INDEX] 펜스 사전 점검용 MD 읽기 실패: {}, {}", mdFile.getFileName(), e.getMessage());
            return List.of();
        }
    }

    /** Fence defects are only logged, never repaired, on the two paths that take a hand-authored MD
     *  as-is (re-index, and a {@code .md} upload with the LLM pass skipped) — the operator already
     *  saw them in the pre-flight and chose to proceed; this line is the record of what they
     *  proceeded with. */
    private static void warnFenceProblems(String tag, String filename,
                                          List<MarkdownCorrectionService.FenceProblem> fenceProblems) {
        if (fenceProblems.isEmpty()) return;
        log.warn("{} {} — 코드 펜스 문제 {}건을 안고 진행합니다: {}", tag, filename, fenceProblems.size(),
                String.join(", ", fenceProblems.stream()
                        .map(p -> p.line() + "행(" + p.kind() + ")").toList()));
    }

    /** The MD file {@link #reindexFromMd} would read — corrected one first, raw fallback — or
     *  {@code null} when neither exists (scanned PDF/image documents never produce one). */
    /**
     * 문서 단위 쓰기 잠금 — 세터로 받는다(이 클래스의 생성자는 여럿이라 더하지 않았다). 빈이 없는 자리(단위 테스트)는 이 인스턴스만의 잠금이다.
     */
    private DocumentWriteLocks writeLocks = new DocumentWriteLocks();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImageStorage(ImageStorage imageStorage) {
        this.imageStorage = imageStorage;
    }

    /** 그림 저장소 — 세터로 받는다(생성자가 여럿). 받지 못한 인스턴스(단위 테스트)는 디스크만 쓰는 예전 동작이다. */
    private ImageStorage imageStorage;

    private ImageStorage imageStorage() {
        if (imageStorage == null) imageStorage = ImageStorage.localOnly(props);
        return imageStorage;
    }

    /** 마커 경로가 가리키는 그림이 있는가 — 링크 모양(디스크/DB)대로 본다. 그 모양이 아닌 옛 경로는 예전처럼 data 폴더 기준 파일로. */
    private boolean imageExists(String path) {
        if (ImageRef.parse(path).isPresent()) return imageStorage().exists(path);
        return Files.exists(dataDir.resolve(path));
    }

    private static boolean hasStagedImages(Path imagesDir) {
        if (!Files.isDirectory(imagesDir)) return false;
        try (Stream<Path> s = Files.list(imagesDir)) {
            return s.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    /** 원본 섹션들의 본문 마커와 {@code image_paths} 에서 이 문서({@code imageId})의 그림 링크만 {@code target} 쪽으로. */
    static List<Document> relocateImageRefs(List<Document> docs, String imageId, ImageLocation target) {
        List<Document> out = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            String text = doc.getText();
            String newText = ImageRef.relocateMarkers(text, imageId, target);
            Object paths = doc.getMetadata().get(MetaKey.IMAGE_PATHS);
            String newPaths = paths == null ? null : ImageRef.relocatePathList(paths.toString(), imageId, target);
            if (java.util.Objects.equals(text, newText) && java.util.Objects.equals(paths == null ? null : paths.toString(), newPaths)) {
                out.add(doc);
                continue;
            }
            Map<String, Object> meta = new HashMap<>(doc.getMetadata());
            if (newPaths != null) meta.put(MetaKey.IMAGE_PATHS, newPaths);
            out.add(new Document(doc.getId(), newText == null ? "" : newText, meta));
        }
        return out;
    }

    private static void relocateImageRefsInFile(Path md, String imageId, ImageLocation target) throws IOException {
        if (!Files.exists(md)) return;
        String text = Files.readString(md);
        String moved = ImageRef.relocateMarkers(text, imageId, target);
        if (!moved.equals(text)) Files.writeString(md, moved);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWriteLocks(DocumentWriteLocks writeLocks) {
        this.writeLocks = writeLocks;
    }

    private Path resolveMdPath(String docId) {
        Path corrected = dataDir.resolve("converted").resolve(docId + "_corrected.md");
        if (Files.exists(corrected)) return corrected;
        Path raw = dataDir.resolve("converted").resolve(docId + ".md");
        return Files.exists(raw) ? raw : null;
    }

    /** Same as {@link #reindexFromMd(String)}, reporting per-stage progress via {@code onProgress}. */
    public void reindexFromMd(String docId, Consumer<IndexingProgressEvent> onProgress) throws IOException {
        // 같은 문서의 유지보수 수정안 적용과 겹치지 않는다 — 재인덱싱은 변환 MD 를 읽어 청크를 모두 다시 쓴다. 기다리지 않고 거절한다.
        try (DocumentWriteLocks.Lease lease = writeLocks.tryAcquire(docId)) {
            if (lease == null) {
                throw new IllegalStateException("이 문서에 수정안 적용 같은 다른 쓰기 작업이 진행 중이라 지금은 재인덱싱할 수 없습니다. 끝난 뒤 다시 시도해 주세요: " + docId);
            }
            reindexFromMdLocked(docId, onProgress);
        }
    }

    private void reindexFromMdLocked(String docId, Consumer<IndexingProgressEvent> onProgress) throws IOException {
        DocRegistry.DocRegistryEntry existing = docRegistry.findByDocId(docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));

        String version  = existing.version();
        String filename = DocRegistry.filenameFromDocId(docId);
        String sha256   = existing.sha256();
        String docType  = inferDocType(filename);

        Path mdPath = resolveMdPath(docId);
        if (mdPath == null) {
            throw new IllegalStateException(
                    "MD 파일이 없습니다 (스캔 PDF처럼 MD로 변환되지 않은 문서는 재인덱싱할 수 없습니다): " + docId);
        }

        log.info("[REINDEX] 시작: docId={}, src={}", docId, mdPath.getFileName());
        long t0 = System.currentTimeMillis();

        // Old chunks are captured but NOT touched yet, so a failure below (embedding/LLM call) leaves the
        // existing document intact instead of wiping it.
        List<String> oldSpringDocIds = existing.springDocIds();

        onProgress.accept(IndexingProgressEvent.of("loading", 0, 0, filename, "MD 파일 로드 중..."));
        String md = Files.readString(mdPath);
        // Fence defects are only reported, never repaired here — this path deliberately does not
        // re-run the rewriting passes (see postProcessIfNeeded). The operator has already been asked
        // to proceed or stop by the pre-flight check (checkFenceHealth); this log is the record of
        // what they proceeded with.
        warnFenceProblems("[REINDEX]", filename, MarkdownCorrectionService.findFenceProblems(md));
        md = removeMissingImageMarkers(md, mdPath, filename);
        md = reapplyHeadingNumbersIfNeeded(md, mdPath, filename);
        md = postProcessIfNeeded(md, mdPath, filename);
        // skipChapterNumbers: re-derived from the original filename extension (see the live-indexing
        // PPTX/PDF branches above) — neither format carries real chapter structure (PPTX headings are
        // slide title/subtitle labels; a plain PDF has none), so MetaKey.CHAPTER_NO stays "0". A ".pdf" reaching this point is always non-scanned — scanned
        // PDFs never produce an MD file, so they fail the "MD 파일이 없습니다" check above instead.
        String lowerFilename = filename.toLowerCase();
        boolean skipChapterNumbers = lowerFilename.endsWith(".pptx") || lowerFilename.endsWith(".pdf");
        List<Document> rawDocs = loaderService.loadFromMarkdown(md, skipChapterNumbers);
        // Captured for the registry entry below — re-reading the hot setting later could record an
        // overlap these chunks were not actually cut with (see index()).
        int usedOverlap = props.chunkOverlapSafe();
        // ↺ 재인덱싱은 전략 전환의 공식 경로다 — /settings에서 app.chunk-split-granular를 바꾼 뒤
        // 이 버튼을 누르면 해당 문서만 반대 전략으로 다시 잘린다(다른 문서는 그대로).
        boolean granular = props.chunkSplitGranularSafe();
        List<Document> chunks  = chunkSplitter.splitDocuments(
            rawDocs, filename, props.chunkSizeSafe(), usedOverlap, props.minChunkSizeSafe(),
            props.embeddingSafe().maxChunkChars(), granular);
        log.debug("[REINDEX] 청크 분할: {}섹션 → {}청크 (granular={})", rawDocs.size(), chunks.size(), granular);
        onProgress.accept(IndexingProgressEvent.of("chunking", 0, chunks.size(), filename,
                chunks.size() + "개 청크로 분할 완료"));
        // Keep tags across re-index (same docId): read from doc_registry.tags (the authoritative source).
        List<String> preservedTags = restoreTags(docId);
        List<Document> tagged  = tagMetadata(chunks, docId, filename, existing.displayName(), version, docType, sha256, DocRegistry.SHARED, preservedTags);

        log.debug("[REINDEX] 키워드 추출 시작: {}개 청크", tagged.size());
        Semaphore gate = new Semaphore(props.indexingSafe().maxConcurrentLlmCalls());
        List<Document> enriched = keywordExtractor.enrichParallel(tagged, gate, filename, onProgress);
        enriched = enriched.stream().map(SearchTextBuilder::precompute).toList(); // §10.8.5

        log.debug("[REINDEX] 벡터 스토어 저장 중: {}개 청크", enriched.size());
        keepHistory(docId, null);
        BiConsumer<Integer, Integer> storing = (done, total) -> onProgress.accept(IndexingProgressEvent.of("storing", done, total, filename,
                done + "/" + total + " 벡터 저장 완료"));
        if (transactions != null && vectorStore.transactional()) {
            // 옛 청크를 같은 id 로 덮으므로 임베딩을 전부 끝낸 뒤 한 트랜잭션으로 바꾼다 — 전부 바뀌거나 하나도 바뀌지 않는다
            Continued c = continued(version, oldSpringDocIds, enriched, null);
            List<float[]> vectors = vectorStore.embed(c.chunks(), storing);
            List<String> ids = c.chunks().stream().map(Document::getId).toList();
            List<String> gone = oldSpringDocIds.stream().filter(id -> !c.kept().contains(id)).toList();
            transactions.executeWithoutResult(s -> {
                write(version, docId, new DocRegistry.DocRegistryEntry(sha256, version, Instant.now().toString(), ids.size(), ids, List.of(), usedOverlap,
                        existing.displayName()), preservedTags, c.chunks(), vectors, c.kept(), c.changed());
                deleteChunkGeneration(version, gone);
            });
            log.info("[REINDEX] 완료: {} → {}개 청크(이어짐 {} · 그중 내용이 바뀜 {} · 없어짐 {}), {}ms", filename, ids.size(), c.kept().size(), c.changed().size(),
                    gone.size(), System.currentTimeMillis() - t0);
            return;
        }

        // 벡터가 앱의 트랜잭션에 들지 않는 저장소(Chroma) — 새 id 로 다 쓴 뒤에 옛 것을 지운다. 같은 id 로 덮으면 도중에 실패했을 때 되돌릴 수 없다.
        List<String> springIds = enriched.stream().map(Document::getId).toList();
        try {
            vectorStore.add(DocRegistry.SHARED, version, enriched, storing);
            keywordRepo.indexChunks(enriched);   // populate FTS keyword index
        } catch (RuntimeException e) {
            // 묶음으로 저장하므로 앞 묶음은 이미 들어가 있다. 레지스트리가 모르는 청크라 여기서 지우지 않으면 다음 재인덱싱도 지우지 못한다.
            cleanupFailedGeneration(version, springIds, e);
            throw e;
        }

        // Only now remove the old chunks — by their captured spring_doc_ids, not by doc_id (both
        // old and new rows share the same doc_id string; a doc_id-based delete would also wipe
        // the rows just inserted above).
        deleteChunkGeneration(version, oldSpringDocIds);

        register(docId, new DocRegistry.DocRegistryEntry(
                sha256, version, Instant.now().toString(), tagged.size(), springIds, List.of(),
                usedOverlap, existing.displayName()), preservedTags);

        log.info("[REINDEX] 완료: {} → {}개 청크, {}ms", filename, tagged.size(), System.currentTimeMillis() - t0);
    }

    /**
     * Synchronises the documents directory with the vector store.
     */
    public SyncResult syncDirectory(String userId, String version, Path documentsDir,
                                    Consumer<IndexingProgressEvent> onProgress) throws IOException {
        log.info("[SYNC] 디렉터리 동기화 시작 (version={})", version);
        long t0 = System.currentTimeMillis();

        // 1단계: 디스크 파일 수집 + 인덱싱 대상 탐지
        Map<String, Path> filesOnDisk = new HashMap<>();
        if (Files.exists(documentsDir)) {
            try (Stream<Path> stream = Files.list(documentsDir)) {
                // NFC normalization: macOS HFS+/APFS returns NFD filenames
                stream.filter(Files::isRegularFile)
                      .filter(p -> isSupportedExtension(p.getFileName().toString()))
                      .forEach(p -> filesOnDisk.put(
                              Normalizer.normalize(p.getFileName().toString(), Normalizer.Form.NFC), p));
            }
        }

        // §10.8.4 — sha256 carried through to step 2 so index() doesn't re-hash the same file.
        record FileEntry(Path path, String staleDocId, String sha256) {}
        Map<String, FileEntry> filesToIndex = new HashMap<>();

        for (Map.Entry<String, Path> e : filesOnDisk.entrySet()) {
            String filename = e.getKey();
            Path   filePath = e.getValue();
            String sha256   = computeSha256(filePath);
            String docId    = documentId(filename, sha256, version);

            if (docRegistry.findByDocId(docId, DocRegistry.SHARED)
                    .filter(row -> row.version().equals(version) && row.sha256().equals(sha256) && row.chunks() > 0)
                    .isPresent()) continue;

            String stale = docRegistry.findStaleDocId(filename, docId, version, DocRegistry.SHARED).orElse(null);
            filesToIndex.put(filename, new FileEntry(filePath, stale, sha256));
        }
        log.info("[SYNC] 1단계 완료: 전체 {}개, 인덱싱 필요 {}개, 스킵 {}개",
                filesOnDisk.size(), filesToIndex.size(), filesOnDisk.size() - filesToIndex.size());
        filesToIndex.forEach((name, fe) ->
                log.debug("[SYNC]   대상: {} (stale={})", name, fe.staleDocId()));

        int totalFiles = filesToIndex.size();
        onProgress.accept(IndexingProgressEvent.of("sync_start", 0, totalFiles, "sync",
                "파일 " + totalFiles + "개 인덱싱 예정"));

        // 2단계: 파일별 병렬 인덱싱
        int fileConcurrency = props.indexingSafe().maxConcurrentFiles();
        Semaphore llmGate   = new Semaphore(props.indexingSafe().maxConcurrentLlmCalls());
        List<String> indexed = new CopyOnWriteArrayList<>();
        List<String> updated = new CopyOnWriteArrayList<>();
        AtomicInteger doneFiles = new AtomicInteger(0);

        try (ExecutorService filePool = Executors.newFixedThreadPool(
                fileConcurrency, Thread.ofVirtual().factory())) {
            // 파일별 작업이 동기화를 시작한 요청의 traceId 를 잇는다 — 그 아래 청킹·키워드 추출의
            // 중첩 실행기도 각자 같은 식으로 감싸, 한 문서의 인덱싱 줄이 전부 한 id 로 묶인다.
            Executor fileExec = MdcPropagation.propagating(filePool);
            List<CompletableFuture<Void>> futures = filesToIndex.entrySet().stream()
                .map(e -> CompletableFuture.runAsync(() -> {
                    boolean failed = false;
                    String errorMsg = null;
                    try {
                        index(IndexRequest.parallel(e.getValue().path(), version,
                                DocRegistry.SHARED, llmGate, e.getValue().staleDocId(), e.getValue().sha256()));
                        (e.getValue().staleDocId() != null ? updated : indexed).add(e.getKey());
                    } catch (Exception ex) {
                        log.error("[SYNC] 병렬 인덱싱 실패: {}", e.getKey(), ex);
                        failed = true;
                        errorMsg = isConnectionError(ex)
                                ? "임베딩/LLM 서버 연결 실패"
                                : (ex.getMessage() != null ? ex.getMessage() : "인덱싱 오류");
                    }
                    int k = doneFiles.incrementAndGet();
                    if (failed) {
                        onProgress.accept(IndexingProgressEvent.syncFileError(k, totalFiles, e.getKey(), errorMsg));
                    } else {
                        onProgress.accept(IndexingProgressEvent.of("sync_file_done", k, totalFiles,
                                e.getKey(), k + "/" + totalFiles + " 완료"));
                    }
                }, fileExec))
                .toList();
            // .get() (not .join()) so a cancel-driven interrupt of this coordinating thread
            // actually unblocks the wait instead of parking through it (§6.16.1).
            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get();
            } catch (InterruptedException e) {
                log.warn("[SYNC] cancelled by user — interrupting in-flight file(s), {}/{} completed",
                        doneFiles.get(), totalFiles);
                filePool.shutdownNow();
                try {
                    filePool.awaitTermination(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                // Whatever finished before the cancel is already durable (each index() wrote its
                // own registry row); step 3 (deletion detection) is skipped — it can run on the
                // next normal sync.
                docRegistry.save();
                throw new IndexingCancelledException(
                        "sync cancelled: " + doneFiles.get() + "/" + totalFiles + " files processed");
            } catch (ExecutionException e) {
                throw new RuntimeException(e.getCause());
            }
        }

        // 3단계: 삭제된 파일 감지
        List<String> deleted = new ArrayList<>();
        for (String docId : new HashSet<>(docRegistry.docIds(DocRegistry.SHARED))) {
            DocRegistry.DocRegistryEntry entry = docRegistry.findByDocId(docId, DocRegistry.SHARED).orElse(null);
            if (entry == null || !version.equals(entry.version())) continue;
            String filename = DocRegistry.filenameFromDocId(docId);
            if (!filesOnDisk.containsKey(filename)
                    && !Files.isRegularFile(documentsDir.resolve(filename))
                    && !hasLegacySource(docId, entry, filename)) {
                log.debug("[SYNC] 삭제 감지: {}", filename);
                deleteArtifacts(DocRegistry.SHARED, docId, version);
                deleted.add(filename);
            }
        }

        docRegistry.save();
        log.info("[SYNC] 동기화 완료: 신규={}, 갱신={}, 삭제={}, 총 {}ms",
                indexed.size(), updated.size(), deleted.size(), System.currentTimeMillis() - t0);
        return new SyncResult(List.copyOf(indexed), List.copyOf(updated), deleted);
    }

    /**
     * Deletes vector chunks, image/MD files, and removes the entry from {@link DocRegistry}.
     */
    public void deleteArtifacts(String userId, String docId, String version) {
        DocumentHistory h = history.get();
        if (h != null) h.forget(docId);     // 새 문서가 대신한 것이면 이력은 이미 그 문서로 옮겨 갔다
        deleteExistingVectorsOnly(userId, docId, version);
        deleteDocFiles(userId, docId);
        docRegistry.remove(docId, userId);
    }

    // ── Private helpers ────────────────────────────────────────────────────

    private boolean hasLegacySource(String docId, DocRegistry.DocRegistryEntry entry, String filename) {
        return !DocumentVersion.usesRootFolder(entry.version()) && isLegacyDocumentId(docId, entry.sha256())
                && Files.isRegularFile(dataDir.resolve("documents").resolve(filename));
    }

    public static boolean isLegacyDocumentId(String docId, String sha256) {
        return sha256.length() >= 8 && docId.equals(DocRegistry.filenameFromDocId(docId) + "_" + sha256.substring(0, 8));
    }

    /** 이 버전의 원본이 놓이는 폴더 — 기본 버전은 {@code documents} 바로 아래다. */
    public static Path sourceFolder(Path documents, String version) {
        return DocumentVersion.usesRootFolder(version) ? documents : documents.resolve("versions").resolve(versionKey(version));
    }

    public static String versionKey(String version) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(version.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 이 파일의 문서 id. <b>같은 버전에 같은 파일이 이미 있으면 그 문서의 id</b> 다(DOCUMENT_VERSION_DESIGN §4.4) — id 는 만들 때의 버전을 담고
     * 있어, 다른 버전으로 옮긴 문서를 이름만으로 다시 계산하면 동기화가 새 문서로 알고 전부 다시 색인한다.
     *
     * <p>없으면 새로 만든다. 옮겨 간 문서가 이 버전에서 만들 id 를 이미 쓰고 있을 수 있어(9.0 에서 10.0 으로 옮긴 뒤 같은 파일을 9.0 에 다시
     * 올린다), 다른 문서가 쓰는 id 는 건너뛴다 — 그대로 쓰면 그 문서의 행을 덮는다.
     */
    private String documentId(String filename, String sha256, String version) {
        java.util.Optional<String> here = docRegistry.findDocIdOfFile(filename, sha256, version);
        if (here.isPresent()) return here.get();
        String content = sha256.substring(0, 8);
        if (DocumentVersion.usesRootFolder(version) && isFree(filename + "_" + content)) return filename + "_" + content;
        return versionedId(filename, sha256, version, this::isFree);
    }

    /** 기본 폴더({@code latest})가 아닌 버전에서 새로 만드는 문서 id — 다른 문서가 쓰는 id 는 건너뛴다. */
    public static String versionedId(String filename, String sha256, String version, java.util.function.Predicate<String> free) {
        for (int n = 0; ; n++) {
            String key = versionKey(n == 0 ? version : version + "\n" + n).substring(0, 16);
            String id = filename + "_" + key + "-" + sha256.substring(0, 8);
            if (free.test(id)) return id;
        }
    }

    private boolean isFree(String docId) {
        return docRegistry.findByDocId(docId, DocRegistry.SHARED).isEmpty();
    }

    /** 동기화가 문서로 보는 파일인가. */
    public static boolean isSupportedExtension(String filename) {
        if (filename == null) return false;
        String lower = filename.toLowerCase();
        return List.of(".pdf", ".pptx", ".docx", ".txt", ".md").stream().anyMatch(lower::endsWith);
    }

    private List<Document> tagMetadata(List<Document> chunks, String docId, String filename, String displayName,
                                        String version, String docType, String sha256, String ownerId,
                                        List<String> tags) {
        // comma-joined storage form (matches the image_paths convention; backend-neutral).
        String tagsMeta = com.example.ragagent.model.TagUtils.toMetaValue(tags);
        List<Document> tagged = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Document chunk = chunks.get(i);
            Map<String, Object> meta = new HashMap<>(chunk.getMetadata());
            meta.put(MetaKey.DOC_ID,       docId);
            meta.put(MetaKey.FILENAME,     filename);
            if (displayName != null && !displayName.isBlank()) meta.put(MetaKey.DOC_NAME, displayName);
            meta.put(MetaKey.VERSION,      version);
            meta.put(MetaKey.DOC_TYPE,     docType);
            meta.put(MetaKey.SHA256,       sha256);
            meta.put(MetaKey.COLLECTED_AT, Instant.now().toString());
            meta.putIfAbsent(MetaKey.SOURCE_TYPE,   "file");
            meta.putIfAbsent(MetaKey.PAGE_OR_SLIDE, i + 1);
            meta.put(MetaKey.CHUNK_INDEX,  i);   // stable per-chunk key (separate from page)
            meta.put(MetaKey.OWNER_ID,     ownerId);
            meta.putIfAbsent(MetaKey.VISIBILITY, "private");
            if (!tagsMeta.isEmpty()) meta.put(MetaKey.TAGS, tagsMeta);
            tagged.add(new Document(chunk.getText(), meta));
        }
        return tagged;
    }

    /**
     * Reports Vision image-description progress ("이미지 분석 중 (N/M)") for the given request —
     * fires while {@code correctionService.correct()}'s image-description pre-pass runs, which
     * otherwise leaves the last pre-correction "loading" message (e.g. "PPTX → Markdown 변환 중...")
     * stuck on screen for the whole Vision phase.
     */
    private BiConsumer<Integer, Integer> imageDescribeProgress(IndexRequest req) {
        return (done, total) -> req.onProgress().accept(
                IndexingProgressEvent.of("describing_images", done, total, req.filename(),
                        "이미지 분석 중 (" + done + "/" + total + ")"));
    }

    /**
     * Recovers a document's search-scope tags from {@code doc_registry} so operator re-index /
     * directory-sync paths — which carry no tag input — do not silently drop tags set at original
     * upload. Returns an empty list when the document has no recorded tags.
     */
    private List<String> restoreTags(String priorDocId) {
        if (priorDocId == null) return List.of();
        return docRegistry.tagsByDocIds(List.of(priorDocId)).getOrDefault(priorDocId, List.of());
    }

    /**
     * Strips {@code [이미지: path]}/{@code [이미지(변환불가): path]} markers whose referenced file
     * no longer exists under {@code data/images/} (manually cleaned up, moved, or lost since the MD
     * was written) before re-indexing from it — otherwise the stale reference is carried forward
     * into the new chunks' {@code image_paths} metadata, pointing at a file that 404s. Persists the
     * cleaned content back to {@code mdPath} so the fix survives (self-healing on next re-index
     * too); a failed write is logged and swallowed since the cleaned string is still used in-memory
     * for the current pass regardless. No-op (returns {@code md} unchanged) when every referenced
     * file exists.
     */
    private String removeMissingImageMarkers(String md, Path mdPath, String filename) {
        Matcher m = IMAGE_MARKER.matcher(md);
        List<String> missing = new ArrayList<>();
        StringBuilder cleaned = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String path = m.group(1).strip();
            if (!imageExists(path)) {
                cleaned.append(md, last, m.start());
                last = m.end();
                missing.add(path);
            }
        }
        if (missing.isEmpty()) return md;
        cleaned.append(md, last, md.length());
        String result = cleaned.toString();
        log.warn("[REINDEX] {} — 존재하지 않는 이미지 참조 {}개 제거: {}", filename, missing.size(), missing);
        try {
            Files.writeString(mdPath, result);
        } catch (IOException e) {
            log.warn("[REINDEX] {} — 정리된 MD 저장 실패(이번 인덱싱은 계속 진행): {}", filename, e.getMessage());
        }
        return result;
    }

    /**
     * Re-checks and re-computes hierarchical heading numbers on re-index — the saved MD may have
     * been edited since the numbers were first assigned (e.g. a chunk edit split/merged a code
     * block, shifting which headings exist), leaving stale numbers behind.
     * {@link MarkdownCorrectionService#reapplyHeadingNumbers} is a no-op unless the document
     * already has a numbered heading, so a document that never had numbers stays that way. PPTX is
     * skipped outright — its headings never get numbered even at upload time (see the {@code
     * .pptx} branch in {@link #index}), so there's nothing to re-check.
     */
    private String reapplyHeadingNumbersIfNeeded(String md, Path mdPath, String filename) {
        if (filename.toLowerCase().endsWith(".pptx")) return md;

        String result = correctionService.reapplyHeadingNumbers(md);
        if (result.equals(md)) return md;

        log.debug("[REINDEX] {} — 소제목 번호 재계산", filename);
        try {
            Files.writeString(mdPath, result);
        } catch (IOException e) {
            log.warn("[REINDEX] {} — 소제목 번호 갱신 MD 저장 실패(이번 인덱싱은 계속 진행): {}", filename, e.getMessage());
        }
        return result;
    }

    /**
     * Re-applies {@link MarkdownCorrectionService#postProcess} (deterministic, no-LLM cleanup —
     * blank-line collapsing, leftover prompt-marker/content-less-dash removal, blank line guarantee
     * around fences/tables) on re-index. Unlike {@link #reapplyHeadingNumbersIfNeeded} this always
     * runs — it's format-agnostic and safe for every source type including PPTX. For PPTX specifically
     * it also re-applies the shape-group/image-anchor formatting fixes
     * ({@link MarkdownCorrectionService#applyPptxShapeFormatting}), same as at upload time. Deliberately
     * does NOT re-run {@code correctionService.correct()}'s other no-LLM passes ({@code
     * fixClosingFences}/{@code normalizeCodeBlocks}) here — those can rewrite code-block content (e.g.
     * dropping a deliberately-placed blank line) if the saved MD was hand-edited since upload, which is
     * a risk worth taking deliberately, not as a side effect of every re-index.
     */
    private String postProcessIfNeeded(String md, Path mdPath, String filename) {
        boolean isPptx = filename.toLowerCase().endsWith(".pptx");
        String result = correctionService.postProcess(md, isPptx);
        if (result.equals(md)) return md;

        log.debug("[REINDEX] {} — 마크다운 후처리(빈 줄/마커 정리) 적용", filename);
        try {
            Files.writeString(mdPath, result);
        } catch (IOException e) {
            log.warn("[REINDEX] {} — 후처리 MD 저장 실패(이번 인덱싱은 계속 진행): {}", filename, e.getMessage());
        }
        return result;
    }

    private void publishConverted(Path imagesDir, ImageLocation imageTarget, Path... markdownFiles) throws IOException {
        // Content-identical originals share one images key; ImageStorage.publish never overwrites another document's
        // images (disk: skip existing files, DB: insert-if-absent).
        imageStorage().publish(imagesDir, imagesDir.getFileName().toString(), imageTarget);
        for (Path file : markdownFiles) {
            if (!Files.exists(file)) continue;
            Path destination = Files.createDirectories(dataDir.resolve("converted"));
            Files.move(file, destination.resolve(file.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 저장하다 실패한 새 청크를 걷는다. 취소로 실패했으면(인터럽트) 그 표시가 정리까지 막지 않게 잠시 내려 둔다. */
    private void cleanupFailedGeneration(String version, List<String> ids, Exception failure) {
        boolean interrupted = Thread.interrupted();
        try {
            deleteFailedGeneration(version, ids, failure);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void deleteFailedGeneration(String version, List<String> ids, Exception failure) {
        try {
            vectorStore.deleteByDocIds(DocRegistry.SHARED, version, ids);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
        try {
            keywordRepo.deleteBySpringDocIds(ids);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    private void deleteChunkGeneration(String version, List<String> ids) {
        if (ids.isEmpty()) return;
        vectorStore.deleteByDocIds(DocRegistry.SHARED, version, ids);
        keywordRepo.deleteBySpringDocIds(ids);
        if (questionReuseService != null) questionReuseService.markChunksDeleted(ids);
    }

    private void deleteExistingVectorsOnly(String userId, String docId, String version) {
        docRegistry.findByDocId(docId, userId).ifPresent(e -> {
            if (!e.springDocIds().isEmpty()) {
                log.debug("[DELETE] docId={} → 벡터 청크 {}개 삭제", docId, e.springDocIds().size());
                vectorStore.deleteByDocIds(userId, version, e.springDocIds());
                if (questionReuseService != null) questionReuseService.markChunksDeleted(e.springDocIds());
            }
        });
        keywordRepo.deleteByDocId(docId);   // keep FTS index in sync
    }

    /**
     * Deletes the images directory (keyed by content-hash {@code imageId} — resolved from the
     * registry entry still present at this point in every caller) plus converted MD files (keyed
     * by {@code docId}, unaffected by the imageId change). Also attempts the legacy
     * {@code images/{docId}/} path for documents indexed before imageId existed, since those
     * images never moved. Before deleting the imageId directory, checks that no other doc_id
     * still shares that sha256 — content-identical documents share one images directory by
     * design, so deleting one must not orphan the other's image links.
     */
    private void deleteDocFiles(String userId, String docId) {
        deleteDocFiles(docId, docRegistry.findByDocId(docId, userId).orElse(null));
    }

    private void deleteDocFiles(String docId, DocRegistry.DocRegistryEntry entry) {
        if (entry != null) {
            String imageId = imageId(entry.sha256());
            DocumentHistory h = history.get();
            if (h != null && h.keepsImagesOf(entry.sha256())) {
                log.debug("[DELETE] imageId={} 는 문서 이력이 쓰고 있다 — 이미지 보존", imageId);
            } else if (!docRegistry.existsOtherBySha256(entry.sha256(), docId)) {
                imageStorage().deleteDir(imageId);   // 디스크와 DB 둘 다 — 한 문서의 그림이 양쪽에 있을 수 있다
            } else {
                log.debug("[DELETE] imageId={} 는 다른 문서와 공유 중 — 이미지 보존", imageId);
            }
        }
        deleteImagesQuietly(dataDir.resolve("images").resolve(docId)); // legacy pre-imageId layout
        for (String suffix : List.of(".md", "_corrected.md", "_imported.md")) {
            Path p = dataDir.resolve("converted").resolve(docId + suffix);
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                log.warn("MD cleanup failed {}: {}", p, e.getMessage());
            }
        }
    }

    private void deleteImagesQuietly(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException ignored) {}
            });
        } catch (IOException e) {
            log.warn("Image directory cleanup failed {}: {}", dir, e.getMessage());
        }
    }

    /**
     * Position-based image attachment: assumes exactly one raw {@code Document} per slide/page
     * ({@code docs.get(i)} ↔ slide/page {@code i+1}). Used only by the untouched scanned-PDF path,
     * where that invariant still holds (no MD conversion, no section merge/split in between).
     */
    private List<Document> injectImagePaths(List<Document> docs, Map<Integer, List<String>> imageMap) {
        if (imageMap.isEmpty()) return docs;
        List<Document> result = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            // 쪽 번호는 문서가 들고 있다 — 글자를 못 읽은 쪽은 목록에 없어 순서로 세면 그 뒤가 한 쪽씩 당겨진다
            List<String> imgs = doc.getMetadata().get(MetaKey.PAGE_OR_SLIDE) instanceof Integer page
                    ? imageMap.getOrDefault(page, List.of()) : List.of();
            if (imgs.isEmpty()) {
                result.add(doc);
            } else {
                Map<String, Object> meta = new HashMap<>(doc.getMetadata());
                meta.put(MetaKey.IMAGE_PATHS, String.join(",", imgs));
                result.add(new Document(doc.getText(), meta));
            }
        }
        return result;
    }

    public static String computeSha256(Path filePath) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = new java.security.DigestInputStream(Files.newInputStream(filePath), digest)) {
                byte[] buf = new byte[8192];
                while (in.read(buf) != -1) { /* drain */ }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new DocumentIndexingException("SHA-256 computation failed", e);
        }
    }

    /**
     * Short content-derived key for the images directory/path, kept separate from {@code docId}
     * (which stays filename-prefixed for display and stale-version detection — see
     * {@link DocRegistry#filenameFromDocId} / {@link DocRegistry#findStaleDocId}). Embedding the
     * full docId in every {@code [이미지: ...]} marker and {@code image_paths} metadata entry
     * scales badly for long (often Korean, 30+ char) filenames on documents with many images —
     * this fixed-length hash prefix is repeated instead. 16 hex chars (64 bits) makes an
     * unintended collision between unrelated documents astronomically unlikely; a genuine
     * collision only happens for byte-identical files, which is handled as intentional image
     * sharing (see {@link DocRegistry#existsOtherBySha256}).
     */
    private static final int IMAGE_ID_LENGTH = 16;

    public static String imageId(String sha256) {
        return imageIdOf(sha256);
    }

    /** 문서 그림의 {@code dir} 키 — 원본 sha256 의 앞 16글자(위 설명). 그림을 옮기는 쪽({@code DocumentImageMoveService})도 같은 규칙. */
    public static String imageIdOf(String sha256) {
        return sha256.substring(0, Math.min(IMAGE_ID_LENGTH, sha256.length()));
    }

    private String inferDocType(String filename) {
        String lower = filename.toLowerCase();
        if (lower.contains("guide")) return "guide";
        if (lower.contains("edu") || lower.contains("lesson")) return "education";
        return "manual";
    }

    private static boolean isConnectionError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof org.springframework.web.client.ResourceAccessException
                    || cur instanceof com.openai.errors.OpenAIIoException
                    || cur instanceof java.net.ConnectException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

}
