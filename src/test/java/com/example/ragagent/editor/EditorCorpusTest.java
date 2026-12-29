package com.example.ragagent.editor;

import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.service.DocumentLoaderService;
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
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 데이터 폴더로 도는 확인(DOCUMENT_EDITOR_DESIGN 부록 A) — 읽기 전용이고 평소에는 건너뛴다.
 * {@code mvn test -Dtest=EditorCorpusTest -Deditor.corpus=C:/…/data} 로 돌린다({@code -Deditor.corpus.per=} 문서·종류마다 수정 수).
 */
@EnabledIfSystemProperty(named = "editor.corpus", matches = ".+")
class EditorCorpusTest {

    private static final EditPlanner.Settings MD = new EditPlanner.Settings(1500, 500, 0, false, true);
    private static final EditPlanner.Settings SLIDES = new EditPlanner.Settings(1500, 500, 0, false, false);

    private record Doc(String id, List<String> md, List<String> chunks, DocumentLineMap map, EditPlanner.Settings settings, EditPlanner.Splitter splitter) {}

    private static List<Doc> load() throws Exception {
        Path data = Path.of(System.getProperty("editor.corpus"));
        Map<String, TreeMap<Integer, String>> rows = new LinkedHashMap<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:file:" + data.resolve("memory.db").toString().replace('\\', '/') + "?mode=ro&immutable=1");
             ResultSet r = c.createStatement().executeQuery(
                     "select doc_id, json_extract(metadata,'$.chunk_index'), content from vec_document_chunks where version='latest'")) {
            while (r.next()) rows.computeIfAbsent(r.getString(1), k -> new TreeMap<>()).put(r.getInt(2), r.getString(3));
        }
        List<Doc> out = new ArrayList<>();
        DocumentLoaderService loader = new DocumentLoaderService(null, Optional.empty());
        for (var e : rows.entrySet()) {
            Path p = data.resolve("converted").resolve(e.getKey() + "_corrected.md");
            if (!Files.exists(p)) p = data.resolve("converted").resolve(e.getKey() + ".md");
            if (!Files.exists(p)) continue;
            List<String> md = MdLines.split(Files.readString(p));
            List<String> chunks = List.copyOf(e.getValue().values());
            String name = DocRegistry.filenameFromDocId(e.getKey());
            EditPlanner.Settings s = SectionSplitter.pageStructured(name) ? SLIDES : MD;
            out.add(new Doc(e.getKey(), md, chunks, DocumentLineMap.of(md, chunks), s, new SectionSplitter(loader, new ChunkSplitter(), name, s)));
        }
        return out;
    }

    @Test
    @DisplayName("줄 대응과 블록 읽기 — 문서마다 몇 개가 맞고 몇 개를 바로 고칠 수 있는가")
    void mapsAndBlocks() throws Exception {
        int chunks = 0, dirty = 0, clean = 0, blocks = 0, rich = 0;
        Map<String, int[]> byType = new TreeMap<>();
        List<Doc> docs = load();
        for (Doc d : docs) {
            chunks += d.chunks.size();
            dirty += (int) d.map.divergedChunks();
            if (d.map.regions().isEmpty()) clean++;
            int max = 0;
            for (MarkdownBlocks.Block b : MarkdownBlocks.parse(d.md)) {
                blocks++;
                boolean ok = b.rich() || b.type() == MarkdownBlocks.Type.PAGE || b.type() == MarkdownBlocks.Type.RULE;
                if (ok) rich++;
                int[] t = byType.computeIfAbsent(b.type().name(), k -> new int[2]);
                t[0]++;
                if (ok) t[1]++;
                max = Math.max(max, b.raw().length());
            }
            if (!d.map.regions().isEmpty()) System.out.println("  다름 " + d.chunks.size() + "청크 중 " + d.map.divergedChunks() + " 구간 " + d.map.regions().size());
        }
        System.out.printf("문서 %d 맞음 %d · 청크 %d 다름 %d · 블록 %d 바로 %d (%.2f%%)%n", docs.size(), clean, chunks, dirty, blocks, rich, 100.0 * rich / blocks);
        byType.forEach((k, v) -> System.out.println("  " + k + " " + v[1] + "/" + v[0]));
        assertThat(blocks).isPositive();
    }

    @Test
    @DisplayName("어긋난 구간 — 하나씩, 그리고 한꺼번에 어느 쪽으로 맞춰도 저장 뒤 그 구간이 이어진다")
    void resolvesRegions() throws Exception {
        List<String> bad = new ArrayList<>();
        int n = 0;
        for (Doc d : load()) {
            List<DocumentLineMap.Region> regions = d.map.regions();
            for (String how : List.of(EditPlanner.TO_MD, EditPlanner.TO_CHUNKS)) {
                Map<String, String> all = new java.util.HashMap<>();
                for (int i = 0; i < regions.size(); i++) {
                    all.put(EditPlanner.regionKey(i), how);
                    n++;
                    resolve(d, Map.of(EditPlanner.regionKey(i), how), List.of(i), how, bad);
                }
                if (!regions.isEmpty()) resolve(d, all, java.util.stream.IntStream.range(0, regions.size()).boxed().toList(), how, bad);
            }
        }
        System.out.println("맞추기 " + n + "건 · 실패 " + bad.size());
        bad.forEach(System.out::println);
        assertThat(bad).isEmpty();
    }

    private static void resolve(Doc d, Map<String, String> choices, List<Integer> done, String how, List<String> bad) {
        String at = how + " " + d.id.substring(0, Math.min(14, d.id.length())) + " " + (done.size() == 1 ? d.map.regions().get(done.get(0)) : "전부");
        EditPlanner.Plan p = EditPlanner.plan(d.md, d.map, d.chunks, List.of(), d.settings, d.splitter, choices);
        if (p.problem() != null) {
            bad.add(at + " " + p.problem());
            return;
        }
        if (!p.lines().equals(EditPlannerTest.applied(d.md, p.hunks()))) bad.add(at + " 계획의 MD 가 수정과 다르다");
        List<String> live = p.items().stream().filter(i -> i.kind() != EditPlanner.Kind.GONE).map(EditPlanner.Item::text).toList();
        DocumentLineMap back = DocumentLineMap.of(p.lines(), live);
        long left = d.map.divergedChunks() - done.stream().mapToInt(i -> d.map.regions().get(i).chunkCount()).sum();
        if (back.divergedChunks() != left || back.regions().size() > d.map.regions().size() - done.size()) bad.add(at + " 아직 어긋남 " + back.divergedChunks() + "/" + left + " 구간 " + back.regions().size());
        if (p.items().stream().map(EditPlanner.Item::from).filter(i -> i >= 0).distinct().count() != d.chunks.size()) bad.add(at + " 청크를 잃었다");
        for (int i : done) {
            DocumentLineMap.Region r = d.map.regions().get(i);
            for (EditPlanner.Item x : p.items()) {
                if (x.from() < r.firstChunk() || x.from() > r.lastChunk()) continue;
                if (how.equals(EditPlanner.TO_CHUNKS) && x.kind() != EditPlanner.Kind.SAME) bad.add(at + " 청크 " + x.from() + " 이 바뀐다");
            }
        }
        if (how.equals(EditPlanner.TO_MD) && !p.lines().equals(d.md)) bad.add(at + " MD 가 바뀐다");
        int page = 0;
        for (String l : d.md) if (MdLines.marker(l)) page++;
        for (String l : p.lines()) if (MdLines.marker(l)) page--;
        if (page != 0) bad.add(at + " 쪽 표지 " + page + "개를 잃었다");
    }

    @Test
    @DisplayName("청크 화면 — 이어진 청크를 고치거나 지워도 저장 뒤 모두 이어지고, 친 글이 그 청크와 MD 에 그대로 있다")
    void chunkScreen() throws Exception {
        int per = Integer.getInteger("editor.corpus.per", 20);
        Map<String, List<int[]>> stats = new ConcurrentHashMap<>();
        Map<String, Integer> refused = new ConcurrentHashMap<>();
        List<String> bad = Collections.synchronizedList(new ArrayList<>());
        load().parallelStream().filter(d -> !d.map.mostlyDiverged()).forEach(d -> {
            Random r = new Random(d.id.hashCode());
            List<DocumentLineMap.Entry> linked = new ArrayList<>(d.map.entries().stream().filter(DocumentLineMap.Entry::aligned).toList());
            Collections.shuffle(linked, r);
            for (DocumentLineMap.Entry e : linked.subList(0, Math.min(linked.size(), 2 * per))) {
                String was = d.chunks.get(e.index());
                List<String> lines = MdLines.split(was);
                List<Integer> own = new ArrayList<>();
                java.util.Set<Integer> hidden = new java.util.HashSet<>();
                e.hidden().forEach(g -> g.lines().forEach(h -> hidden.add(h.at())));
                for (int i = 0; i < lines.size(); i++) if (!lines.get(i).isBlank() && !hidden.contains(i) && !MdLines.fence(lines.get(i))) own.add(i);
                if (own.isEmpty()) continue;
                screen("1 그대로", d, e, was, stats, refused, bad);
                screen("2 한 줄 고치기", d, e, with(lines, any(own, r), " 고침", true), stats, refused, bad);
                screen("3 한 줄 지우기", d, e, with(lines, any(own, r), null, false), stats, refused, bad);
                screen("4 끝에 문단", d, e, was + "\n\n" + P, stats, refused, bad);
                screen("5 가운데에 새 제목과 글", d, e, with(lines, any(own, r), "\n\n## 새 제목\n\n" + P + "\n", true), stats, refused, bad);
                screen("6 앞 절반만", d, e, String.join("\n", lines.subList(0, own.get(own.size() / 2) + 1)), stats, refused, bad);
                screen("7 지우기", d, e, null, stats, refused, bad);
            }
        });
        new TreeMap<>(stats).forEach((k, v) -> System.out.printf("청크 화면 %s n=%d | 고친 청크 %s | 따라 바뀜 %s%n", k, v.size(), pct(v, 0), pct(v, 1)));
        new TreeMap<>(refused).forEach((k, v) -> System.out.println("  거절 " + v + " " + k));
        bad.stream().limit(12).forEach(System.out::println);
        assertThat(bad).as("어긋난 수정 " + bad.size() + "건").isEmpty();
    }

    private static String with(List<String> lines, int at, String add, boolean keep) {
        List<String> out = new ArrayList<>(lines);
        if (keep) out.set(at, lines.get(at) + add);
        else out.remove(at);
        return String.join("\n", out);
    }

    /** @param text 고친 본문, {@code null} 이면 지우기 */
    private static void screen(String kind, Doc d, DocumentLineMap.Entry e, String text, Map<String, List<int[]>> stats, Map<String, Integer> refused, List<String> bad) {
        String at = "청크 화면 " + kind + " " + d.id.substring(0, Math.min(14, d.id.length())) + "#" + e.index();
        try {
            List<EditPlanner.Hunk> hunks;
            try {
                hunks = text == null ? List.of(ChunkTextEdit.remove(d.md, d.map, e.index(), d.settings.chapters())) : ChunkTextEdit.edit(d.md, e, d.chunks.get(e.index()), text);
            } catch (IllegalArgumentException x) {
                refused.merge(kind + ": " + x.getMessage().replaceAll("^\"[^\n]*\" ", ""), 1, Integer::sum);
                return;
            }
            EditPlanner.Plan p = EditPlanner.plan(d.md, d.map, d.chunks, hunks, d.settings, d.splitter, new EditPlanner.Focus(e.index(), text == null));
            if (!p.lines().equals(EditPlannerTest.applied(d.md, hunks))) bad.add(at + " 계획의 MD 가 수정과 다르다");
            List<EditPlanner.Item> live = p.items().stream().filter(i -> i.kind() != EditPlanner.Kind.GONE).toList();
            DocumentLineMap back = DocumentLineMap.of(p.lines(), live.stream().map(EditPlanner.Item::text).toList());
            if (back.regions().size() > d.map.regions().size() || back.divergedChunks() != d.map.divergedChunks()) {
                bad.add(at + " 어긋남 " + back.regions().stream().filter(x -> !d.map.regions().contains(x)).findFirst().orElse(null));
            }
            if (d.md.stream().filter(MdLines::marker).count() != p.lines().stream().filter(MdLines::marker).count()) bad.add(at + " 쪽 표지 수가 달라졌다");
            EditPlanner.Item mine = p.items().stream().filter(i -> i.from() == e.index()).findFirst().orElseThrow();
            if (text == null) {
                if (mine.kind() != EditPlanner.Kind.GONE) bad.add(at + " 지워지지 않았다 " + mine.kind());
            } else if (text.equals(d.chunks.get(e.index()))) {
                if (!hunks.isEmpty() || p.changed()) bad.add(at + " 고치지 않았는데 바뀐다");
            } else {
                if (p.items().stream().anyMatch(i -> i.kind() == EditPlanner.Kind.NEW || i.kind() == EditPlanner.Kind.GONE)) bad.add(at + " 청크 수가 달라졌다");
                // 친 글은 모두 그 청크에 있다(숨은 줄은 규칙대로 다시 붙을 수 있다)
                List<String> got = new ArrayList<>(MdLines.split(mine.text()).stream().map(MdLines::norm).toList());
                for (String l : MdLines.split(text)) if (!l.isBlank() && MdLines.headingLevel(l) == 0 && !MdLines.marker(l) && !got.remove(MdLines.norm(l))) {
                    bad.add(at + " 친 줄이 없다 <" + l + ">");
                    break;
                }
            }
            for (EditPlanner.Item i : p.items()) {
                if (i.from() != e.index() && i.kind() == EditPlanner.Kind.EDIT && (text != null || i.from() != e.index() + 1)) bad.add(at + " 다른 청크 " + i.from() + " 를 고쳤다");
            }
            stats.computeIfAbsent(kind, k -> Collections.synchronizedList(new ArrayList<>())).add(new int[] {(int) p.count(EditPlanner.Kind.EDIT), (int) p.count(EditPlanner.Kind.FOLLOW)});
        } catch (RuntimeException x) {
            bad.add(at + " 예외 " + x + " " + x.getStackTrace()[0]);
        }
    }

    private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("^(#{2,6}) [0-9]+(?:\\.[0-9]+)*\\.? ");

    /** 번호를 뗀 줄들 — 번호만 바뀌었는지 볼 때. */
    private static List<String> bare(String text) {
        return MdLines.split(text).stream().map(l -> NUMBER.matcher(l).replaceFirst("$1 ")).toList();
    }

    @Test
    @DisplayName("청크 하나를 지우며 번호 다시 매기기 — 지우기만 한 계획과 번호 말고는 같고, 어긋난 제목이 남지 않는다")
    void removesAndRenumbers() throws Exception {
        int per = Math.max(3, Integer.getInteger("editor.corpus.per", 20) / 2);
        List<String> bad = Collections.synchronizedList(new ArrayList<>());
        List<int[]> seen = Collections.synchronizedList(new ArrayList<>());
        List<Long> slow = Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.atomic.AtomicInteger none = new java.util.concurrent.atomic.AtomicInteger();
        DocumentEditService s = EditorFixture.service(Files.createTempDirectory("editor-corpus"), null, List.of(), 1500, 500);
        s.setNumbering(HeadingNumbersTest.rule());
        load().parallelStream().filter(d -> !d.map.mostlyDiverged() && d.settings.chapters() && d.chunks.size() > 1).forEach(d -> {
            Random r = new Random(d.id.hashCode());
            EditorDocument doc = new EditorDocument(d.id, DocRegistry.filenameFromDocId(d.id), null, "latest", null, false, d.md, MarkdownBlocks.parse(d.md), EditorFixture.rows(d.chunks), d.map, "t",
                    EditorDocument.State.OK);
            for (int k = 0; k < per; k++) {
                int c = r.nextInt(d.chunks.size());
                if (!d.map.entries().get(c).aligned()) continue;
                String at = "지우기 " + d.id.substring(0, Math.min(14, d.id.length())) + "#" + c;
                try {
                    DocumentEditService.Planned as;
                    try {
                        as = s.planRemoval(doc, c);
                    } catch (IllegalArgumentException e) {
                        continue;
                    }
                    long t0 = System.nanoTime();
                    DocumentEditService.Renumbered fixed = s.planRenumbering(as, c);
                    slow.add((System.nanoTime() - t0) / 1_000_000);
                    int wrong = s.misnumbered(doc, as.plan().lines());
                    if (fixed == null) {
                        none.incrementAndGet();
                        if (wrong > s.misnumbered(doc, d.md)) bad.add(at + " 어긋난 제목 " + wrong + " 을 매기지 못한다");
                        continue;
                    }
                    EditPlanner.Plan p = fixed.planned().plan();
                    int left = s.misnumbered(doc, p.lines());
                    if (left > 0 && d.map.regions().isEmpty()) bad.add(at + " 아직 어긋난 제목 " + left);
                    if (!bare(String.join("\n", as.plan().lines())).equals(bare(String.join("\n", p.lines())))) bad.add(at + " 번호 말고도 MD 가 바뀐다");
                    if (p.items().size() != as.plan().items().size()) { bad.add(at + " 청크 수가 다르다"); continue; }
                    for (int i = 0; i < p.items().size(); i++) {
                        EditPlanner.Item u = as.plan().items().get(i), v = p.items().get(i);
                        if (u.from() != v.from() || u.kind() != v.kind() && !(u.kind() == EditPlanner.Kind.SAME && v.kind() == EditPlanner.Kind.FOLLOW)) { bad.add(at + " 청크 " + u.from() + " " + u.kind() + "→" + v.kind()); break; }
                        // 코드 블록의 짝이 안 맞는 청크는 제목인지 코드인지 가릴 수 없어 번호만 바뀐 것으로 보지 않는다
                        boolean paired = MdLines.split(v.text()).stream().filter(MdLines::fence).count() % 2 == 0;
                        if (paired && u.kind() == EditPlanner.Kind.SAME && v.kind() == EditPlanner.Kind.FOLLOW && !ChunkMatch.renumbered(d.chunks.get(u.from()), v.text())) { bad.add(at + " 청크 " + u.from() + " 는 번호만 바뀐 것이 아니다"); break; }
                    }
                    seen.add(new int[] {fixed.planned().renumbered(), (int) p.count(EditPlanner.Kind.FOLLOW)});
                } catch (RuntimeException e) {
                    bad.add(at + " 예외 " + e + " " + e.getStackTrace()[0]);
                }
            }
        });
        System.out.println("지우며 번호 매기기 n=" + seen.size() + " · 어긋나지 않음 " + none + " | 고친 제목 " + pct(seen, 0) + " | 따라 바뀐 청크 " + pct(seen, 1) + " | 가장 오래 걸린 계획 "
                + slow.stream().mapToLong(Long::longValue).max().orElse(0) + "ms · 실패 " + bad.size());
        bad.stream().limit(12).forEach(System.out::println);
        assertThat(bad).isEmpty();
    }

    @Test
    @DisplayName("제목 번호 다시 매기기 — 제목을 넣고 지우고 옮겨도, 고친 계획에 번호만 바뀐 청크가 더해질 뿐이다")
    void renumbers() throws Exception {
        int per = Math.max(3, Integer.getInteger("editor.corpus.per", 20) / 4);
        List<String> bad = Collections.synchronizedList(new ArrayList<>());
        List<int[]> seen = Collections.synchronizedList(new ArrayList<>());
        List<Long> slow = Collections.synchronizedList(new ArrayList<>());
        Path none = java.nio.file.Files.createTempDirectory("editor-corpus");
        DocumentEditService s = EditorFixture.service(none, null, List.of(), 1500, 500);
        s.setNumbering(HeadingNumbersTest.rule());
        load().parallelStream().filter(d -> !d.map.mostlyDiverged() && d.settings.chapters()).forEach(d -> {
            Random r = new Random(d.id.hashCode());
            List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse(d.md);
            List<MarkdownBlocks.Block> heads = blocks.stream().filter(b -> b.type() == MarkdownBlocks.Type.HEADING && b.level() > 1).toList();
            EditorDocument doc = new EditorDocument(d.id, DocRegistry.filenameFromDocId(d.id), null, "latest", null, false, d.md, blocks, EditorFixture.rows(d.chunks), d.map, "t", EditorDocument.State.OK);
            if (s.misnumbered(doc, d.md) != 0) System.out.println("  처음부터 어긋난 제목 " + s.misnumbered(doc, d.md) + " " + d.id);
            for (int k = 0; k < per; k++) {
                MarkdownBlocks.Block b = any(blocks, r), h = any(heads, r);
                for (List<BlockEdits.Touch> t : List.of(List.of(after(b, "## 새 장", P)), List.of(after(b, "### 새 절", P, P, P)), List.of(new BlockEdits.Touch(h.start(), "delete", null, null)),
                        List.of(new BlockEdits.Touch(h.start(), "set", raw("#".repeat(h.level() < 6 ? h.level() + 1 : 5) + d.md.get(h.start()).substring(h.level())), null)))) {
                    String at = "번호 " + d.id.substring(0, Math.min(14, d.id.length())) + "@" + t.get(0).block();
                    try {
                        DocumentEditService.Planned as, fixed;
                        long t0 = System.nanoTime();
                        try {
                            as = s.plan(doc, new DocumentEditService.Draft("t", t, Map.of()));
                            if (as.plan().problem() != null) continue;      // 어긋난 구간 안
                            t0 = System.nanoTime();
                            fixed = s.plan(doc, new DocumentEditService.Draft("t", t, Map.of(DocumentEditService.NUMBERS, "fix")));
                        } catch (IllegalArgumentException e) {
                            continue;
                        }
                        slow.add((System.nanoTime() - t0) / 1_000_000);
                        if (fixed.plan().problem() != null) { bad.add(at + " " + fixed.plan().problem()); continue; }
                        long locked = HeadingNumbers.wrong(fixed.plan().lines(), HeadingNumbersTest.rule()::reapplyHeadingNumbers).size();
                        if (locked > 0 && d.map.regions().isEmpty()) bad.add(at + " 아직 어긋난 제목 " + locked);
                        if (!bare(String.join("\n", as.plan().lines())).equals(bare(String.join("\n", fixed.plan().lines())))) bad.add(at + " 번호 말고도 MD 가 바뀐다");
                        List<EditPlanner.Item> x = as.plan().items(), y = fixed.plan().items();
                        if (x.size() != y.size()) { bad.add(at + " 청크 수가 다르다 " + x.size() + " " + y.size()); continue; }
                        for (int i = 0; i < x.size(); i++) {
                            EditPlanner.Item u = x.get(i), v = y.get(i);
                            boolean same = u.from() == v.from() && (u.kind() == v.kind() || u.kind() == EditPlanner.Kind.SAME && v.kind() == EditPlanner.Kind.FOLLOW);
                            if (!same || u.kind() == EditPlanner.Kind.SAME && !bare(u.text().strip()).equals(bare(v.text().strip()))) { bad.add(at + " 청크 " + u.from() + " " + u.kind() + "→" + v.kind()); break; }
                        }
                        seen.add(new int[] {fixed.renumbered(), (int) fixed.plan().count(EditPlanner.Kind.FOLLOW)});
                    } catch (RuntimeException e) {
                        bad.add(at + " 예외 " + e + " " + e.getStackTrace()[0]);
                    }
                }
            }
        });
        System.out.println("번호 다시 매기기 n=" + seen.size() + " | 고친 제목 " + pct(seen, 0) + " | 따라 바뀐 청크 " + pct(seen, 1) + " | 가장 오래 걸린 계획 " + slow.stream().mapToLong(Long::longValue).max().orElse(0) + "ms");
        bad.stream().limit(12).forEach(System.out::println);
        assertThat(bad).as("틀린 결과 " + bad.size() + "건").isEmpty();
    }

    private static final String P = "추가한 문단입니다. 설정을 바꾸면 다음 기동부터 적용됩니다. ".repeat(9).strip();

    @Test
    @DisplayName("무작위 수정 — 저장 뒤 다시 열었을 때 모든 청크가 MD 와 이어진다")
    void randomEdits() throws Exception {
        int per = Integer.getInteger("editor.corpus.per", 20);
        Map<String, List<int[]>> stats = new ConcurrentHashMap<>();
        List<String> bad = Collections.synchronizedList(new ArrayList<>());
        load().parallelStream().filter(d -> !d.map.mostlyDiverged()).forEach(d -> {
            Random r = new Random(d.id.hashCode());
            List<MarkdownBlocks.Block> blocks = MarkdownBlocks.parse(d.md);
            List<MarkdownBlocks.Block> heads = blocks.stream().filter(b -> b.type() == MarkdownBlocks.Type.HEADING).toList();
            List<MarkdownBlocks.Block> tables = blocks.stream().filter(b -> b.type() == MarkdownBlocks.Type.TABLE && b.rich()).toList();
            List<MarkdownBlocks.Block> images = blocks.stream().filter(b -> b.type() == MarkdownBlocks.Type.IMAGE).toList();
            List<MarkdownBlocks.Block> imageTables = tables.stream().filter(b -> b.rows().stream().anyMatch(row -> row.stream().anyMatch(c -> !c.images().isEmpty()))).toList();
            List<MarkdownBlocks.Block> edge = blocks.stream().filter(b -> d.map.entries().stream().anyMatch(e -> e.aligned() && e.end() == b.end())).toList();
            for (int k = 0; k < per; k++) {
                MarkdownBlocks.Block b = any(blocks, r);
                run("01 한 줄 고치기", d, blocks, new BlockEdits.Touch(b.start(), "set", raw(b.raw() + " 고침"), null), stats, bad);
                run("02 문단 300자 추가", d, blocks, after(b, P), stats, bad);
                run("03 2,000자 추가", d, blocks, after(b, P, P, P, P, P, P, P), stats, bad);
                run("04 새 소제목 800자", d, blocks, after(b, "### 새 소제목", P, P, P), stats, bad);
                run("05 블록 지우기", d, blocks, new BlockEdits.Touch(b.start(), "delete", null, null), stats, bad);
                MarkdownBlocks.Block g = any(edge, r);
                run("06 경계에 문단", d, blocks, after(g, P), stats, bad);
                run("07 경계에 새 소제목 800자", d, blocks, after(g, "### 새 소제목", P, P, P), stats, bad);
                run("08 경계에 짧은 소제목", d, blocks, after(g, "#### 새 소제목", "짧은 안내 한 줄입니다."), stats, bad);
                MarkdownBlocks.Block h = any(heads, r);
                run("09 제목 글자 고치기", d, blocks, new BlockEdits.Touch(h.start(), "set", raw(h.raw() + " 개정"), null), stats, bad);
                int level = h.level() < 6 ? h.level() + 1 : 5;
                run("10 제목 수준 바꾸기", d, blocks, new BlockEdits.Touch(h.start(), "set", raw("#".repeat(level) + d.md.get(h.start()).substring(h.level())), null), stats, bad);
                run("11 제목 지우기", d, blocks, new BlockEdits.Touch(h.start(), "delete", null, null), stats, bad);
                if (!tables.isEmpty()) {
                    MarkdownBlocks.Block t = any(tables, r);
                    run("12 표 열 추가", d, blocks, table(t, true, r), stats, bad);
                    run("13 표 행 추가", d, blocks, table(t, false, r), stats, bad);
                }
                if (!images.isEmpty()) {
                    MarkdownBlocks.Block i = any(images, r);
                    run("18 그림 설명 고치기", d, blocks, imageEdit(i, null, "순서도: 고친 설명입니다"), stats, bad);
                    run("19 그림 바꾸기", d, blocks, imageEdit(i, "images/chunks/new.png", null), stats, bad);
                }
                if (!imageTables.isEmpty()) {
                    MarkdownBlocks.Block t = any(imageTables, r);
                    run("20 표 칸 그림 설명", d, blocks, cellImages(t, new TableEdit.CellImage(false, null, "표 안의 고친 설명")), stats, bad);
                    run("21 표 칸 그림 빼기", d, blocks, cellImages(t, new TableEdit.CellImage(true, null, null)), stats, bad);
                }
                DocumentLineMap.Entry c = d.map.entries().get(r.nextInt(d.map.entries().size()));
                List<BlockEdits.Touch> cut = blocks.stream().filter(x -> x.type() != MarkdownBlocks.Type.PAGE && x.start() >= c.start() && x.end() <= c.end()).map(x -> new BlockEdits.Touch(x.start(), "delete", null, null)).toList();
                if (!cut.isEmpty()) {
                    run("14 청크 통째로 지우기", d, blocks, cut, stats, bad);
                    if (cut.size() > 2) run("15 청크 거의 비우기", d, blocks, cut.subList(1, cut.size() - 1), stats, bad);
                }
                List<BlockEdits.Touch> many = new ArrayList<>();
                java.util.Set<Integer> used = new java.util.HashSet<>();
                for (int q = 0; q < 6; q++) {
                    MarkdownBlocks.Block x = any(blocks, r);
                    if (used.add(x.start())) many.add(q % 3 == 0 ? new BlockEdits.Touch(x.start(), "set", raw(x.raw() + " 고침"), null) : q % 3 == 1 ? after(x, P) : new BlockEdits.Touch(x.start(), x.type() == MarkdownBlocks.Type.PAGE ? "keep" : "delete", null, null));
                }
                run("16 여섯 곳 한꺼번에", d, blocks, many, stats, bad);
                if (k % 4 == 0) for (BlockEdits.Touch t : List.of(after(g, P), after(g, "#### 새 소제목", "짧은 안내 한 줄입니다."), after(b, P, P, P, P, P),
                        new BlockEdits.Touch(b.start(), "set", raw("짧게"), List.of(raw(P))))) choose(d, blocks, List.of(t), stats, bad);
                if (k % 4 == 0 && cut.size() > 2) choose(d, blocks, cut.subList(1, cut.size() - 1), stats, bad);
            }
        });
        new TreeMap<>(stats).forEach((k, v) -> System.out.printf("%s n=%d | 임베딩 %s | 새 청크 %d | 따라 바뀜 %s | 가장 긴 청크 %s%n", k, v.size(), pct(v, 0),
                v.stream().filter(x -> x[1] > 0).count(), pct(v, 2), pct(v, 3)));
        bad.stream().limit(12).forEach(System.out::println);
        assertThat(bad).as("이어지지 않은 수정 " + bad.size() + "건").isEmpty();
    }

    private static <T> T any(List<T> l, Random r) {
        return l.get(r.nextInt(l.size()));
    }

    private static BlockEdits.Content raw(String s) {
        return new BlockEdits.Content(null, 0, null, null, null, s, null, null, null, null, null);
    }

    private static BlockEdits.Touch after(MarkdownBlocks.Block b, String... raws) {
        return new BlockEdits.Touch(b.start(), "keep", null, java.util.Arrays.stream(raws).map(EditorCorpusTest::raw).toList());
    }

    private static BlockEdits.Touch imageEdit(MarkdownBlocks.Block b, String path, String description) {
        return new BlockEdits.Touch(b.start(), "set", new BlockEdits.Content("IMAGE", 0, null, null, null, null, null, null, path, description, null), null);
    }

    /** 그림이 든 칸마다 첫 그림을 고친다. */
    private static BlockEdits.Touch cellImages(MarkdownBlocks.Block t, TableEdit.CellImage e) {
        List<List<TableEdit.NewCell>> rows = new ArrayList<>();
        for (int r = 0; r < t.rows().size(); r++) {
            List<TableEdit.NewCell> row = new ArrayList<>();
            for (int c = 0; c < t.rows().get(r).size(); c++) row.add(new TableEdit.NewCell(r, c, null, t.rows().get(r).get(c).images().isEmpty() ? null : List.of(e)));
            rows.add(row);
        }
        List<Integer> cols = java.util.stream.IntStream.range(0, t.rows().get(0).size()).boxed().toList();
        return new BlockEdits.Touch(t.start(), "set", new BlockEdits.Content("TABLE", 0, null, null, null, null, rows, cols, null, null, null), null);
    }

    private static BlockEdits.Touch table(MarkdownBlocks.Block t, boolean column, Random r) {
        int rows = t.rows().size();
        int cols = t.rows().get(0).size();
        List<List<TableEdit.NewCell>> out = new ArrayList<>();
        List<Integer> map = new ArrayList<>();
        for (int c = 0; c < cols; c++) map.add(c);
        if (column) map.add(r.nextInt(cols + 1), -1);
        for (int i = 0; i < rows; i++) {
            int row = i;
            out.add(map.stream().map(c -> new TableEdit.NewCell(c < 0 ? -1 : row, Math.max(c, 0), null, null)).toList());
        }
        if (!column) out.add(1 + r.nextInt(rows), map.stream().map(c -> new TableEdit.NewCell(-1, 0, List.of(InlineText.Span.plain("새 값")), null)).toList());
        return new BlockEdits.Touch(t.start(), "set", new BlockEdits.Content("TABLE", 0, null, null, null, null, out, map, null, null, null), null);
    }

    private static void run(String kind, Doc d, List<MarkdownBlocks.Block> blocks, BlockEdits.Touch t, Map<String, List<int[]>> stats, List<String> bad) {
        run(kind, d, blocks, List.of(t), stats, bad);
    }

    /** 내놓은 처리 방법은 모두 지켜져야 한다 — 고르면 그 선택이 계획에 남고, 저장 뒤에도 청크가 MD 와 이어진다. */
    private static void choose(Doc d, List<MarkdownBlocks.Block> blocks, List<BlockEdits.Touch> t, Map<String, List<int[]>> stats, List<String> bad) {
        EditPlanner.Plan auto;
        List<EditPlanner.Hunk> hunks;
        try {
            hunks = BlockEdits.toHunks(d.md, blocks, t);
            auto = EditPlanner.plan(d.md, d.map, d.chunks, hunks, d.settings, d.splitter, Map.of());
        } catch (IllegalArgumentException e) {
            return;
        }
        for (EditPlanner.Item i : auto.items()) {
            for (String o : i.options()) {
                if (o.equals(EditPlanner.AUTO)) continue;
                Map<String, String> choices = Map.of(i.key(), o);
                run("17 고른 방법 " + o, d, blocks, t, choices, stats, bad);
                EditPlanner.Plan p = EditPlanner.plan(d.md, d.map, d.chunks, hunks, d.settings, d.splitter, choices);
                if (p.items().stream().noneMatch(x -> i.key().equals(x.key()) && x.choice().equals(o))) bad.add("17 " + o + " " + d.id + "@" + t.get(0).block() + " 고른 방법이 계획에 없다");
            }
        }
    }

    private static void run(String kind, Doc d, List<MarkdownBlocks.Block> blocks, List<BlockEdits.Touch> t, Map<String, List<int[]>> stats, List<String> bad) {
        run(kind, d, blocks, t, Map.of(), stats, bad);
    }

    private static void run(String kind, Doc d, List<MarkdownBlocks.Block> blocks, List<BlockEdits.Touch> t, Map<String, String> choices, Map<String, List<int[]>> stats,
                            List<String> bad) {
        String at = kind + " " + d.id.substring(0, Math.min(14, d.id.length())) + "@" + t.get(0).block();
        try {
            EditPlanner.Plan p;
            List<EditPlanner.Hunk> hunks;
            try {
                hunks = BlockEdits.toHunks(d.md, blocks, t);
                p = EditPlanner.plan(d.md, d.map, d.chunks, hunks, d.settings, d.splitter, choices);
            } catch (IllegalArgumentException e) {
                return;     // 쪽 구분선처럼 원래 못 고치는 것
            }
            if (p.problem() != null) return;
            if (!p.lines().equals(EditPlannerTest.applied(d.md, hunks))) bad.add(at + " 계획의 MD 가 수정과 다르다");
            List<EditPlanner.Item> live = p.items().stream().filter(i -> i.kind() != EditPlanner.Kind.GONE).toList();
            DocumentLineMap back = DocumentLineMap.of(p.lines(), live.stream().map(EditPlanner.Item::text).toList());
            // 어긋난 구간 둘 사이의 청크를 지우면 하나로 붙으므로 구간 수는 줄 수 있다
            if (back.regions().size() > d.map.regions().size() || back.divergedChunks() != d.map.divergedChunks()) {
                DocumentLineMap.Region r = back.regions().stream().filter(x -> !d.map.regions().contains(x)).findFirst().orElse(null);
                String text = r == null || r.firstChunk() >= live.size() ? "" : live.get(r.firstChunk()).kind() + " <" + live.get(r.firstChunk()).text().replace("\n", "⏎").substring(0, Math.min(160, live.get(r.firstChunk()).text().length())) + ">";
                bad.add(at + " 구간 " + r + " " + text + " md<" + (r == null ? "" : String.join("⏎", p.lines().subList(r.start(), Math.min(p.lines().size(), r.start() + 3)))) + ">");
            }
            java.util.Set<Integer> seen = new java.util.HashSet<>();
            for (EditPlanner.Item i : p.items()) if (i.from() >= 0 && !seen.add(i.from())) bad.add(at + " 청크 " + i.from() + " 가 두 번");
            if (seen.size() != d.chunks.size()) bad.add(at + " 청크 " + (d.chunks.size() - seen.size()) + "개를 잃었다");
            for (EditPlanner.Item i : p.items()) if (i.kind() == EditPlanner.Kind.SAME && !i.text().equals(d.chunks.get(i.from()))) bad.add(at + " 그대로라는데 다르다");
            int edits = (int) (p.count(EditPlanner.Kind.EDIT) + p.count(EditPlanner.Kind.NEW));
            int longest = p.items().stream().filter(i -> i.kind() == EditPlanner.Kind.EDIT || i.kind() == EditPlanner.Kind.NEW).mapToInt(i -> i.text().length()).max().orElse(0);
            stats.computeIfAbsent(kind, k -> Collections.synchronizedList(new ArrayList<>())).add(new int[] {edits, (int) p.count(EditPlanner.Kind.NEW), (int) p.count(EditPlanner.Kind.FOLLOW), longest});
        } catch (RuntimeException e) {
            StackTraceElement s = e.getStackTrace()[0];
            bad.add(at + " 예외 " + e + " " + s);
        }
    }

    private static String pct(List<int[]> v, int k) {
        int[] s = v.stream().mapToInt(x -> x[k]).sorted().toArray();
        return s[s.length / 2] + "/" + s[(int) (s.length * 0.9)] + "/" + s[s.length - 1];
    }
}
