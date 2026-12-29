package com.example.ragagent.editor;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.editor.BlockEdits.Content;
import com.example.ragagent.editor.BlockEdits.Touch;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.SqliteVecVectorStoreProvider;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.DocumentEditRepository;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DatabaseBackupService;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.QuestionReuseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 저장과 저장 취소를 앱과 같은 스키마의 SQLite 파일과 <b>진짜 vec0</b> 위에서 본다 — 청크·벡터·FTS·레지스트리·변환 MD 가 함께 바뀌거나 전혀 안 바뀐다.
 * 임베딩 모델·백업만 가짜다. 확장을 넣지 않은 빌드나 번들하지 않는 플랫폼에서는 건너뛴다.
 */
class DocumentSaveServiceTest {

    private static final String DOC = EditorFixture.DOC;

    @TempDir Path data;

    private Connection conn;
    private JdbcTemplate jdbc;
    private AppProperties props;
    private EmbeddingModel embedding;
    private KeywordExtractor keywords;
    private KeywordSearchRepository fts;
    private DocRegistry registry;
    private QuestionReuseService reuse;
    private DatabaseBackupService backups;
    private DocumentWriteLocks locks;
    private IndexingProgressService progress;
    private DocumentEditRepository history;
    private DocumentEditService edits;
    private DocumentSaveService saves;
    private ChunkScreenService screen;
    private AdminService admin;
    private VectorStoreFacade store;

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
        jdbc.execute((String) ReflectionTestUtils.invokeMethod(SqliteVecSchemaInitializer.class, "embeddingTableDdl", 4));

        props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        when(props.chunkSizeSafe()).thenReturn(300);
        when(props.minChunkSizeSafe()).thenReturn(20);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        AppProperties.VectorStoreConfig vs = mock(AppProperties.VectorStoreConfig.class);
        when(vs.type()).thenReturn("sqlite-vec");
        when(props.vectorStoreSafe()).thenReturn(vs);
        AppProperties.IndexingConfig ix = mock(AppProperties.IndexingConfig.class);
        when(ix.maxConcurrentLlmCalls()).thenReturn(2);
        when(props.indexingSafe()).thenReturn(ix);
        embedding = mock(EmbeddingModel.class);
        when(embedding.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {t.toString().length(), 1, 2, 3}).toList());
        ObjectMapper json = new ObjectMapper();
        store = new VectorStoreFacade(new SqliteVecVectorStoreProvider(jdbc, embedding, json, props));
        fts = spy(new KeywordSearchRepository(jdbc));
        ReflectionTestUtils.invokeMethod(fts, "init");
        registry = new DocRegistry(jdbc);
        reuse = mock(QuestionReuseService.class);
        keywords = mock(KeywordExtractor.class);
        admin = new AdminService(Optional.empty(), jdbc, props, json, store, fts, keywords);
        backups = mock(DatabaseBackupService.class);
        when(backups.run(anyString())).thenAnswer(i -> {
            String name = "memory-" + java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + "-000000.db";
            Files.writeString(data.resolve(name), "backup");
            return new DatabaseBackupService.RunResult("pre-edit", Instant.now(), name, 1, 1, null);
        });
        when(backups.backupFile(anyString())).thenAnswer(i -> data.resolve((String) i.getArgument(0)));
        locks = new DocumentWriteLocks();
        when(props.sseTimeoutMs()).thenReturn(60_000L);
        progress = new IndexingProgressService(props);
        history = new DocumentEditRepository(jdbc);
        edits = new DocumentEditService(admin, registry, props, new DocumentLoaderService(null, Optional.empty()), new ChunkSplitter());
        saves = new DocumentSaveService(edits, history, store, fts, keywords, registry, reuse, locks, backups, progress, props, json, jdbc, "Asia/Seoul");
        screen = new ChunkScreenService(admin, edits, saves);

        Files.createDirectories(data.resolve("converted"));
        Files.writeString(md(), EditorFixture.MD);
        List<Document> docs = new ArrayList<>();
        String[] headings = {"안내서", "점검", "주간"};
        String[] chapters = {"0", "1", "1.2"};
        for (int i = 0; i < 3; i++) {
            Map<String, Object> m = new HashMap<>(Map.of(MetaKey.DOC_ID, DOC, MetaKey.FILENAME, "guide.md", MetaKey.VERSION, "latest", MetaKey.CHUNK_INDEX, i,
                    MetaKey.HEADING, headings[i], MetaKey.CHAPTER_NO, chapters[i], MetaKey.CHUNK_CONTEXT, "guide.md > " + headings[i] + "\n요약 " + i,
                    MetaKey.EXCERPT_KEYWORDS, "낱말" + i, MetaKey.TAGS, "운영"));
            docs.add(SearchTextBuilder.precompute(new Document("chunk-" + i, EditorFixture.CHUNKS.get(i), m)));
        }
        store.add("shared", "latest", docs);
        fts.indexChunks(docs);
        registry.put(DOC, "shared", new DocRegistry.DocRegistryEntry("sha", "latest", "2026-12-01T00:00:00Z", 3, List.of("chunk-0", "chunk-1", "chunk-2"), List.of(), 0));
        when(embedding.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {t.toString().length(), 9, 9, 9}).toList());
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    private Path md() {
        return data.resolve("converted").resolve(DOC + "_corrected.md");
    }

    private static Content raw(String t) {
        return new Content(null, 0, null, null, null, t, null, null, null, null, null);
    }

    private DocumentEditService.Draft draft(Touch... touches) {
        return new DocumentEditService.Draft(edits.open(DOC).token(), List.of(touches), Map.of());
    }

    private IndexingProgressEvent finish(String task) throws Exception {
        for (int i = 0; i < 400; i++) {
            IndexingProgressEvent e = progress.status(task);
            if ("done".equals(e.stage()) || "error".equals(e.stage())) {
                while (locks.isLocked(DOC)) Thread.sleep(5);
                return e;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("끝나지 않았다: " + progress.status(task));
    }

    private IndexingProgressEvent save(DocumentEditService.Draft draft, boolean kw) throws Exception {
        String digest = edits.plan(edits.open(DOC), draft).digest();
        return finish(saves.save(DOC, draft, digest, kw, "root"));
    }

    /** 문서가 저장된 모습 전부 — 되돌리기가 "똑같다"를 보려고 한 번에 읽는다. */
    private List<String> snapshot() throws Exception {
        List<String> out = new ArrayList<>();
        out.add(Files.readString(md()));
        out.addAll(jdbc.query("SELECT spring_doc_id, content, json_extract(metadata,'$.chunk_index') i, json_extract(metadata,'$.heading') h, "
                + "json_extract(metadata,'$.chapter_no') c, json_extract(metadata,'$.chunk_context') x, json_extract(metadata,'$.excerpt_keywords') k, "
                + "json_extract(metadata,'$.tags') t FROM vec_document_chunks ORDER BY CAST(i AS INTEGER)",
                (rs, n) -> rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6)
                        + "|" + rs.getString(7) + "|" + rs.getString(8)));
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || chunk_index || chapter || content || keywords FROM chunk_fts ORDER BY spring_doc_id", String.class));
        out.add(registry.findByDocId(DOC).orElseThrow().springDocIds().toString());
        return out;
    }

    /** 문서 태그 바꾸기 — 진짜 경로와 같은 세 곳을 쓴다. */
    private void retag(String tags) {
        registry.updateTags(DOC, "shared", tags);
        store.updateTags("shared", "latest", registry.findByDocId(DOC).orElseThrow().springDocIds(), tags);
        fts.updateDocTags(DOC, tags);
    }

    /** 청크마다의 태그 — 벡터 메타데이터와 FTS 를 이어 붙인다. 한 문서의 것은 모두 같아야 한다. */
    private List<String> tags() {
        List<String> out = new ArrayList<>(jdbc.queryForList("SELECT json_extract(metadata, '$.tags') FROM vec_document_chunks", String.class));
        out.addAll(jdbc.queryForList("SELECT doc_tags FROM chunk_fts", String.class));
        return out.stream().distinct().toList();
    }

    private String meta(String id, String key) {
        return jdbc.queryForObject("SELECT CAST(json_extract(metadata, '$." + key + "') AS TEXT) FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, id);
    }

    private float firstOf(String id) {
        byte[] b = jdbc.queryForObject("SELECT embedding FROM vec_embeddings WHERE spring_doc_id = ?", byte[].class, id);
        return java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat(4);
    }

    @Test
    @DisplayName("한 청크를 고치면 그 청크의 본문·벡터·색인과 MD 만 바뀌고 id 와 나머지는 그대로다")
    void savesOneChunk() throws Exception {
        assertThat(save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false).stage()).isEqualTo("done");

        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD.replace("매일 **확인**합니다.", "매일 두 번 확인합니다."));
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-1'", String.class)).contains("두 번 확인");
        assertThat(firstOf("chunk-1")).isEqualTo(9f);          // 다시 임베딩했다
        assertThat(firstOf("chunk-0")).isEqualTo(1f);          // 손대지 않은 청크는 그대로
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 점검\n요약 1");
        assertThat(meta("chunk-1", MetaKey.TAGS)).isEqualTo("운영");
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNull();
        assertThat(fts.search("latest", "번 확인합니다", 5)).extracting(Document::getId).contains("chunk-1");
        verify(reuse).invalidateChunkIfHashChanged(eq("chunk-1"), any());
        verify(keywords, never()).enrichParallel(anyList(), any(), any(), any());
        EditorDocument again = edits.open(DOC);
        assertThat(again.map().regions()).isEmpty();
        assertThat(saves.undoable(again)).isPresent();
    }

    @Test
    @DisplayName("중간에 새 절을 넣으면 새 청크가 생기고, 뒤 청크는 순번·장 번호만 바뀐다(벡터는 그대로)")
    void insertsChunkAndRenumbers() throws Exception {
        assertThat(save(draft(new Touch(8, "keep", null, List.of(raw("### 격일"), raw("이틀에 한 번 하는 점검을 적습니다. 빠뜨리지 않습니다.")))), false).stage()).isEqualTo("done");

        List<String> ids = registry.findByDocId(DOC).orElseThrow().springDocIds();
        assertThat(ids).hasSize(4);
        String added = ids.get(2);
        assertThat(ids).containsExactly("chunk-0", "chunk-1", added, "chunk-2");
        assertThat(registry.findByDocId(DOC).orElseThrow().chunks()).isEqualTo(4);
        assertThat(meta(added, MetaKey.HEADING)).isEqualTo("격일");
        assertThat(meta(added, MetaKey.CHAPTER_NO)).isEqualTo("1.2");
        assertThat(meta(added, MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 격일");
        assertThat(meta(added, MetaKey.TAGS)).isEqualTo("운영");
        assertThat(meta("chunk-2", MetaKey.CHUNK_INDEX)).isEqualTo("3");
        assertThat(meta("chunk-2", MetaKey.CHAPTER_NO)).isEqualTo("1.3");
        assertThat(firstOf("chunk-2")).isEqualTo(1f);
        assertThat(jdbc.queryForObject("SELECT chunk_index || '/' || chapter FROM chunk_fts WHERE spring_doc_id = 'chunk-2'", String.class)).isEqualTo("3/1.3");
        assertThat(edits.open(DOC).map().regions()).isEmpty();
    }

    @Test
    @DisplayName("저장을 취소하면 청크·색인·레지스트리·MD 가 모두 저장 전과 같다. 두 번은 취소되지 않는다")
    void undoRestoresEverything() throws Exception {
        List<String> before = snapshot();
        save(draft(new Touch(4, "set", raw("## 정기 점검"), null), new Touch(8, "keep", null, List.of(raw("### 격일"), raw("이틀에 한 번 하는 점검을 적습니다."))),
                new Touch(10, "delete", null, null), new Touch(12, "delete", null, null)), false);
        assertThat(snapshot()).isNotEqualTo(before);
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 정기 점검\n요약 1");

        EditorDocument d = edits.open(DOC);
        assertThat(finish(saves.undo(DOC, d.token(), "root"))).extracting(IndexingProgressEvent::stage, IndexingProgressEvent::message).containsExactly("done", "");
        assertThat(snapshot()).isEqualTo(before);
        EditorDocument again = edits.open(DOC);
        assertThat(saves.undoable(again)).isEmpty();
        assertThatThrownBy(() -> saves.undo(DOC, again.token(), "root")).isInstanceOf(IllegalArgumentException.class);
        assertThat(locks.isLocked(DOC)).isFalse();
    }

    @Test
    @DisplayName("임베딩이 실패하면 아무것도 바뀌지 않는다")
    void embeddingFailureChangesNothing() throws Exception {
        List<String> before = snapshot();
        when(embedding.embed(anyList())).thenThrow(new IllegalStateException("down"));
        IndexingProgressEvent e = save(draft(new Touch(8, "set", raw("바뀐 글"), null)), false);
        assertThat(e.stage()).isEqualTo("error");
        assertThat(e.message()).contains("바뀌지 않았습니다");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(locks.isLocked(DOC)).isFalse();
    }

    @Test
    @DisplayName("쓰는 도중 실패하면 전부 되돌아가고 임시 파일도 남지 않는다")
    void writeFailureRollsBack() throws Exception {
        List<String> before = snapshot();
        doThrow(new IllegalStateException("disk")).when(fts).updatePositions(anyList());
        IndexingProgressEvent e = save(draft(new Touch(8, "keep", null, List.of(raw("### 격일"), raw("이틀에 한 번 하는 점검을 적습니다. 빠뜨리지 않습니다.")))), false);
        assertThat(e.stage()).isEqualTo("error");
        assertThat(snapshot()).isEqualTo(before);
        try (var files = Files.list(data.resolve("converted"))) {
            assertThat(files).hasSize(1);
        }
    }

    @Test
    @DisplayName("맥락·키워드 — 고친 청크와 새 청크만 새로 만들고, 모델이 답하지 않으면 고친 청크는 옛 값을 둔다")
    void keywordsOnlyForChangedChunks() throws Exception {
        when(keywords.enrichParallel(anyList(), any(), any(), any())).thenAnswer(i -> ((List<Document>) i.getArgument(0)).stream().map(d -> {
            Map<String, Object> m = new HashMap<>(d.getMetadata());
            boolean ok = d.getText().contains("매일");
            m.put(MetaKey.CHUNK_CONTEXT, KeywordExtractor.buildStructuralContext(d) + (ok ? "\n새 요약" : ""));
            m.put(MetaKey.EXCERPT_KEYWORDS, ok ? "새낱말" : "빈도");
            return new Document(d.getText(), m);
        }).toList());
        IndexingProgressEvent e = save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null), new Touch(12, "set", raw("한 주에 한 번 정리합니다."), null)), true);
        assertThat(e.message()).contains("1개");
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 점검\n새 요약");
        assertThat(meta("chunk-1", MetaKey.EXCERPT_KEYWORDS)).isEqualTo("새낱말");
        assertThat(meta("chunk-2", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 주간\n요약 2");
        assertThat(meta("chunk-2", MetaKey.EXCERPT_KEYWORDS)).isEqualTo("낱말2");
    }

    @Test
    @DisplayName("거절 — 그사이 바뀐 문서, 달라진 계획, 다른 쓰기 작업 중, 바뀐 것 없음. 잠금은 남지 않는다")
    void refusals() {
        DocumentEditService.Draft ok = draft(new Touch(8, "set", raw("바뀐 글입니다."), null));
        assertThatThrownBy(() -> saves.save(DOC, new DocumentEditService.Draft("옛 표", ok.touches(), Map.of()), null, false, "root"))
                .isInstanceOf(DocumentEditService.ChangedException.class);
        assertThatThrownBy(() -> saves.save(DOC, ok, "다른 계획", false, "root")).isInstanceOf(DocumentSaveService.PlanChangedException.class);
        assertThatThrownBy(() -> saves.save(DOC, draft(), null, false, "root")).isInstanceOf(IllegalArgumentException.class);
        try (DocumentWriteLocks.Lease lease = locks.tryAcquire(DOC)) {
            assertThat(lease).isNotNull();
            assertThatThrownBy(() -> saves.save(DOC, ok, null, false, "root")).isInstanceOf(DocumentSaveService.BusyException.class);
        }
        assertThat(locks.isLocked(DOC)).isFalse();
    }

    @Test
    @DisplayName("백업은 하루에 한 번만 뜨고, 실패하면 저장하지 않는다")
    void backsUpOncePerDay() throws Exception {
        save(draft(new Touch(8, "set", raw("한 번 고친 글입니다."), null)), false);
        save(draft(new Touch(8, "set", raw("두 번 고친 글입니다."), null)), false);
        verify(backups, times(1)).run("pre-edit");
        verify(backups, times(2)).copyConvertedFiles(anyString(), anyList());

        jdbc.update("UPDATE document_edit SET backup_name = 'memory-20200101-000000.db'");
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-edit", Instant.now(), null, 0, 0, "디스크 부족"));
        List<String> before = snapshot();
        assertThat(save(draft(new Touch(8, "set", raw("세 번 고친 글입니다."), null)), false).message()).contains("디스크 부족");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("청크를 바꾼 직후 앱이 멈췄으면 다음 기동 때 MD 를 마저 옮긴다")
    void finishesInterruptedSave() throws Exception {
        save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false);
        String after = Files.readString(md());
        DocumentEditRepository.Edit e = saves.undoable(edits.open(DOC)).orElseThrow();
        Files.writeString(md().resolveSibling(e.mdFile() + ".edit-" + e.id() + ".tmp"), after);
        Files.writeString(md(), EditorFixture.MD);
        history.setStatus(e.id(), DocumentEditRepository.STORED);

        saves.finishInterrupted();
        assertThat(Files.readString(md())).isEqualTo(after);
        assertThat(saves.undoable(edits.open(DOC))).isPresent();
    }

    @Test
    @DisplayName("고른 처리 방법대로 저장한다 — 뒤 청크에 붙이거나 새 청크로 떼고, 취소하면 처음과 같다")
    void savesAsChosen() throws Exception {
        List<String> before = snapshot();
        Touch t = new Touch(8, "keep", null, List.of(raw("경계에 넣은 글입니다.")));
        EditPlanner.Item asked = edits.plan(edits.open(DOC), draft(t)).plan().items().stream().filter(i -> i.key() != null).findFirst().orElseThrow();

        save(new DocumentEditService.Draft(edits.open(DOC).token(), List.of(t), Map.of(asked.key(), EditPlanner.NEXT)), false);
        assertThat(edits.open(DOC).chunks()).hasSize(3).filteredOn(c -> c.fullText().contains("경계에 넣은 글입니다.")).singleElement()
                .satisfies(c -> assertThat(c.id()).isEqualTo("chunk-2"));
        finish(saves.undo(DOC, edits.open(DOC).token(), "root"));
        assertThat(snapshot()).isEqualTo(before);

        save(new DocumentEditService.Draft(edits.open(DOC).token(), List.of(t), Map.of(asked.key(), EditPlanner.OWN)), false);
        assertThat(edits.open(DOC).chunks()).hasSize(4).filteredOn(c -> c.fullText().contains("경계에 넣은 글입니다.")).singleElement()
                .satisfies(c -> assertThat(c.id()).doesNotStartWith("chunk-"));
        assertThat(edits.open(DOC).map().regions()).isEmpty();
    }

    /** 청크를 화면에서 따로 고친 것처럼 MD 와 어긋나게 한다. */
    private void diverge() throws Exception {
        Files.writeString(md(), EditorFixture.MD.replace("매일 **확인**합니다.", "MD 에서만 고친 글입니다."));
        jdbc.update("UPDATE vec_document_chunks SET metadata = json_set(metadata, '$.edited_at', '2026-12-01T00:00:00Z') WHERE spring_doc_id = 'chunk-1'");
        assertThat(edits.open(DOC).map().regions()).hasSize(1);
    }

    private DocumentEditService.Draft resolving(String how) {
        return new DocumentEditService.Draft(edits.open(DOC).token(), List.of(), Map.of("r0", how));
    }

    @Test
    @DisplayName("번호를 다시 매겨 저장하면 번호만 바뀐 청크는 임베딩만 다시 하고 맥락·키워드는 만들지 않는다. 취소하면 처음과 같다")
    void savesRenumbered() throws Exception {
        Files.writeString(md(), EditorFixture.MD.replace("## 점검", "## 3. 점검").replace("### 주간", "### 3.9 주간"));
        for (String table : List.of("vec_document_chunks", "chunk_fts")) {
            jdbc.update("UPDATE " + table + " SET content = replace(replace(content, '## 점검', '## 3. 점검'), '### 주간', '### 3.9 주간')");
        }
        List<String> before = snapshot();
        edits.setNumbering(HeadingNumbersTest.rule());
        EditorDocument d = edits.open(DOC);
        assertThat(edits.misnumbered(d, d.lines())).isEqualTo(3);
        assertThat(save(new DocumentEditService.Draft(d.token(), List.of(), Map.of(DocumentEditService.NUMBERS, "fix")), true).stage()).isEqualTo("done");

        assertThat(Files.readString(md())).contains("## 1. 점검", "### 1.1 매일", "### 1.2 주간");
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-2'", String.class)).isEqualTo("## 1. 점검\n### 1.2 주간\n\n주간 정리를 합니다.");
        assertThat(firstOf("chunk-2")).isEqualTo(9f);
        assertThat(firstOf("chunk-0")).as("번호가 없는 청크는 그대로").isEqualTo(1f);
        verify(reuse, never()).invalidateChunkIfHashChanged(any(), any());
        verify(reuse).carryChunkHash(eq("chunk-2"), any(), any());
        verify(keywords, never()).enrichParallel(anyList(), any(), any(), any());
        EditorDocument now = edits.open(DOC);
        assertThat(now.map().regions()).isEmpty();
        assertThat(edits.misnumbered(now, now.lines())).isZero();

        finish(saves.undo(DOC, now.token(), "root"));
        assertThat(snapshot()).isEqualTo(before);
    }

    // ── 청크 화면 ─────────────────────────────────────────────────────────────

    private static ChunkScreenService.Request text(String text) {
        return new ChunkScreenService.Request(text, null, null, false, false);
    }

    private static final String DAILY = "## 점검\n\n### 매일\n\n매일 두 번 확인합니다.";

    @Test
    @DisplayName("청크 화면에서 본문을 고치면 MD 도 함께 바뀌고 다시 임베딩한다 — 편집 화면에서 취소할 수 있다")
    void chunkScreenSavesToMd() throws Exception {
        List<String> before = snapshot();
        assertThat(screen.link("latest", "chunk-1")).isEqualTo(ChunkScreenService.Link.MD);
        ChunkScreenService.Result r = screen.save("latest", "chunk-1", text(DAILY), "root");
        assertThat(r.done()).isEqualTo(ChunkScreenService.Done.MD);
        assertThat(r.chunks()).isEqualTo(3);
        assertThat(finish(r.taskId()).stage()).isEqualTo("done");

        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD.replace("매일 **확인**합니다.", "매일 두 번 확인합니다."));
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-1'", String.class)).isEqualTo(DAILY);
        assertThat(firstOf("chunk-1")).isEqualTo(9f);
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).as("MD 에 있으므로 재인덱싱해도 사라지지 않는다").isNull();
        verify(keywords, never()).enrichParallel(anyList(), any(), any(), any());
        EditorDocument d = edits.open(DOC);
        assertThat(d.map().regions()).isEmpty();

        finish(saves.undo(DOC, d.token(), "root"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("함께 고친 요약·키워드는 그 청크에 쓰고, MD 에 담을 자리가 없으므로 손으로 고친 표식을 남긴다")
    void chunkScreenSavesHandWrittenMeta() throws Exception {
        Map<String, String> hand = Map.of(MetaKey.CHUNK_CONTEXT, "guide.md > 점검\n손으로 쓴 요약", MetaKey.EXCERPT_KEYWORDS, "낱말1", MetaKey.TAGS, "몰래");
        finish(screen.save("latest", "chunk-1", new ChunkScreenService.Request(DAILY, hand, null, false, false), "root").taskId());
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 점검\n손으로 쓴 요약");
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNotNull();
        assertThat(meta("chunk-1", MetaKey.TAGS)).as("화면에서 고칠 수 없는 값은 받지 않는다").isEqualTo("운영");
        assertThat(fts.search("latest", "손으로 쓴", 5)).as("검색 글에도 들어간다").extracting(Document::getId).contains("chunk-1");
    }

    @Test
    @DisplayName("줄 끝이 섞인 MD — 많은 쪽으로 저장하고, 취소하면 섞인 원래 파일이 글자까지 돌아온다")
    void mixedLineEndings() throws Exception {
        String mixed = EditorFixture.MD.replaceFirst("\n", "\r\n");
        Files.writeString(md(), mixed);
        assertThat(save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false).stage()).isEqualTo("done");
        assertThat(Files.readString(md())).contains("매일 두 번 확인합니다.").doesNotContain("\r");

        assertThat(finish(saves.undo(DOC, edits.open(DOC).token(), "root")).stage()).isEqualTo("done");
        assertThat(Files.readString(md())).isEqualTo(mixed);

        // 한 가지로 쓴 파일은 바뀐 줄만 남긴다
        Files.writeString(md(), EditorFixture.MD.replace("\n", "\r\n"));
        save(draft(new Touch(8, "set", raw("매일 세 번 확인합니다."), null)), false);
        assertThat(Files.readString(md())).contains("세 번 확인합니다.\r\n");
        assertThat(jdbc.queryForObject("SELECT before_json FROM document_edit ORDER BY id DESC LIMIT 1", String.class)).doesNotContain("첫 문단입니다");
    }

    @Test
    @DisplayName("저장이 실패한 까닭은 부탁한 사람의 언어로 온다 — 저장은 워커 스레드가 하지만 언어는 요청에서 떠 둔다")
    void failuresSpeakTheAskersLanguage() throws Exception {
        org.springframework.context.support.ReloadableResourceBundleMessageSource bundles = new org.springframework.context.support.ReloadableResourceBundleMessageSource();
        bundles.setBasename("classpath:messages");
        bundles.setDefaultEncoding("UTF-8");
        bundles.setFallbackToSystemLocale(false);
        saves.setMessages(bundles);
        when(embedding.embed(anyList())).thenThrow(new IllegalStateException("connection refused"));
        DocumentEditService.Draft draft = draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null));
        try {
            org.springframework.context.i18n.LocaleContextHolder.setLocale(java.util.Locale.ENGLISH);
            assertThat(save(draft, false).message()).isEqualTo("Not saved: the embedding server did not answer. The document was not changed");
            org.springframework.context.i18n.LocaleContextHolder.setLocale(java.util.Locale.KOREAN);
            assertThat(save(draft, false).message()).startsWith("임베딩 서버에서 답을 받지 못해");
        } finally {
            org.springframework.context.i18n.LocaleContextHolder.resetLocaleContext();
        }
    }

    @Test
    @DisplayName("마지막 저장을 다른 사람이 했으면 이름을 알려 준다 — 내 것이면 비어 있다")
    void namesWhoMadeTheLastSave() throws Exception {
        jdbc.update("INSERT INTO users (id, email, password_hash, display_name, role, created_at, updated_at) VALUES ('root', 'root@example.com', 'x', '첫 관리자', 'ADMIN', '2026-12-23 00:00:00', '2026-12-23 00:00:00')");
        save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false);
        assertThat(saves.lastSave(edits.open(DOC), "root").by()).isNull();
        assertThat(saves.lastSave(edits.open(DOC), "other").by()).isEqualTo("첫 관리자");
        jdbc.update("UPDATE users SET display_name = NULL");
        assertThat(saves.lastSave(edits.open(DOC), "other").by()).isEqualTo("root@example.com");
        jdbc.update("DELETE FROM users");
        assertThat(saves.lastSave(edits.open(DOC), "other").by()).isEqualTo("?");
    }

    @Test
    @DisplayName("너무 긴 청크 — 서버 탓이 아니라 길이 탓이라고 말한다(다시 해도 같다)")
    void saysTheChunkIsTooLong() throws Exception {
        String longText = "## 점검\n\n### 매일\n\n" + "설정을 바꾸면 다음 요청부터 바로 반영되고 재시작은 필요하지 않습니다. ".repeat(700);
        IndexingProgressEvent e = finish(screen.save("latest", "chunk-1", text(longText), "root").taskId());
        assertThat(e.stage()).isEqualTo("error");
        assertThat(e.message()).contains("너무 길어").contains("28,0").doesNotContain("답을 받지 못해");
        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD);

        when(embedding.embed(anyList())).thenThrow(new IllegalStateException("connection refused"));
        assertThat(save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false).message()).contains("답을 받지 못해");
    }

    @Test
    @DisplayName("감사 기록 — 저장·취소는 부탁한 사람과 IP 로, 청크만 바꾼 저장과 삭제도 남는다")
    void auditsWhoDidIt() throws Exception {
        com.example.ragagent.audit.AuditLogger audit = mock(com.example.ragagent.audit.AuditLogger.class);
        var root = new com.example.ragagent.audit.AuditLogger.Actor("root", "10.0.0.7");
        when(audit.actorOf("root")).thenReturn(root);
        saves.setAudit(audit);
        screen.setAudit(audit);

        save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false);
        verify(audit).log(eq(root), eq("document.edit"), eq(DOC), any());
        finish(saves.undo(DOC, edits.open(DOC).token(), "root"));
        verify(audit).log(eq(root), eq("document.edit.undo"), eq(DOC), any());

        screen.save("latest", "chunk-1", new ChunkScreenService.Request(null, Map.of(MetaKey.EXCERPT_KEYWORDS, "손으로"), null, false, false), "root");
        verify(audit).log("chunk.edit", "chunk-1", Map.of("doc", DOC, "changed", "context"));
        screen.delete("latest", "chunk-2", true, false, false, "root");
        verify(audit, never()).log(eq("chunk.delete"), any(), any());        // 아직 묻는 중이다
        screen.delete("latest", "chunk-2", true, true, false, "root");
        verify(audit).log("chunk.delete", "chunk-2", Map.of("doc", DOC, "changed", "text"));
    }

    @Test
    @DisplayName("태그는 문서의 것이다 — 저장하는 사이에 바꿔도, 저장한 뒤에 바꾸고 저장을 취소해도 그대로 남는다")
    void tagsSurviveSaveAndUndo() throws Exception {
        when(embedding.embed(anyList())).thenAnswer(i -> {
            retag("배포");       // 임베딩을 기다리는 사이에 다른 관리자가 태그를 바꾼다
            return ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {1, 9, 9, 9}).toList();
        });
        assertThat(save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false).stage()).isEqualTo("done");
        assertThat(tags()).containsExactly("배포");

        when(embedding.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {1, 2, 2, 2}).toList());
        retag("점검,주간");
        assertThat(finish(saves.undo(DOC, edits.open(DOC).token(), "root")).stage()).isEqualTo("done");
        assertThat(tags()).containsExactly("점검,주간");
        assertThat(edits.open(DOC).chunks().get(1).fullText()).isEqualTo(EditorFixture.CHUNKS.get(1));

        retag("");
        save(draft(new Touch(8, "set", raw("매일 세 번 확인합니다."), null)), false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM vec_document_chunks WHERE json_extract(metadata, '$.tags') IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    @DisplayName("저장하는 사이에 쓰려던 청크가 바뀌면 덮지 않는다 — 아무것도 저장하지 않고 까닭을 말하며, 다시 저장하면 된다")
    void doesNotOverwriteAChunkChangedMeanwhile() throws Exception {
        List<String> once = new ArrayList<>();
        when(embedding.embed(anyList())).thenAnswer(i -> {
            if (once.isEmpty()) admin.updateChunk("latest", "chunk-1", null, Map.of(MetaKey.CHUNK_CONTEXT, "guide.md > 점검\n그사이 손으로 쓴 요약"));
            once.add("");
            return ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {1, 9, 9, 9}).toList();
        });
        DocumentEditService.Draft draft = draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null));

        IndexingProgressEvent e = save(draft, false);

        assertThat(e.stage()).isEqualTo("error");
        assertThat(e.message()).contains("청크가 바뀌어");
        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD);
        assertThat(edits.open(DOC).chunks().get(1).fullText()).isEqualTo(EditorFixture.CHUNKS.get(1));
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).contains("그사이 손으로 쓴 요약");

        assertThat(save(draft, false).stage()).isEqualTo("done");
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).contains("그사이 손으로 쓴 요약");
    }

    @Test
    @DisplayName("태그 바꾸기와 청크만 고치기는 읽어서 고쳐 쓰는 일을 한 트랜잭션에서 한다 — 그 사이에 끝난 저장의 순번·맥락을 옛 값으로 덮지 않는다")
    void changesMetadataInOneTransaction() {
        int[] borrowed = new int[1];
        JdbcTemplate counted = new JdbcTemplate(new DelegatingDataSource(jdbc.getDataSource()) {
            @Override
            public Connection getConnection() throws java.sql.SQLException {
                borrowed[0]++;
                return super.getConnection();
            }
        });
        new SqliteVecVectorStoreProvider(counted, embedding, new ObjectMapper(), props).updateTags("shared", "latest", List.of("chunk-0", "chunk-1", "chunk-2"), "배포");
        assertThat(borrowed[0]).isEqualTo(1);
        assertThat(meta("chunk-1", MetaKey.TAGS)).isEqualTo("배포");

        new AdminService(Optional.empty(), counted, props, new ObjectMapper(), store, fts, keywords).updateChunk("latest", "chunk-1", "손으로 고친 글", Map.of(MetaKey.EXCERPT_KEYWORDS, "새 낱말"));
        assertThat(borrowed[0]).isEqualTo(2);
        assertThat(meta("chunk-1", MetaKey.EXCERPT_KEYWORDS)).isEqualTo("새 낱말");
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-1'", String.class)).isEqualTo("손으로 고친 글");
    }

    @Test
    @DisplayName("청크만 저장할 때도, 문서를 여는 사이에 바뀐 본문은 덮지 않는다")
    void chunkOnlySaveDoesNotOverwriteAChangeMadeMeanwhile() {
        DocumentEditService slow = spy(edits);
        doAnswer(i -> {
            jdbc.update("UPDATE vec_document_chunks SET content = '그사이 저장한 글' WHERE spring_doc_id = 'chunk-1'");
            return i.callRealMethod();
        }).when(slow).open(DOC);
        ChunkScreenService late = new ChunkScreenService(admin, slow, saves);
        assertThatThrownBy(() -> late.save("latest", "chunk-1", new ChunkScreenService.Request("내가 고친 글", null, null, true, true), "root"))
                .isInstanceOf(DocumentEditService.ChangedException.class);
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-1'", String.class)).isEqualTo("그사이 저장한 글");
    }

    @Test
    @DisplayName("저장한 뒤에 맥락·키워드를 손질한 청크의 수를 알려 준다 — 취소하면 그것도 돌아가므로 먼저 묻는다")
    void countsChunksRetouchedAfterTheSave() throws Exception {
        save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false);
        assertThat(saves.lastSave(edits.open(DOC), "root").retouched()).isZero();

        admin.updateChunk("latest", "chunk-2", null, Map.of(MetaKey.CHUNK_CONTEXT, "이 저장이 건드리지 않은 청크"));
        assertThat(saves.lastSave(edits.open(DOC), "root").retouched()).isZero();
        admin.updateChunk("latest", "chunk-1", null, Map.of(MetaKey.EXCERPT_KEYWORDS, "손으로 고친 낱말"));
        assertThat(saves.lastSave(edits.open(DOC), "root").retouched()).isEqualTo(1);
    }

    @Test
    @DisplayName("청크 하나를 재인덱싱하는 사이에 저장한 글은 덮이지 않는다 — 새 글로 다시 재인덱싱한다")
    void reindexDoesNotOverwriteASaveMadeMeanwhile() throws Exception {
        List<String> seen = new ArrayList<>();
        when(keywords.enrichSingle(any())).thenAnswer(i -> {
            Document in = i.getArgument(0);
            // 요약을 다시 만드는 LLM 을 기다리는 사이에 같은 청크를 고쳐 저장한다
            if (seen.isEmpty()) finish(screen.save("latest", "chunk-1", text(DAILY), "root").taskId());
            seen.add(in.getText());
            return new Document(in.getText(), Map.of(MetaKey.EXCERPT_KEYWORDS, "새 낱말", MetaKey.CHUNK_CONTEXT, "guide.md > 점검\n새 요약"));
        });

        assertThat(admin.reindexChunk("latest", "chunk-1", true)).isTrue();

        assertThat(seen).hasSize(2);        // 고친 글로 요약도 다시 만들었다
        EditorDocument d = edits.open(DOC);
        assertThat(d.chunks().get(1).fullText()).isEqualTo(DAILY);
        assertThat(d.map().regions()).isEmpty();
        assertThat(meta("chunk-1", MetaKey.EXCERPT_KEYWORDS)).isEqualTo("새 낱말");
        assertThat(jdbc.queryForObject("SELECT content FROM chunk_fts WHERE spring_doc_id = 'chunk-1'", String.class)).contains("두 번").contains("새 요약");
    }

    @Test
    @DisplayName("다른 청크까지 바뀌는 저장은 먼저 확인받는다 — 확인 전에는 아무것도 하지 않는다")
    void chunkScreenAsksBeforeTouchingOthers() throws Exception {
        List<String> before = snapshot();
        String text = "## 정기 점검\n\n### 매일\n\n매일 **확인**합니다.";
        ChunkScreenService.Result ask = screen.save("latest", "chunk-1", text(text), "root");
        assertThat(ask.done()).isEqualTo(ChunkScreenService.Done.CONFIRM);
        assertThat(ask.taskId()).isNull();
        assertThat(ask.summary().followed()).isEqualTo(1);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(locks.isLocked(DOC)).isFalse();

        finish(screen.save("latest", "chunk-1", new ChunkScreenService.Request(text, null, null, false, true), "root").taskId());
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = 'chunk-2'", String.class)).startsWith("## 정기 점검\n### 주간");
        assertThat(edits.open(DOC).map().regions()).isEmpty();
    }

    @Test
    @DisplayName("청크 화면에서 지우면 MD 에서도 지우고, 뒤 청크가 쓰는 제목은 그 청크로 옮긴다")
    void chunkScreenDeletes() throws Exception {
        List<String> before = snapshot();
        ChunkScreenService.Result ask = screen.delete("latest", "chunk-1", false, false, false, "root");
        assertThat(ask.done()).isEqualTo(ChunkScreenService.Done.CONFIRM);
        assertThat(ask.summary()).isEqualTo(new DocumentSaveService.Summary(1, 0, 1, 0));
        assertThat(snapshot()).isEqualTo(before);

        ChunkScreenService.Result r = screen.delete("latest", "chunk-1", false, true, false, "root");
        assertThat(r.chunks()).isEqualTo(2);
        assertThat(finish(r.taskId()).stage()).isEqualTo("done");
        assertThat(Files.readString(md())).isEqualTo("# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 주간\n\n주간 정리를 합니다.\n");
        assertThat(registry.findByDocId(DOC).orElseThrow().springDocIds()).containsExactly("chunk-0", "chunk-2");
        verify(reuse).markChunksDeleted(List.of("chunk-1"));

        finish(saves.undo(DOC, edits.open(DOC).token(), "root"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("이미 어긋난 청크와 '청크에만'을 고른 저장은 MD 를 건드리지 않고 표식을 남긴다")
    void chunkScreenChunkOnly() throws Exception {
        String md = Files.readString(md());
        ChunkScreenService.Request only = new ChunkScreenService.Request("## 점검\n\n### 매일\n\n청크에만 쓴 글", null, null, true, true);
        assertThat(screen.save("latest", "chunk-1", only, "root").done()).isEqualTo(ChunkScreenService.Done.CHUNK);
        assertThat(firstOf("chunk-1")).as("임베딩은 그대로다").isEqualTo(1f);
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNotNull();

        assertThat(screen.link("latest", "chunk-1")).isEqualTo(ChunkScreenService.Link.DIVERGED);
        assertThat(screen.save("latest", "chunk-1", text("또 고침"), "root").done()).isEqualTo(ChunkScreenService.Done.CHUNK);
        assertThat(screen.delete("latest", "chunk-1", false, false, false, "root").link()).isEqualTo(ChunkScreenService.Link.DIVERGED);
        assertThat(screen.delete("latest", "chunk-1", false, true, false, "root").done()).isEqualTo(ChunkScreenService.Done.CHUNK);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_document_chunks", Integer.class)).isEqualTo(2);
        assertThat(Files.readString(md())).isEqualTo(md);
        assertThat(history.lastBackupName()).isNull();
    }

    @Test
    @DisplayName("고친 것이 없으면 아무것도 쓰지 않고, 요약만 고치면 MD 없이 그 청크만 저장한다")
    void chunkScreenMetaOnly() throws Exception {
        List<String> before = snapshot();
        String same = EditorFixture.CHUNKS.get(1).replace("\n", "\r\n");
        assertThat(screen.save("latest", "chunk-1", text(same), "root").done()).as("줄 끝만 다르다").isEqualTo(ChunkScreenService.Done.NOTHING);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNull();

        Map<String, String> hand = Map.of(MetaKey.CHUNK_CONTEXT, "guide.md > 점검\n새 요약");
        assertThat(screen.save("latest", "chunk-1", new ChunkScreenService.Request(same, hand, null, false, false), "root").done()).isEqualTo(ChunkScreenService.Done.META);
        assertThat(meta("chunk-1", MetaKey.CHUNK_CONTEXT)).isEqualTo("guide.md > 점검\n새 요약");
        verify(reuse, never()).invalidateChunk(any());
        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD);
    }

    @Test
    @DisplayName("그사이 바뀐 본문 · MD 로 옮길 수 없는 수정 · 없는 청크 · 하나뿐인 청크 지우기는 거절하고 잠금을 푼다")
    void chunkScreenRefusals() throws Exception {
        List<String> before = snapshot();
        assertThatThrownBy(() -> screen.save("latest", "chunk-1", new ChunkScreenService.Request(DAILY, null, "옛 해시", false, false), "root")).isInstanceOf(DocumentEditService.ChangedException.class);
        assertThatThrownBy(() -> screen.save("latest", "chunk-1", text("## 점검\n\n### 매일\n\n[이미지: images/none/x.png]"), "root")).hasMessageContaining("사용할 수 없는 그림");
        assertThatThrownBy(() -> screen.save("latest", "chunk-2", text("### 주간\n\n주간 정리를 합니다."), "root")).hasMessageContaining("자동으로 붙는 사본");
        assertThatThrownBy(() -> screen.save("latest", "none", text("x"), "root")).isInstanceOf(DocumentEditService.NotFoundException.class);
        try (DocumentWriteLocks.Lease lease = locks.tryAcquire(DOC)) {
            assertThat(lease).isNotNull();
            assertThatThrownBy(() -> screen.save("latest", "chunk-1", text(DAILY), "root")).isInstanceOf(DocumentSaveService.BusyException.class);
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(locks.isLocked(DOC)).isFalse();

        Files.writeString(md(), "# 안내서\n\n첫 문단입니다.\n");
        screen.delete("latest", "chunk-1", true, true, false, "root");
        screen.delete("latest", "chunk-2", true, true, false, "root");
        assertThatThrownBy(() -> screen.delete("latest", "chunk-0", false, false, false, "root")).hasMessageContaining("하나뿐인 청크");
    }

    @Test
    @DisplayName("변환 MD 가 없는 문서와 레지스트리에 없는 청크는 예전처럼 청크만 다룬다")
    void chunkScreenWithoutMd() throws Exception {
        Files.delete(md());
        assertThat(screen.link("latest", "chunk-1")).isEqualTo(ChunkScreenService.Link.NO_MD);
        assertThat(screen.save("latest", "chunk-1", text(DAILY), "root").done()).isEqualTo(ChunkScreenService.Done.CHUNK);
        registry.remove(DOC, "shared");
        assertThat(screen.link("latest", "chunk-1")).isEqualTo(ChunkScreenService.Link.NONE);
    }

    @Test
    @DisplayName("어긋난 구간을 청크 내용으로 — MD 만 바뀌고 임베딩하지 않는다. 취소하면 처음과 같다")
    void savesRegionToChunks() throws Exception {
        diverge();
        List<String> before = snapshot();
        org.mockito.Mockito.clearInvocations(embedding);
        assertThat(save(resolving(EditPlanner.TO_CHUNKS), true).stage()).isEqualTo("done");
        assertThat(Files.readString(md())).isEqualTo(EditorFixture.MD);
        assertThat(edits.open(DOC).map().regions()).isEmpty();
        assertThat(snapshot().subList(1, before.size())).as("청크·색인은 그대로").isEqualTo(before.subList(1, before.size()));
        verify(embedding, never()).embed(org.mockito.ArgumentMatchers.<List<String>>argThat(l -> l != null && !l.isEmpty()));

        finish(saves.undo(DOC, edits.open(DOC).token(), "root"));
        assertThat(snapshot()).isEqualTo(before);
        assertThat(edits.open(DOC).map().regions()).hasSize(1);
    }

    @Test
    @DisplayName("어긋난 구간을 MD 내용으로 — 그 청크만 같은 id 로 다시 만들고, 손으로 고친 표식을 지운다")
    void savesRegionToMd() throws Exception {
        diverge();
        List<String> before = snapshot();
        String md = Files.readString(md());
        save(resolving(EditPlanner.TO_MD), false);
        assertThat(Files.readString(md())).isEqualTo(md);
        EditorDocument d = edits.open(DOC);
        assertThat(d.map().regions()).isEmpty();
        assertThat(d.chunks()).extracting(AdminService.ChunkRow::id).containsExactly("chunk-0", "chunk-1", "chunk-2");
        assertThat(d.chunks().get(1).fullText()).isEqualTo("## 점검\n\n### 매일\n\nMD 에서만 고친 글입니다.");
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNull();

        finish(saves.undo(DOC, d.token(), "root"));
        assertThat(snapshot()).isEqualTo(before);
        assertThat(meta("chunk-1", MetaKey.EDITED_AT)).isNotNull();
    }

    @Test
    @DisplayName("다른 저장 뒤 — 고치기 전 글이 그대로인 자리에만 앞서 모은 수정을 다시 얹는다")
    void rebase() throws Exception {
        save(draft(new Touch(0, "keep", null, List.of(raw("맨 앞에 넣은 새 문단입니다."))), new Touch(12, "set", raw("주간 정리를 바꿨습니다."), null)), false);
        Touch mine = new Touch(8, "set", raw("매일 세 번 확인합니다."), null);
        Touch clash = new Touch(12, "set", raw("주간 정리를 내가 바꿈"), null);
        DocumentEditService.Rebased r = edits.rebase(edits.open(DOC), List.of(new DocumentEditService.Moved(mine, "매일 **확인**합니다."),
                new DocumentEditService.Moved(clash, "주간 정리를 합니다.")));
        assertThat(r.placed()).singleElement().satisfies(m -> assertThat(m.touch().block()).isEqualTo(10));
        assertThat(r.lost()).singleElement().satisfies(m -> assertThat(m.touch().block()).isEqualTo(12));
    }

    @Test
    @DisplayName("문서를 지우면 편집 이력도 지운다")
    void historyGoesWithDocument() throws Exception {
        save(draft(new Touch(8, "set", raw("매일 두 번 확인합니다."), null)), false);
        registry.remove(DOC, "shared");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_edit", Integer.class)).isZero();
    }
}
