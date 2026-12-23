package com.example.ragagent.editor;

import com.example.ragagent.service.ChunkImageEditor;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 표의 칸 읽기와 행·열 편집(DOCUMENT_EDITOR_DESIGN §4.6). 화면은 표의 새 모양을 칸 목록으로 보내고, 칸마다 <b>원래 어느 칸이었는지</b>를 함께 적는다 —
 * 손대지 않은 칸의 글은 원문을 그대로 옮기고, 행이 통째로 그대로면 줄도 그대로 쓴다. 그래서 행 하나를 더해도 나머지 줄은 바뀌지 않는다.
 */
public final class TableEdit {

    /**
     * 새 표의 칸.
     *
     * @param row          원래 칸의 행(0 = 머리글, 구분선은 세지 않는다). 새 칸이면 -1
     * @param col          원래 칸의 열
     * @param spans        고친 글 — {@code null} 이면 원래 글 그대로(새 칸이면 빈 칸). 고쳤다가 되돌려 원래 글과 같아진 칸은 그대로인 칸으로 본다
     * @param images       칸 안 그림의 수정 — 원래 그림 순서대로, 손대지 않은 자리는 {@code null}
     */
    public record NewCell(int row, int col, List<InlineText.Span> spans, List<CellImage> images) {}

    /**
     * 칸 안 그림 하나의 수정.
     *
     * @param gone        뺀다(설명도 함께)
     * @param path        바꿀 그림 — {@code null} 이면 그대로. 바꾸면 옛 설명은 지운다
     * @param description 새 설명 — {@code null} 이면 그대로, 빈 글이면 지운다
     */
    public record CellImage(boolean gone, String path, String description) {}

    private static final Pattern SEPARATOR = Pattern.compile("^\\s*:?-+:?\\s*$");
    private static final Pattern BR = Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);

    /** 글자로 친 {@code <br>} — 칸 안에서는 {@code \<br>} 도 줄바꿈으로 읽히므로({@code C:\temp\<br>D:\} 같은 원본이 있다) {@code &lt;br>} 로 적는다. */
    private static final Pattern TYPED_BR = Pattern.compile("\\\\<(?=br\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern KEPT_BR = Pattern.compile("&lt;(?=br\\b)", Pattern.CASE_INSENSITIVE);

    private static final Pattern LEADING_BR = Pattern.compile("^(?:<br\\s*/?>\\s*)+", Pattern.CASE_INSENSITIVE);

    private TableEdit() {}

    /** 줄 하나를 칸으로(양끝 {@code |} 제외, {@code \|} 는 가르지 않는다). */
    static List<String> cells(String line) {
        String t = line.strip();
        int from = t.startsWith("|") ? 1 : 0;
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = from; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\\' && i + 1 < t.length()) {
                cur.append(c).append(t.charAt(++i));
            } else if (c == '|') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString());
        return out;
    }

    /** 표를 행(머리글 + 본문)의 칸으로 — 구분선이 없거나 줄마다 열 수가 다르면 {@code null}(MD 글자로 고친다). */
    static List<List<MarkdownBlocks.Cell>> read(List<String> lines) {
        if (lines.size() < 2) return null;
        List<String> sep = cells(lines.get(1));
        int width = cells(lines.get(0)).size();
        if (width == 0 || sep.size() != width || !sep.stream().allMatch(c -> SEPARATOR.matcher(c).matches())) return null;
        List<List<MarkdownBlocks.Cell>> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (i == 1) continue;
            List<String> cs = cells(lines.get(i));
            if (cs.size() != width) return null;
            rows.add(cs.stream().map(TableEdit::cell).toList());
        }
        return rows;
    }

    private static MarkdownBlocks.Cell cell(String raw) {
        List<MarkdownBlocks.Image> images = ChunkImageEditor.markers(raw).stream()
                .map(m -> new MarkdownBlocks.Image(m.index(), m.path(), m.unconvertible(), m.description(), m.hasDescription())).toList();
        if (!images.isEmpty()) {        // 그림과 함께 있는 글도 보인다 — 화면이 그림만 그리면 글이 있는 줄 모르고 지운다
            String rest = raw;
            for (int i = images.size() - 1; i >= 0; i--) rest = ChunkImageEditor.remove(rest, i);
            InlineText.Parsed around = InlineText.parse(decode(rest));
            return new MarkdownBlocks.Cell(around.spans(), false, images);
        }
        String text = decode(raw);
        InlineText.Parsed p = InlineText.parse(text);
        boolean rich = p.exact() && !text.contains("[이미지") && encode(p.spans()).equals(raw.strip());
        return new MarkdownBlocks.Cell(rich ? p.spans() : List.of(InlineText.Span.plain(text)), rich, images);
    }

    /** 칸의 원문을 글로 — {@code <br>} 는 줄바꿈, {@code \|} 는 {@code |}. */
    private static String decode(String raw) {
        return KEPT_BR.matcher(BR.matcher(raw.strip()).replaceAll("\n").replace("\\|", "|")).replaceAll("\\\\<");
    }

    static String encode(List<InlineText.Span> spans) {
        return TYPED_BR.matcher(InlineText.write(spans == null ? List.of() : spans).strip()).replaceAll("&lt;").replace("|", "\\|").replaceAll("\\s*\n\\s*", "<br>");
    }

    /**
     * 새 모양의 표를 MD 줄로.
     *
     * @param old  원래 표의 줄들(새 표면 빈 목록)
     * @param rows 새 표의 행들(첫 행이 머리글)
     * @param cols 새 열마다 원래 열 번호, 새 열이면 -1 — 구분선의 정렬 표시를 옮긴다
     */
    static List<String> write(List<String> old, List<List<NewCell>> rows, List<Integer> cols) {
        if (rows == null || rows.isEmpty() || cols == null || cols.isEmpty()) throw new RefusedException("editor.why.table-empty");
        List<List<String>> was = new ArrayList<>();
        for (int i = 0; i < old.size(); i++) if (i != 1) was.add(cells(old.get(i)));
        List<String> sep = old.size() > 1 ? cells(old.get(1)) : List.of();
        boolean sameCols = !old.isEmpty() && cols.size() == sep.size();
        for (int c = 0; c < cols.size() && sameCols; c++) sameCols = cols.get(c) == c;

        List<String> out = new ArrayList<>();
        for (int r = 0; r < rows.size(); r++) {
            List<NewCell> row = rows.get(r);
            if (row.size() != cols.size()) throw new RefusedException("editor.why.table-width");
            boolean untouched = sameCols;
            for (int c = 0; c < row.size() && untouched; c++) {
                NewCell x = row.get(c);
                untouched = x.row() >= 0 && x.row() < was.size() && x.row() == row.get(0).row() && x.col() == c
                        && text(x, was).equals(was.get(x.row()).get(c).strip());
            }
            if (untouched) {
                int src = row.get(0).row();
                out.add(old.get(src == 0 ? 0 : src + 1));
            } else {
                StringBuilder sb = new StringBuilder("|");
                for (NewCell x : row) sb.append(' ').append(text(x, was)).append(" |");
                out.add(sb.toString());
            }
            if (r == 0) {
                if (sameCols) {
                    out.add(old.get(1));
                } else {
                    StringBuilder sb = new StringBuilder("|");
                    for (int c : cols) sb.append(' ').append(c >= 0 && c < sep.size() ? sep.get(c).strip() : "---").append(" |");
                    out.add(sb.toString());
                }
            }
        }
        return out;
    }

    private static String text(NewCell x, List<List<String>> was) {
        if (x.spans() != null) return encode(x.spans());
        if (x.row() < 0 || x.row() >= was.size() || x.col() < 0 || x.col() >= was.get(x.row()).size()) return "";
        String raw = was.get(x.row()).get(x.col()).strip();
        if (x.images() == null) return raw;
        // 앞에 | 를 붙여 표 줄로 보이게 한다 — 설명이 없던 그림에 설명을 붙일 때 줄바꿈이 아니라 <br> 로 잇는 근거다
        String line = "| " + raw;
        boolean gone = false;
        for (int i = x.images().size() - 1; i >= 0; i--) {      // 뒤에서부터 — 빼도 앞 그림의 순번이 그대로다
            CellImage e = x.images().get(i);
            if (e == null) continue;
            if (e.gone()) {
                line = ChunkImageEditor.remove(line, i);
                gone = true;
                continue;
            }
            if (e.path() != null) line = ChunkImageEditor.replace(line, i, e.path());
            if (e.description() != null) line = ChunkImageEditor.setDescription(line, i, BlockEdits.caption(e.description()));
        }
        String out = line.substring(1).strip();
        return gone ? LEADING_BR.matcher(out).replaceFirst("") : out;       // 칸 첫머리의 그림을 뺀 자리에 줄바꿈이 매달리지 않게
    }
}
