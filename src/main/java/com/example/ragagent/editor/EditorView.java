package com.example.ragagent.editor;

import com.example.ragagent.model.UtcTime;
import com.example.ragagent.service.ChunkDiff;
import com.example.ragagent.service.ChunkImageService;
import com.example.ragagent.service.ChunkReportService;
import com.example.ragagent.workflow.ReviewDiff;
import org.springframework.context.MessageSource;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 편집 화면이 받는 JSON — {@link EditorDocument} 를 화면이 쓰기 좋은 모양으로 옮긴다. 판정은 하지 않는다. */
public final class EditorView {

    /** 제목 목록의 한 줄. {@code block} 은 블록 번호(0부터). */
    public record Heading(int block, int level, String text) {}

    /** 청크 하나 — {@code line} 은 자기 줄의 시작(MD 줄 번호), 어긋난 청크는 -1. */
    public record Chunk(int no, String id, int line, int end, int length) {}

    /** 어긋난 구간. {@code block} 은 구간이 시작하는 블록 번호. */
    public record Diverged(int index, int block, int blocks, int firstChunk, int chunks) {}

    /**
     * 취소할 수 있는 마지막 저장 — {@code at} 은 UTC ISO.
     *
     * @param by        다른 사람이 저장했으면 그 이름, 내가 저장했으면 {@code null}
     * @param retouched 그 뒤에 맥락·키워드를 손질한 청크의 수(취소하면 함께 돌아간다)
     */
    public record LastSave(String at, String by, DocumentSaveService.Summary summary, int retouched) {}

    /** 신고 1건 — {@code at} 은 UTC ISO, {@code changed} 는 신고한 뒤 청크가 바뀌었다는 뜻. */
    public record ReportItem(String reason, String comment, String question, String at, boolean changed) {}

    /**
     * 열린 신고가 있는 청크 하나.
     *
     * @param chunkId 신고를 닫을 때 쓰는 id(지금은 없는 청크일 수 있다)
     * @param no      보일 청크의 순번(1부터), 지금 문서에서 찾지 못했으면 0
     * @param block   보일 블록 번호, 보일 블록이 없으면 -1
     * @param moved   신고한 청크는 없어졌고 원문이 비슷한 다른 청크에 보인다
     * @param name    그 글의 이름(첫 제목이나 첫머리)
     */
    public record Reported(String chunkId, int no, int block, boolean moved, String name, List<ReportItem> reports) {}

    /**
     * @param ids       블록마다의 이름(시작 줄 번호), 블록 번호 순서
     * @param proposals 이 문서를 고치려고 검토를 기다리는 유지보수 수정안 수
     * @param reports   열린 신고 — 문서에 나오는 순서, 자리를 못 찾은 것은 맨 뒤
     * @param misnumbered 번호가 없거나 순서와 어긋나는 제목 수
     */
    public record Outline(String token, String title, String filename, String state, int blocks, List<Integer> ids, List<Heading> headings, List<Chunk> chunks,
                          List<Diverged> diverged, int proposals, LastSave lastSave, List<Reported> reports, int misnumbered) {}

    /**
     * 저장하면 바뀌는 청크 하나.
     *
     * @param no     저장 뒤의 순번(1부터), 없어지는 청크는 지금의 순번
     * @param anchor 화면의 블록 — {@code b줄번호}(원래 블록) 또는 {@code a줄번호:순번}(그 뒤에 넣은 블록), 없어지는 청크는 {@code null}
     * @param key     처리 방법을 고를 때의 이름, 고를 것이 없으면 {@code null}
     * @param options 고를 수 있는 처리 방법, {@code choice} 는 그중 지금 따르는 것
     */
    public record PlanItem(String kind, int no, String name, int before, int after, String why, String anchor, String key, List<String> options,
                           String choice) {}

    /** 저장 뒤의 청크 경계. {@code inside} 는 블록 안에서 시작한다는 뜻. */
    public record Border(int no, String kind, int length, String anchor, boolean inside) {}

    /**
     * @param md          어긋난 구간을 청크 내용으로 맞추며 고치는 MD — 청크는 그대로라 {@code items} 와 따로 센다({@code before}·{@code after} 는 뺀 줄·더한 줄 수)
     * @param changed     저장하면 달라지는 것이 있는가 — 고쳤다가 되돌려 같아졌으면 거짓이다
     * @param misnumbered 저장한 뒤에도 번호가 없거나 순서와 어긋나는 제목 수
     * @param renumbered  저장하며 번호를 다시 매기는 제목 수
     */
    public record PlanView(boolean changed, String digest, String problem, int edited, int added, int removed, int followed, int same, List<PlanItem> items,
                           List<PlanItem> md, List<Border> borders, int misnumbered, int renumbered) {}

    /** 어긋난 구간의 두 글 — 왼쪽은 변환 MD, 오른쪽은 청크(숨은 줄을 뺀 모습). */
    public record RegionView(int index, List<ReviewDiff.Row> md, List<ReviewDiff.Row> chunk) {}

    public record ImageView(int index, String path, String url, boolean unconvertible, String description, boolean described) {}

    public record CellView(List<InlineText.Span> spans, boolean rich, List<ImageView> images) {}

    /**
     * 블록 하나.
     *
     * @param id     시작 줄 번호 — 저장 요청이 블록을 가리키는 이름
     * @param locked 어긋난 구간이라 고칠 수 없다
     */
    public record BlockView(int index, int id, int end, String type, int level, boolean rich, boolean locked, String raw, List<InlineText.Span> spans,
                            List<MarkdownBlocks.Item> items, List<List<CellView>> rows, String code, ImageView image, Integer page) {}

    public record Found(int block, String text) {}

    private static final int MAX_FOUND = 200;

    private EditorView() {}

    /** 열린 신고를 화면의 말로 — 사유 이름은 채팅의 신고 폼과 같은 번들 키({@code chunk.report.reason.*})에서 푼다. */
    public static List<Reported> reports(EditorDocument d, List<ChunkReportService.ReportView> open, MessageSource messages, Locale locale) {
        return ReportPlaces.of(d, open).stream().map(p -> new Reported(p.chunkId(), p.index() + 1, p.block(), p.moved(), name(reported(d, p)),
                p.reports().stream().map(v -> new ReportItem(messages.getMessage("chunk.report.reason." + v.report().reasonCode().toLowerCase(Locale.ROOT), null, v.report().reasonCode(), locale),
                        v.report().comment(), v.report().question(), UtcTime.iso(v.report().createdAt()), v.snapshotStale())).toList())).toList();
    }

    /** 신고된 글 — 이어진 청크면 자기 줄만(첫머리에 붙은 상위 제목은 그 청크의 이름이 아니다), 문서에 없으면 신고할 때의 글. */
    private static List<String> reported(EditorDocument d, ReportPlaces.Place p) {
        if (p.index() < 0) return MdLines.split(p.reports().get(p.reports().size() - 1).report().chunkSnapshot());
        DocumentLineMap.Entry e = d.map().entries().get(p.index());
        return e.aligned() ? d.lines().subList(e.start(), e.end()) : MdLines.split(d.chunks().get(p.index()).fullText());
    }

    public static Outline outline(EditorDocument d, int proposals, LastSave lastSave, List<Reported> reports, int misnumbered) {
        List<Heading> headings = new ArrayList<>();
        List<Diverged> diverged = new ArrayList<>();
        for (int i = 0; i < d.blocks().size(); i++) {
            MarkdownBlocks.Block b = d.blocks().get(i);
            if (b.type() == MarkdownBlocks.Type.HEADING) headings.add(new Heading(i, b.level(), InlineText.plain(b.spans())));
        }
        for (int r = 0; r < d.map().regions().size(); r++) {
            DocumentLineMap.Region g = d.map().regions().get(r);
            int first = d.blocks().size();
            int count = 0;
            for (int i = 0; i < d.blocks().size(); i++) {
                MarkdownBlocks.Block b = d.blocks().get(i);
                boolean in = b.start() < g.end() && g.start() < b.end();
                if (in || b.start() >= g.start() && first == d.blocks().size()) first = Math.min(first, i);
                if (in) count++;
            }
            diverged.add(new Diverged(r, first, count, g.firstChunk(), g.chunkCount()));
        }
        List<Chunk> chunks = new ArrayList<>();
        for (DocumentLineMap.Entry e : d.map().entries()) {
            var row = d.chunks().get(e.index());
            chunks.add(new Chunk(e.index(), row.id(), e.start(), e.end(), row.chunkSize()));
        }
        return new Outline(d.token(), d.title(), d.filename(), d.state().name(), d.blocks().size(), d.blocks().stream().map(MarkdownBlocks.Block::start).toList(), headings, chunks, diverged, proposals, lastSave, reports, misnumbered);
    }

    /** 저장 계획을 화면의 말로. 이유는 요청 언어의 번들에서 푼다({@code editor.why.*}). */
    public static PlanView plan(DocumentEditService.Planned p, int misnumbered, MessageSource messages, Locale locale) {
        EditPlanner.Plan plan = p.plan();
        if (plan.problem() != null) {
            return new PlanView(true, null, why(plan.problem(), messages, locale), 0, 0, 0, 0, 0, List.of(), List.of(), List.of(), 0, 0);
        }
        List<PlanItem> items = new ArrayList<>();
        List<Border> borders = new ArrayList<>();
        Map<EditPlanner.Hunk, Integer> order = new IdentityHashMap<>();         // 화면이 보낸 수정의 순번 — 어긋난 구간을 맞추는 수정은 없다
        for (int i = 0; i < p.edits().hunks().size(); i++) order.put(p.edits().hunks().get(i), i);
        int no = 0;
        for (EditPlanner.Item i : plan.items()) {
            boolean gone = i.kind() == EditPlanner.Kind.GONE;
            if (!gone) no++;
            Anchor at = i.start() < 0 ? null : anchor(p, order, i.start());
            if (i.kind() != EditPlanner.Kind.SAME) {
                items.add(new PlanItem(i.kind().name(), gone ? i.from() + 1 : no, name(gone ? MdLines.split(i.oldText()) : plan.lines().subList(i.start(), i.end())),
                        i.oldText() == null ? 0 : i.oldText().length(), i.text() == null ? 0 : i.text().length(), why(i.why(), messages, locale),
                        at == null ? null : at.name(), i.key(), i.options(), i.choice()));
            }
            if (at != null) borders.add(new Border(no, i.kind().name(), i.text().length(), at.name(), at.inside()));
        }
        return new PlanView(p.changed(), p.digest(), null, (int) plan.count(EditPlanner.Kind.EDIT), (int) plan.count(EditPlanner.Kind.NEW),
                (int) plan.count(EditPlanner.Kind.GONE), (int) plan.count(EditPlanner.Kind.FOLLOW), (int) plan.count(EditPlanner.Kind.SAME), items, resolved(p, order, messages, locale), borders, misnumbered, p.renumbered());
    }

    /** 청크 내용으로 맞추는 구간마다 MD 의 몇 줄이 바뀌는가. */
    private static List<PlanItem> resolved(DocumentEditService.Planned p, Map<EditPlanner.Hunk, Integer> order, MessageSource messages, Locale locale) {
        List<PlanItem> out = new ArrayList<>();
        for (EditPlanner.Hunk h : p.plan().hunks()) {
            if (order.containsKey(h)) continue;
            List<String> was = p.doc().lines().subList(h.start(), h.end());
            ChunkDiff.Result d = ChunkDiff.compare(content(was), content(h.lines()));
            int removed = d == null ? 0 : d.removedLines();
            int added = d == null ? 0 : d.addedLines();
            String block = p.doc().blocks().stream().filter(b -> b.end() > h.start()).findFirst().map(b -> "b" + b.start()).orElse(null);
            out.add(new PlanItem("MD", 0, name(h.lines().isEmpty() ? was : h.lines()), removed, added, why(EditPlanner.Why.of("resolve.md"), messages, locale), block,
                    null, List.of(), EditPlanner.AUTO));
        }
        return out;
    }

    private static String content(List<String> lines) {
        return String.join("\n", lines.stream().filter(l -> !MdLines.empty(l)).toList());
    }

    public static RegionView region(EditorDocument d, int index) {
        if (index < 0 || index >= d.map().regions().size()) throw new RefusedException("editor.why.no-region", index);
        RegionMerge m = new RegionMerge(d.lines(), d.map().regions().get(index), d.chunkTexts(), !SectionSplitter.pageStructured(d.filename()));
        ReviewDiff.Panes panes = ReviewDiff.of(m.mdText(), m.chunkText());
        return new RegionView(index, panes.before(), panes.after());
    }

    private static String why(EditPlanner.Why w, MessageSource messages, Locale locale) {
        return messages.getMessage("editor.why." + w.code(), w.args().toArray(), locale);
    }

    /** 청크의 이름 — 첫 제목, 없으면 글의 첫머리. */
    private static String name(List<String> lines) {
        String first = "";
        for (String l : lines) {
            if (MdLines.empty(l)) continue;
            int level = MdLines.headingLevel(l);
            if (level > 0) return InlineText.plain(InlineText.parse(l.substring(level).strip()).spans());
            if (first.isEmpty()) first = InlineText.plain(InlineText.parse(l.strip()).spans());
        }
        return first.length() > 40 ? first.substring(0, 40) + "…" : first;
    }

    private record Anchor(String name, boolean inside) {}

    /** 새 MD 의 줄이 화면의 어느 블록인가. */
    private static Anchor anchor(DocumentEditService.Planned p, Map<EditPlanner.Hunk, Integer> order, int line) {
        int shift = 0;
        for (EditPlanner.Hunk k : p.plan().hunks()) {
            int at = k.start() + shift;
            if (line < at) break;
            if (line < at + k.lines().size()) {
                int h = order.getOrDefault(k, -1);
                for (BlockEdits.Placed x : p.edits().placed()) {
                    if (x.hunk() != h || line - at < x.offset() || line - at >= x.offset() + x.length()) continue;
                    return new Anchor(x.after() < 0 ? "b" + x.block() : "a" + x.block() + ":" + x.after(), line - at > x.offset());
                }
                return null;        // 맞춘 구간의 새 줄은 저장하고 다시 열어야 블록이 된다
            }
            shift += k.lines().size() - (k.end() - k.start());
        }
        int was = line - shift;
        for (MarkdownBlocks.Block b : p.doc().blocks()) if (was >= b.start() && was < b.end()) return new Anchor("b" + b.start(), was > b.start());
        return null;
    }

    public static List<BlockView> blocks(EditorDocument d, int from, int to) {
        List<BlockView> out = new ArrayList<>();
        for (int i = Math.max(0, from); i < Math.min(to, d.blocks().size()); i++) {
            MarkdownBlocks.Block b = d.blocks().get(i);
            boolean locked = d.map().regions().stream().anyMatch(g -> b.start() < g.end() && g.start() < b.end());
            List<List<CellView>> rows = b.rows() == null ? null : b.rows().stream()
                    .map(r -> r.stream().map(c -> new CellView(c.spans(), c.rich(), c.images().stream().map(EditorView::image).toList())).toList()).toList();
            out.add(new BlockView(i, b.start(), b.end(), b.type().name(), b.level(), b.rich(), locked, b.raw(), b.spans(), b.items(), rows, b.code(),
                    b.image() == null ? null : image(b.image()), b.page()));
        }
        return out;
    }

    private static ImageView image(MarkdownBlocks.Image i) {
        return new ImageView(i.index(), i.path(), ChunkImageService.urlOf(i.path()), i.unconvertible(), i.description(), i.described());
    }

    /** 문서 전체에서 찾기 — 화면은 아직 받지 않은 구간을 못 찾으므로 서버가 찾는다. 대소문자는 가리지 않는다. */
    public static List<Found> find(EditorDocument d, String query) {
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return List.of();
        List<Found> out = new ArrayList<>();
        for (int i = 0; i < d.blocks().size() && out.size() < MAX_FOUND; i++) {
            MarkdownBlocks.Block b = d.blocks().get(i);
            if (b.type() == MarkdownBlocks.Type.PAGE) continue;
            // 그림은 설명에서 찾는다 — 마커의 파일 경로는 사람이 찾는 글이 아니다
            String text = b.spans() != null ? InlineText.plain(b.spans()) : b.image() != null ? b.image().description() : b.raw();
            int at = text.toLowerCase(Locale.ROOT).indexOf(q);
            if (at < 0) continue;
            int s = Math.max(0, at - 30);
            int e = Math.min(text.length(), at + q.length() + 50);
            out.add(new Found(i, (s > 0 ? "…" : "") + text.substring(s, e).replace('\n', ' ') + (e < text.length() ? "…" : "")));
        }
        return out;
    }

    /** 청크 화면에서 넘어올 때 — 그 청크가 시작하는 블록 번호, 모르면 0. */
    public static int blockOfChunk(EditorDocument d, String chunkId) {
        for (DocumentLineMap.Entry e : d.map().entries()) {
            if (!d.chunks().get(e.index()).id().equals(chunkId)) continue;
            int line = e.start();
            if (!e.aligned()) {
                line = d.map().regions().stream().filter(g -> e.index() >= g.firstChunk() && e.index() <= g.lastChunk())
                        .mapToInt(DocumentLineMap.Region::start).findFirst().orElse(0);
            }
            for (int i = 0; i < d.blocks().size(); i++) if (d.blocks().get(i).end() > line) return i;
            return Math.max(0, d.blocks().size() - 1);      // 문서 끝에 있어야 할 청크 — 뒤에 블록이 없다
        }
        return 0;
    }
}
