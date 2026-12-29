package com.example.ragagent.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class SourcePageTest {

    @ParameterizedTest
    @ValueSource(strings = {"guide.docx", "guide.MD", "guide.txt"})
    @DisplayName("쪽이 없는 형식은 메타데이터에 1 이 있어도 쪽이 없다")
    void flowingDocumentsHaveNoPage(String filename) {
        Map<String, Object> meta = Map.of(MetaKey.FILENAME, filename, MetaKey.PAGE_OR_SLIDE, 1);
        assertThat(SourcePage.raw(meta)).isNull();
        assertThat(SourcePage.of(meta)).isNull();
    }

    @Test
    @DisplayName("pptx · pdf 는 저장된 번호 그대로 — 모양(숫자/글자)도 바꾸지 않는다")
    void pagedDocumentsKeepTheirPage() {
        assertThat(SourcePage.raw(Map.of(MetaKey.FILENAME, "a.pptx", MetaKey.PAGE_OR_SLIDE, 3))).isEqualTo(3);
        assertThat(SourcePage.raw(Map.of(MetaKey.FILENAME, "a.pdf", MetaKey.PAGE_OR_SLIDE, "12"))).isEqualTo("12");
        assertThat(SourcePage.of(Map.of(MetaKey.FILENAME, "a.pptx", MetaKey.PAGE_OR_SLIDE, 3))).isEqualTo("3");
    }

    @Test
    @DisplayName("관리자가 정한 이름이 아니라 원본 파일명으로 가린다")
    void readsTheRealFilename() {
        assertThat(SourcePage.of(Map.of(MetaKey.FILENAME, "a.pptx", MetaKey.DOC_NAME, "가이드.docx", MetaKey.PAGE_OR_SLIDE, 3))).isEqualTo("3");
        assertThat(SourcePage.of(Map.of(MetaKey.FILENAME, "a.docx", MetaKey.DOC_NAME, "가이드", MetaKey.PAGE_OR_SLIDE, 1))).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "?", "-", "null"})
    @DisplayName("모르는 값은 쪽이 아니다")
    void placeholdersAreNotPages(String page) {
        assertThat(SourcePage.of(Map.of(MetaKey.FILENAME, "a.pdf", MetaKey.PAGE_OR_SLIDE, page))).isNull();
    }

    @Test
    @DisplayName("큐레이션 항목과 값이 없는 문서에는 쪽이 없다")
    void curatedAndMissing() {
        assertThat(SourcePage.of(Map.of(MetaKey.DOC_TYPE, "curated_qa", MetaKey.FILENAME, "curated_qa", MetaKey.PAGE_OR_SLIDE, 1))).isNull();
        assertThat(SourcePage.of(Map.of(MetaKey.FILENAME, "a.pdf"))).isNull();
    }

    /** 저장 · 색인 · 식별 키로 쓰는 자리 — 사람이나 모델에게 보이지 않는다. */
    private static final Set<String> STORES = Set.of("MetaKey.java", "SourcePage.java", "SentPrompt.java", "CarryOverService.java", "DocumentSaveService.java",
            "SectionIndex.java", "ChunkSplitter.java", "DocumentIndexer.java", "KeywordSearchRepository.java", "CuratedQaService.java", "DocumentLoaderService.java",
            "HybridSearchService.java", "QuestionReuseService.java", "ToolDispatchService.java", "VersionDiffEvidence.java");

    @Test
    @DisplayName("쪽을 보이는 자리는 메타데이터를 바로 읽지 않는다 — 새로 읽는 파일은 SourcePage 를 쓰거나, 보이지 않는 값이면 목록에 더할 것")
    void nothingElseReadsTheStoredPage() throws IOException {
        List<String> readers;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            readers = files.filter(p -> p.toString().endsWith(".java") && !STORES.contains(p.getFileName().toString()))
                    .filter(p -> code(p).contains("MetaKey.PAGE_OR_SLIDE")).map(Path::toString).toList();
        }
        assertThat(readers).isEmpty();
    }

    /** 주석은 뺀다 — 설명에는 이름이 나올 수 있다. */
    private static String code(Path p) {
        try {
            return Files.readString(p).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
