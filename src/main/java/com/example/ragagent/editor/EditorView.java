package com.example.ragagent.editor;

import com.example.ragagent.service.ChunkImageService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 편집 화면이 받는 JSON — {@link EditorDocument} 를 화면이 쓰기 좋은 모양으로 옮긴다. 판정은 하지 않는다. */
public final class EditorView {

    /** 제목 목록의 한 줄. {@code block} 은 블록 번호(0부터). */
    public record Heading(int block, int level, String text) {}

    /** 청크 하나 — {@code line} 은 자기 줄의 시작(MD 줄 번호), 어긋난 청크는 -1. */
    public record Chunk(int no, String id, int line, int end, int length) {}

    /** 어긋난 구간. {@code block} 은 구간이 시작하는 블록 번호. */
    public record Diverged(int index, int block, int blocks, int firstChunk, int chunks) {}

    public record Outline(String token, String title, String filename, String state, int blocks, List<Heading> headings, List<Chunk> chunks,
                          List<Diverged> diverged) {}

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

    public static Outline outline(EditorDocument d) {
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
        return new Outline(d.token(), d.title(), d.filename(), d.state().name(), d.blocks().size(), headings, chunks, diverged);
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
        }
        return 0;
    }
}
