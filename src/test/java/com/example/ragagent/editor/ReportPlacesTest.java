package com.example.ragagent.editor;

import com.example.ragagent.repository.ChunkReportRepository.Report;
import com.example.ragagent.service.ChunkReportService.ReportView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** 열린 신고를 문서의 어느 자리에 보일까 — 청크 id 로 찾고, 재인덱싱으로 id 가 바뀌었으면 신고할 때의 글로 찾는다. */
class ReportPlacesTest {

    @TempDir Path data;

    private static ReportView report(long id, String chunkId, String snapshot, boolean stale) {
        return new ReportView(new Report(id, chunkId, EditorFixture.DOC, "latest", "guide.md", "u1", "t1", 1L, "점검은 언제?", "WRONG", "틀림 " + id, "h", snapshot, "open", null, null,
                "2026-12-20 01:02:03", null), stale);
    }

    private EditorDocument open(String md, List<String> chunks) throws Exception {
        return EditorFixture.service(data, md, chunks).open(EditorFixture.DOC);
    }

    @Test
    @DisplayName("청크마다 묶어 문서 순서대로, 그 청크가 시작하는 블록에 보인다")
    void byChunkId() throws Exception {
        EditorDocument d = open(EditorFixture.MD, EditorFixture.CHUNKS);
        List<ReportPlaces.Place> p = ReportPlaces.of(d, List.of(report(1, "chunk-2", "옛 글", true), report(2, "chunk-0", "x", false), report(3, "chunk-2", "옛 글", false)));
        assertThat(p).extracting(ReportPlaces.Place::chunkId).containsExactly("chunk-0", "chunk-2");
        assertThat(p).extracting(ReportPlaces.Place::block).containsExactly(0, 5);
        assertThat(p).noneMatch(ReportPlaces.Place::moved);
        assertThat(p.get(1).reports()).extracting(ReportView::snapshotStale).as("바뀌었는지는 신고 서비스의 판정 그대로").containsExactly(true, false);
    }

    @Test
    @DisplayName("재인덱싱으로 청크 id 가 바뀌었으면 신고할 때의 글과 가장 비슷한 청크에 보인다 — 닫을 때 쓸 id 는 신고의 것 그대로다")
    void bySnapshot() throws Exception {
        EditorDocument d = open(EditorFixture.MD, EditorFixture.CHUNKS);
        ReportPlaces.Place same = ReportPlaces.of(d, List.of(report(1, "old-1", EditorFixture.CHUNKS.get(1), true))).get(0);
        assertThat(same.chunkId()).isEqualTo("old-1");
        assertThat(same.index()).isEqualTo(1);
        assertThat(same.moved()).isTrue();
        assertThat(same.reports().get(0).snapshotStale()).as("글이 그대로면 바뀐 것이 아니다").isFalse();

        ReportPlaces.Place edited = ReportPlaces.of(d, List.of(report(1, "old-2", "## 점검\n### 주간\n\n주간 정리를 합니다.\n\n지워진 줄", true))).get(0);
        assertThat(edited.index()).isEqualTo(2);
        assertThat(edited.reports().get(0).snapshotStale()).isTrue();
    }

    @Test
    @DisplayName("비슷한 글이 없거나 원문을 떠 두지 못했으면 자리 없이 맨 뒤에 둔다")
    void lost() throws Exception {
        EditorDocument d = open(EditorFixture.MD, EditorFixture.CHUNKS);
        List<ReportPlaces.Place> p = ReportPlaces.of(d, List.of(report(1, "old-1", "## 점검\n\n전혀 다른 글이 길게 이어집니다. 지금 문서에는 없습니다.", true), report(2, "old-2", null, true), report(3, "chunk-1", "x", false)));
        assertThat(p).extracting(ReportPlaces.Place::chunkId).containsExactly("chunk-1", "old-1", "old-2");
        assertThat(p.subList(1, 3)).allSatisfy(x -> {
            assertThat(x.index()).isEqualTo(-1);
            assertThat(x.block()).isEqualTo(-1);
            assertThat(x.moved()).isFalse();
        });
    }

    @Test
    @DisplayName("어긋난 청크는 그 구간에, 문서 끝에만 있는 청크는 마지막 블록에 보인다. 변환 MD 가 없으면 자리가 없다")
    void unusualPlaces() throws Exception {
        EditorDocument d = open(EditorFixture.MD, List.of(EditorFixture.CHUNKS.get(0), "## 점검\n\n따로 고침", EditorFixture.CHUNKS.get(2), "청크에만 있는 글"));
        List<ReportPlaces.Place> p = ReportPlaces.of(d, List.of(report(1, "chunk-1", "x", false), report(2, "chunk-3", "x", false)));
        assertThat(p).extracting(ReportPlaces.Place::block).containsExactly(2, d.blocks().size() - 1);

        EditorDocument none = EditorFixture.service(data.resolve("other"), null, EditorFixture.CHUNKS).open(EditorFixture.DOC);
        assertThat(ReportPlaces.of(none, List.of(report(1, "chunk-1", "x", false)))).singleElement().satisfies(x -> {
            assertThat(x.index()).isEqualTo(1);
            assertThat(x.block()).isEqualTo(-1);
        });
    }

    @Test
    @DisplayName("화면이 받는 모양 — 순번은 1부터, 사유는 채팅 신고 폼과 같은 문구, 시각은 UTC")
    void view() throws Exception {
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        EditorDocument d = open(EditorFixture.MD, EditorFixture.CHUNKS);
        List<EditorView.Reported> r = EditorView.reports(d, List.of(report(1, "chunk-1", "x", true), report(2, "gone", "# 옛 제목\n\n글", true)), messages, Locale.KOREAN);
        assertThat(r.get(0)).satisfies(x -> {
            assertThat(x.no()).isEqualTo(2);
            assertThat(x.name()).isEqualTo("점검");
            assertThat(x.reports()).containsExactly(new EditorView.ReportItem("사실이 틀림", "틀림 1", "점검은 언제?", "2026-12-20T01:02:03Z", true));
        });
        assertThat(r.get(1)).satisfies(x -> {
            assertThat(x.no()).isZero();
            assertThat(x.name()).as("무엇에 대한 신고였는지는 신고할 때의 글로").isEqualTo("옛 제목");
        });
        assertThat(EditorView.outline(d, 0, null, r, 0).reports()).isEqualTo(r);
        // 셋째 청크의 첫머리 "## 점검" 은 앞에서 옮겨 온 상위 제목이다
        assertThat(EditorView.reports(d, List.of(report(3, "chunk-2", "x", true)), messages, Locale.KOREAN).get(0).name()).isEqualTo("주간");
    }
}
