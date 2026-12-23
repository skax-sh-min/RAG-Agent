package com.example.ragagent.ingestion;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecSchemaInitializer;
import com.example.ragagent.config.VecExtension;
import com.example.ragagent.model.MetaKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 버전이 섞이지 않는다 — 진짜 vec0 위에서. 확장을 넣지 않은 빌드나 번들하지 않는 플랫폼에서는 건너뛴다. */
class VersionPartitionTest {

    @TempDir Path data;

    private Connection conn;
    private JdbcTemplate jdbc;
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
        jdbc.execute(SqliteVecSchemaInitializer.embeddingTableDdl(4));
        AppProperties props = mock(AppProperties.class);
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(null, null, null, 4, 10, 120, true, 0, List.of(), 1));
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(i -> ((List<?>) i.getArgument(0)).stream().map(t -> new float[] {1, 0, 0, 0}).toList());
        when(model.embed(anyString())).thenReturn(new float[] {1, 0, 0, 0});
        store = new VectorStoreFacade(new SqliteVecVectorStoreProvider(jdbc, model, new ObjectMapper(), props));
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null) conn.close();
    }

    private void add(String partition, String docId, String version, String text) {
        store.add("shared", partition, List.of(Document.builder().id("id-" + docId).text(text)
                .metadata(Map.of(MetaKey.DOC_ID, docId, MetaKey.VERSION, version)).build()));
        new DocRegistry(jdbc).put(docId, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry("sha", version, "2026-12-23T00:00:00Z", 1, List.of("id-" + docId), List.of()));
    }

    private List<String> found(String version) {
        return store.search("shared", "포트", version, 9).stream().map(Document::getText).sorted().toList();
    }

    @Test
    @DisplayName("한글·공백이 든 버전의 문서는 그 버전에서만 나온다")
    void versionsStayApart() {
        add("latest", "a.md", "latest", "운영 8080");
        add("개발", "b.md", "개발", "개발 9090");
        add("v1.0 (초안)", "c.md", "v1.0 (초안)", "초안 7070");

        assertThat(found("latest")).containsExactly("운영 8080");
        assertThat(found("개발")).containsExactly("개발 9090");
        assertThat(found("v1.0 (초안)")).containsExactly("초안 7070");
    }

    @Test
    @DisplayName("예전에 latest 에 들어간 벡터를 기동 때 제 버전으로 옮긴다 — 다른 것은 건드리지 않는다")
    void movesMisplacedVectors() {
        add("latest", "a.md", "latest", "운영 8080");
        add("latest", "b.md", "개발", "개발 9090");       // 고치기 전의 모양: 레지스트리는 '개발', 벡터는 latest
        assertThat(found("latest")).hasSize(2);

        VersionPartitionRepair repair = new VersionPartitionRepair(jdbc);
        repair.repair();
        repair.repair();

        assertThat(found("latest")).containsExactly("운영 8080");
        assertThat(found("개발")).containsExactly("개발 9090");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_embeddings", Integer.class)).isEqualTo(2);
    }
}
