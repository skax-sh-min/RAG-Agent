package com.example.ragagent.editor;

import com.example.ragagent.service.ChunkImageEditor;
import com.example.ragagent.service.VisionDescriptionService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 화면이 보낸 블록 단위 수정을 MD 줄 구간({@link EditPlanner.Hunk})으로 옮긴다. 원래 블록은 <b>시작 줄 번호</b>로 가리키고, 서버가 같은 MD 를 다시 나눠
 * 그 번호의 블록을 찾는다 — 화면이 본 MD 와 지금의 MD 가 같은지는 부르는 쪽이 해시로 먼저 확인한다.
 */
public final class BlockEdits {

    public static final String SET = "set";
    public static final String DELETE = "delete";
    public static final String KEEP = "keep";
    /** {@link Touch#block()} — 문서 맨 앞(첫 블록보다 앞)에 넣기. */
    public static final int TOP = -1;

    /**
     * 블록의 새 내용. {@code raw} 가 있으면 MD 글자 그대로(글자 편집·옮긴 블록)이고 나머지는 보지 않는다.
     *
     * @param type        {@link MarkdownBlocks.Type} 이름
     * @param rows        표의 새 모양, {@code cols} 는 열마다 원래 열 번호(새 열은 -1)
     * @param path        그림 경로 — 새 그림이거나 바꿀 때만
     * @param description 그림 설명 — {@code null} 이면 그대로, 빈 글이면 지운다
     * @param from        새 자리로 옮긴 표·그림이 원래 어느 블록이었나(시작 줄 번호) — 손대지 않은 칸의 글이나 그림을 거기서 찾는다. 새로 만든 것은 {@code null}
     */
    public record Content(String type, int level, List<InlineText.Span> spans, List<MarkdownBlocks.Item> items, String code, String raw,
                          List<List<TableEdit.NewCell>> rows, List<Integer> cols, String path, String description, Integer from) {

        Content movedTo(Integer start) {
            return new Content(type, level, spans, items, code, raw, rows, cols, path, description, start);
        }
    }

    /** 원래 블록 하나에 일어난 일 — 그대로 두거나 고치거나 지우고, 그 뒤에 새 블록들을 넣는다. */
    public record Touch(int block, String action, Content content, List<Content> after) {}

    /**
     * 고친 줄들 안에서 블록 하나가 놓인 자리 — 저장 계획의 청크 경계를 화면의 블록에 되짚는다.
     *
     * @param hunk   몇째 구간의
     * @param offset 몇째 줄부터
     * @param after  원래 블록 자신이면 -1, 그 뒤에 넣은 블록이면 그 순번
     */
    public record Placed(int hunk, int offset, int length, int block, int after) {}

    public record Resolved(List<EditPlanner.Hunk> hunks, List<Placed> placed) {}

    private BlockEdits() {}

    /** @throws IllegalArgumentException 없는 블록을 가리키거나 쓸 수 없는 내용 */
    public static List<EditPlanner.Hunk> toHunks(List<String> md, List<MarkdownBlocks.Block> blocks, List<Touch> touches) {
        return resolve(md, blocks, touches).hunks();
    }

    /** @throws IllegalArgumentException 없는 블록을 가리키거나 쓸 수 없는 내용 */
    public static Resolved resolve(List<String> md, List<MarkdownBlocks.Block> blocks, List<Touch> touches) {
        Map<Integer, MarkdownBlocks.Block> byStart = new HashMap<>();
        for (MarkdownBlocks.Block b : blocks) byStart.put(b.start(), b);
        Map<Integer, Touch> sorted = new TreeMap<>();
        for (Touch t : touches == null ? List.<Touch>of() : touches) {
            if (t.block() != TOP && !byStart.containsKey(t.block())) throw new IllegalArgumentException("문서에 없는 자리입니다: " + t.block());
            if (sorted.put(t.block(), t) != null) throw new IllegalArgumentException("같은 자리를 두 번 고쳤습니다: " + t.block());
        }
        List<EditPlanner.Hunk> out = new ArrayList<>();
        List<Placed> placed = new ArrayList<>();
        for (Touch t : sorted.values()) {
            List<Part> added = new ArrayList<>();
            int k = 0;
            for (Content c : t.after() == null ? List.<Content>of() : t.after()) {
                List<String> l = render(c, null, md, byStart);
                if (!l.isEmpty()) added.add(new Part(l, k));
                k++;
            }
            if (t.block() == TOP) {
                int at = blocks.isEmpty() ? md.size() : blocks.get(0).start();
                if (!added.isEmpty()) put(out, placed, at, at, t.block(), added, false, at < md.size());
                continue;
            }
            MarkdownBlocks.Block b = byStart.get(t.block());
            String action = t.action() == null ? KEEP : t.action();
            List<String> own = List.of();
            if (SET.equals(action)) {
                own = render(t.content(), b, md, byStart);
                if (own.equals(md.subList(b.start(), b.end()))) action = KEEP;
                else if (own.isEmpty()) action = DELETE;
            }
            boolean tight = b.end() < md.size() && !md.get(b.end()).isBlank();
            if (KEEP.equals(action)) {
                if (!added.isEmpty()) put(out, placed, b.end(), b.end(), t.block(), added, true, tight);
            } else if (SET.equals(action)) {
                put(out, placed, b.start(), b.end(), t.block(), List.of(new Part(own, -1)), false, false);
                // 뒤에 넣은 글은 따로 둔다 — 한 구간으로 묶으면 청크 경계에 넣은 글인데도 앞 청크의 수정으로 보여 자리를 고를 수 없다
                if (!added.isEmpty()) put(out, placed, b.end(), b.end(), t.block(), added, true, tight);
            } else if (DELETE.equals(action)) {
                if (b.type() == MarkdownBlocks.Type.PAGE) throw new IllegalArgumentException("쪽 구분선은 지울 수 없습니다");
                if (added.isEmpty()) {
                    // 앞이 빈 줄이면 뒤따르는 빈 줄도 함께 지운다 — 빈 줄이 두 겹으로 남지 않게
                    int end = b.end();
                    if (b.start() == 0 || md.get(b.start() - 1).isBlank()) while (end < md.size() && md.get(end).isBlank()) end++;
                    out.add(new EditPlanner.Hunk(b.start(), end, List.of()));
                } else {
                    put(out, placed, b.start(), b.end(), t.block(), added, false, tight);
                }
            } else {
                throw new IllegalArgumentException("알 수 없는 작업입니다: " + action);
            }
        }
        return new Resolved(List.copyOf(out), List.copyOf(placed));
    }

    private record Part(List<String> lines, int after) {}

    /** 블록들을 빈 줄 하나씩 사이에 두고 이어 한 구간으로 — 블록마다의 자리를 함께 적는다. */
    private static void put(List<EditPlanner.Hunk> out, List<Placed> placed, int start, int end, int block, List<Part> parts, boolean before, boolean after) {
        List<String> lines = new ArrayList<>();
        if (before) lines.add("");
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) lines.add("");
            placed.add(new Placed(out.size(), lines.size(), parts.get(i).lines().size(), block, parts.get(i).after()));
            lines.addAll(parts.get(i).lines());
        }
        if (after) lines.add("");
        out.add(new EditPlanner.Hunk(start, end, List.copyOf(lines)));
    }

    /**
     * 고친 블록 하나를 MD 글자로 — 화면이 고치던 블록을 MD 글자 편집으로 넘길 때 쓴다.
     *
     * @param block 고친 원래 블록, 새로 넣은 블록이면 {@code null}
     * @throws IllegalArgumentException 없는 블록을 가리키거나 쓸 수 없는 내용
     */
    public static String markdown(List<String> md, List<MarkdownBlocks.Block> blocks, Integer block, Content content) {
        Map<Integer, MarkdownBlocks.Block> byStart = new HashMap<>();
        for (MarkdownBlocks.Block b : blocks) byStart.put(b.start(), b);
        if (block != null && !byStart.containsKey(block)) throw new IllegalArgumentException("문서에 없는 자리입니다: " + block);
        return String.join("\n", render(content, block == null ? null : byStart.get(block), md, byStart));
    }

    /** 블록 하나의 새 줄들. 비었으면 빈 목록(부르는 쪽이 지우기로 본다). */
    private static List<String> render(Content c, MarkdownBlocks.Block old, List<String> md, Map<Integer, MarkdownBlocks.Block> byStart) {
        if (c == null) throw new IllegalArgumentException("내용이 없습니다");
        if (old != null && old.type() == MarkdownBlocks.Type.PAGE) throw new IllegalArgumentException("쪽 구분선은 고칠 수 없습니다");
        List<String> was = old == null ? List.of() : md.subList(old.start(), old.end());
        if (c.raw() != null) return raw(c.raw());
        MarkdownBlocks.Type type;
        try {
            type = MarkdownBlocks.Type.valueOf(c.type() == null ? "" : c.type());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("알 수 없는 블록입니다: " + c.type());
        }
        boolean same = old != null && old.type() == type;
        switch (type) {
            case PAGE -> throw new IllegalArgumentException("쪽 구분선은 넣을 수 없습니다");
            case TABLE -> {
                MarkdownBlocks.Block src = same ? old : moved(c, type, byStart);
                if (src != null) return TableEdit.write(md.subList(src.start(), src.end()), c.rows(), c.cols());
                List<String> made = TableEdit.write(List.of(), c.rows(), c.cols());
                // 넣기만 하고 아무 칸도 채우지 않은 표는 빈 문단처럼 저장하지 않는다
                boolean blank = made.stream().filter(l -> l != made.get(1)).flatMap(l -> TableEdit.cells(l).stream()).allMatch(String::isBlank);
                return blank ? List.of() : made;
            }
            case IMAGE -> {
                MarkdownBlocks.Block src = same ? old : moved(c, type, byStart);
                String text = src != null ? String.join("\n", md.subList(src.start(), src.end())) : "[이미지: " + requirePath(c.path()) + "]";
                if (src != null && c.path() != null && !c.path().equals(src.image().path())) text = ChunkImageEditor.replace(text, 0, c.path());
                if (c.description() != null) text = ChunkImageEditor.setDescription(text, 0, caption(c.description()));
                return MdLines.split(text);
            }
            case CODE -> {
                List<String> lines = new ArrayList<>(MarkdownBlocks.write(type, 0, null, null, c.code()));
                if (same && old.rich()) {       // 언어 표시가 붙은 여는 줄과 닫는 줄은 원문 그대로
                    lines.set(0, was.get(0));
                    lines.set(lines.size() - 1, was.get(was.size() - 1));
                }
                return lines;
            }
            default -> {
                return MarkdownBlocks.write(type, c.level(), c.spans(), c.items(), null);
            }
        }
    }

    /** 옮기기 전의 블록 — 옮긴 것이 아니면 {@code null}. */
    private static MarkdownBlocks.Block moved(Content c, MarkdownBlocks.Type type, Map<Integer, MarkdownBlocks.Block> byStart) {
        if (c.from() == null) return null;
        MarkdownBlocks.Block src = byStart.get(c.from());
        if (src == null || src.type() != type) throw new IllegalArgumentException("옮긴 블록의 원래 자리를 찾을 수 없습니다: " + c.from());
        return src;
    }

    /** 사람이 쓴 그림 설명 — 구조를 깨는 글자를 바꾸고, 너무 길면 자르지 않고 거절한다. */
    static String caption(String description) {
        String d = ChunkImageEditor.cleanDescription(description);
        if (d.length() > VisionDescriptionService.MAX_CAPTION_CHARS) {
            throw new IllegalArgumentException("그림 설명은 " + VisionDescriptionService.MAX_CAPTION_CHARS + "자까지 쓸 수 있습니다(지금 " + d.length() + "자)");
        }
        return d;
    }

    /** 이 수정이 새로 쓰는 그림 경로들 — 쓸 수 있는 그림인지는 부르는 쪽이 확인한다. */
    static List<String> newImages(Content c) {
        List<String> out = new ArrayList<>();
        if (c == null || c.raw() != null) return out;
        if (c.path() != null) out.add(c.path());
        for (List<TableEdit.NewCell> row : c.rows() == null ? List.<List<TableEdit.NewCell>>of() : c.rows()) {
            for (TableEdit.NewCell x : row) {
                for (TableEdit.CellImage i : x.images() == null ? List.<TableEdit.CellImage>of() : x.images()) if (i != null && i.path() != null) out.add(i.path());
            }
        }
        return out;
    }

    private static List<String> raw(String raw) {
        List<String> l = new ArrayList<>(MdLines.split(raw));
        while (!l.isEmpty() && l.get(0).isBlank()) l.remove(0);
        while (!l.isEmpty() && l.get(l.size() - 1).isBlank()) l.remove(l.size() - 1);
        if (l.stream().filter(MdLines::fence).count() % 2 != 0) throw new IllegalArgumentException("코드 블록이 닫히지 않았습니다 — ``` 의 짝을 맞춰 주세요");
        boolean code = false;
        for (String line : l) {
            if (MdLines.fence(line)) code = !code;
            else if (!code && MdLines.marker(line)) throw new IllegalArgumentException("쪽 구분선은 넣을 수 없습니다");
        }
        return l;
    }

    private static String requirePath(String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("그림 파일이 없습니다");
        return path.strip();
    }
}
