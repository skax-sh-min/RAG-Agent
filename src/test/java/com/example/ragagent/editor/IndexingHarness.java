package com.example.ragagent.editor;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.IndexRequest;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SqliteVecVectorStoreProvider;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.MarkdownCorrectionService;
import com.example.ragagent.service.QuestionReuseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** 색인 전체를 앱과 같은 스키마의 SQLite 파일과 진짜 vec0 위에서 돌리는 테스트의 바탕. 임베딩 모델과 키워드 추출만 가짜고 LLM 은 부르지 않는다. */
abstract class IndexingHarness {

    @TempDir Path data;

    Connection conn;
    JdbcTemplate jdbc;
    KeywordSearchRepository fts;
    DocRegistry registry;
    QuestionReuseService reuse;
    DocumentIndexer indexer;
    CarryOverService carry;
    VectorStoreFacade store;
    MarkdownCorrectionService correction;
    com.example.ragagent.service.DocumentSnapshotService snapshots;
    AppProperties props;
    final DocumentWriteLocks locks = new DocumentWriteLocks();
    final List<String> embedded = new ArrayList<>();
    final List<String> enriched = new ArrayList<>();
    final List<String> messages = new ArrayList<>();

    static String section(String title, String body) {
        return "## " + title + "\n\n" + (body + " ").repeat(12).strip() + "\n\n";
    }

    static final String INTRO = "# 가이드\n\n이 문서는 설치와 운영을 설명한다. 처음부터 차례로 읽는다.\n\n";
    static final String V9 = INTRO + section("설치", "자바를 깔고 경로를 잡는다.") + section("설정", "포트는 8080 이다.") + section("실행", "스크립트를 돌린다.")
            + section("점검", "로그를 본다.");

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
        when(props.chunkSizeSafe()).thenReturn(200);
        when(props.minChunkSizeSafe()).thenReturn(20);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        AppProperties.VectorStoreConfig vs = mock(AppProperties.VectorStoreConfig.class);
        when(vs.type()).thenReturn("sqlite-vec");
        when(props.vectorStoreSafe()).thenReturn(vs);
        when(props.indexingSafe()).thenReturn(new AppProperties.IndexingConfig(1, 2, 10, 1));

        EmbeddingModel embedding = mock(EmbeddingModel.class);
        when(embedding.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> {
            embedded.add(t.toString());
            return new float[] {t.toString().length(), t.hashCode() % 1000, 1, 1};
        }).toList());
        KeywordExtractor keywords = mock(KeywordExtractor.class);
        when(keywords.enrichParallel(anyList(), any(), anyString(), any())).thenAnswer(i -> {
            List<Document> out = new ArrayList<>();
            for (Document d : (List<Document>) i.getArgument(0)) {
                enriched.add(d.getText());
                Map<String, Object> m = new HashMap<>(d.getMetadata());
                m.put(MetaKey.CHUNK_CONTEXT, KeywordExtractor.buildStructuralContext(d) + "\n요약 " + enriched.size());
                m.put(MetaKey.EXCERPT_KEYWORDS, "낱말" + enriched.size());
                out.add(new Document(d.getText(), m));
            }
            return out;
        });
        ObjectMapper json = new ObjectMapper();
        store = spy(new VectorStoreFacade(new SqliteVecVectorStoreProvider(jdbc, embedding, json, props)));
        fts = spy(new KeywordSearchRepository(jdbc));
        ReflectionTestUtils.invokeMethod(fts, "init");
        registry = new DocRegistry(jdbc);
        reuse = mock(QuestionReuseService.class);
        when(reuse.currentChunkHash(any())).thenReturn("h");
        AppProperties.LlmConfig llm = mock(AppProperties.LlmConfig.class);
        when(llm.maxTokens()).thenReturn(4000);
        when(props.llmSafe()).thenReturn(llm);
        correction = spy(new MarkdownCorrectionService(mock(com.example.ragagent.llm.LlmRouter.class), props, new com.example.ragagent.llm.ProviderContextWindows(),
                mock(com.example.ragagent.llm.ThinkingBudget.class)));
        DocumentLoaderService loader = new DocumentLoaderService(null, Optional.empty());
        ChunkSplitter splitter = new ChunkSplitter();
        AdminService admin = new AdminService(Optional.empty(), jdbc, props, json, store, fts, keywords);
        DocumentEditService edits = new DocumentEditService(admin, registry, props, loader, splitter);
        carry = new CarryOverService(edits, registry, store, keywords, correction, loader, props);
        when(props.pptxImageSafe()).thenReturn(new AppProperties.PptxShapeExtractionConfig(30.0, 15.0, false, false));
        indexer = new DocumentIndexer(loader, correction, null, new com.example.ragagent.service.PptxToMarkdownConverter(new com.example.ragagent.service.PptxImageExtractor(props), props), null, null, store, registry, fts, splitter, keywords, props, reuse);
        ReflectionTestUtils.invokeMethod(indexer, "init");
        indexer.setVectorJdbc(jdbc);
        indexer.setWriteLocks(locks);
        ObjectProvider<com.example.ragagent.ingestion.CarryOver> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(carry);
        indexer.setCarryOver(provider);
        snapshots = new com.example.ragagent.service.DocumentSnapshotService(new com.example.ragagent.repository.DocumentSnapshotRepository(jdbc), registry, store, fts, reuse, locks,
                props, json, jdbc);
        ObjectProvider<com.example.ragagent.ingestion.DocumentHistory> history = mock(ObjectProvider.class);
        when(history.getIfAvailable()).thenReturn(snapshots);
        indexer.setHistory(history);
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    IndexRequest request(String filename, String md, String version, List<String> tags) throws Exception {
        Path file = Files.createTempFile(data, "up", ".md");
        Files.writeString(file, md);
        return request(file, filename, version, tags);
    }

    IndexRequest request(Path file, String filename, String version, List<String> tags) {
        return IndexRequest.single(file, filename, version, "shared", tags, false, true, true, (IndexingProgressEvent e) -> {
            if (DocumentIndexer.CARRIED_STAGE.equals(e.stage())) messages.add(e.message());
        });
    }

    DocumentInfo index(String filename, String md, String version) throws Exception {
        return indexer.index(request(filename, md, version, List.of()));
    }

    void forget() {
        embedded.clear();
        enriched.clear();
        messages.clear();
        clearInvocations(reuse, correction);
    }

    List<String> column(String expression, String docId) {
        return jdbc.queryForList("SELECT " + expression + " FROM vec_document_chunks WHERE doc_id = ? ORDER BY CAST(json_extract(metadata,'$.chunk_index') AS INTEGER)",
                String.class, docId);
    }

    static String meta(String key) {
        return "CAST(json_extract(metadata,'$." + key + "') AS TEXT)";
    }

    List<String> everything(String docId) {
        List<String> out = column("spring_doc_id || '|' || content || '|' || metadata || '|' || version", docId);
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || hex(embedding) FROM vec_embeddings WHERE spring_doc_id IN (SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ?)",
                String.class, docId));
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || content FROM chunk_fts WHERE doc_id = ?", String.class, docId));
        return out;
    }

    String md(String docId, String suffix) throws Exception {
        return Files.readString(data.resolve("converted").resolve(docId + suffix));
    }
}
