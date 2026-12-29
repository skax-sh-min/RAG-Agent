package com.example.ragagent.editor;

import com.example.ragagent.editor.EditionDiff.Change;
import com.example.ragagent.editor.EditionDiff.Piece;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.MarkdownCorrectionService;
import com.example.ragagent.config.AppProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 실제 데이터 폴더의 문서를 개정판처럼 고쳐 이어받을 계획을 세워 본다(DOCUMENT_VERSION_DESIGN 부록 A.5) — 읽기 전용이고 평소에는 건너뛴다.
 * {@code mvn test -Dtest=CarryOverCorpusTest -Deditor.corpus=C:/…/data}
 */
@EnabledIfSystemProperty(named = "editor.corpus", matches = ".+")
class CarryOverCorpusTest {

    private record Doc(EditorDocument now, String raw) {}

    private static List<Doc> load() throws Exception {
        Path data = Path.of(System.getProperty("editor.corpus"));
        Map<String, TreeMap<Integer, String>> rows = new LinkedHashMap<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:file:" + data.resolve("memory.db").toString().replace('\\', '/') + "?mode=ro&immutable=1");
             ResultSet r = c.createStatement().executeQuery("select doc_id, json_extract(metadata,'$.chunk_index'), content from vec_document_chunks where doc_id <> '' and doc_id not like 'curated%'")) {
            while (r.next()) rows.computeIfAbsent(r.getString(1), k -> new TreeMap<>()).put(r.getInt(2), r.getString(3));
        }
        List<Doc> out = new ArrayList<>();
        for (var e : rows.entrySet()) {
            String name = DocRegistry.filenameFromDocId(e.getKey());
            Path raw = data.resolve("converted").resolve(e.getKey() + ".md");
            Path md = data.resolve("converted").resolve(e.getKey() + "_corrected.md");
            if (!CarryOverService.supports(name) || !Files.exists(raw) || !Files.exists(md)) continue;
            List<String> lines = MdLines.split(Files.readString(md));
            List<AdminService.ChunkRow> chunks = e.getValue().values().stream().map(t -> new AdminService.ChunkRow("", "", t, Map.of())).toList();
            out.add(new Doc(new EditorDocument(e.getKey(), name, null, "9.0", md, false, lines, MarkdownBlocks.parse(lines), chunks,
                    DocumentLineMap.of(lines, List.copyOf(e.getValue().values())), "", EditorDocument.State.OK), Files.readString(raw)));
        }
        return out;
    }

    private interface Revision {
        void on(List<List<String>> chapters, Random r);
    }

    @Test
    @DisplayName("문서마다 여러 모양으로 고쳐 — 계획이 서고, 만든 MD 의 절이 새 원본의 절과 같다")
    void revisions() throws Exception {
        Map<String, Revision> kinds = new LinkedHashMap<>();
        kinds.put("1 그대로", (c, r) -> {});
        kinds.put("2 맨 앞에 챕터 추가", (c, r) -> c.add(Math.min(1, c.size()), chapter()));
        kinds.put("3 챕터 하나 삭제", (c, r) -> { if (c.size() > 2) c.remove(1 + r.nextInt(c.size() - 1)); });
        kinds.put("4 챕터 하나 옮김", (c, r) -> { if (c.size() > 3) c.add(1 + r.nextInt(c.size() - 2), c.remove(1 + r.nextInt(c.size() - 1))); });
        kinds.put("5 절 5% 수정 + 추가 + 삭제", (c, r) -> {
            for (List<String> chapter : c) {
                for (int i = 0; i < chapter.size(); i++) {
                    if (MdLines.headingLevel(chapter.get(i)) > 0 && r.nextInt(20) == 0) chapter.add(i + 1, "\n이 절은 새 판에서 고쳤다. 값은 " + r.nextInt(1000) + " 이다.\n");
                }
            }
            if (c.size() > 2) c.remove(1 + r.nextInt(c.size() - 1));
            c.add(Math.min(1, c.size()), chapter());
        });
        AppProperties props = new AppPropertiesFixture().chunks(1500, 500);
        DocumentEditService edits = new DocumentEditService(mock(AdminService.class), mock(DocRegistry.class), props, new DocumentLoaderService(null, Optional.empty()),
                new ChunkSplitter());
        MarkdownCorrectionService numbering = new MarkdownCorrectionService(null, props, null, null);
        List<String> bad = new ArrayList<>();
        List<Doc> docs = load();
        for (var kind : kinds.entrySet()) {
            int[] n = new int[6];
            long slow = 0;
            for (Doc d : docs) {
                List<List<String>> chapters = chapters(MdLines.split(d.raw()));
                kind.getValue().on(chapters, new Random(d.now().docId().hashCode()));
                List<String> next = MdLines.split(String.join("\n", chapters.stream().flatMap(List::stream).toList()));
                long t = System.nanoTime();
                EditionDiff.Result diff = EditionDiff.compare(MdLines.split(d.raw()), d.now().lines(), null, next, p -> p);
                List<EditPlanner.Hunk> hunks = diff.hunks(d.now().lines(), diff.pieces().stream().map(Piece::lines).toList(), p -> false);
                EditPlanner.Plan p = edits.planEdition(d.now(), hunks, numbering::reapplyHeadingNumbers).plan();
                slow = Math.max(slow, (System.nanoTime() - t) / 1_000_000);
                String at = kind.getKey() + " " + d.now().docId();
                if (p.problem() != null) {
                    bad.add(at + " 계획 실패 " + p.problem());
                    n[5]++;
                    continue;
                }
                if (!body(p.lines()).equals(body(EditPlannerTest.applied(d.now().lines(), hunks)))) bad.add(at + " 계획의 MD 가 수정과 다르다");
                List<String> want = titles(next), got = titles(p.lines()), was = titles(MdLines.split(d.raw())), now = titles(d.now().lines());
                // 교정이 제목을 바꾼 문서는 그만큼만 달라야 한다
                List<String> extra = minus(got, want), lost = minus(want, got);
                if (extra.size() > minus(now, was).size() || lost.size() > minus(was, now).size()) bad.add(at + " 절이 다르다 +" + first(extra) + " -" + first(lost) + " (원래 +" + minus(now, was).size() + " -" + minus(was, now).size() + ")");
                n[0] += (int) p.count(EditPlanner.Kind.SAME);
                n[1] += (int) p.count(EditPlanner.Kind.FOLLOW);
                n[2] += (int) (p.count(EditPlanner.Kind.EDIT) + p.count(EditPlanner.Kind.NEW));
                n[3] += (int) p.count(EditPlanner.Kind.GONE);
                n[4] += diff.count(Change.CHANGED) + diff.count(Change.ADDED);
            }
            double all = n[0] + n[1] + n[2];
            System.out.printf("%s | 같음 %.1f%% 번호만 %.1f%% 다시 %.1f%% (%d) · 없어짐 %d · 교정할 절 %d · 실패 %d/%d · 가장 느린 문서 %dms%n", kind.getKey(), 100 * n[0] / all,
                    100 * n[1] / all, 100 * n[2] / all, n[2], n[3], n[4], n[5], docs.size(), slow);
        }
        bad.stream().limit(20).forEach(System.out::println);
        assertThat(bad).isEmpty();
    }

    /** 번호를 뺀 글 — 계획은 제목 번호만 다시 매긴다. */
    private static List<String> body(List<String> lines) {
        int[] fence = MdLines.fenceOpen(lines);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            if (!lines.get(i).isBlank()) out.add(level > 0 ? HeadingPaths.normal(lines.get(i).substring(level)) : lines.get(i));
        }
        return out;
    }

    private static String first(List<String> l) {
        return l.size() + "" + l.stream().limit(3).toList();
    }

    private static List<String> minus(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        b.forEach(out::remove);
        return out;
    }

    private static List<String> chapter() {
        return new ArrayList<>(List.of("## 새로 생긴 장", "", "새 판에서 더한 장이다. 무엇이 달라졌는지 설명한다.", "", "### 바뀐 점", "", "첫째와 둘째가 있다.", ""));
    }

    /** 수준 2 까지의 제목으로 나눈다. */
    private static List<List<String>> chapters(List<String> raw) {
        int[] fence = MdLines.fenceOpen(raw);
        List<List<String>> out = new ArrayList<>(List.of(new ArrayList<>()));
        for (int i = 0; i < raw.size(); i++) {
            int level = fence[i] < 0 ? MdLines.headingLevel(raw.get(i)) : 0;
            if (level > 0 && level <= 2) out.add(new ArrayList<>());
            out.getLast().add(raw.get(i));
        }
        return out;
    }

    private static List<String> titles(List<String> lines) {
        int[] fence = MdLines.fenceOpen(lines);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            if (level > 0) out.add(HeadingPaths.normal(lines.get(i).substring(level)));
        }
        Collections.sort(out);
        return out;
    }

    /** 계획이 읽는 설정만 있는 {@link AppProperties}. */
    private static final class AppPropertiesFixture {
        AppProperties chunks(int size, int min) {
            AppProperties p = mock(AppProperties.class);
            when(p.chunkSizeSafe()).thenReturn(size);
            when(p.minChunkSizeSafe()).thenReturn(min);
            AppProperties.EmbeddingConfig embedding = mock(AppProperties.EmbeddingConfig.class);
            when(p.embeddingSafe()).thenReturn(embedding);
            return p;
        }
    }
}
