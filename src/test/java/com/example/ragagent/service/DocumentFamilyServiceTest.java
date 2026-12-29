package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.service.DocumentFamilyService.Candidate;
import com.example.ragagent.service.DocumentFamilyService.Comparison;
import com.example.ragagent.service.DocumentFamilyService.Doc;
import com.example.ragagent.service.DocumentFamilyService.Linked;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersionService.Why;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 버전이 다른 같은 문서 찾기와 잇기 (DOCUMENT_VERSION_DESIGN §7.1). */
class DocumentFamilyServiceTest {

    @TempDir
    Path data;

    private JdbcTemplate jdbc;
    private DocRegistry registry;
    private KeywordSearchRepository keywords;
    private DocumentRenameService names;
    private DocumentFamilyService service;

    @BeforeEach
    void open() throws IOException {
        jdbc = SqliteTestDatabase.open(data.resolve("memory.db"));
        registry = new DocRegistry(jdbc);
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        keywords = mock(KeywordSearchRepository.class);
        when(keywords.updateDocTags(any(), any())).thenReturn(1);
        RagService rag = new RagService(mock(DocumentIndexer.class), registry, mock(VectorStoreFacade.class), keywords, props, mock(DocumentBackupCleaner.class));
        names = mock(DocumentRenameService.class);
        service = new DocumentFamilyService(registry, rag, names, props);
        Files.createDirectories(data.resolve("converted"));
    }

    private static int next = 10_000_000;

    /** @param md {@code null} 이면 변환 MD 가 없는 문서(스캔 PDF) */
    private String document(String version, String filename, String md) throws IOException {
        String id = filename + "_" + version.replace(".", "") + "-" + ++next;
        registry.put(id, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry("sha" + next, version, "2026-01-01T00:00:00Z", 3, List.of("c" + next), List.of()));
        if (md != null) Files.writeString(data.resolve("converted").resolve(id + ".md"), md);
        return id;
    }

    /** 주제마다 다른 소제목 {@code n} 개. */
    private static String md(String title, String topic, int from, int to) {
        return "# " + title + "\n" + IntStream.range(from, to).mapToObj(i -> "## " + (i - from + 1) + ". " + topic + " " + i + "\n본문\n").collect(Collectors.joining());
    }

    private static List<String> pairs(Comparison c) {
        return c.candidates().stream().map(x -> x.pair().left().filename() + "=" + x.pair().right().filename() + " " + x.percent()).toList();
    }

    private static List<String> files(List<Doc> docs) {
        return docs.stream().map(Doc::filename).toList();
    }

    @Test
    @DisplayName("소제목이 가장 많이 겹치는 문서를 후보로 — 이름이 비슷한 다른 문서가 아니다. 겹침이 적으면 후보가 아니다")
    void findsTheSameDocumentByHeadings() throws IOException {
        document("9.0", "framework-batch-fio.md", md("배치 9.0", "파일", 0, 20));
        document("9.0", "framework-batch-mem.md", md("배치 9.0", "메모리", 0, 20));
        document("9.0", "old-only.md", md("없어진 것", "옛것", 0, 20));
        document("10.0", "framework-batch-fio-new.md", md("배치 10.0", "메모리", 5, 25));      // 이름은 fio 인데 내용은 mem
        document("10.0", "new-only.md", md("새것", "새것", 0, 20));
        document("10.0", "little.md", md("조금", "파일", 17, 37));                             // 겹침 3/37

        Comparison c = service.compare("9.0", "10.0");

        assertThat(pairs(c)).containsExactly("framework-batch-mem.md=framework-batch-fio-new.md 60");
        assertThat(c.candidates().getFirst().preselected()).isTrue();
        assertThat(files(c.onlyLeft())).containsExactly("framework-batch-fio.md", "old-only.md");
        assertThat(files(c.onlyRight())).containsExactly("little.md", "new-only.md");
        assertThat(c.linked()).isEmpty();
    }

    @Test
    @DisplayName("한 문서는 한 후보에만 — 많이 겹치는 짝부터")
    void oneCandidateEach() throws IOException {
        document("9.0", "a.md", md("A", "공통", 0, 10));
        document("9.0", "b.md", md("B", "공통", 5, 15));
        document("10.0", "b2.md", md("B2", "공통", 5, 15));
        document("10.0", "a2.md", md("A2", "공통", 1, 10));
        assertThat(pairs(service.compare("9.0", "10.0"))).containsExactly("b.md=b2.md 100", "a.md=a2.md 90");
    }

    @Test
    @DisplayName("소제목이 없는 문서는 원본 파일명이 같을 때만 후보다 — 미리 골라 두지는 않는다")
    void sameFilenameWithoutHeadings() throws IOException {
        document("9.0", "scan.pdf", null);
        document("9.0", "note.md", "본문뿐이다");
        document("10.0", "scan.pdf", null);
        document("10.0", "note2.md", "본문뿐이다");
        Comparison c = service.compare("9.0", "10.0");
        assertThat(pairs(c)).containsExactly("scan.pdf=scan.pdf 0");
        assertThat(c.candidates()).allSatisfy(x -> assertThat(x.sameFile() && !x.preselected()).isTrue());
    }

    @Test
    @DisplayName("교정한 MD 를 먼저 보고, MD 가 바뀌면 다시 읽는다")
    void readsTheCurrentMarkdown() throws IOException {
        document("9.0", "a.md", md("A", "주제", 0, 10));
        String b = document("10.0", "b.md", md("B", "다른", 0, 10));
        assertThat(service.compare("9.0", "10.0").candidates()).isEmpty();
        Files.writeString(data.resolve("converted").resolve(b + "_corrected.md"), md("B", "주제", 0, 10));
        assertThat(pairs(service.compare("9.0", "10.0"))).containsExactly("a.md=b.md 100");
    }

    @Test
    @DisplayName("이으면 후보에서 이은 문서로 옮겨 가고, 끊으면 돌아온다. 목록에는 상대 문서가 보인다")
    void linkAndUnlink() throws IOException {
        String a = document("9.0", "a.md", md("A", "주제", 0, 10)), b = document("10.0", "a.md", md("A", "주제", 0, 10));
        registry.updateDisplayName(b, DocRegistry.SHARED, "안내서");
        service.link(a, b);
        Comparison c = service.compare("9.0", "10.0");
        assertThat(c.candidates()).isEmpty();
        assertThat(c.linked()).hasSize(1);
        assertThat(service.compare("10.0", "9.0").linked().getFirst().left().docId()).as("거꾸로 견줘도 같다").isEqualTo(b);
        RagService rag = new RagService(mock(DocumentIndexer.class), registry, mock(VectorStoreFacade.class), keywords, mockProps(), mock(DocumentBackupCleaner.class));
        assertThat(service.partners(rag.listDocuments("u"))).containsEntry(a, List.of("10.0 · 안내서")).containsEntry(b, List.of("9.0 · a.md"));

        service.unlink(b);
        assertThat(service.compare("9.0", "10.0").candidates()).hasSize(1);
        assertThat(service.partners(rag.listDocuments("u"))).as("홀로 남은 문서는 이은 것이 아니다").isEmpty();
    }

    private AppProperties mockProps() {
        AppProperties p = mock(AppProperties.class);
        when(p.dataDir()).thenReturn(data.toString());
        return p;
    }

    @Test
    @DisplayName("세 버전 — 따로 이은 두 묶음은 하나로 합쳐지고, 한 버전에 같은 문서가 둘이 되면 거절한다")
    void familiesAcrossThreeVersions() throws IOException {
        String a8 = document("8.0", "a.md", null), a9 = document("9.0", "a.md", null), a10 = document("10.0", "a.md", null), b10 = document("10.0", "b.md", null);
        String b9 = document("9.0", "b.md", null);
        service.link(a8, a9);
        service.link(a9, a10);
        assertThat(service.compare("8.0", "10.0").linked()).as("9.0 을 거쳐 이어진다").hasSize(1);
        assertThatThrownBy(() -> service.link(a8, b10)).isInstanceOfSatisfying(RefusedException.class, e -> {
            assertThat(e.reasons()).extracting(Why::key).containsExactly("link-taken");
            assertThat(e.reasons().getFirst().args()).contains("10.0");
        });
        assertThatThrownBy(() -> service.link(a9, b9)).isInstanceOfSatisfying(RefusedException.class, e -> assertThat(e.reasons()).extracting(Why::key).containsExactly("link-same-version"));
        assertThatThrownBy(() -> service.link(a9, "없는 문서")).isInstanceOfSatisfying(RefusedException.class, e -> assertThat(e.reasons()).extracting(Why::key).containsExactly("doc-gone"));

        // 8-9 와 10-11 을 따로 이은 뒤 9-10 을 이으면 넷이 한 묶음이다
        String c8 = document("8.0", "c.md", null), c9 = document("9.0", "c.md", null), c10 = document("10.0", "c.md", null), c11 = document("11.0", "c.md", null);
        service.link(c8, c9);
        service.link(c10, c11);
        service.link(c9, c10);
        Map<String, String> families = registry.families();
        assertThat(List.of(families.get(c8), families.get(c9), families.get(c10), families.get(c11))).containsOnly(families.get(c8));
    }

    @Test
    @DisplayName("DB 도 막는다 — 한 버전에 같은 문서는 하나")
    void uniquePerVersion() throws IOException {
        String a = document("9.0", "a.md", null), b = document("9.0", "b.md", null);
        assertThatThrownBy(() -> registry.link("f", a, b, null)).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("이을 때 한쪽에만 있는 이름과 태그를 채운다 — 둘 다 있으면 건드리지 않고, 채우지 못해도 잇기는 된다")
    void fillsMissingNameAndTags() throws IOException {
        String a = document("9.0", "a.md", null), a2 = document("10.0", "a.md", null);
        registry.updateDisplayName(a, DocRegistry.SHARED, "안내서");
        registry.updateTags(a2, DocRegistry.SHARED, "batch,online");
        String b = document("9.0", "b.md", null), b2 = document("10.0", "b.md", null);
        registry.updateDisplayName(b, DocRegistry.SHARED, "이름 9");
        registry.updateDisplayName(b2, DocRegistry.SHARED, "이름 10");
        String c = document("9.0", "c.md", null), c2 = document("10.0", "c.md", null);
        registry.updateDisplayName(c2, DocRegistry.SHARED, "바쁜 문서");
        when(names.rename(any(), eq(c), any(), any())).thenThrow(new DocumentBusyException("다른 작업이 진행 중입니다"));

        Linked done = service.linkAll("u", List.of(Map.entry(a, a2), Map.entry(b, b2), Map.entry(c, c2), Map.entry(a, b)), true);

        assertThat(done.linked()).isEqualTo(3);
        assertThat(done.refused()).extracting(Why::key).containsExactly("link-same-version");
        assertThat(done.renamed()).containsExactly(a2);
        assertThat(done.tagged()).isEqualTo(1);
        assertThat(done.skipped()).singleElement().asString().contains("c.md").contains("진행 중");
        verify(names).rename("u", a2, "안내서", null);
        verify(names, never()).rename(any(), eq(b), any(), any());
        assertThat(registry.tagsCsv(a)).isEqualTo("batch,online");
        assertThat(service.compare("9.0", "10.0").linked()).hasSize(3);
    }

    @Test
    @DisplayName("채우지 않기로 하면 잇기만 한다")
    void linksWithoutFilling() throws IOException {
        String a = document("9.0", "a.md", null), a2 = document("10.0", "a.md", null);
        registry.updateDisplayName(a, DocRegistry.SHARED, "안내서");
        assertThat(service.linkAll("u", List.of(Map.entry(a, a2)), false)).isEqualTo(new Linked(1, List.of(), List.of(), 0, List.of()));
        verify(names, never()).rename(any(), any(), any(), any());
    }

    @Test
    @DisplayName("이미 이은 문서와 부딪히는 짝은 후보로 내지 않는다")
    void noImpossibleCandidates() throws IOException {
        String a8 = document("8.0", "a.md", md("A", "주제", 0, 10)), a9 = document("9.0", "a.md", md("A", "주제", 0, 10));
        String x8 = document("8.0", "x.md", null), a10 = document("10.0", "a10.md", md("A", "주제", 0, 10));
        service.link(a8, a9);
        service.link(x8, a10);
        assertThat(service.compare("9.0", "10.0").candidates()).as("이으면 8.0 에 같은 문서가 둘이 된다").isEmpty();
        assertThat(new Candidate(new DocumentFamilyService.Pair(null, null), 49, true).preselected()).isFalse();
    }
}
