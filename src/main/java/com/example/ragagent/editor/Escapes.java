package com.example.ragagent.editor;

import com.example.ragagent.editor.MarkdownBlocks.Block;
import com.example.ragagent.editor.MarkdownBlocks.Cell;

import java.util.ArrayList;
import java.util.List;

/**
 * 글자를 지키려고 붙은 {@code \} 를 벗긴다. 편집 화면에서 친 {@code List<String>} 이나 {@code __init__.py} 는 MD 에 {@code List\<String>}·{@code \_\_init\_\_.py} 로
 * 적힌다 — 그래야 화면이 태그나 굵은 글씨로 읽지 않는다. 그런데 검색·답변 프롬프트·DOCX·TXT 는 MD 를 그리지 않으므로, 두면 {@code \} 가 글자로 남아 검색에서
 * 찾지 못하고 답변이 그대로 베낀다.
 *
 * <p><b>원본 문서의 {@code \} 는 건드리지 않는다.</b> 변환기는 {@code C:\_temp}·{@code \\서버\공유} 같은 글을 그대로 옮겨 적으므로 모양만으로는 가를 수 없다. 그래서
 * 바로 고칠 수 있는 블록({@link Block#rich}, 표는 칸마다)에서만 벗긴다: 그런 블록은 다시 쓰면 글자까지 같고, 쓰는 쪽은 없으면 모양이 달라질 때만 {@code \} 를
 * 붙이므로, 거기 있는 {@code \} 는 모두 글자를 지키려고 붙은 것이다.
 *
 * <p>벗긴 글자는 잠시 사용자 정의 영역의 글자로 바꿔 둔다({@link #shield}) — 뒤따르는 정리가 {@code *} 를 다시 굵게 표시로 읽지 않게. 정리가 끝나면
 * {@link #reveal} 로 되돌린다.
 */
public final class Escapes {

    /** {@code 0xE000 + 원래 글자} — 원문에 이 영역의 글자가 있으면 섞이므로 아예 벗기지 않는다. */
    private static final char BASE = '\uE000';
    private static final int SIZE = 128;
    /** 칸 안의 {@code \|} 를 잠시 대신하는 글자. */
    private static final String PIPE = String.valueOf((char) (BASE + 1));

    private Escapes() {}

    /** {@code \} 를 벗기고 그 글자를 가려 둔 글. 벗길 것이 없으면 받은 글 그대로다. */
    public static String shield(String md) {
        if (md == null || !suspicious(md)) return md;
        List<String> lines = new ArrayList<>(List.of(md.split("\n", -1)));
        for (Block b : MarkdownBlocks.parse(lines)) {
            if (b.raw().indexOf('\\') < 0) continue;
            switch (b.type()) {
                case HEADING, PARAGRAPH, QUOTE, LIST -> {
                    if (!b.rich()) continue;
                    boolean heads = b.type() == MarkdownBlocks.Type.PARAGRAPH || b.type() == MarkdownBlocks.Type.QUOTE;
                    String[] now = shieldText(b.raw(), heads).split("\n", -1);
                    for (int i = 0; i < now.length; i++) lines.set(b.start() + i, now[i]);
                }
                case TABLE -> {
                    if (b.rows() == null) continue;
                    for (int r = 0; r < b.rows().size(); r++) {
                        int at = b.start() + (r == 0 ? 0 : r + 1);      // 둘째 줄은 구분선
                        lines.set(at, shieldRow(lines.get(at), b.rows().get(r)));
                    }
                }
                default -> { }
            }
        }
        return String.join("\n", lines);
    }

    /** 가려 둔 글자를 원래 글자로. */
    public static String reveal(String text) {
        if (text == null) return null;
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < BASE || c >= BASE + SIZE) continue;
            if (out == null) out = new StringBuilder(text);
            out.setCharAt(i, (char) (c - BASE));
        }
        return out == null ? text : out.toString();
    }

    private static boolean suspicious(String md) {
        boolean found = false;
        for (int i = 0; i < md.length(); i++) {
            char c = md.charAt(i);
            if (c >= BASE && c < BASE + SIZE) return false;
            if (c == '\\' && i + 1 < md.length() && escaped(md, i, true)) found = true;
        }
        return found;
    }

    /** 칸을 가르는 {@code \|} 는 그대로 둔다 — 벗기면 열이 하나 늘어난다. */
    private static String shieldRow(String line, List<Cell> cells) {
        List<String> raw = TableEdit.cells(line);
        boolean changed = false;
        for (int c = 0; c < raw.size() && c < cells.size(); c++) {
            if (!cells.get(c).rich()) continue;
            String now = shieldText(raw.get(c).replace("\\|", PIPE), false).replace(PIPE, "\\|");
            changed |= !now.equals(raw.get(c));
            raw.set(c, now);
        }
        return changed ? "|" + String.join("|", raw) + "|" : line;
    }

    private static boolean escaped(String text, int at, boolean heads) {
        return InlineText.ESCAPABLE.indexOf(text.charAt(at + 1)) >= 0 || heads && MarkdownBlocks.headEscape(text, at);
    }

    /** @param heads 줄머리에만 붙는 {@code \} 도 본다 — 문단과 인용을 쓸 때만 붙는다 */
    private static String shieldText(String raw, boolean heads) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int p = 0; p < raw.length(); p++) {
            char c = raw.charAt(p);
            if (c == '`') {                     // 코드 안의 \ 는 글자다
                int end = raw.indexOf('`', p + 1);
                if (end < 0) end = raw.length() - 1;
                out.append(raw, p, end + 1);
                p = end;
            } else if (c == '\\' && p + 1 < raw.length() && escaped(raw, p, heads)) {
                out.append((char) (BASE + raw.charAt(++p)));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
