package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.DocumentsMovingException;
import com.example.ragagent.exception.DocumentIndexingException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.IndexRequest;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.SyncResult;
import com.example.ragagent.model.TagUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

/**
 * RAG pipeline orchestrator.
 * Delegates indexing logic to {@link DocumentIndexer}, registry to {@link DocRegistry},
 * and vector-store operations to {@link VectorStoreFacade}.
 * Documents are stored in shared paths (data/documents, data/images, data/converted) and indexed
 * under the single shared owner key {@link DocRegistry#SHARED} — no per-user isolation. Which
 * backend that lands in (a Chroma collection or the sqlite-vec tables) is
 * {@link VectorStoreFacade}'s business, not this class's.
 */
@Service
public class RagService {

    private static final Logger log = LoggerFactory.getLogger(RagService.class);

    private final DocumentIndexer indexer;
    private final DocRegistry docRegistry;
    private final VectorStoreFacade vectorStore;
    private final KeywordSearchRepository keywordRepo;
    private final AppProperties props;
    /** §6.15 — bounds {@code documents/backup/}, which the storage cap deliberately does not count. */
    private final DocumentBackupCleaner backupCleaner;

    public RagService(DocumentIndexer indexer, DocRegistry docRegistry,
                      VectorStoreFacade vectorStore, KeywordSearchRepository keywordRepo,
                      AppProperties props, DocumentBackupCleaner backupCleaner) {
        this.indexer       = indexer;
        this.docRegistry   = docRegistry;
        this.vectorStore   = vectorStore;
        this.keywordRepo   = keywordRepo;
        this.props         = props;
        this.backupCleaner = backupCleaner;
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    /** 버전 이름을 푸는 곳 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    /** 옮기는 중인지 보는 잠금 — 세터 주입(없으면 자기만의 잠금이라 아무것도 막지 않는다). */
    private com.example.ragagent.ingestion.DocumentWriteLocks writeLocks = new com.example.ragagent.ingestion.DocumentWriteLocks();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWriteLocks(com.example.ragagent.ingestion.DocumentWriteLocks writeLocks) {
        this.writeLocks = writeLocks;
    }

    /**
     * 문서 폴더를 쓰는 작업의 시작 — 문서를 다른 버전으로 옮기는 중이면 거절한다. 요청이 들어온 뒤 기본 버전의 이름이 바뀌었으면({@code latest} →
     * {@code 9.0}) 그것도 거절한다: 그대로 두면 이제 없는 {@code latest} 라는 버전에 문서가 생겨 아무도 닿지 못한다.
     */
    private com.example.ragagent.ingestion.DocumentWriteLocks.Lease enterCorpus(String version) {
        var lease = writeLocks.tryShare();
        if (lease == null) throw new DocumentsMovingException("문서를 다른 버전으로 옮기는 중입니다. 끝난 뒤 다시 하세요.");
        if (DocumentVersion.usesRootFolder(version) && !versions.names().contains(version)) {
            lease.close();
            throw new DocumentsMovingException("버전의 이름이 방금 바뀌었습니다. 화면을 새로 고친 뒤 다시 하세요.");
        }
        return lease;
    }

    /** 이 버전에 문서가 실제로 생겼으면 버전 목록에 더한다 — 색인이 실패해 아무것도 남지 않은 이름(오타)은 버전이 되지 않는다. */
    private void registerVersion(String version) {
        if (versions.names().contains(version)) return;
        try {
            if (docRegistry.hasDocuments(version)) versions.register(version);
        } catch (RuntimeException e) {
            log.warn("[VERSION] 버전 '{}' 을 목록에 더하지 못했다(다음 기동에 다시 한다): {}", version, e.getMessage());
        }
    }

    /** 이 버전에 문서가 하나라도 있는가 — 검색 0건의 답변이 "이 버전에는 문서가 없다"를 가려 말한다. */
    public boolean hasDocuments(String version) {
        return docRegistry.hasDocuments(version);
    }

    // ── Public API ─────────────────────────────────────────────────────────

    public DocumentInfo indexDocument(String userId, Path filePath, String version) throws IOException {
        return indexDocument(userId, filePath, filePath.getFileName().toString(), version);
    }

    public DocumentInfo indexDocument(String userId, Path filePath, String filename,
                                      String version) throws IOException {
        return indexDocument(userId, filePath, filename, version, event -> {});
    }

    public DocumentInfo indexDocument(String userId, Path filePath, String filename, String version,
                                      Consumer<IndexingProgressEvent> onProgress) throws IOException {
        return indexDocument(userId, filePath, filename, version, List.of(), onProgress);
    }

    /** index with search-scope tags stored in chunk metadata. */
    public DocumentInfo indexDocument(String userId, Path filePath, String filename, String version,
                                      List<String> tags,
                                      Consumer<IndexingProgressEvent> onProgress) throws IOException {
        return indexDocument(userId, filePath, filename, version, tags, false, onProgress);
    }

    /** index with search-scope tags and optional local image-description insertion during MD correction. */
    public DocumentInfo indexDocument(String userId, Path filePath, String filename, String version,
                                      List<String> tags,
                                      boolean addImageDescriptions,
                                      Consumer<IndexingProgressEvent> onProgress) throws IOException {
        return indexDocument(userId, filePath, filename, version, tags,
                addImageDescriptions, false, onProgress);
    }

    /** index with optional second-pass heading numbering + code-block polishing. */
    public DocumentInfo indexDocument(String userId, Path filePath, String filename, String version,
                                      List<String> tags,
                                      boolean addImageDescriptions,
                                      boolean addHeadingNumbers,
                                      Consumer<IndexingProgressEvent> onProgress) throws IOException {
        return indexDocument(userId, filePath, filename, version, tags,
                addImageDescriptions, addHeadingNumbers, false, onProgress);
    }

    /** index with the option to skip the LLM rewrite in MD correction ({@code .md} uploads only —
     *  see {@link IndexRequest#single(Path, String, String, String, List, boolean, boolean, boolean, Consumer)}). */
    public DocumentInfo indexDocument(String userId, Path filePath, String filename, String version,
                                      List<String> tags,
                                      boolean addImageDescriptions,
                                      boolean addHeadingNumbers,
                                      boolean skipLlmCorrection,
                                      Consumer<IndexingProgressEvent> onProgress) throws IOException {
        try (var lease = enterCorpus(version)) {
            DocumentInfo info = indexer.index(IndexRequest.single(
                    filePath, filename, version, userId, tags,
                    addImageDescriptions, addHeadingNumbers, skipLlmCorrection, onProgress));
            docRegistry.save();
            return info;
        } finally {
            registerVersion(version);
        }
    }

    /** Read-only code-fence pre-flight for a {@code .md} upload that skips the LLM correction pass —
     *  see {@link DocumentIndexer#checkFenceHealth(Path)}. */
    public List<MarkdownCorrectionService.FenceProblem> checkUploadFenceHealth(Path mdFile) {
        return indexer.checkFenceHealth(mdFile);
    }

    public DocumentInfo indexUpload(String userId, Path staged, Path destination,
                                    String version, List<String> tags, boolean addImageDescriptions,
                                    boolean addHeadingNumbers, boolean skipLlmCorrection,
                                    Consumer<IndexingProgressEvent> onProgress, Runnable beginCommit) throws IOException {
        // REST 업로드는 요청 스레드에서 돌아 IndexingProgressService 가 모른다
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.DOCUMENT_INDEX); var lease = enterCorpus(version)) {
            return publishUpload(userId, staged, destination, version, tags, addImageDescriptions, addHeadingNumbers,
                    skipLlmCorrection, onProgress, beginCommit);
        } finally {
            registerVersion(version);
        }
    }

    private DocumentInfo publishUpload(String userId, Path staged, Path destination,
                                       String version, List<String> tags, boolean addImageDescriptions,
                                       boolean addHeadingNumbers, boolean skipLlmCorrection,
                                       Consumer<IndexingProgressEvent> onProgress, Runnable beginCommit) throws IOException {
        return indexer.index(IndexRequest.single(staged, destination.getFileName().toString(),
                version, userId, tags, addImageDescriptions, addHeadingNumbers, skipLlmCorrection, onProgress),
                new DocumentIndexer.UploadPublication() {
                    @Override
                    public void beginCommit() {
                        beginCommit.run();
                    }

                    @Override
                    public void publishSource() throws IOException {
                        if (!Files.exists(destination)) {
                            Files.move(staged, destination);
                        } else if (!DocumentIndexer.computeSha256(staged).equals(DocumentIndexer.computeSha256(destination))) {
                            throw new IOException("업로드 중 원본 파일이 변경되었습니다: " + destination.getFileName());
                        }
                    }
                });
    }

    public SyncResult syncDirectory(String userId, String version) throws IOException {
        return syncDirectory(userId, version, event -> {});
    }

    public SyncResult syncDirectory(String userId, String version,
                                    Consumer<IndexingProgressEvent> onProgress) throws IOException {
        Path documentsDir = userDocumentsDir(userId, version);
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.DOCUMENT_SYNC); var lease = enterCorpus(version)) {
            Files.createDirectories(documentsDir);
            return indexer.syncDirectory(userId, version, documentsDir, onProgress);
        } finally {
            registerVersion(version);
        }
    }

    public void deleteDocument(String userId, String docId, String version) throws IOException {
        try (var lease = enterCorpus(version)) {
            deleteNow(userId, docId, version);
        }
    }

    private void deleteNow(String userId, String docId, String version) throws IOException {
        var entry = docRegistry.findByDocId(docId, DocRegistry.SHARED)
                .filter(row -> version.equals(row.version()))
                .orElseThrow(() -> new IllegalArgumentException("문서 또는 버전을 찾을 수 없습니다: " + docId));
        Path root = userDocumentsDir(userId).toAbsolutePath().normalize();
        Path directory = userDocumentsDir(userId, version).toAbsolutePath().normalize();
        String filename = DocRegistry.filenameFromDocId(docId);
        Path source = directory.resolve(filename).normalize();
        if (!isMatchingSource(source, directory, entry.sha256())) {
            Path legacySource = root.resolve(filename).normalize();
            if (directory.equals(root) || !Files.notExists(source)
                    || !DocumentIndexer.isLegacyDocumentId(docId, entry.sha256())
                    || !isMatchingSource(legacySource, root, entry.sha256())) {
                throw new IllegalArgumentException("등록된 원본과 디스크의 파일이 일치하지 않습니다: " + docId);
            }
            source = legacySource;
        }
        boolean keepRootSource = false;
        if (source.getParent().equals(root)) {
            for (var other : docRegistry.entries(DocRegistry.SHARED)) {
                if (other.getKey().equals(docId) || !DocRegistry.filenameFromDocId(other.getKey()).equals(filename)
                        || !entry.sha256().equals(other.getValue().sha256())) continue;
                String otherVersion = other.getValue().version();
                if (DocumentVersion.usesRootFolder(otherVersion)) {
                    keepRootSource = true;
                } else if (DocumentIndexer.isLegacyDocumentId(other.getKey(), entry.sha256())) {
                    // Copy the legacy original out of latest's scan before archiving latest's file.
                    Path ownSource = userDocumentsDir(userId, otherVersion).resolve(filename);
                    if (Files.notExists(ownSource)) {
                        Files.createDirectories(ownSource.getParent());
                        Files.copy(source, ownSource);
                    }
                }
            }
        }
        indexer.deleteArtifacts(DocRegistry.SHARED, docId, version);
        docRegistry.save();
        if (!keepRootSource) archiveSourceFile(source, docId, root, version);
    }

    private static boolean isMatchingSource(Path source, Path directory, String sha256) {
        return directory.equals(source.getParent())
                && Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && sha256.equals(DocumentIndexer.computeSha256(source));
    }

    private static final DateTimeFormatter BACKUP_TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    /**
     * Moves the original uploaded file ({@code data/documents/{filename}}) into
     * {@code data/documents/backup/}, renamed to {@code {baseName}_{deletedAtUtc}.{ext}} — deleting
     * a document currently only removes its vectors/registry entry (see {@link
     * DocumentIndexer#deleteArtifacts}), leaving the source file behind in the active documents
     * directory. Archiving it here preserves the file for recovery instead of leaving it an
     * untracked orphan, and — since {@code backup/} sits below {@code syncDirectory()}'s flat
     * (non-recursive) {@code Files.list()} scan — it is never re-detected as a "new" file on the
     * next sync. Best-effort: logged and swallowed on failure (e.g. permissions) so a filesystem
     * hiccup here never fails the delete itself.
     */
    private void archiveSourceFile(Path source, String docId, Path root, String version) {
        try {
            String filename = source.getFileName().toString();
            int dot = filename.lastIndexOf('.');
            String base = dot > 0 ? filename.substring(0, dot) : filename;
            String ext  = dot > 0 ? filename.substring(dot) : "";
            if (!DocumentVersion.usesRootFolder(version)) base += "_" + DocumentIndexer.versionKey(version).substring(0, 16);
            Path backupDir = root.resolve(DocumentBackupCleaner.BACKUP_DIR_NAME);
            Path dest = backupDir.resolve(base + "_" + BACKUP_TIMESTAMP_FMT.format(Instant.now()) + ext);
            Files.createDirectories(backupDir);
            Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
            log.debug("[DELETE] 원본 파일 백업: {} → {}", source, dest);
            // §6.15 — this directory is excluded from the storage cap, so something has to bound
            // it; sweeping right after each archive keeps the work proportional to the deletes.
            backupCleaner.sweep();
        } catch (Exception e) {
            // Best-effort — never let an archiving hiccup (permissions, unresolvable data dir in
            // tests, etc.) fail a delete that has already succeeded.
            log.warn("[DELETE] 원본 파일 백업 실패 (docId={}): {}", docId, e.getMessage());
        }
    }

    public List<DocumentInfo> listDocuments(String userId) {
        List<Map.Entry<String, DocRegistry.DocRegistryEntry>> entries = docRegistry.entries(DocRegistry.SHARED).stream()
            .toList();
        List<String> docIds = entries.stream().map(Map.Entry::getKey).toList();
        // 태그의 출처는 doc_registry 다 — 예전에는 chunk_fts.doc_tags 를 읽었는데, 그 컬럼은
        // FTS5 의 UNINDEXED 라 WHERE doc_id IN (...) 이 코퍼스 전체 스캔이었다(본문까지 읽는다).
        // 이 메서드는 문서 목록·관리자 화면·/admin/chunks 페이지 넘김마다 도는 자리다.
        Map<String, List<String>> tagsByDocId = docRegistry.tagsByDocIds(docIds);

        return entries.stream()
                .map(e -> {
                    DocRegistry.DocRegistryEntry r = e.getValue();
                    String filename = DocRegistry.filenameFromDocId(e.getKey());
                    return new DocumentInfo(e.getKey(), filename, r.displayName(), r.version(),
                    r.chunks(), r.indexedAt(), r.sha256(),
                    tagsByDocId.getOrDefault(e.getKey(), List.of()),
                    r.errors());
                })
                .sorted(Comparator.comparing(DocumentInfo::indexedAt).reversed())
                .toList();
    }

    /** Single-document lookup (current tags included) — powers the tag-edit UI. Empty if not found. */
    public Optional<DocumentInfo> findDocument(String userId, String docId) {
        return docRegistry.findByDocId(docId, DocRegistry.SHARED).map(r -> {
            List<String> tags = docRegistry.tagsByDocIds(List.of(docId)).getOrDefault(docId, List.of());
            return new DocumentInfo(docId, DocRegistry.filenameFromDocId(docId), r.displayName(), r.version(),
                    r.chunks(), r.indexedAt(), r.sha256(), tags, r.errors());
        });
    }

    /** Batch display-name lookup for chat citations (§ 표시 이름) — see {@link DocRegistry#findDisplayNames}. */
    public Map<String, String> findDisplayNames(Collection<String> docIds) {
        return docRegistry.findDisplayNames(docIds);
    }

    private static final int MAX_DISPLAY_NAME_LEN = 200;

    /**
     * Sets (or clears, when {@code rawDisplayName} is blank) a document's display-name override
     * — purely cosmetic (see {@link DocRegistry.DocRegistryEntry#displayName}), never touches
     * docId, vector-store data, or files on disk. Throws {@link IllegalArgumentException} when
     * the document does not exist or the name exceeds {@link #MAX_DISPLAY_NAME_LEN}.
     *
     * <p>Checks the UPDATE's affected-row count rather than assuming success — the pre-fix version
     * pre-checked existence with a SELECT, then returned the requested name unconditionally without
     * ever verifying the subsequent UPDATE actually took effect, so a write that silently affected
     * 0 rows still reported success with the new name, which reverted on the next page load. Mirrors
     * {@link #updateDocumentTags} verifying its write below.
     */
    public DocumentInfo updateDisplayName(String userId, String docId, String rawDisplayName) {
        String trimmed = rawDisplayName == null ? "" : rawDisplayName.strip();
        if (trimmed.length() > MAX_DISPLAY_NAME_LEN) {
            throw new IllegalArgumentException("표시 이름은 " + MAX_DISPLAY_NAME_LEN + "자를 넘을 수 없습니다");
        }
        String displayName = trimmed.isEmpty() ? null : trimmed;

        int updated = docRegistry.updateDisplayName(docId, DocRegistry.SHARED, displayName);
        if (updated == 0) {
            throw new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId);
        }
        DocRegistry.DocRegistryEntry entry = docRegistry.findByDocId(docId, DocRegistry.SHARED)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));

        List<String> tags = docRegistry.tagsByDocIds(List.of(docId)).getOrDefault(docId, List.of());
        return new DocumentInfo(docId, DocRegistry.filenameFromDocId(docId), entry.displayName(), entry.version(),
                entry.chunks(), entry.indexedAt(), entry.sha256(), tags, entry.errors());
    }

    /**
     * Replaces a document's search-scope tags — metadata-only, no re-embedding (tags never
     * influence the vector). Updates both the vector store (search filter source) and
     * {@code chunk_fts.doc_tags} (suggestion UI + reindex-tag-restore source) so the two stay
     * consistent. Throws {@link IllegalArgumentException} on tag policy violation ({@link
     * TagUtils#normalize}) or when {@code docId} does not exist in {@code doc_registry}.
     *
     * <p>Verifies the {@code chunk_fts} write actually touched a row — a {@code doc_registry}
     * entry can outlive its real chunk data (e.g. a prior indexing/reindex failure that wrote the
     * early "MD ready, not yet chunked" row and then died), in which case the update would silently
     * affect 0 rows and this method would otherwise return a falsely successful result. Throws
     * {@link DocumentIndexingException} in that case, telling the caller to re-sync/re-upload.
     */
    public DocumentInfo updateDocumentTags(String userId, String docId, List<String> rawTags) {
        List<String> tags = TagUtils.normalize(rawTags);
        String tagsCsv = TagUtils.toMetaValue(tags);
        // 레지스트리가 목록·제안 UI 가 읽는 권위 있는 출처이고 벡터 메타데이터와 chunk_fts 는 검색이 쓰는 사본이다 — 셋이 함께 갱신돼야 화면과 검색
        // 필터가 어긋나지 않는다. 출처를 먼저 쓰고 그 뒤에 청크 목록을 읽는다: 같은 때 끝나는 문서 편집 저장은 새 청크에 레지스트리의 태그를 적으므로
        // (DocumentSaveService), 이 순서면 그 저장이 앞서든 뒤서든 새 태그가 남는다.
        docRegistry.updateTags(docId, DocRegistry.SHARED, tagsCsv);
        DocRegistry.DocRegistryEntry entry = docRegistry.findByDocId(docId, DocRegistry.SHARED)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        vectorStore.updateTags(DocRegistry.SHARED, entry.version(), entry.springDocIds(), tagsCsv);
        int updatedRows = keywordRepo.updateDocTags(docId, tagsCsv);
        if (updatedRows == 0) {
            throw new DocumentIndexingException(
                    "문서의 색인 데이터를 찾을 수 없어 태그를 저장하지 못했습니다 (재동기화 또는 재업로드가 필요합니다): " + docId);
        }

        return new DocumentInfo(docId, DocRegistry.filenameFromDocId(docId), entry.displayName(), entry.version(),
                entry.chunks(), entry.indexedAt(), entry.sha256(), tags, entry.errors());
    }

    public List<Document> search(String userId, String query, String version, int topK) {
        return vectorStore.search(DocRegistry.SHARED, query, version, topK);
    }

    /** batched multi-query search — one embedding call + one Chroma query for all variants. */
    public List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK) {
        return vectorStore.searchBatch(DocRegistry.SHARED, queries, version, topK);
    }

    /** 청크 id 로 저장된 원문·메타데이터 — 없는 id 는 빠진다({@link com.example.ragagent.ingestion.VectorStoreProvider#findByIds}). */
    public List<Document> findChunksByIds(String version, List<String> springDocIds) {
        return vectorStore.findByIds(DocRegistry.SHARED, version, springDocIds);
    }

    /** Distinct tags in use (optionally scoped to a version) for tag-suggestion UI. */
    public List<String> listTags(String version) {
        return docRegistry.distinctTags(version);
    }

    /**
     * Same as {@link #listTags(String)}, but drops tags common to every document in scope —
     * used by the chat search-scope chip list, where such a tag is a no-op filter and just
     * adds clutter (see {@link com.example.ragagent.ingestion.DocRegistry#distinctTagsExcludingCommon}).
     */
    public List<String> listTagsExcludingCommon(String version) {
        return docRegistry.distinctTagsExcludingCommon(version);
    }

    /** 화면의 버전 선택이 보이는 이름들 — 기본 버전이 맨 앞이다({@link DocumentVersions#names}). */
    public List<String> listVersions() {
        return versions.names();
    }

    /** BM25 keyword (FTS5) search axis for hybrid retrieval. */
    public List<Document> keywordSearch(String version, String question, int topK) {
        return keywordRepo.search(version, question, topK);
    }

    public void reindexFromMd(String docId) throws IOException {
        indexer.reindexFromMd(docId);
    }

    /** Same as {@link #reindexFromMd(String)}, reporting per-stage progress via {@code onProgress}. */
    public void reindexFromMd(String docId, Consumer<IndexingProgressEvent> onProgress) throws IOException {
        indexer.reindexFromMd(docId, onProgress);
    }

    /** Read-only code-fence pre-flight for {@link #reindexFromMd} — see
     *  {@link DocumentIndexer#checkFenceHealth}. Nothing is modified. */
    public List<MarkdownCorrectionService.FenceProblem> checkReindexFenceHealth(String docId) {
        return indexer.checkFenceHealth(docId);
    }

    // ── Path helpers ───────────────────────────────────────────────────────

    /** Shared documents directory: {dataDir}/documents */
    public Path userDocumentsDir(String userId) {
        return Path.of(props.dataDir()).resolve("documents");
    }

    public Path userDocumentsDir(String userId, String version) {
        Path root = userDocumentsDir(userId);
        return DocumentVersion.usesRootFolder(version) ? root : root.resolve("versions").resolve(DocumentIndexer.versionKey(version));
    }

    // ── Static utilities (kept here for backward compatibility) ────────────

    public static final List<String> SUPPORTED_EXTENSIONS = List.of(".pdf", ".pptx", ".docx", ".txt", ".md");

    public static boolean isSupportedExtension(String filename) {
        if (filename == null) return false;
        String lower = filename.toLowerCase();
        return SUPPORTED_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }
}
