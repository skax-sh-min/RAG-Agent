package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.SqliteVecVectorStoreProvider;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.QuestionReuseRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 문서 이름 바꾸기 (DOCUMENT_VERSION_DESIGN §5) — 진짜 vec0 · FTS5 · 재사용 스냅샷 위에서. 확장을 넣지 않은 빌드나 번들하지 않는 플랫폼에서는 건너뛴다.
 */
class DocumentRenameServiceTest {

    private static final String DOC = "guide_v1.7.md_12345678";
    private static final String OTHER = "other.md_87654321";

    @TempDir
    Path data;

    private Connection conn;
    private JdbcTemplate jdbc;
    private DocRegistry registry;
    private AdminService admin;
    private QuestionReuseService reuse;
    private DocumentWriteLocks locks;
    private IndexingProgressService progress;
    private DocumentRenameService service;
    /** 임베딩을 요청할 때마다 부른다 — 실패나 그사이의 변경을 흉내 낸다. */
    private final AtomicReference<Runnable> onEmbed = new AtomicReference<>(() -> {});
    private final List<List<?>> embedded = new ArrayList<>();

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
        when(props.sseTimeoutMs()).thenReturn(60_000L);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        AppProperties.VectorStoreConfig vs = mock(AppProperties.VectorStoreConfig.class);
        when(vs.type()).thenReturn("sqlite-vec");
        when(props.vectorStoreSafe()).thenReturn(vs);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(i -> {
            List<?> texts = i.getArgument(0);
            onEmbed.get().run();
            embedded.add(texts);
            return texts.stream().map(t -> vectorOf(t.toString())).toList();
        });
        when(model.embed(anyString())).thenAnswer(i -> vectorOf(i.getArgument(0)));

        ObjectMapper json = new ObjectMapper();
        VectorStoreFacade vectors = new VectorStoreFacade(new SqliteVecVectorStoreProvider(jdbc, model, json, props));
        KeywordSearchRepository fts = new KeywordSearchRepository(jdbc);
        ReflectionTestUtils.invokeMethod(fts, "init");
        registry = new DocRegistry(jdbc);
        reuse = new QuestionReuseService(new QuestionReuseRepository(jdbc, jdbc), registry);
        admin = new AdminService(Optional.empty(), jdbc, props, json, vectors, fts, mock(KeywordExtractor.class), reuse, registry);
        locks = new DocumentWriteLocks();
        progress = new IndexingProgressService(props);
        RagService rag = new RagService(null, registry, vectors, fts, props, mock(DocumentBackupCleaner.class));
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        service = new DocumentRenameService(registry, vectors, fts, reuse, locks, rag, progress, messages, jdbc);

        for (String doc : List.of(DOC, OTHER)) {
            String file = DocRegistry.filenameFromDocId(doc);
            List<Document> docs = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String heading = i == 0 ? "" : "절 " + i;
                Map<String, Object> m = new HashMap<>(Map.of(MetaKey.DOC_ID, doc, MetaKey.FILENAME, file, MetaKey.VERSION, "latest", MetaKey.CHUNK_INDEX, i,
                        MetaKey.HEADING, heading, MetaKey.EXCERPT_KEYWORDS, "낱말", MetaKey.TAGS, "운영",
                        MetaKey.CHUNK_CONTEXT, file + (heading.isEmpty() ? "" : " > " + heading) + "\n요약 " + i));
                docs.add(SearchTextBuilder.precompute(new Document(doc + "-" + i, "본문 " + i + " " + file.length(), m)));
            }
            vectors.add("shared", "latest", docs);
            fts.indexChunks(docs);
            registry.put(doc, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry("sha", "latest", "2026-12-01T00:00:00Z", 3,
                    docs.stream().map(Document::getId).toList(), List.of(), 0));
        }
        embedded.clear();
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    private static float[] vectorOf(String text) {
        int h = text.hashCode();
        return new float[] {1 + (h & 0xff), 1 + (h >> 8 & 0xff), 1 + (h >> 16 & 0xff), 1 + (h >>> 24)};
    }

    private List<String> contexts(String doc) {
        return jdbc.queryForList("SELECT json_extract(metadata, '$.chunk_context') FROM vec_document_chunks WHERE doc_id = ? ORDER BY spring_doc_id", String.class, doc);
    }

    private List<String> names(String doc) {
        return jdbc.queryForList("SELECT DISTINCT json_extract(metadata, '$.doc_name') FROM vec_document_chunks WHERE doc_id = ?", String.class, doc);
    }

    /** 이름과 맥락을 뺀 청크의 모든 것. */
    private List<String> bodies() {
        return jdbc.queryForList("SELECT spring_doc_id || content || version || json_remove(metadata, '$.doc_name', '$.chunk_context') FROM vec_document_chunks ORDER BY 1", String.class);
    }

    private List<String> vectors(String doc) {
        return jdbc.queryForList("SELECT hex(e.embedding) FROM vec_embeddings e WHERE e.spring_doc_id LIKE ? ORDER BY e.spring_doc_id", String.class, doc + "%");
    }

    private IndexingProgressEvent finish(String task) throws Exception {
        assertThat(task).isNotNull();
        for (int i = 0; i < 500; i++) {
            IndexingProgressEvent e = progress.status(task);
            if (List.of("done", "error", "cancelled").contains(e.stage())) return e;
            Thread.sleep(10);
        }
        throw new AssertionError("끝나지 않았다: " + progress.status(task));
    }

    private DocumentInfo rename(String name, String edition) {
        return service.rename("u", DOC, name, edition);
    }

    @Test
    @DisplayName("이름은 바로 바뀐다 — 레지스트리와 청크의 사본. 임베딩은 부르지 않고, 검색용 글은 옛 이름으로 남았다고 말한다")
    void nameChangesAtOnce() {
        List<String> before = vectors(DOC);
        DocumentInfo doc = rename("  개발\n가이드  ", " v1.7 ");

        assertThat(doc.displayName()).as("줄바꿈은 공백으로 — 이름은 검색용 글의 첫 줄이다").isEqualTo("개발 가이드");
        assertThat(doc.edition()).isEqualTo("v1.7");
        assertThat(doc.filename()).isEqualTo("guide_v1.7.md");
        assertThat(names(DOC)).containsExactly("개발 가이드");
        assertThat(names(OTHER)).containsOnlyNulls();
        assertThat(contexts(DOC).getFirst()).startsWith("guide_v1.7.md");
        assertThat(embedded).isEmpty();
        assertThat(vectors(DOC)).isEqualTo(before);
        assertThat(service.outdated()).containsExactly(DOC);
    }

    @Test
    @DisplayName("검색용 글 — 첫 줄의 이름만 바뀌고 본문 · 요약 · 태그 · 다른 문서는 그대로다. 재사용 스냅샷은 '수정됨'이 되지 않는다")
    void refreshChangesOnlyTheFirstLine() throws Exception {
        jdbc.update("INSERT INTO turn_source_ref(turn_id, chunk_id, user_id, thread_id, doc_id, chunk_hash, status) VALUES (1, ?, 'u', 't', ?, ?, 'active')",
                DOC + "-1", DOC, reuse.currentChunkHash(DOC + "-1"));
        List<String> bodies = bodies(), otherVectors = vectors(OTHER);
        rename("개발 가이드", null);

        IndexingProgressEvent end = finish(service.refresh(List.of(DOC), Locale.KOREAN));

        assertThat(end.stage()).isEqualTo("done");
        assertThat(end.message()).contains("문서 1개").contains("청크 3개");
        assertThat(contexts(DOC)).containsExactly("개발 가이드\n요약 0", "개발 가이드 > 절 1\n요약 1", "개발 가이드 > 절 2\n요약 2");
        assertThat(bodies()).isEqualTo(bodies);
        assertThat(vectors(OTHER)).isEqualTo(otherVectors);
        assertThat(vectors(DOC)).hasSize(3);
        assertThat(embedded).as("하나씩 보낸다").hasSize(3).allSatisfy(t -> assertThat(t).hasSize(1));
        assertThat(jdbc.queryForList("SELECT content FROM chunk_fts WHERE doc_id = ? ORDER BY spring_doc_id", String.class, DOC))
                .allSatisfy(c -> assertThat(c).startsWith("개발 가이드"));
        assertThat(service.outdated()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT chunk_hash FROM turn_source_ref", String.class)).isEqualTo(reuse.currentChunkHash(DOC + "-1"));
        assertThat(jdbc.queryForObject("SELECT status FROM turn_source_ref", String.class)).isEqualTo("active");
        assertThat(service.refresh(List.of(DOC), Locale.KOREAN)).as("고칠 것이 없다").isNull();
    }

    @Test
    @DisplayName("이름을 지우면 원본 파일명으로 돌아간다 — 검색용 글도")
    void clearingTheNameGoesBack() throws Exception {
        List<String> contexts = contexts(DOC), vectors = vectors(DOC);
        rename("개발 가이드", "v1.7");
        finish(service.refresh(List.of(DOC), Locale.KOREAN));
        assertThat(rename("guide_v1.7.md", "").displayName()).as("원본 파일명과 같은 이름은 없는 것이다").isNull();
        assertThat(rename("", null).edition()).isNull();
        assertThat(names(DOC)).containsOnlyNulls();
        finish(service.refresh(List.of(DOC), Locale.KOREAN));
        assertThat(contexts(DOC)).isEqualTo(contexts);
        assertThat(vectors(DOC)).isEqualTo(vectors);
    }

    @Test
    @DisplayName("임베딩이 실패하면 옛 벡터와 색인이 그대로 남고, 다시 하면 이어진다 — 이름을 그사이 또 바꿨어도")
    void embeddingFailureKeepsTheOldIndex() throws Exception {
        List<String> contexts = contexts(DOC), vectors = vectors(DOC);
        rename("이름 A", null);
        onEmbed.set(() -> {
            if (embedded.size() == 2) throw new IllegalStateException("연결 거부");
        });
        IndexingProgressEvent end = finish(service.refresh(List.of(DOC), Locale.KOREAN));
        assertThat(end.stage()).isEqualTo("error");
        assertThat(end.message()).contains("연결 거부").contains("옛 이름으로 계속됩니다");
        assertThat(contexts(DOC)).isEqualTo(contexts);
        assertThat(vectors(DOC)).isEqualTo(vectors);
        assertThat(service.outdated()).containsExactly(DOC);

        onEmbed.set(() -> {});
        rename("이름 B", null);
        assertThat(finish(service.refresh(List.of(DOC), Locale.KOREAN)).stage()).isEqualTo("done");
        assertThat(contexts(DOC).get(1)).isEqualTo("이름 B > 절 1\n요약 1");
    }

    @Test
    @DisplayName("임베딩하는 사이 고친 청크를 옛 글로 덮지 않는다 — 그 청크만 새 글로 다시 한다. 그사이 지운 청크는 되살아나지 않는다")
    void keepsAConcurrentEdit() throws Exception {
        rename("개발 가이드", null);
        onEmbed.set(() -> {
            if (embedded.size() != 2) return;
            admin.updateChunk("latest", DOC + "-0", "그사이 고친 본문", Map.of());
            admin.deleteChunk("latest", DOC + "-2");
        });
        assertThat(finish(service.refresh(List.of(DOC), Locale.KOREAN)).stage()).isEqualTo("done");
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, DOC + "-0")).isEqualTo("그사이 고친 본문");
        assertThat(jdbc.queryForObject("SELECT content FROM chunk_fts WHERE spring_doc_id = ?", String.class, DOC + "-0")).isEqualTo("개발 가이드\n요약 0\n\n그사이 고친 본문");
        assertThat(contexts(DOC)).containsExactly("개발 가이드\n요약 0", "개발 가이드 > 절 1\n요약 1");
        assertThat(service.outdated()).isEmpty();
    }

    @Test
    @DisplayName("손으로 고친 첫 줄은 건드리지 않는다")
    void leavesHandWrittenContextAlone() throws Exception {
        admin.updateChunk("latest", DOC + "-0", null, Map.of(MetaKey.CHUNK_CONTEXT, "관리자가 쓴 설명"));
        rename("개발 가이드", null);
        finish(service.refresh(List.of(DOC), Locale.KOREAN));
        assertThat(contexts(DOC).getFirst()).isEqualTo("관리자가 쓴 설명");
        assertThat(service.outdated()).isEmpty();
    }

    @Test
    @DisplayName("다른 작업이 쥔 문서의 이름은 바꾸지 않는다 — 색인이 끝나며 옛 이름을 되돌린다")
    void refusesWhileBusy() {
        try (var held = locks.tryAcquire(DOC)) {
            assertThat(held).isNotNull();
            assertThatThrownBy(() -> rename("개발 가이드", null)).isInstanceOf(DocumentBusyException.class);
        }
        assertThat(registry.findByDocId(DOC).orElseThrow().displayName()).isNull();
        assertThatThrownBy(() -> rename("가".repeat(201), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rename("이름", "v".repeat(31))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.rename("u", "없는 문서", "이름", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("여러 문서 — 한 작업이 차례로 한다. 도는 사이 더 부탁한 문서도 그 작업에 더해진다")
    void oneTaskForMany() throws Exception {
        rename("이름 하나", null);
        AtomicReference<String> second = new AtomicReference<>();
        onEmbed.set(() -> {
            if (embedded.isEmpty()) {
                service.rename("u", OTHER, "이름 둘", null);
                second.set(service.refresh(List.of(OTHER), Locale.KOREAN));
            }
        });
        String first = service.refresh(List.of(DOC), Locale.KOREAN);
        assertThat(finish(first).message()).contains("문서 2개").contains("청크 6개");
        assertThat(second.get()).isEqualTo(first);
        assertThat(contexts(OTHER).get(2)).isEqualTo("이름 둘 > 절 2\n요약 2");
        assertThat(service.outdated()).isEmpty();
    }

    @Test
    @DisplayName("기존 배포 — 이름이 있는데 청크에 사본이 없으면 기동 때 채운다. 두 번째 기동은 할 일이 없다")
    void copiesMissingNamesAtStartup() {
        jdbc.update("UPDATE doc_registry SET display_name = '예전에 붙인 이름' WHERE doc_id = ?", DOC);
        service.copyMissingNames();
        assertThat(names(DOC)).containsExactly("예전에 붙인 이름");
        assertThat(names(OTHER)).containsOnlyNulls();
        assertThat(embedded).isEmpty();
        assertThat(service.outdated()).as("검색용 글은 저절로 고치지 않고 알린다").containsExactly(DOC);
        service.copyMissingNames();
        assertThat(names(DOC)).containsExactly("예전에 붙인 이름");
    }

    @Test
    @DisplayName("이름을 바꾸기 전에 만든 수정안을 적용해도 옛 이름이 되살아나지 않는다")
    void olderProposalsUseTheCurrentName() throws Exception {
        String chunk = DOC + "-1", before = admin.getChunk("latest", chunk).fullText();
        rename("개발 가이드", null);
        finish(service.refresh(List.of(DOC), Locale.KOREAN));
        assertThat(admin.applyChunkEdit("latest", chunk, "고친 본문", Map.of(MetaKey.CHUNK_CONTEXT, "guide_v1.7.md > 절 1\n새 요약"),
                com.example.ragagent.model.TextHash.sha256(before))).isEqualTo(AdminService.ApplyOutcome.APPLIED);
        assertThat(contexts(DOC).get(1)).isEqualTo("개발 가이드 > 절 1\n새 요약");
    }
}
