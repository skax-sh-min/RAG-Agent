package com.example.ragagent.editor;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.ingestion.CarryOver.Previous;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 이전 판에서 이어받아 색인하기 — 앱과 같은 스키마의 SQLite 파일과 진짜 vec0 위에서 색인 전체를 돌린다. 임베딩 모델과 키워드 추출만 가짜다. */
class CarryOverServiceTest {

    @TempDir Path data;

    private Connection conn;
    private JdbcTemplate jdbc;
    private KeywordSearchRepository fts;
    private DocRegistry registry;
    private QuestionReuseService reuse;
    private DocumentIndexer indexer;
    private CarryOverService carry;
    private VectorStoreFacade store;
    private MarkdownCorrectionService correction;
    private final List<String> embedded = new ArrayList<>();
    private final List<String> enriched = new ArrayList<>();
    private final List<String> messages = new ArrayList<>();

    private static String section(String title, String body) {
        return "## " + title + "\n\n" + (body + " ").repeat(12).strip() + "\n\n";
    }

    private static final String INTRO = "# 가이드\n\n이 문서는 설치와 운영을 설명한다. 처음부터 차례로 읽는다.\n\n";
    private static final String V9 = INTRO + section("설치", "자바를 깔고 경로를 잡는다.") + section("설정", "포트는 8080 이다.") + section("실행", "스크립트를 돌린다.")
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

        AppProperties props = mock(AppProperties.class);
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
        indexer = new DocumentIndexer(loader, correction, null, null, null, null, store, registry, fts, splitter, keywords, props, reuse);
        ReflectionTestUtils.invokeMethod(indexer, "init");
        indexer.setVectorJdbc(jdbc);
        indexer.setWriteLocks(new DocumentWriteLocks());
        ObjectProvider<com.example.ragagent.ingestion.CarryOver> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(carry);
        indexer.setCarryOver(provider);
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    private IndexRequest request(String filename, String md, String version, List<String> tags) throws Exception {
        Path file = Files.createTempFile(data, "up", ".md");
        Files.writeString(file, md);
        return IndexRequest.single(file, filename, version, "shared", tags, false, true, true, (IndexingProgressEvent e) -> {
            if (DocumentIndexer.CARRIED_STAGE.equals(e.stage())) messages.add(e.message());
        });
    }

    private DocumentInfo index(String filename, String md, String version) throws Exception {
        return indexer.index(request(filename, md, version, List.of()));
    }

    private void forget() {
        embedded.clear();
        enriched.clear();
        messages.clear();
        clearInvocations(reuse, correction);
    }

    private List<String> column(String expression, String docId) {
        return jdbc.queryForList("SELECT " + expression + " FROM vec_document_chunks WHERE doc_id = ? ORDER BY CAST(json_extract(metadata,'$.chunk_index') AS INTEGER)",
                String.class, docId);
    }

    private static String meta(String key) {
        return "CAST(json_extract(metadata,'$." + key + "') AS TEXT)";
    }

    private List<String> everything(String docId) {
        List<String> out = column("spring_doc_id || '|' || content || '|' || metadata || '|' || version", docId);
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || hex(embedding) FROM vec_embeddings WHERE spring_doc_id IN (SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ?)",
                String.class, docId));
        out.addAll(jdbc.queryForList("SELECT spring_doc_id || content FROM chunk_fts WHERE doc_id = ?", String.class, docId));
        return out;
    }

    private String md(String docId, String suffix) throws Exception {
        return Files.readString(data.resolve("converted").resolve(docId + suffix));
    }

    @Test
    @DisplayName("다른 버전의 새 판 — 바뀐 절의 청크에만 LLM 과 임베딩을 쓰고, 나머지는 맥락 · 키워드 · 벡터를 가져온다. 이전 판은 그대로다")
    void onlyChangedChunksAreMadeAgain() throws Exception {
        String old = indexer.index(request("guide.md", V9, "9.0", List.of("운영"))).docId();
        registry.updateDisplayName(old, "shared", "운영 가이드");
        // 이름을 바꾼 뒤 검색용 글까지 새로 만든 문서처럼
        jdbc.update("UPDATE vec_document_chunks SET metadata = json_set(metadata, '$.doc_name', '운영 가이드', '$.chunk_context', "
                + "replace(json_extract(metadata, '$.chunk_context'), 'guide.md > ', '운영 가이드 > '))");
        registry.markSearchName(old, "운영 가이드");
        List<String> before = everything(old);
        int chunks = column("content", old).size();
        forget();

        DocumentInfo now = index("guide-10.md", V9.replace("8080", "9090"), "10.0");

        assertThat(enriched).hasSize(1).allMatch(t -> t.contains("9090"));
        assertThat(embedded).hasSize(1).allMatch(t -> t.contains("9090"));
        assertThat(everything(old)).as("이전 판").isEqualTo(before);
        assertThat(now.docId()).isNotEqualTo(old);
        assertThat(now.chunks()).isEqualTo(chunks);
        assertThat(now.displayName()).isEqualTo("운영 가이드");
        assertThat(now.tags()).containsExactly("운영");
        assertThat(column(meta("version"), now.docId())).containsOnly("10.0");
        assertThat(column(meta("filename"), now.docId())).containsOnly("guide-10.md");
        assertThat(column(meta("tags"), now.docId())).containsOnly("운영");
        assertThat(column("spring_doc_id", now.docId())).doesNotContainAnyElementsOf(column("spring_doc_id", old));
        // 가져온 맥락 · 키워드 · 벡터
        List<String> was = column(meta("chunk_context"), old), is = column(meta("chunk_context"), now.docId());
        for (int i = 0; i < chunks; i++) if (!column("content", now.docId()).get(i).contains("9090")) assertThat(is.get(i)).isEqualTo(was.get(i));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_embeddings a JOIN vec_document_chunks c ON c.spring_doc_id = a.spring_doc_id WHERE c.doc_id = ? AND a.version = '10.0'",
                Integer.class, now.docId())).isEqualTo(chunks);
        assertThat(registry.families().get(now.docId())).isNotNull().isEqualTo(registry.families().get(old));
        assertThat(md(now.docId(), "_corrected.md")).contains("9090").doesNotContain("8080");
        assertThat(md(now.docId(), "_imported.md")).contains("9090");
        assertThat(messages).singleElement().asString().contains("운영 가이드 (9.0) 에서 이어받음", (chunks - 1) + "개 그대로", "1개 새로 만듦");
    }

    @Test
    @DisplayName("앞에 장이 하나 생긴 새 판 — 뒤 청크는 번호만 바뀌어 LLM 없이 임베딩만 다시 한다")
    void renumberedChunksNeedNoLlm() throws Exception {
        String old = index("guide.md", V9, "9.0").docId();
        forget();

        DocumentInfo now = index("guide.md", V9.replace(section("설치", "자바를 깔고 경로를 잡는다."), section("준비", "계정을 만든다.") + section("설치", "자바를 깔고 경로를 잡는다.")), "10.0");

        assertThat(enriched).allMatch(t -> t.contains("준비"));
        assertThat(column("content", now.docId())).anyMatch(t -> t.contains("## 5. 점검")).noneMatch(t -> t.contains("## 4. 점검"));
        assertThat(column("content", old)).anyMatch(t -> t.contains("## 4. 점검"));
        assertThat(column(meta("chapter_no"), now.docId())).contains("5");
        assertThat(column(meta("chunk_context"), now.docId())).as("맥락은 가져온다").anyMatch(c -> c.contains("점검\n요약"));
        // 청크와 MD 가 이어져 있어 편집 화면에서 바로 열린다
        assertThat(carryBase(now.docId()).map().regions()).isEmpty();
    }

    private EditorDocument carryBase(String docId) {
        return ((DocumentEditService) ReflectionTestUtils.getField(carry, "edits")).open(docId);
    }

    @Test
    @DisplayName("같은 버전에서 새 판으로 바꾸기 — 청크 id 가 이어지고, 옛 문서와 옛 파일은 남지 않고, 내용이 바뀐 청크만 수정됨이다")
    void replacesInTheSameVersion() throws Exception {
        String old = index("guide v1.7.md", V9, "9.0").docId();
        registry.updateEdition(old, "v1.7");
        jdbc.update("INSERT INTO turn_source_ref (turn_id, user_id, thread_id, chunk_id, doc_id, chunk_hash, status) VALUES (1, 'u', 't', ?, ?, 'h', 'active')",
                column("spring_doc_id", old).getFirst(), old);
        List<String> ids = column("spring_doc_id", old);
        String changed = jdbc.queryForObject("SELECT spring_doc_id FROM vec_document_chunks WHERE content LIKE '%8080%'", String.class);
        forget();

        DocumentInfo now = indexer.index(request("guide v1.8.md", V9.replace("8080", "9090").replace(section("점검", "로그를 본다."), ""), "9.0", List.of())
                .from(Previous.AUTO, old));

        assertThat(registry.findByDocId(old)).isEmpty();
        assertThat(column("spring_doc_id", old)).isEmpty();
        assertThat(ids).containsAll(column("spring_doc_id", now.docId()));
        assertThat(registry.findByDocId(now.docId()).orElseThrow().springDocIds()).isEqualTo(column("spring_doc_id", now.docId()));
        assertThat(jdbc.queryForList("SELECT DISTINCT doc_id FROM chunk_fts", String.class)).containsExactly(now.docId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_embeddings", Integer.class)).isEqualTo(now.chunks());
        assertThat(jdbc.queryForObject("SELECT doc_id FROM turn_source_ref", String.class)).isEqualTo(now.docId());
        assertThat(registry.editions().get(now.docId())).isEqualTo("v1.7");
        assertThat(Files.list(data.resolve("converted")).map(f -> f.getFileName().toString()).filter(f -> f.startsWith(old))).isEmpty();
        verify(reuse).invalidateChunkIfHashChanged(changed, "h");
        verify(reuse, never()).invalidateChunkIfHashChanged(ids.getFirst(), "h");
        verify(reuse).carryChunkHash(ids.getFirst(), "h", "h");
        verify(reuse).markChunksDeleted(List.of(ids.getLast()));
    }

    @Test
    @DisplayName("바꾸다 실패하면 옛 문서가 그대로다 — 청크 · 벡터 · FTS · 레지스트리 · 변환 MD")
    void failedReplacementChangesNothing() throws Exception {
        String old = index("guide.md", V9, "9.0").docId();
        List<String> before = everything(old);
        doThrow(new IllegalStateException("디스크")).when(fts).indexChunks(anyList());

        assertThatThrownBy(() -> indexer.index(request("guide.md", V9.replace("8080", "9090"), "9.0", List.of()).from(Previous.AUTO, old))).hasMessage("디스크");

        assertThat(everything(old)).isEqualTo(before);
        assertThat(registry.docIds("shared")).containsExactly(old);
        assertThat(md(old, "_corrected.md")).contains("8080");
    }

    @Test
    @DisplayName("앱에서 고친 글 — 원본이 그대로인 절은 따라오고, 원본도 바뀐 절은 새 원본을 쓰되 고르면 남긴다")
    void editsMadeInTheApp() throws Exception {
        String old = index("guide.md", V9, "9.0").docId();
        Path corrected = data.resolve("converted").resolve(old + "_corrected.md");
        edit(old, corrected, "자바를 깔고 경로를 잡는다. 자바를", "자바 21 을 깔고 경로를 잡는다. 자바를");
        edit(old, corrected, "포트는 8080 이다. 포트는", "포트는 8080(사내는 80) 이다. 포트는");
        forget();

        DocumentInfo now = index("guide.md", V9.replace("8080", "9090"), "10.0");

        assertThat(md(now.docId(), "_corrected.md")).contains("자바 21 을 깔고").contains("9090").doesNotContain("사내는 80");
        assertThat(md(now.docId(), "_imported.md")).as("가져온 그대로의 글에는 앱에서 고친 것이 없다").contains("9090").doesNotContain("자바 21");
        assertThat(messages).singleElement().asString().contains("앱에서 고쳤던 절 1개는 새 원본을 따랐습니다: 설정");

        Path file = Files.writeString(Files.createTempFile(data, "cmp", ".md"), V9.replace("8080", "9090") + section("부록", "표를 싣는다."));
        var report = carry.compare(file, "guide.md", "11.0", true, null, new Previous(old, false, Set.of())).report();
        assertThat(report.edited()).singleElement().satisfies(s -> assertThat(s.heading()).isEqualTo("설정"));
        assertThat(report.added()).extracting(com.example.ragagent.ingestion.CarryOver.Section::heading).containsExactly("부록");

        DocumentInfo kept = indexer.index(request("guide.md", Files.readString(file), "11.0", List.of()).from(new Previous(old, false, Set.of(report.edited().getFirst().key())), null));
        assertThat(md(kept.docId(), "_corrected.md")).contains("자바 21 을 깔고").contains("사내는 80").contains("부록").doesNotContain("9090");
    }

    /** 문서 편집 화면이 저장한 것처럼 — 청크와 변환 MD 를 함께 고친다. */
    private void edit(String docId, Path md, String from, String to) throws Exception {
        String text = Files.readString(md);
        assertThat(text).contains(from);
        Files.writeString(md, text.replaceFirst(java.util.regex.Pattern.quote(from), to));
        assertThat(jdbc.update("UPDATE vec_document_chunks SET content = replace(content, ?, ?) WHERE doc_id = ? AND content LIKE ?", from, to, docId, "%" + from + "%")).isEqualTo(1);
    }

    @Test
    @DisplayName("닮은 문서가 없거나 이어받지 않기로 했으면 전체를 새로 색인한다")
    void fullIndexWhenNothingToCarry() throws Exception {
        index("guide.md", V9, "9.0");
        forget();

        DocumentInfo other = index("other.md", "# 요금\n\n" + section("단가", "표를 본다.") + section("할인", "조건을 본다.") + section("청구", "월말에 보낸다."), "10.0");
        assertThat(enriched).hasSize(other.chunks());
        assertThat(messages).isEmpty();
        assertThat(registry.families()).isEmpty();
        assertThat(md(other.docId(), "_imported.md")).isEqualTo(md(other.docId(), "_corrected.md"));
        forget();

        DocumentInfo off = indexer.index(request("guide.md", V9, "10.0", List.of()).from(Previous.NONE, null));
        assertThat(enriched).hasSize(off.chunks());
        assertThat(messages).isEmpty();
    }

    @Test
    @DisplayName("같은 파일을 다시 올려도 이어받는다. 같은 버전의 문서에서 이어받아 따로 올릴 수도 있고, 그때는 같은 문서로 잇지 않는다")
    void uploadedAgainOrBesideTheOldOne() throws Exception {
        String old = index("guide.md", V9, "9.0").docId();
        String next = V9.replace("8080", "9090");
        String first = index("guide.md", next, "10.0").docId();
        forget();

        DocumentInfo again = index("guide.md", next, "10.0");

        assertThat(again.docId()).isEqualTo(first);
        assertThat(enriched).hasSize(1);
        assertThat(column("content", first)).hasSize(again.chunks());
        assertThat(registry.families()).containsOnlyKeys(old, first);
        forget();

        DocumentInfo beside = indexer.index(request("guide copy.md", next, "9.0", List.of()).from(new Previous(old, false, Set.of()), null));
        assertThat(enriched).hasSize(1);
        assertThat(registry.docIds("shared")).containsExactlyInAnyOrder(old, first, beside.docId());
        assertThat(registry.families()).containsOnlyKeys(old, first);
    }

    @Test
    @DisplayName("견주기는 아무것도 남기지 않고, 같은 버전의 닮은 문서를 새 판으로 바꿀 만한 것으로 알려 준다")
    void comparingLeavesNothingBehind() throws Exception {
        String old = index("guide.md", V9, "9.0").docId();
        List<String> before = everything(old);
        List<Path> files = tree();
        forget();
        Path file = data.resolveSibling("up-" + System.nanoTime() + ".md");
        Files.writeString(file, V9.replace("8080", "9090"));
        try {
            var same = carry.compare(file, "guide v2.md", "9.0", true, null, Previous.AUTO);
            assertThat(same.replace().docId()).isEqualTo(old);
            assertThat(same.report()).as("다른 버전에는 이어받을 문서가 없다").isNull();
            assertThat(carry.compare(file, "guide v2.md", "9.0", true, old, Previous.AUTO).report().remade()).isEqualTo(1);
            assertThat(carry.compare(file, "guide.txt", "9.0", true, null, Previous.AUTO).report()).isNull();
        } finally {
            Files.delete(file);
        }

        assertThat(tree()).isEqualTo(files);
        assertThat(everything(old)).isEqualTo(before);
        assertThat(embedded).isEmpty();
        assertThat(enriched).isEmpty();
    }

    private List<Path> tree() throws Exception {
        try (var s = Files.walk(data)) {
            return s.filter(p -> !p.getFileName().toString().startsWith("memory.db")).sorted().toList();
        }
    }
}
