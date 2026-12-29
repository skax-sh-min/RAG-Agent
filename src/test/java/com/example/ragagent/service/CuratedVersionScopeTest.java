package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.CuratedQaRepository;
import com.example.ragagent.repository.CuratedSubmissionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.context.MessageSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 큐레이션 항목은 적용 버전으로 묻는 검색에만 나온다 (DOCUMENT_VERSION_DESIGN §6.3). */
class CuratedVersionScopeTest {

    @TempDir
    Path dir;
    private CuratedQaRepository curated;
    private RagService rag;
    private HybridSearchService hybrid;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = SqliteTestDatabase.open(dir.resolve("scope.db"));
        curated = new CuratedQaRepository(jdbc);
        rag = mock(RagService.class);
        when(rag.searchBatch(anyString(), any(), anyString(), anyInt())).thenReturn(List.of(List.of()));
        AppProperties props = mock(AppProperties.class);
        when(props.searchCuratedQaEnabledSafe()).thenReturn(true);
        when(props.searchHybridEnabledSafe()).thenReturn(true);
        when(props.searchCuratedQaWeightSafe()).thenReturn(1.0);
        when(props.searchRrfKSafe()).thenReturn(60);
        when(props.searchCuratedQaMinSimilaritySafe()).thenReturn(0.5);
        MessageSource messages = mock(MessageSource.class);
        when(messages.getMessage(anyString(), any(), any(Locale.class))).thenReturn("{query} {number}");
        hybrid = new HybridSearchService(mock(LlmRouter.class), rag, props, messages);
        hybrid.setCuratedRepository(curated);
    }

    private static Document hit(long rowId, double score) {
        return Document.builder().id("curated-" + rowId).text("vpn 설정 방법 " + rowId)
                .metadata(Map.of(MetaKey.DOC_ID, CuratedQaService.curatedDocId(rowId), MetaKey.CHUNK_INDEX, 0, MetaKey.DOC_TYPE, "curated_qa"))
                .score(score).build();
    }

    private List<String> search(String version) {
        return hybrid.search(new HybridSearchService.SearchRequest("u", version, "vpn 설정", "vpn 설정", "vpn 설정",
                List.of(), Set.of(), Optional.empty(), 3, false)).candidates().stream().map(Document::getId).toList();
    }

    private long entry(String scope) {
        long id = curated.insertManual(1L, "u", "vpn 설정", "본문", null, null, null);
        curated.updateScope(id, scope);
        return id;
    }

    @Test
    @DisplayName("벡터로 찾은 것도 키워드로만 찾은 것도 다른 버전의 항목은 빠지고, 적용 버전이 없으면 모든 버전에 나온다")
    void onlyEntriesOfTheAskedVersion() {
        long all = entry(null);
        long nine = entry("9.0");
        long both = entry("9.0\n10.0");
        long keywordOnly = entry("10.0");
        when(rag.search(anyString(), anyString(), eq(CuratedQaService.CURATED_VERSION), anyInt()))
                .thenReturn(List.of(hit(all, 0.9), hit(nine, 0.8), hit(both, 0.7)));
        when(rag.keywordSearch(eq(CuratedQaService.CURATED_VERSION), anyString(), anyInt())).thenReturn(List.of(hit(keywordOnly, 0)));

        assertThat(search("9.0")).containsExactlyInAnyOrder("curated-" + all, "curated-" + nine, "curated-" + both);
        assertThat(search("10.0")).containsExactlyInAnyOrder("curated-" + all, "curated-" + both, "curated-" + keywordOnly);
        assertThat(search("11.0")).containsExactly("curated-" + all);
    }

    @Test
    @DisplayName("버전이 둘 이상이면 넉넉히 받아, 다른 버전의 항목이 자리를 다 차지하지 않는다")
    void otherVersionsDoNotCrowdOut() {
        DocumentVersions versions = mock(DocumentVersions.class);
        when(versions.multiple()).thenReturn(true);
        hybrid.setDocumentVersions(versions);
        List<Document> hits = new ArrayList<>();
        for (int i = 0; i < 4; i++) hits.add(hit(entry("9.0"), 0.9 - i * 0.01));
        long ten = entry("10.0");
        hits.add(hit(ten, 0.6));
        when(rag.search(anyString(), anyString(), eq(CuratedQaService.CURATED_VERSION), anyInt()))
                .thenAnswer(inv -> hits.subList(0, Math.min(hits.size(), inv.<Integer>getArgument(3))));

        assertThat(search("10.0")).containsExactly("curated-" + ten);
    }

    @Test
    @DisplayName("한 제안에서 나온 항목은 적용 버전이 함께 바뀐다")
    void scopeOfOneSubmissionMovesTogether() {
        CuratedQaService service = new CuratedQaService(curated, null, null, null, null, null);
        long a = curated.insertManual(7L, "u", "q", "a1", null, null, null);
        long b = curated.insertManual(7L, "u", "q", "a2", null, null, null);
        long other = curated.insertManual(8L, "u", "q", "a3", null, null, null);

        assertThat(service.updateScope(a, "9.0")).isTrue();

        assertThat(curated.scopesOf(List.of(a, b, other))).containsOnlyKeys(a, b);
        assertThat(curated.findById(b).orElseThrow().docVersionList()).containsExactly("9.0");
        assertThat(service.updateScope(999L, "9.0")).isFalse();
    }

    @Test
    @DisplayName("제안은 적용 버전을 들고 있다가 읽을 때 돌려준다")
    void submissionKeepsItsScope() {
        CuratedSubmissionRepository repo = new CuratedSubmissionRepository(SqliteTestDatabase.jdbc(dir.resolve("scope.db")));
        long id = repo.insert("u", "제목", "본문", null);
        assertThat(repo.findById(id).orElseThrow().docVersionList()).isEmpty();
        repo.updateScope(id, "9.0, 패치\n10.0");
        assertThat(repo.findById(id).orElseThrow().docVersionList()).containsExactly("9.0, 패치", "10.0");
    }
}
