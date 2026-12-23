package com.example.ragagent.editor;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 변환 MD 를 화면이 한 덩어리씩 고칠 수 있는 블록으로 나누고(DOCUMENT_EDITOR_DESIGN §4.3), 고친 블록을 MD 줄로 되돌린다.
 *
 * <p><b>왕복 검사가 전부다.</b> 블록을 읽어 다시 쓴 줄이 원래 줄과 <b>글자까지 같을 때만</b> 화면에서 바로 고치게 한다({@link Block#rich()}). 하나라도 다르면
 * 그 블록은 MD 글자로 고친다 — 그래서 화면이 모르는 모양을 잃은 채 저장되는 일이 없다. 손대지 않은 블록은 다시 쓰지 않으므로 애초에 바뀌지 않는다.
 */
public final class MarkdownBlocks {

    public enum Type { HEADING, PARAGRAPH, LIST, QUOTE, CODE, TABLE, IMAGE, RULE, PAGE }

    /** 목록의 한 항목 — {@code prefix} 는 들여쓰기·글머리·공백까지 원문 그대로({@code "  - "}). */
    public record Item(String prefix, List<InlineText.Span> spans) {}

    /** 표의 한 칸. {@code images} 가 있으면 그림이 든 칸(글자로 고치지 않는다)이고 {@code spans} 는 그림을 뺀 나머지 글이다. */
    public record Cell(List<InlineText.Span> spans, boolean rich, List<Image> images) {}

    public record Image(int index, String path, boolean unconvertible, String description, boolean described) {}

    /**
     * 블록 하나. MD 의 [{@code start}, {@code end}) 줄이고 블록 사이의 빈 줄은 어느 블록에도 들지 않는다.
     *
     * @param level 제목 수준(1~6), 제목이 아니면 0
     * @param rich  화면에서 바로 고칠 수 있는가 — 거짓이면 {@code raw} 를 글자로 고친다
     * @param page  {@link Type#PAGE} 의 쪽 번호
     */
    public record Block(int start, int end, Type type, int level, boolean rich, String raw, List<InlineText.Span> spans, List<Item> items,
                        List<List<Cell>> rows, String code, Image image, Integer page) {}

    private static final Pattern ITEM = Pattern.compile("^(\\s*(?:[-*+]|\\d{1,9}[.)])\\s+)(\\S.*)$");
    private static final Pattern ITEM_START = Pattern.compile("^\\s*(?:[-*+]|\\d{1,9}[.)])(?:\\s.*)?$");
    private static final Pattern IMAGE = Pattern.compile("^\\s*\\[이미지(\\([^)]*\\))?:[ \\t]*([^\\]]+?)[ \\t]*]\\s*$");
    private static final Pattern DESCRIPTION = Pattern.compile("^\\s*\\[이미지 설명:([^\\]]*)]\\s*$");
    private static final Pattern PAGE_NO = Pattern.compile("(\\d+)");

    private MarkdownBlocks() {}

    // ── 읽기 ────────────────────────────────────────────────────────────────

    public static List<Block> parse(List<String> lines) {
        List<Block> out = new ArrayList<>();
        int i = 0;
        while (i < lines.size()) {
            if (lines.get(i).isBlank()) {
                i++;
                continue;
            }
            int end = endOf(lines, i);
            out.add(read(lines, i, end));
            i = end;
        }
        return out;
    }

    private static int endOf(List<String> lines, int i) {
        String line = lines.get(i);
        int n = lines.size();
        if (MdLines.fence(line)) {
            for (int k = i + 1; k < n; k++) if (MdLines.fence(lines.get(k))) return k + 1;
            return n;
        }
        if (MdLines.marker(line) || MdLines.headingLevel(line) > 0 || MdLines.rule(line)) return i + 1;
        if (IMAGE.matcher(line).matches()) return i + 1 < n && DESCRIPTION.matcher(lines.get(i + 1)).matches() ? i + 2 : i + 1;
        boolean table = MdLines.table(line);
        boolean list = ITEM_START.matcher(line).matches();
        boolean quote = line.strip().startsWith(">");
        int k = i + 1;
        for (; k < n; k++) {
            String next = lines.get(k);
            if (next.isBlank() || MdLines.fence(next) || MdLines.marker(next) || MdLines.headingLevel(next) > 0 || IMAGE.matcher(next).matches()) break;
            if (table != MdLines.table(next) || quote != next.strip().startsWith(">")) break;
            if (!list && !table && !quote && (ITEM_START.matcher(next).matches() || MdLines.rule(next))) break;
        }
        return k;
    }

    private static Block read(List<String> lines, int start, int end) {
        String first = lines.get(start);
        String raw = String.join("\n", lines.subList(start, end));
        Block b;
        if (MdLines.marker(first)) {
            Matcher m = PAGE_NO.matcher(first);
            return new Block(start, end, Type.PAGE, 0, false, raw, null, null, null, null, null, m.find() ? Integer.valueOf(m.group(1)) : null);
        }
        if (MdLines.fence(first)) {
            boolean closed = end - start >= 2 && MdLines.fence(lines.get(end - 1));
            String code = closed ? String.join("\n", lines.subList(start + 1, end - 1)) : null;
            return new Block(start, end, Type.CODE, 0, closed, raw, null, null, null, code, null, null);
        }
        int level = MdLines.headingLevel(first);
        if (level > 0) {
            InlineText.Parsed p = InlineText.parse(first.substring(level).strip());
            b = new Block(start, end, Type.HEADING, level, p.exact(), raw, p.spans(), null, null, null, null, null);
        } else if (MdLines.rule(first)) {
            return new Block(start, end, Type.RULE, 0, false, raw, null, null, null, null, null, null);
        } else if (IMAGE.matcher(first).matches()) {
            Matcher m = IMAGE.matcher(first);
            m.matches();
            Matcher d = end - start == 2 ? DESCRIPTION.matcher(lines.get(start + 1)) : null;
            boolean described = d != null && d.matches();
            return new Block(start, end, Type.IMAGE, 0, true, raw, null, null, null, null,
                    new Image(0, m.group(2).strip(), m.group(1) != null, described ? d.group(1).strip() : "", described), null);
        } else if (MdLines.table(first)) {
            List<List<Cell>> rows = TableEdit.read(lines.subList(start, end));
            return new Block(start, end, Type.TABLE, 0, rows != null, raw, null, null, rows, null, null, null);
        } else if (first.strip().startsWith(">")) {
            boolean simple = lines.subList(start, end).stream().allMatch(l -> l.startsWith("> ") && l.length() > 2 && plainStart(l.substring(2)));
            InlineText.Parsed p = simple ? InlineText.parse(String.join("\n", lines.subList(start, end).stream().map(l -> opened(l.substring(2))).toList())) : null;
            b = new Block(start, end, Type.QUOTE, 0, simple && p.exact(), raw, simple ? p.spans() : null, null, null, null, null, null);
        } else if (ITEM_START.matcher(first).matches()) {
            // 글머리 없는 줄은 앞 항목에 이어지는 줄이다 — 항목 안의 줄바꿈으로 다룬다
            List<String[]> found = new ArrayList<>();
            boolean ok = true;
            for (String l : lines.subList(start, end)) {
                Matcher m = ITEM.matcher(l);
                if (m.matches()) found.add(new String[] {m.group(1), m.group(2)});
                else if (found.isEmpty() || ITEM_START.matcher(l).matches()) ok = false;
                else found.get(found.size() - 1)[1] += "\n" + l;
            }
            List<Item> items = new ArrayList<>();
            for (String[] f : found) {
                InlineText.Parsed p = InlineText.parse(f[1]);
                ok &= p.exact();
                items.add(new Item(f[0], p.spans()));
            }
            b = new Block(start, end, Type.LIST, 0, ok, raw, null, ok ? items : null, null, null, null, null);
        } else {
            InlineText.Parsed p = InlineText.parse(String.join("\n", lines.subList(start, end).stream().map(MarkdownBlocks::opened).toList()));
            b = new Block(start, end, Type.PARAGRAPH, 0, p.exact(), raw, p.spans(), null, null, null, null, null);
        }
        if (!b.rich()) return b;
        List<String> back;
        try {
            back = write(b.type(), b.level(), b.spans(), b.items(), null);
        } catch (IllegalArgumentException e) {
            back = null;
        }
        if (lines.subList(start, end).equals(back)) return b;
        return new Block(start, end, b.type(), b.level(), false, raw, b.spans(), null, null, null, null, null);
    }

    /**
     * {@link #paragraph} 가 줄머리에 붙인 {@code \} 중 글자 모양 읽기({@link InlineText#ESCAPABLE})가 모르는 둘 — {@code 1\)} 과 {@code \~~~} — 을 벗긴 줄. 줄머리에서만
     * 본다: 글 가운데의 {@code \)} 는 원본의 경로({@code (예: C:\temp\)})일 수 있다.
     */
    private static String opened(String line) {
        int at = headEscape(line);
        return at < 0 ? line : line.substring(0, at) + line.substring(at + 1);
    }

    /** 줄머리의 {@code 1\)}·{@code \~~~} 에서 {@code \} 의 자리, 없으면 -1. */
    private static int headEscape(String line) {
        if (line.startsWith("\\~~~")) return 0;
        int d = 0;
        while (d < line.length() && d < 9 && Character.isDigit(line.charAt(d))) d++;
        return d > 0 && line.startsWith("\\)", d) ? d : -1;
    }

    /** {@code text} 의 {@code at} 자리가 줄머리의 {@code 1\)}·{@code \~~~} 에 있는 {@code \} 인가. */
    static boolean headEscape(String text, int at) {
        int line = text.lastIndexOf('\n', at) + 1;
        if (text.startsWith("> ", line)) line += 2;
        int end = text.indexOf('\n', at);
        return line <= at && headEscape(text.substring(line, end < 0 ? text.length() : end)) == at - line;
    }

    /** 글 첫머리가 다른 블록으로 읽히지 않는가. */
    private static boolean plainStart(String line) {
        List<String> one = List.of(line);
        return !line.isBlank() && !MdLines.fence(line) && !MdLines.marker(line) && MdLines.headingLevel(line) == 0 && !MdLines.table(line)
                && !IMAGE.matcher(line).matches() && !ITEM_START.matcher(line).matches() && !MdLines.rule(line)
                && !one.get(0).strip().startsWith(">");
    }

    // ── 쓰기 ────────────────────────────────────────────────────────────────

    /**
     * 고친 블록을 MD 줄로 — 글이 없는 제목·문단·항목은 빈 목록이다(부르는 쪽이 지우기로 본다). 표와 그림은 {@link TableEdit}·{@code ChunkImageEditor} 가 맡고 여기로 오지 않는다.
     *
     * @throws IllegalArgumentException 쓸 수 없는 내용(코드 안의 ``` 줄 등)
     */
    static List<String> write(Type type, int level, List<InlineText.Span> spans, List<Item> items, String code) {
        return switch (type) {
            case HEADING -> {
                // 제목 글은 목차·출처·숨은 줄에 그대로 복사되므로 코드 말고는 모양을 싣지 않는다
                List<InlineText.Span> bare = nullSafe(spans).stream()
                        .map(s -> new InlineText.Span(s.text().replace('\n', ' '), false, false, false, s.c(), s.href(), null)).toList();
                String text = InlineText.write(bare).strip();
                yield text.isEmpty() ? List.of() : List.of("#".repeat(Math.max(1, Math.min(6, level))) + " " + text);
            }
            case QUOTE -> paragraph(spans).stream().map(l -> "> " + l).toList();
            case LIST -> {
                List<String> out = new ArrayList<>();
                for (Item it : items == null ? List.<Item>of() : items) {
                    String[] text = InlineText.write(nullSafe(it.spans())).stripLeading().split("\n", -1);
                    if (text[0].isBlank()) continue;
                    String prefix = it.prefix() != null && ITEM.matcher(it.prefix() + "x").matches() ? it.prefix() : "- ";
                    out.add(MdLines.rule(prefix + text[0]) ? prefix + "\\" + text[0] : prefix + text[0]);        // "- --" 는 구분선이다
                    for (int k = 1; k < text.length; k++) {
                        if (text[k].isBlank()) continue;
                        if (plainStart(text[k])) out.add(text[k]);
                        else out.set(out.size() - 1, out.get(out.size() - 1) + " " + text[k].strip());   // 새 항목·제목으로 읽힐 줄은 앞줄에 잇는다
                    }
                }
                yield out;
            }
            case CODE -> {
                String body = code == null ? "" : code.replace("\r\n", "\n");
                if (body.lines().anyMatch(MdLines::fence)) throw new IllegalArgumentException("코드 안에는 ``` 로 시작하는 줄을 넣을 수 없습니다");
                List<String> out = new ArrayList<>();
                out.add("```");
                if (!body.isEmpty()) out.addAll(List.of(body.split("\n", -1)));
                out.add("```");
                yield out;
            }
            case RULE -> List.of("---");
            default -> paragraph(spans);
        };
    }

    /** 문단 — 다른 블록으로 읽힐 첫머리(#, -, 1., |, > …)는 역슬래시로 막는다. 빈 줄은 문단을 가르므로 뺀다. */
    private static List<String> paragraph(List<InlineText.Span> spans) {
        List<String> out = new ArrayList<>();
        for (String line : InlineText.write(nullSafe(spans)).split("\n", -1)) {
            if (line.isBlank()) continue;
            if (!plainStart(line)) {
                String t = line.stripLeading();
                Matcher number = Pattern.compile("^(\\d{1,9})([.)].*)$").matcher(t);
                line = number.matches() ? number.group(1) + "\\" + number.group(2) : "\\" + t;
            } else if (headEscape(line) >= 0) {
                line = line.substring(0, headEscape(line)) + "\\" + line.substring(headEscape(line));      // 글이 정말 "1\)" 로 시작한다
            }
            out.add(line);
        }
        return out;
    }

    private static List<InlineText.Span> nullSafe(List<InlineText.Span> spans) {
        return spans == null ? List.of() : spans;
    }
}
