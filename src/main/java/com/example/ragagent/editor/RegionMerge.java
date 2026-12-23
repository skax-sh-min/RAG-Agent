package com.example.ragagent.editor;

import com.example.ragagent.editor.DocumentLineMap.Region;
import com.example.ragagent.ingestion.ChunkSplitter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 어긋난 구간의 청크 본문을 <b>문서의 글</b>로 되돌린다(DOCUMENT_EDITOR_DESIGN §7) — 청크에는 분할기가 덧붙인 숨은 줄(상위 제목 · {@code (2)} 제목 · 코드 이어짐
 * 표시 · 다시 넣은 표 머리글)이 있어, 그대로 MD 에 옮기면 제목이 두 번 나온다.
 *
 * <p>MD 의 줄과 청크의 줄을 짝지어(LCS) 같은 줄은 MD 의 것을 그대로 두고 다른 곳만 청크의 줄로 바꾼다. 쪽 표지와 분할기가 뺀 반복 제목은 청크에 없는 것이
 * 정상이므로 남긴다. 결과가 정말 이어지는지는 부르는 쪽({@link EditPlanner})이 줄 대응표를 다시 만들어 확인한다.
 */
final class RegionMerge {

    /** @param md 짝지은 MD 줄 번호, 청크에만 있으면 -1. 빈 줄이면 {@code text} 가 비었다 */
    private record Row(int chunk, String text, int md) {
        boolean blank() {
            return text.isEmpty();
        }
    }

    private static final Pattern PIECE_NO = Pattern.compile(" \\(\\d+\\)$");
    private static final long MAX_CELLS = 16_000_000L;

    private final List<String> md;
    private final Region region;
    private final List<Row> rows;
    /** 청크에는 없지만 MD 에 남겨 둘 줄 — 쪽 표지와 그 뒤에 되풀이된 제목. */
    private final Set<Integer> kept = new HashSet<>();

    /** @param chapters 제목이 장 구조인 형식인가 — 슬라이드·쪽 단위 형식은 상위 제목을 덧붙이지 않으므로, 청크의 제목은 번호가 붙은 것만 숨은 줄이다 */
    RegionMerge(List<String> md, Region region, List<String> chunks, boolean chapters) {
        this.md = md;
        this.region = region;
        this.rows = visible(chunks, chapters);
        Set<String> seen = new HashSet<>();
        Set<Integer> matched = new HashSet<>();
        for (Row r : rows) if (r.md() >= 0) matched.add(r.md());
        int[] fence = MdLines.fenceOpen(md);
        boolean newPage = false;
        for (int i = region.start(); i < region.end(); i++) {
            String line = md.get(i);
            if (MdLines.marker(line)) {
                kept.add(i);
                newPage = true;
            } else if (!line.isBlank()) {
                boolean heading = fence[i] < 0 && MdLines.headingLevel(line) > 0;
                if (newPage && heading && !matched.contains(i) && seen.contains(MdLines.norm(line))) kept.add(i);
                else newPage = false;
                if (heading) seen.add(MdLines.norm(line));
            }
        }
    }

    // ── 결과 ────────────────────────────────────────────────────────────────

    /** 이 구간의 MD 글 — 쪽 표지와 반복 제목을 뺀, 청크와 견줄 수 있는 모습. */
    String mdText() {
        List<String> out = new ArrayList<>();
        for (int i = region.start(); i < region.end(); i++) if (!kept.contains(i)) push(out, md.get(i));
        return trimmed(out);
    }

    /** 이 구간의 청크 글 — 숨은 줄을 뺀 모습. */
    String chunkText() {
        List<String> out = new ArrayList<>();
        for (Row r : rows) push(out, r.text());
        return trimmed(out);
    }

    /** MD 를 청크 내용으로 바꾸는 수정. 코드 블록의 짝이 깨지면 {@code null}. */
    EditPlanner.Hunk toChunks() {
        List<String> out = new ArrayList<>();
        int last = region.start() - 1;
        int lastChunk = -1;
        List<Row> gap = new ArrayList<>();
        for (Row r : rows) {
            if (r.md() < 0) {
                gap.add(r);
                continue;
            }
            fill(out, last + 1, r.md(), gap, lastChunk, r.chunk());
            gap.clear();
            out.add(md.get(r.md()));
            last = r.md();
            lastChunk = r.chunk();
        }
        fill(out, last + 1, region.end(), gap, lastChunk, -1);
        while (!out.isEmpty() && out.get(0).isBlank()) out.remove(0);
        while (!out.isEmpty() && out.get(out.size() - 1).isBlank()) out.remove(out.size() - 1);
        long fences = out.stream().filter(MdLines::fence).count();
        if ((fences - md.subList(region.start(), region.end()).stream().filter(MdLines::fence).count()) % 2 != 0) return null;

        int start = region.start();
        int end = region.end();
        if (start == end && !out.isEmpty()) {           // MD 에 없던 글 — 앞뒤와 빈 줄로 띄운다
            if (start > 0 && !md.get(start - 1).isBlank()) out.add(0, "");
            if (start < md.size() && !md.get(start).isBlank()) out.add("");
        } else if (out.isEmpty() && (start == 0 || md.get(start - 1).isBlank())) {
            while (end < md.size() && md.get(end).isBlank()) end++;     // 통째로 지울 때 빈 줄이 두 겹으로 남지 않게
        }
        return new EditPlanner.Hunk(start, end, List.copyOf(out));
    }

    /** 짝지은 줄 사이 — 다른 것이 없으면 MD 그대로, 있으면 청크의 줄로 바꾸되 쪽 표지와 반복 제목은 남긴다. */
    private void fill(List<String> out, int from, int to, List<Row> gap, int before, int after) {
        boolean changed = gap.stream().anyMatch(r -> !r.blank());
        for (int i = from; i < to; i++) changed |= !md.get(i).isBlank() && !kept.contains(i);
        if (!changed) {
            out.addAll(md.subList(from, Math.max(from, to)));
            return;
        }
        List<String> stay = new ArrayList<>();
        for (int i = from; i < to; i++) if (kept.contains(i)) stay.add(md.get(i));
        // 쪽이 바뀌는 자리면, 앞 줄과 같은 청크의 글은 앞 쪽에 다음 청크의 글은 뒤 쪽에 둔다
        for (Row r : gap) if (stay.isEmpty() || r.chunk() == before) push(out, r.text());
        if (stay.isEmpty()) return;
        push(out, "");
        for (String s : stay) {
            push(out, s);
            push(out, "");
        }
        for (Row r : gap) if (r.chunk() != before) push(out, r.text());
    }

    private static void push(List<String> out, String line) {
        if (line.isBlank() && (out.isEmpty() || out.get(out.size() - 1).isBlank())) return;
        out.add(line);
    }

    private static String trimmed(List<String> lines) {
        return String.join("\n", lines).strip();
    }

    // ── 숨은 줄 걷어 내기 ──────────────────────────────────────────────────────

    private List<Row> visible(List<String> chunks, boolean chapters) {
        List<Row> all = new ArrayList<>();
        List<Boolean> code = new ArrayList<>();
        for (int c = region.firstChunk(); c <= region.lastChunk(); c++) {
            if (!all.isEmpty()) {
                all.add(new Row(c, "", -1));
                code.add(false);
            }
            List<String> lines = MdLines.split(chunks.get(c));
            int[] fence = MdLines.fenceOpen(lines);
            for (int i = 0; i < lines.size(); i++) {
                String n = MdLines.norm(lines.get(i));
                boolean note = n.equals(ChunkSplitter.CODE_CONTINUATION_BEFORE) || n.equals(ChunkSplitter.CODE_CONTINUATION_AFTER);
                boolean reopened = MdLines.fence(n) && (near(lines, i, -1).equals(ChunkSplitter.CODE_CONTINUATION_BEFORE)
                        || near(lines, i, 1).equals(ChunkSplitter.CODE_CONTINUATION_AFTER));
                if (note || reopened || MdLines.marker(n)) continue;
                all.add(new Row(c, n.isEmpty() ? "" : lines.get(i).stripTrailing(), -1));
                code.add(fence[i] >= 0);
            }
        }
        int[] pair = pair(all);
        // 이미 나온 제목의 사본과 청크 첫머리의 표 머리글은 숨은 줄이다 — 분할기가 앞에서 옮겨 온 것
        Set<String> headings = new HashSet<>();
        Set<String> tables = new HashSet<>();
        int[] fence = MdLines.fenceOpen(md);
        for (int i = 0; i < region.start(); i++) note(md.get(i), fence[i] >= 0, headings, tables);
        List<Row> out = new ArrayList<>();
        boolean leading = true;
        int chunk = -1;
        for (int i = 0; i < all.size(); i++) {
            Row r = all.get(i);
            if (r.chunk() != chunk) {
                chunk = r.chunk();
                leading = true;
            }
            if (r.blank()) {
                out.add(r);
                continue;
            }
            String n = MdLines.norm(r.text());
            if (pair[i] < 0) {
                boolean heading = !code.get(i) && MdLines.headingLevel(n) > 0;
                String base = PIECE_NO.matcher(n).replaceAll("");
                if (heading && (chapters && headings.contains(n) || !base.equals(n) && headings.contains(base))) continue;
                if (leading && !code.get(i) && MdLines.table(n) && tables.contains(n)) continue;
            }
            leading = false;
            note(r.text(), code.get(i), headings, tables);
            out.add(new Row(r.chunk(), r.text(), pair[i]));
        }
        return out;
    }

    private static void note(String line, boolean code, Set<String> headings, Set<String> tables) {
        if (code) return;
        String n = MdLines.norm(line);
        if (MdLines.headingLevel(n) > 0) headings.add(n);
        else if (MdLines.table(n)) tables.add(n);
    }

    private static String near(List<String> lines, int i, int step) {
        int k = i + step;
        while (k >= 0 && k < lines.size() && lines.get(k).isBlank()) k += step;
        return k < 0 || k >= lines.size() ? "" : MdLines.norm(lines.get(k));
    }

    /** 청크의 줄마다 짝이 되는 MD 줄 번호(없으면 -1) — 순서를 지키는 가장 긴 짝. */
    private int[] pair(List<Row> all) {
        List<Integer> a = new ArrayList<>();
        for (int i = region.start(); i < region.end(); i++) if (!MdLines.empty(md.get(i))) a.add(i);
        List<Integer> b = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) if (!all.get(i).blank()) b.add(i);
        int[] out = new int[all.size()];
        Arrays.fill(out, -1);
        if ((long) a.size() * b.size() > MAX_CELLS) return out;
        String[] x = a.stream().map(i -> MdLines.norm(md.get(i))).toArray(String[]::new);
        String[] y = b.stream().map(i -> MdLines.norm(all.get(i).text())).toArray(String[]::new);
        int[][] lcs = new int[x.length + 1][y.length + 1];
        for (int i = x.length - 1; i >= 0; i--) {
            for (int j = y.length - 1; j >= 0; j--) lcs[i][j] = x[i].equals(y[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        }
        for (int i = 0, j = 0; i < x.length && j < y.length; ) {
            if (x[i].equals(y[j])) {
                out[b.get(j++)] = a.get(i++);
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }
}
