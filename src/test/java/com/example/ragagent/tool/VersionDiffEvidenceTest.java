package com.example.ragagent.tool;

import com.example.ragagent.editor.DocumentDiffService;
import com.example.ragagent.editor.DocumentDiffService.Diff;
import com.example.ragagent.editor.DocumentDiffService.Section;
import com.example.ragagent.editor.DocumentDiffService.Side;
import com.example.ragagent.editor.DocumentDiffService.VersionDiff;
import com.example.ragagent.service.DocumentFamilyService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VersionDiffEvidenceTest {

    private final DocumentDiffService diffs = mock(DocumentDiffService.class);
    private final VersionDiffEvidence evidence = new VersionDiffEvidence(diffs);

    private static Side side(String name, String version) {
        return new Side("doc:" + name, name, name, version, null);
    }

    private void given(Diff... docs) {
        when(diffs.versions("9.0", "10.0")).thenReturn(new VersionDiff("9.0", "10.0", List.of(docs),
                List.of(new DocumentFamilyService.Doc("x", "옛 안내서", "x.md", false, "9.0", 3, List.of())), List.of()));
    }

    private static Diff guide() {
        return new Diff(side("배치 가이드", "9.0"), side("배치 가이드", "10.0"), 40, List.of(
                new Section("changed", "스레드 설정", 1, "## 3.1 스레드 설정\n머리말\n기본 스레드는 4 개다.", "## 4.1 스레드 설정\n머리말\n기본 스레드는 8 개다.", false),
                new Section("added", "모니터링", 1, "", "지표를 본다.", false), new Section("removed", "수동 배포", 1, "손으로 올린다.", "", false),
                new Section("changed", "용어", 1, "가", "나", true)));
    }

    private List<Document> of(String... topic) {
        return evidence.of(new VersionQuestion("9.0", "10.0", List.of(topic)));
    }

    @Test
    @DisplayName("전체를 물으면 요약과 바뀐 절들 — 원본이 같은 절(교정 차이)은 바뀐 것으로 세지 않는다")
    void overview() {
        given(guide(), new Diff(side("요금표", "9.0"), side("요금표", "10.0"), 9, List.of()));

        List<Document> out = of();

        assertThat(out).hasSize(4);
        assertThat(out.getFirst().getText()).contains("배치 가이드: 그대로인 절 40개 · 바뀐 절 1개(스레드 설정) · 10.0 에서 새로 생긴 절 1개(모니터링) · 10.0 에서 없어진 절 1개(수동 배포)",
                "내용이 같은 문서: 요금표", "9.0 에만 있는 문서: 옛 안내서").doesNotContain("용어");
        assertThat(out).allSatisfy(d -> assertThat(d.getMetadata()).containsEntry("filename", "버전 비교 9.0 → 10.0"));
    }

    @Test
    @DisplayName("주제가 있으면 그 절만 — 어느 버전의 글인지 갈라 주고, 같은 줄은 빼고, 없으면 없다고 말한다")
    void topic() {
        given(guide());

        List<Document> out = of("스레드");
        assertThat(out).hasSize(2);
        assertThat(out.get(1).getText()).contains("[9.0 에만 있는 글]\n기본 스레드는 4 개다.", "[10.0 에만 있는 글]\n기본 스레드는 8 개다.").doesNotContain("머리말", "3.1", "4.1");

        assertThat(of("방화벽")).singleElement().satisfies(d -> assertThat(d.getText()).contains("바뀐 절 어디에도 없는 것: 방화벽"));
    }

    @Test
    @DisplayName("이은 문서가 없으면 근거가 없다 — 그 턴은 평소처럼 검색한다")
    void nothingLinked() {
        given();
        assertThat(of()).isEmpty();
    }
}
