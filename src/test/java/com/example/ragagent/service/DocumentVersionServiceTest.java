package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.exception.DocumentsMovingException;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SqliteVecVectorStoreProvider;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.ingestion.VersionFolderMover;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.SyncResult;
import com.example.ragagent.repository.DocVersionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 버전 이름 바꾸기 · 문서 옮기기 (DOCUMENT_VERSION_DESIGN §4) — 진짜 vec0 과 FTS5, 진짜 동기화로. 확장을 넣지 않은 빌드나 번들하지 않는 플랫폼에서는
 * 건너뛴다.
 */
class DocumentVersionServiceTest {

    @TempDir
    Path data;

    private Connection conn;
    private JdbcTemplate jdbc;
    private DocRegistry registry;
    private KeywordSearchRepository keywords;
    private VectorStoreFacade vectors;
    private DocumentVersions versions;
    private DocumentWriteLocks locks;
    private RunningWork work;
    private DatabaseBackupService backups;
    private VersionFolderMover folders;
    private RagService rag;
    private DocumentFamilyService families;
    private DocumentVersionService service;

    @BeforeEach
    void open() throws Exception {
        Assumptions.assumeTrue(VecExtension.isBundled(), "이 빌드는 sqlite-vec 를 넣지 않았다");
        try {
            VecExtension.platform();
        } catch (IllegalStateException e) {
            Assumptions.abort("번들하는 플랫폼이 아니다: " + e.getMessage());
        }
        Path db = data.resolve("memory.db");
        SqliteTestDatabase.open(db);
        Properties p = new Properties();
        p.setProperty("enable_load_extension", "true");
        conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString().replace('\\', '/'), p);
        try (Statement st = conn.createStatement()) {
            st.execute("SELECT load_extension('" + VecExtension.extractTo(data).toString().replace('\\', '/') + "')");
        }
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
        SqliteTestDatabase.createSearchIndexTables(jdbc);
        jdbc.execute(SqliteVecSchemaInitializer.embeddingTableDdl(4));

        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        when(props.chunkSizeSafe()).thenReturn(2000);
        when(props.chunkOverlapSafe()).thenReturn(200);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        AppProperties.IndexingConfig indexing = mock(AppProperties.IndexingConfig.class);
        when(indexing.maxConcurrentLlmCalls()).thenReturn(1);
        when(indexing.maxConcurrentFiles()).thenReturn(1);
        when(indexing.keywordTimeoutSeconds()).thenReturn(5);
        when(props.indexingSafe()).thenReturn(indexing);
        when(props.llmSafe()).thenReturn(new AppProperties.LlmConfig(
                List.of(), 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 8000, 1));

        // 글마다 다른 벡터 — 옮긴 뒤에도 그 청크의 것인지 가릴 수 있게
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> vectorOf(String.valueOf(t))).toList());
        when(model.embed(anyString())).thenAnswer(i -> vectorOf(i.getArgument(0)));
        vectors = new VectorStoreFacade(new SqliteVecVectorStoreProvider(jdbc, model, new ObjectMapper(), props));

        registry = new DocRegistry(jdbc);
        keywords = new KeywordSearchRepository(jdbc);
        ReflectionTestUtils.invokeMethod(keywords, "init");
        DocVersionRepository repository = new DocVersionRepository(jdbc);
        versions = new DocumentVersions(repository);
        versions.load();
        locks = new DocumentWriteLocks();
        work = new RunningWork();
        backups = mock(DatabaseBackupService.class);
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-version", Instant.now(), "memory-1.db", 1, 1, null));
        folders = new VersionFolderMover(props, registry, repository);
        MarkdownCorrectionService correction = mock(MarkdownCorrectionService.class);
        when(correction.correct(any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(i -> i.getArgument(0));
        DocumentLoaderService loader = mock(DocumentLoaderService.class);
        when(loader.loadFromMarkdown(any())).thenAnswer(i -> List.of(new Document(textOf(i.getArgument(0)))));
        when(loader.loadFromMarkdown(any(), anyBoolean())).thenAnswer(i -> List.of(new Document(textOf(i.getArgument(0)))));
        LlmRouter router = mock(LlmRouter.class);
        when(router.executeWithTracking(any(), any(), any(), any())).thenThrow(new RuntimeException("no LLM in test"));
        DocumentIndexer indexer = new DocumentIndexer(loader, correction, mock(TextToMarkdownService.class), mock(PptxToMarkdownConverter.class),
                mock(PdfToMarkdownConverter.class), mock(ImageExtractorService.class), vectors, registry, keywords, new ChunkSplitter(),
                new KeywordExtractor(router, props), props);
        ReflectionTestUtils.invokeMethod(indexer, "init");
        indexer.setWriteLocks(locks);
        rag = new RagService(indexer, registry, vectors, keywords, props, mock(DocumentBackupCleaner.class));
        rag.setWriteLocks(locks);
        rag.setDocumentVersions(versions);
        families = new DocumentFamilyService(registry, rag, mock(DocumentRenameService.class), props);
        ObjectProvider<EmbeddingRebuildService> noRebuild = mock();
        service = new DocumentVersionService(repository, versions, registry, vectors, keywords, folders, locks, backups, work, noRebuild, families, jdbc);
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    private static String textOf(Object pathOrText) throws IOException {
        return pathOrText instanceof Path p ? Files.readString(p) : String.valueOf(pathOrText);
    }

    private static float[] vectorOf(String text) {
        int h = text.strip().hashCode();
        return new float[] {1 + (h & 0xff), 1 + (h >> 8 & 0xff), 1 + (h >> 16 & 0xff), 1 + (h >>> 24)};
    }

    /** 원본을 버전의 폴더에 두고 색인한다. */
    private DocumentInfo upload(String version, String filename, String text) throws IOException {
        Path file = Files.createDirectories(rag.userDocumentsDir("u", version)).resolve(filename);
        Files.writeString(file, text);
        return rag.indexDocument("u", file, version);
    }

    private DocumentVersionService.Result rename(String from, String to) throws IOException {
        return service.apply(service.planRename(from, to), () -> {}, s -> {});
    }

    private DocumentVersionService.Result move(String to, String... docIds) throws IOException {
        return service.apply(service.planMove(List.of(docIds), to), () -> {}, s -> {});
    }

    private List<String> found(String version, String question) {
        return vectors.search("shared", question, version, 9).stream().map(Document::getText).map(String::strip).sorted().toList();
    }

    /** 청크마다 id · 글 · 벡터 · 검색 글의 해시 — 버전 말고 모두. */
    private List<String> chunks() {
        return jdbc.queryForList("SELECT c.spring_doc_id || '|' || c.content || '|' || hex(e.embedding) || '|' || k.content_hash || '|' || json_remove(c.metadata, '$.version') "
                + "FROM vec_document_chunks c JOIN vec_embeddings e ON e.spring_doc_id = c.spring_doc_id "
                + "JOIN chunk_fts_key k ON k.spring_doc_id = c.spring_doc_id ORDER BY c.spring_doc_id", String.class);
    }

    /** 버전이 적힌 다섯 자리가 모두 이 버전들뿐인가. */
    private void assertVersionsEverywhere(String... expected) {
        for (String sql : List.of("SELECT DISTINCT version FROM doc_registry", "SELECT DISTINCT version FROM vec_document_chunks",
                "SELECT DISTINCT version FROM vec_embeddings", "SELECT DISTINCT json_extract(metadata, '$.version') FROM vec_document_chunks",
                "SELECT DISTINCT version FROM chunk_fts", "SELECT DISTINCT version FROM chunk_fts_key")) {
            assertThat(jdbc.queryForList(sql, String.class)).as(sql).containsExactlyInAnyOrder(expected);
        }
    }

    private void assertSyncDoesNothing(String version) throws IOException {
        SyncResult r = rag.syncDirectory("u", version);
        assertThat(r.indexed()).as("새로 색인 " + version).isEmpty();
        assertThat(r.updated()).as("다시 색인 " + version).isEmpty();
        assertThat(r.deleted()).as("삭제 " + version).isEmpty();
    }

    private List<String> keysOf(DocumentVersionService.Plan plan) {
        return plan.blockers().stream().map(DocumentVersionService.Why::key).toList();
    }

    private void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String key) {
        assertThatThrownBy(call).isInstanceOfSatisfying(DocumentVersionService.RefusedException.class,
                e -> assertThat(e.reasons()).extracting(DocumentVersionService.Why::key).containsExactly(key));
    }

    // ── 이름 바꾸기 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("latest → 9.0 — 청크의 id · 글 · 벡터 · 해시는 그대로이고 버전만 바뀐다. 그 뒤의 동기화는 아무것도 하지 않는다")
    void renamesTheDefaultVersion() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 포트는 8080");
        upload("latest", "b.md", "개발 포트는 9090");
        upload("10.0", "a.md", "새 운영 포트는 7070");
        List<String> before = chunks();
        List<String> answer = found("latest", "운영 포트는 8080");

        DocumentVersionService.Plan plan = service.planRename("latest", " 9.0 ");
        assertThat(plan.possible()).isTrue();
        assertThat(plan.documents()).isEqualTo(2);
        assertThat(plan.chunks()).isEqualTo(2);
        assertThat(plan.missing()).isEmpty();
        List<DocumentVersionService.Step> steps = new ArrayList<>();
        DocumentVersionService.Result r = service.apply(plan, () -> {}, steps::add);

        assertThat(steps).containsExactlyElementsOf(plan.steps()).contains(DocumentVersionService.Step.WAIT);
        assertThat(r.files()).isEqualTo(2);
        assertThat(chunks()).isEqualTo(before);
        assertVersionsEverywhere("9.0", "10.0");
        assertThat(found("9.0", "운영 포트는 8080")).isEqualTo(answer).hasSize(2);
        assertThat(keywords.search("9.0", "운영", 9)).hasSize(1);
        assertThat(versions.names()).containsExactly("9.0", "10.0");
        assertThat(versions.resolve("latest")).as("latest 는 여전히 기본 버전이다").isEqualTo("9.0");
        assertThat(registry.findByDocId(a.docId())).get().extracting(DocRegistry.DocRegistryEntry::version).isEqualTo("9.0");
        assertThat(rag.userDocumentsDir("u").resolve("a.md")).doesNotExist();
        assertSyncDoesNothing("9.0");
        assertSyncDoesNothing("10.0");
        verify(backups).run("pre-version");

        // 되돌리기는 거꾸로 하면 된다
        rename("9.0", "latest");
        assertThat(chunks()).isEqualTo(before);
        assertThat(rag.userDocumentsDir("u").resolve("a.md")).exists();
        assertSyncDoesNothing("latest");
    }

    @Test
    @DisplayName("latest 가 9.0 이 된 뒤 latest 로 동기화하거나 올리면 거절한다 — 없는 버전에 문서가 생기지 않게")
    void staleNameIsRefused() throws IOException {
        upload("latest", "a.md", "운영 포트는 8080");
        rename("latest", "9.0");

        assertThatThrownBy(() -> rag.syncDirectory("u", "latest")).isInstanceOf(DocumentsMovingException.class);
        assertThat(versions.names()).containsExactly("9.0");
        assertThat(registry.docIds(DocRegistry.SHARED)).hasSize(1);
    }

    @Test
    @DisplayName("레지스트리가 모르는 청크도 함께 — 없는 버전에 남지 않는다")
    void takesOrphanChunksAlong() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 포트는 8080");
        jdbc.update("UPDATE doc_registry SET spring_doc_ids = '[]' WHERE doc_id = ?", a.docId());
        rename("latest", "9.0");
        assertVersionsEverywhere("9.0");
    }

    @Test
    @DisplayName("할 수 없는 이름 — 비었다 · 쓸 수 없는 글자 · 이미 있다 · latest 는 기본 버전만")
    void refusesNames() throws IOException {
        upload("latest", "a.md", "운영");
        upload("10.0", "b.md", "개발");
        assertThat(keysOf(service.planRename("latest", " "))).containsExactly("name-empty");
        assertThat(keysOf(service.planRename("latest", "a/b"))).containsExactly("name-invalid");
        assertThat(keysOf(service.planRename("latest", "curated"))).containsExactly("name-invalid");
        assertThat(keysOf(service.planRename("latest", "10.0"))).containsExactly("name-taken");
        assertThat(keysOf(service.planRename("latest", "latest"))).containsExactly("same-name");
        assertThat(keysOf(service.planRename("10.0", "Latest"))).contains("latest-reserved");
        assertThat(keysOf(service.planRename("없는 버전", "9.0"))).containsExactly("gone");
        assertRefused(() -> rename("latest", "10.0"), "name-taken");
        assertVersionsEverywhere("latest", "10.0");
    }

    // ── 문서 옮기기 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("고른 문서만 새 버전으로 — 나머지와 두 버전의 동기화는 그대로")
    void movesOneDocument() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 포트는 8080");
        upload("latest", "b.md", "개발 포트는 9090");
        List<String> before = chunks();

        DocumentVersionService.Plan plan = service.planMove(List.of(a.docId()), "10.0");
        assertThat(plan.creates()).isTrue();
        assertThat(plan.from()).isEqualTo("latest");
        service.apply(plan, () -> {}, s -> {});

        assertThat(chunks()).isEqualTo(before);
        assertThat(found("10.0", "포트")).containsExactly("운영 포트는 8080");
        assertThat(found("latest", "포트")).containsExactly("개발 포트는 9090");
        assertThat(versions.names()).containsExactly("latest", "10.0");
        assertSyncDoesNothing("latest");
        assertSyncDoesNothing("10.0");
    }

    @Test
    @DisplayName("옮긴 문서와 같은 파일을 원래 버전에 다시 올려도 옮긴 문서를 덮지 않는다")
    void reuploadAfterMoveKeepsBoth() throws IOException {
        upload("9.0", "a.md", "운영 포트는 8080");
        String moved = registry.docIds(DocRegistry.SHARED).iterator().next();
        move("10.0", moved);

        DocumentInfo again = upload("9.0", "a.md", "운영 포트는 8080");

        assertThat(again.docId()).isNotEqualTo(moved);
        assertThat(registry.findByDocId(moved)).get().extracting(DocRegistry.DocRegistryEntry::version).isEqualTo("10.0");
        assertThat(found("9.0", "포트")).hasSize(1);
        assertThat(found("10.0", "포트")).hasSize(1);
        assertSyncDoesNothing("9.0");
        assertSyncDoesNothing("10.0");
    }

    @Test
    @DisplayName("옮길 버전에 같은 이름의 문서나 파일이 있으면 막는다 — 어느 문서인지 말한다")
    void refusesFilenameConflicts() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        DocumentInfo b = upload("latest", "b.md", "개발 9090");
        DocumentInfo other = upload("10.0", "a.md", "새 운영 7070");
        Files.writeString(rag.userDocumentsDir("u", "10.0").resolve("b.md"), "아직 색인하지 않은 파일");

        DocumentVersionService.Plan plan = service.planMove(List.of(a.docId(), b.docId()), "10.0");
        assertThat(keysOf(plan)).containsExactly("file-exists", "file-exists");
        assertThat(plan.blockers()).extracting(w -> w.args().getFirst()).containsExactlyInAnyOrder("a.md", "b.md");
        assertThat(keysOf(service.planMove(List.of(a.docId(), other.docId()), "9.0"))).containsExactly("mixed-versions");
        assertThat(keysOf(service.planMove(List.of(a.docId()), "latest"))).containsExactly("same-version");
        assertThat(keysOf(service.planMove(List.of("없는 문서"), "9.0"))).containsExactly("doc-gone");
        assertThat(keysOf(service.planMove(List.of(), "9.0"))).containsExactly("nothing-chosen");
    }

    @Test
    @DisplayName("원본이 디스크에 없는 문서는 막지 않고 알린다")
    void reportsMissingOriginals() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        Files.delete(rag.userDocumentsDir("u").resolve("a.md"));
        DocumentVersionService.Plan plan = service.planMove(List.of(a.docId()), "10.0");
        assertThat(plan.possible()).isTrue();
        assertThat(plan.missing()).containsExactly("a.md");
        assertThat(service.apply(plan, () -> {}, s -> {}).files()).isZero();
        assertThat(found("10.0", "운영")).hasSize(1);
    }

    // ── 실패하면 아무것도 바뀌지 않는다 ─────────────────────────────────────────────

    private void assertUntouched(List<String> before) throws IOException {
        assertThat(chunks()).isEqualTo(before);
        assertVersionsEverywhere("latest");
        assertThat(versions.names()).containsExactly("latest");
        assertThat(rag.userDocumentsDir("u").resolve("a.md")).exists();
        assertThat(folders.folder("9.0")).doesNotExist();
        assertSyncDoesNothing("latest");
        assertThat(locks.tryAcquireAll()).as("잠금을 풀었다").isNotNull();
    }

    @Test
    @DisplayName("백업이 실패하면 시작하지 않는다")
    void stopsWhenTheBackupFails() throws IOException {
        upload("latest", "a.md", "운영 8080");
        List<String> before = chunks();
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-version", Instant.now(), null, 0, 1, "디스크 부족"));
        assertRefused(() -> rename("latest", "9.0"), "backup-failed");
        assertUntouched(before);
    }

    @Test
    @DisplayName("DB 를 바꾸다 실패하면 벡터까지 모두 되돌아오고 사본을 지운다")
    void rollsBackTogether() throws IOException {
        upload("latest", "a.md", "운영 8080");
        List<String> before = chunks();
        jdbc.execute("CREATE TRIGGER boom BEFORE UPDATE ON doc_registry BEGIN SELECT RAISE(ABORT, 'boom'); END");
        assertThatThrownBy(() -> rename("latest", "9.0")).hasMessageContaining("boom");
        jdbc.execute("DROP TRIGGER boom");
        assertUntouched(before);
    }

    @Test
    @DisplayName("DB 를 바꾸기 직전의 취소는 아무것도 남기지 않는다")
    void cancelBeforeCommit() throws IOException {
        upload("latest", "a.md", "운영 8080");
        List<String> before = chunks();
        assertThatThrownBy(() -> service.apply(service.planRename("latest", "9.0"), () -> {
            throw new IndexingCancelledException("취소");
        }, s -> {})).isInstanceOf(IndexingCancelledException.class);
        assertUntouched(before);
    }

    // ── 버전 복사 ─────────────────────────────────────────────────────────────

    private DocumentVersionService.Result copy(String from, String to) throws IOException {
        return service.apply(service.planCopy(from, to), () -> {}, s -> {});
    }

    private List<String> of(String version) {
        return jdbc.queryForList("SELECT c.content || '|' || hex(e.embedding) || '|' || k.content_hash || '|' || f.content || '|' || f.keywords || '|' || f.doc_tags || '|' || "
                + "json_remove(c.metadata, '$.version', '$.doc_id') FROM vec_document_chunks c JOIN vec_embeddings e ON e.spring_doc_id = c.spring_doc_id "
                + "JOIN chunk_fts_key k ON k.spring_doc_id = c.spring_doc_id JOIN chunk_fts f ON f.rowid = k.fts_rowid AND f.spring_doc_id = c.spring_doc_id "
                + "WHERE c.version = ? AND e.version = ? AND k.version = ? AND f.version = ? AND json_extract(c.metadata, '$.version') = ? "
                + "AND json_extract(c.metadata, '$.doc_id') = c.doc_id AND k.doc_id = c.doc_id AND f.doc_id = c.doc_id ORDER BY 1", String.class, version, version, version, version, version);
    }

    @Test
    @DisplayName("latest 를 두고 9.0 으로 복사 — 글 · 벡터 · 키워드 · 이름 · 태그 · 판이 같고, 그 뒤 latest 를 고치거나 지워도 9.0 은 그대로다")
    void copiesAVersion() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 포트는 8080");
        upload("latest", "b.md", "개발 포트는 9090");
        registry.updateDisplayName(a.docId(), DocRegistry.SHARED, "운영 안내");
        registry.updateEdition(a.docId(), "v1.7");
        rag.updateDocumentTags("u", a.docId(), List.of("운영"));
        Path converted = Files.createDirectories(data.resolve("converted"));
        Files.writeString(converted.resolve(a.docId() + "_corrected.md"), "앱에서 고친 글");
        jdbc.update("INSERT INTO curated_qa(source_user_id, source_thread_id, question, answer, created_at, updated_at, doc_versions) VALUES ('u', 't', 'q', 'a', '2026-12-30', '2026-12-30', 'latest')");
        List<String> before = chunks(), text = of("latest");
        assertThat(text).hasSize(2);

        DocumentVersionService.Plan plan = service.planCopy("latest", "9.0");
        assertThat(plan.possible()).isTrue();
        assertThat(plan.creates()).isTrue();
        assertThat(plan.bytes()).isPositive();
        List<DocumentVersionService.Step> steps = new ArrayList<>();
        DocumentVersionService.Result r = service.apply(plan, () -> {}, steps::add);

        assertThat(steps).containsExactlyElementsOf(plan.steps()).doesNotContain(DocumentVersionService.Step.WAIT);
        assertThat(r.files()).isEqualTo(2);
        assertThat(of("9.0")).isEqualTo(text);
        assertThat(of("latest")).isEqualTo(text);
        assertThat(chunks()).as("원래 청크").containsAll(before).hasSize(4);
        assertThat(versions.names()).containsExactly("latest", "9.0");
        assertThat(versions.defaultName()).isEqualTo("latest");
        Map.Entry<String, DocRegistry.DocRegistryEntry> twin = registry.entries(DocRegistry.SHARED).stream()
                .filter(e -> e.getValue().version().equals("9.0") && e.getKey().startsWith("a.md")).findFirst().orElseThrow();
        assertThat(twin.getValue().displayName()).isEqualTo("운영 안내");
        assertThat(registry.editions()).containsEntry(twin.getKey(), "v1.7");
        assertThat(registry.tagsCsv(twin.getKey())).isEqualTo(registry.tagsCsv(a.docId())).contains("운영");
        assertThat(registry.families().get(twin.getKey())).isNotNull().isEqualTo(registry.families().get(a.docId()));
        assertThat(twin.getValue().springDocIds()).doesNotContainAnyElementsOf(registry.findByDocId(a.docId()).orElseThrow().springDocIds());
        assertThat(converted.resolve(twin.getKey() + "_corrected.md")).hasContent("앱에서 고친 글");
        assertThat(jdbc.queryForObject("SELECT doc_versions FROM curated_qa", String.class).lines()).containsExactly("latest", "9.0");
        assertSyncDoesNothing("latest");
        assertSyncDoesNothing("9.0");

        // 폴더의 원본을 그 자리에서 고쳐도(링크가 아니다) 9.0 은 바뀌지 않는다
        Path source = rag.userDocumentsDir("u", "latest").resolve("a.md");
        try (var out = Files.newBufferedWriter(source)) {
            out.write("운영 포트는 7070");
        }
        rag.syncDirectory("u", "latest");
        assertThat(found("latest", "운영 포트는 7070")).contains("운영 포트는 7070").doesNotContain("운영 포트는 8080");
        assertThat(of("9.0")).isEqualTo(text);
        assertSyncDoesNothing("9.0");
        rag.deleteDocument("u", registry.entries(DocRegistry.SHARED).stream().filter(e -> e.getValue().version().equals("latest") && e.getKey().startsWith("b.md")).findFirst().orElseThrow().getKey(), "latest");
        assertThat(of("9.0")).isEqualTo(text);
        assertThat(rag.userDocumentsDir("u", "9.0").resolve("b.md")).hasContent("개발 포트는 9090");
    }

    @Test
    @DisplayName("복사할 수 없는 이름 — 이미 있는 버전 · latest · 파일이 남은 폴더, 그리고 문서가 없는 버전과 모자란 저장 공간")
    void refusesToCopy() throws IOException {
        upload("latest", "a.md", "운영 8080");
        upload("10.0", "a.md", "새 운영 7070");
        assertThat(keysOf(service.planCopy("latest", "10.0"))).containsExactly("copy-name-taken");
        assertThat(keysOf(service.planCopy("10.0", "latest"))).containsExactly("latest-reserved");
        assertThat(keysOf(service.planCopy("latest", ""))).containsExactly("name-empty");
        assertThat(keysOf(service.planCopy("8.0", "9.0"))).containsExactly("gone");
        Files.writeString(Files.createDirectories(rag.userDocumentsDir("u", "9.0")).resolve("left.md"), "남은 파일");
        assertThat(keysOf(service.planCopy("latest", "9.0"))).containsExactly("folder-has-files");
        StorageQuotaService quota = mock(StorageQuotaService.class);
        org.mockito.Mockito.doThrow(new com.example.ragagent.exception.StorageQuotaExceededException("9.1", 1L, 1L, 1L)).when(quota).checkCanAccept(org.mockito.ArgumentMatchers.anyLong(), any());
        service.setQuota(quota);
        assertThat(keysOf(service.planCopy("latest", "9.1"))).containsExactly("storage-full");
    }

    @Test
    @DisplayName("복사하다 실패하거나 취소하면 새 버전에 아무것도 남지 않는다 — 청크 · 버전 이름 · 파일 · 변환 MD")
    void failedCopyLeavesNothing() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        Path converted = Files.createDirectories(data.resolve("converted"));
        Files.writeString(converted.resolve(a.docId() + "_corrected.md"), "글");
        List<String> before = chunks(), mds = names(converted);
        jdbc.execute("CREATE TRIGGER boom BEFORE INSERT ON doc_version BEGIN SELECT RAISE(ABORT, 'boom'); END");
        assertThatThrownBy(() -> copy("latest", "9.0")).hasMessageContaining("boom");
        jdbc.execute("DROP TRIGGER boom");
        assertThatThrownBy(() -> service.apply(service.planCopy("latest", "9.0"), () -> {
            throw new IndexingCancelledException("취소");
        }, s -> {})).isInstanceOf(IndexingCancelledException.class);
        // 레지스트리에는 있는데 저장소에 없는 청크
        jdbc.update("UPDATE doc_registry SET spring_doc_ids = replace(spring_doc_ids, ']', ',\"ghost\"]')");
        assertRefused(() -> copy("latest", "9.0"), "chunks-missing");

        assertThat(chunks()).isEqualTo(before);
        assertThat(versions.names()).containsExactly("latest");
        assertThat(names(converted)).isEqualTo(mds);
        assertThat(rag.userDocumentsDir("u", "9.0")).doesNotExist();
        assertThat(rag.userDocumentsDir("u").resolve("a.md")).exists();
    }

    private static List<String> names(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // ── 겹치지 않는다 ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("문서를 쓰는 작업이 있으면 시작하지 않고, 옮기는 동안에는 그런 작업이 시작되지 못한다")
    void excludesOtherWriters() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        try (var editing = locks.tryAcquire(a.docId())) {
            assertThat(editing).isNotNull();
            assertRefused(() -> rename("latest", "9.0"), "documents-busy");
        }
        try (var running = work.begin(RunningWork.Kind.IMPACT_ANALYSIS)) {
            assertThat(running).isNotNull();
            assertThat(keysOf(service.planRename("latest", "9.0"))).containsExactly("work-running");
        }
        service.apply(service.planRename("latest", "9.0"), () -> {
            assertThatThrownBy(() -> rag.syncDirectory("u", "latest")).isInstanceOf(DocumentsMovingException.class);
            assertThatThrownBy(() -> rag.deleteDocument("u", a.docId(), "latest")).isInstanceOf(DocumentsMovingException.class);
        }, s -> {});
        assertSyncDoesNothing("9.0");
    }

    @Test
    @DisplayName("도는 답변이 끝나기를 기다리고, 그사이에 온 질문은 바뀐 이름으로 시작한다")
    void waitsForAnswers() throws Exception {
        upload("latest", "a.md", "운영 8080");
        DocumentVersions.Stay answering = versions.stay();
        List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread moving = Thread.ofVirtual().start(() -> {
            try {
                service.apply(service.planRename("latest", "9.0"), () -> order.add("이름 바꿈"), s -> {});
            } catch (IOException e) {
                order.add(e.toString());
            }
        });
        Thread.sleep(300);
        Thread next = Thread.ofVirtual().start(() -> {
            try (var stay = versions.stay()) {
                order.add("다음 질문 " + versions.resolve("latest"));
            }
        });
        Thread.sleep(200);
        order.add("앞 답변 끝");
        answering.close();
        moving.join(10_000);
        next.join(10_000);
        assertThat(order).containsExactly("앞 답변 끝", "이름 바꿈", "다음 질문 9.0");
    }

    // ── 기본 버전 · 지우기 ───────────────────────────────────────────────────────

    @Test
    @DisplayName("latest 에 문서가 남아 있으면 기본 버전을 바꿀 수 없다 — 비우면 바뀌고 latest 는 없어진다")
    void defaultCannotLeaveDocumentsBehind() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        upload("10.0", "b.md", "개발 9090");
        assertRefused(() -> service.setDefault("10.0"), "latest-has-documents");
        assertThat(versions.defaultName()).isEqualTo("latest");

        move("9.0", a.docId());
        service.setDefault("9.0");
        assertThat(versions.names()).containsExactly("9.0", "10.0");
        service.setDefault("10.0");
        assertThat(versions.names()).as("이름이 있는 버전은 기본에서 내려와도 남는다").containsExactly("10.0", "9.0");
        assertThat(versions.resolve("latest")).isEqualTo("10.0");
        assertRefused(() -> service.setDefault("없는 버전"), "gone");
    }

    @Test
    @DisplayName("전환 점검 — 올리다 빠뜨린 문서, 색인이 끝나지 않은 문서와 파일, 잇지 않은 후보, 쓰이지 않게 되는 지식 항목을 보인다. 막지는 않는다")
    void switchCheck() throws IOException {
        String guide = "# 안내 %s\n## 설치\n## 점검\n## 복구\n";
        rename("latest", "9.0");
        upload("9.0", "guide9.md", guide.formatted("9.0"));
        DocumentInfo linked = upload("9.0", "linked.md", "이은 문서"), linked10 = upload("10.0", "linked10.md", "이은 문서의 새 글");
        upload("9.0", "forgotten.md", "빠뜨린 문서");
        upload("10.0", "guide10.md", guide.formatted("10.0"));
        families.link(linked.docId(), linked10.docId());
        jdbc.update("UPDATE doc_registry SET chunks = 0 WHERE doc_id = ?", upload("10.0", "failed.md", "색인 실패").docId());
        Files.writeString(folders.folder("10.0").resolve("dropped.md"), "아직 색인 안 함");
        Files.writeString(folders.folder("10.0").resolve("desktop.ini"), "문서가 아니다");
        jdbc.update("INSERT INTO curated_qa(source_user_id, source_thread_id, question, answer, created_at, updated_at, doc_versions) VALUES "
                + "('u', 't', '9.0 만', 'a', 't', 't', '9.0'), ('u', 't', '둘 다', 'a', 't', 't', '9.0\n10.0'), ('u', 't', '모두', 'a', 't', 't', NULL)");

        DocumentVersionService.SwitchCheck c = service.checkDefault("10.0");

        assertThat(c.from()).isEqualTo("9.0");
        assertThat(c.documents()).isEqualTo(2);
        assertThat(c.onlyInOld()).extracting(DocumentFamilyService.Doc::filename).containsExactly("forgotten.md");
        assertThat(c.unfinished()).containsExactlyInAnyOrder("failed.md", "dropped.md");
        assertThat(c.candidates()).isEqualTo(1);
        assertThat(c.curated()).containsExactly("9.0 만");
        assertThat(c.blockers()).isEmpty();
        assertThat(c.clean()).isFalse();
        service.setDefault("10.0");
        assertThat(versions.defaultName()).as("알리기만 하고 막지 않는다").isEqualTo("10.0");
    }

    @Test
    @DisplayName("전환 점검 — 바꿀 수 없는 까닭은 눌러 보기 전에 보인다")
    void switchCheckBlockers() throws IOException {
        upload("latest", "a.md", "운영 8080");
        upload("10.0", "a.md", "운영 7070");
        assertThat(service.checkDefault("10.0").blockers()).extracting(DocumentVersionService.Why::key).containsExactly("latest-has-documents");
        assertThat(service.checkDefault("latest").blockers()).extracting(DocumentVersionService.Why::key).containsExactly("already-default");
        assertThat(service.checkDefault("없는 버전").blockers()).extracting(DocumentVersionService.Why::key).containsExactly("gone");
    }

    @Test
    @DisplayName("이은 문서가 이미 있는 버전으로는 옮기지 않는다 — 한 버전에 같은 문서가 둘이 된다. 버전 이름을 바꿔도 이은 것은 그대로다")
    void linkedDocumentsAndMoves() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080"), b = upload("10.0", "b.md", "운영 7070");
        families.link(a.docId(), b.docId());
        assertThat(keysOf(service.planMove(List.of(a.docId()), "10.0"))).containsExactly("linked-there");
        rename("latest", "9.0");
        assertThat(families.compare("9.0", "10.0").linked()).hasSize(1);
        move("8.0", a.docId());
        assertThat(families.compare("8.0", "10.0").linked()).hasSize(1);
    }

    @Test
    @DisplayName("빈 버전만 지운다 — 문서나 파일이 있거나, 기본이거나, 그 버전에만 쓰는 큐레이션 항목이 있으면 거절")
    void deletesOnlyEmptyVersions() throws IOException {
        DocumentInfo b = upload("10.0", "b.md", "개발 9090");
        assertRefused(() -> service.delete("10.0"), "not-empty");
        assertRefused(() -> service.delete("latest"), "is-default");
        move("latest", b.docId());

        Path stray = Files.createDirectories(folders.folder("10.0")).resolve("색인 안 함.md");
        Files.writeString(stray, "x");
        assertRefused(() -> service.delete("10.0"), "not-empty");
        Files.delete(stray);

        jdbc.update("INSERT INTO curated_qa(source_user_id, source_thread_id, question, answer, created_at, updated_at, doc_versions) "
                + "VALUES ('u', 't', 'q', 'a', 't', 't', '10.0')");
        assertRefused(() -> service.delete("10.0"), "curated-only");
        jdbc.update("DELETE FROM curated_qa");

        service.delete("10.0");
        assertThat(versions.names()).containsExactly("latest");
        assertThat(folders.folder("10.0")).doesNotExist();
    }

    @Test
    @DisplayName("버전 카드 — 기본 버전이 앞, 문서와 청크 수, 빈 버전만 지울 수 있다")
    void overview() throws IOException {
        upload("latest", "a.md", "운영 8080");
        DocumentInfo b = upload("10.0", "b.md", "개발 9090");
        move("11.0", b.docId());
        assertThat(service.overview()).containsExactly(
                new DocumentVersionService.Row("latest", true, 1, 1, 0, false),
                new DocumentVersionService.Row("10.0", false, 0, 0, 0, true),
                new DocumentVersionService.Row("11.0", false, 1, 1, 0, false));
    }

    @Test
    @DisplayName("트랜잭션이 없는 벡터 저장소(Chroma)에서는 하지 않는다")
    void refusesWithoutTransactions() throws IOException {
        VectorStoreFacade chroma = mock(VectorStoreFacade.class);
        ObjectProvider<EmbeddingRebuildService> noRebuild = mock();
        DocumentVersionService s = new DocumentVersionService(new DocVersionRepository(jdbc), versions, registry, chroma, keywords, folders, locks,
                backups, work, noRebuild, families, jdbc);
        assertThat(s.supported()).isFalse();
        assertRefused(() -> s.apply(s.planRename("latest", "9.0"), () -> {}, x -> {}), "chroma");
        verify(chroma, never()).moveVersion(any(), any());
    }

    @Test
    @DisplayName("묶음(500개)보다 많은 청크도 모두 옮긴다")
    void movesMoreThanOneBatch() throws IOException {
        DocumentInfo a = upload("latest", "a.md", "운영 8080");
        List<String> ids = new ArrayList<>();
        List<Document> many = new ArrayList<>();
        for (int i = 0; i < 1_203; i++) {
            ids.add("n" + i);
            many.add(Document.builder().id("n" + i).text("글 " + i).metadata(Map.of("doc_id", a.docId(), "version", "latest")).build());
        }
        vectors.add("shared", "latest", many);
        keywords.indexChunks(many);
        jdbc.update("UPDATE doc_registry SET spring_doc_ids = ?", new ObjectMapper().writeValueAsString(ids));
        List<String> before = chunks();
        rename("latest", "9.0");
        assertThat(chunks()).hasSize(1_204).isEqualTo(before);
        assertVersionsEverywhere("9.0");
    }
}
