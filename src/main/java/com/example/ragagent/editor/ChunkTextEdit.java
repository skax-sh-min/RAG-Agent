package com.example.ragagent.editor;

import com.example.ragagent.editor.DocumentLineMap.Entry;
import com.example.ragagent.editor.DocumentLineMap.Hidden;
import com.example.ragagent.editor.DocumentLineMap.HiddenGroup;
import com.example.ragagent.editor.DocumentLineMap.HiddenKind;
import com.example.ragagent.editor.EditPlanner.Hunk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 청크 화면에서 고친 본문을 <b>변환 MD 의 수정</b>으로 옮긴다(DOCUMENT_EDITOR_DESIGN §7) — 청크만 고치면 MD 와 어긋나 다음 재인덱싱이 그 수정을 버린다.
 *
 * <p>청크 본문에는 MD 에 없는 숨은 줄(이어지는 제목 · 상위 제목 · 표 머리글 사본 · 코드 이어짐 표시)이 섞여 있다. 고치기 전 본문의 어느 줄이 MD 의 몇째 줄인지는
 * {@link DocumentLineMap} 이 이미 알고 있으므로, 고친 본문을 고치기 전 본문과 견줘 바뀐 줄만 MD 로 옮긴다. 숨은 줄 자체를 고친 것은 옮길 자리가 없어 거절한다.
 *
 * <p>순수 클래스다. 거절은 사유를 담은 {@link IllegalArgumentException} 이고, 화면은 그 사유를 보인 뒤 청크에만 저장할지 묻는다.
 */
final class ChunkTextEdit {

    /** @param md 이 줄의 MD 줄 번호 — 새로 쓴 줄과 빈 줄은 -1 */
    private record Piece(String text, int md) {}

    /** 고치기 전 본문의 줄 종류({@link #sources} 의 값) — 0 이상이면 MD 줄 번호. */
    private static final int BLANK = -1;
    private static final int HIDDEN = -2;
    private static final long MAX_CELLS = 16_000_000L;

    private ChunkTextEdit() {}

    // ── 고치기 ──────────────────────────────────────────────────────────────

    /** @throws IllegalArgumentException MD 로 옮길 수 없는 수정 */
    static List<Hunk> edit(List<String> md, Entry e, String oldText, String newText) {
        List<String> was = MdLines.split(oldText);
        List<String> now = MdLines.split(newText);
        int[] src = sources(md, e, was);
        int[] from = pair(was, now, src);
        boolean[] kept = new boolean[was.size()];
        for (int k : from) if (k >= 0) kept[k] = true;
        checkHidden(e, was, src, kept);
        int[] fence = MdLines.fenceOpen(now);
        for (int j = 0; j < from.length; j++) {
            if (from[j] < 0 && fence[j] < 0 && MdLines.marker(now.get(j))) throw new IllegalArgumentException("쪽 구분선은 넣을 수 없습니다");
        }

        List<Piece> before = visible(was, src);
        int[] at = new int[now.size()];
        for (int j = 0; j < at.length; j++) at[j] = from[j] >= 0 ? src[from[j]] : BLANK;
        List<Piece> after = visible(now, at);
        if (after.isEmpty()) throw new IllegalArgumentException("본문이 비었습니다. 청크를 없애려면 목록에서 삭제해 주세요");

        List<Hunk> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        int lo = e.start();
        while (true) {
            List<String> gapNow = new ArrayList<>();
            while (j < after.size() && after.get(j).md() < 0) gapNow.add(after.get(j++).text());
            int next = j < after.size() ? after.get(j).md() : -1;
            List<String> gapWas = new ArrayList<>();
            while (i < before.size() && (next < 0 || before.get(i).md() != next)) gapWas.add(before.get(i++).text());
            if (!gapWas.equals(gapNow)) out.addAll(replace(md, e, lo, next < 0 ? e.end() : next, gapNow));
            if (next < 0) break;
            lo = next + 1;
            i++;
            j++;
        }
        List<String> made = applied(md, out);
        if (openAfter(made, e.end() - 1 + made.size() - md.size()) != openAfter(md, e.end() - 1)) {
            throw new IllegalArgumentException("코드 블록의 ``` 짝이 맞지 않습니다. 그대로 넣으면 문서의 뒷부분까지 코드로 바뀝니다");
        }
        return out;
    }

    /** 고치기 전 본문의 줄마다 MD 줄 번호, 숨은 줄이면 {@link #HIDDEN}, 빈 줄이면 {@link #BLANK}. */
    private static int[] sources(List<String> md, Entry e, List<String> was) {
        Set<Integer> hidden = new HashSet<>();
        for (HiddenGroup g : e.hidden()) for (Hidden h : g.lines()) if (h.kind() != HiddenKind.BLANK) hidden.add(h.at());
        int[] out = new int[was.size()];
        int p = e.start();
        for (int k = 0; k < out.length; k++) {
            if (was.get(k).isBlank()) out[k] = BLANK;
            else if (hidden.contains(k)) out[k] = HIDDEN;
            else {
                while (p < e.end() && (MdLines.empty(md.get(p)) || e.omitted().contains(p))) p++;
                if (p >= e.end() || !MdLines.norm(md.get(p)).equals(MdLines.norm(was.get(k)))) throw new IllegalStateException("청크의 줄과 변환 MD 의 줄이 맞지 않는다: " + k);
                out[k] = p++;
            }
        }
        return out;
    }

    /** 고친 본문의 줄마다 짝이 되는 옛 줄(없으면 -1) — 순서를 지키는 짝 가운데 숨은 줄을 가장 많이, 그다음 글자를 가장 많이 지키는 것. */
    private static int[] pair(List<String> was, List<String> now, int[] src) {
        int[] out = new int[now.size()];
        Arrays.fill(out, -1);
        List<Integer> a = new ArrayList<>();
        for (int k = 0; k < was.size(); k++) if (src[k] != BLANK) a.add(k);
        List<Integer> b = new ArrayList<>();
        for (int j = 0; j < now.size(); j++) if (!now.get(j).isBlank()) b.add(j);
        if ((long) a.size() * b.size() > MAX_CELLS) throw new IllegalArgumentException("본문이 너무 길어 바뀐 곳을 찾지 못했습니다");
        long[][] best = new long[a.size() + 1][b.size() + 1];
        for (int x = a.size() - 1; x >= 0; x--) {
            for (int y = b.size() - 1; y >= 0; y--) {
                long skip = Math.max(best[x + 1][y], best[x][y + 1]);
                best[x][y] = same(was, now, src, a.get(x), b.get(y)) ? Math.max(skip, best[x + 1][y + 1] + weight(was, src, a.get(x))) : skip;
            }
        }
        for (int x = 0, y = 0; x < a.size() && y < b.size(); ) {
            if (same(was, now, src, a.get(x), b.get(y)) && best[x][y] == best[x + 1][y + 1] + weight(was, src, a.get(x))) out[b.get(y++)] = a.get(x++);
            else if (best[x + 1][y] >= best[x][y + 1]) x++;
            else y++;
        }
        return out;
    }

    private static boolean same(List<String> was, List<String> now, int[] src, int k, int j) {
        return src[k] == HIDDEN ? MdLines.norm(was.get(k)).equals(MdLines.norm(now.get(j))) : was.get(k).equals(now.get(j));
    }

    private static long weight(List<String> was, int[] src, int k) {
        return src[k] == HIDDEN ? 1_000_000_000L : was.get(k).strip().length() + 1L;
    }

    /** 숨은 줄은 여기서 고칠 수 없다 — 그 줄이 꾸미던 본문을 함께 지웠을 때만 없어져도 된다. */
    private static void checkHidden(Entry e, List<String> was, int[] src, boolean[] kept) {
        for (HiddenGroup g : e.hidden()) {
            int anchor = -1;
            for (int k = 0; k < src.length; k++) if (src[k] >= 0 && (g.before() < 0 || src[k] == g.before())) anchor = k;     // 뒤에 붙은 묶음이면 마지막 본문 줄
            for (Hidden h : g.lines()) {
                if (h.kind() == HiddenKind.BLANK || h.kind() == HiddenKind.PAGE || kept[h.at()] || anchor >= 0 && !kept[anchor]) continue;
                throw new IllegalArgumentException("\"" + shorten(was.get(h.at()).strip()) + "\" 줄은 나뉜 청크에 자동으로 붙는 사본이라 여기서 고칠 수 없습니다. 원래 줄을 문서 편집 화면에서 고쳐 주세요");
            }
        }
    }

    private static String shorten(String s) {
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    /** 숨은 줄을 뺀 본문 — 빼면서 겹치게 된 빈 줄도 하나로 줄인다. 앞뒤 빈 줄은 없다. */
    private static List<Piece> visible(List<String> lines, int[] at) {
        List<Piece> out = new ArrayList<>();
        boolean joined = true;          // 숨은 줄을 막 뺐거나 아직 시작 전 — 이어지는 빈 줄은 앞의 빈 줄과 겹친다
        for (int k = 0; k < lines.size(); k++) {
            if (at[k] == HIDDEN) {
                joined = true;
                continue;
            }
            boolean blank = lines.get(k).isBlank();
            if (blank && joined && (out.isEmpty() || out.get(out.size() - 1).text().isBlank())) continue;
            joined &= blank;
            out.add(new Piece(blank ? "" : lines.get(k), at[k]));
        }
        while (!out.isEmpty() && out.get(out.size() - 1).text().isBlank()) out.remove(out.size() - 1);
        return out;
    }

    /** MD 의 [{@code lo}, {@code hi}) 를 {@code lines} 로 — 청크에는 보이지 않는 줄(쪽 표지, 그 뒤에 되풀이된 제목)은 제자리에 남긴다. */
    private static List<Hunk> replace(List<String> md, Entry e, int lo, int hi, List<String> lines) {
        List<Integer> cuts = new ArrayList<>();
        for (int i = lo; i < hi; i++) if (MdLines.marker(md.get(i)) || e.omitted().contains(i)) cuts.add(i);
        if (cuts.isEmpty()) return List.of(new Hunk(lo, hi, List.copyOf(lines)));

        List<int[]> spans = new ArrayList<>();      // 표지 사이마다 자기 줄의 [처음, 끝) 과 그 줄 수
        int from = lo;
        for (int c = 0; c <= cuts.size(); c++) {
            int to = c < cuts.size() ? cuts.get(c) : hi;
            int first = -1;
            int last = -1;
            int n = 0;
            for (int i = from; i < to; i++) {
                if (md.get(i).isBlank()) continue;
                if (first < 0) first = i;
                last = i;
                n++;
            }
            if (n > 0) spans.add(new int[] {first, last + 1, n});
            from = to + 1;
        }
        long content = lines.stream().filter(l -> !l.isBlank()).count();
        if (spans.isEmpty()) return content == 0 ? List.of() : List.of(new Hunk(lo, lo, trimEnd(lines)));     // 쪽 사이에 쓴 글은 앞 쪽의 것
        // 바뀐 줄끼리 차례로 짝지어 제 쪽에 두고, 남는 줄은 마지막 짝에 붙인다
        List<Hunk> out = new ArrayList<>();
        int k = 0;
        for (int s = 0; s < spans.size(); s++) {
            int[] span = spans.get(s);
            List<String> mine = new ArrayList<>();
            int n = 0;
            while (k < lines.size() && (s == spans.size() - 1 || n < span[2])) {
                if (!lines.get(k).isBlank()) n++;
                mine.add(lines.get(k++));
            }
            while (!mine.isEmpty() && mine.get(0).isBlank()) mine.remove(0);
            int start = mine.isEmpty() && endsPage(md, span[1]) ? repeatedBefore(md, e, span[0]) : span[0];
            out.add(cut(md, start, span[1], trimEnd(mine)));
        }
        return out;
    }

    /** 이 줄부터는 다른 쪽이거나 다른 제목인가. */
    private static boolean endsPage(List<String> md, int at) {
        while (at < md.size() && md.get(at).isBlank()) at++;
        return at >= md.size() || MdLines.marker(md.get(at)) || MdLines.headingLevel(md.get(at)) > 0;
    }

    /** 그 쪽의 글을 모두 지우면 청크에 보이지 않던 되풀이된 제목도 함께 지운다 — 남기면 제목뿐인 쪽이 된다. */
    private static int repeatedBefore(List<String> md, Entry e, int at) {
        int start = at;
        for (int i = at - 1; i >= e.start() && (md.get(i).isBlank() || e.omitted().contains(i)); i--) if (!md.get(i).isBlank()) start = i;
        return start;
    }

    private static List<String> trimEnd(List<String> lines) {
        int n = lines.size();
        while (n > 0 && lines.get(n - 1).isBlank()) n--;
        return List.copyOf(lines.subList(0, n));
    }

    /** 통째로 지울 때 빈 줄이 두 겹으로 남지 않게 뒤의 빈 줄까지 거둔다. */
    private static Hunk cut(List<String> md, int start, int end, List<String> lines) {
        if (lines.isEmpty() && (start == 0 || md.get(start - 1).isBlank())) while (end < md.size() && md.get(end).isBlank()) end++;
        return new Hunk(start, end, lines);
    }

    private static List<String> applied(List<String> md, List<Hunk> hunks) {
        List<String> out = new ArrayList<>(md);
        for (int i = hunks.size() - 1; i >= 0; i--) {
            out.subList(hunks.get(i).start(), hunks.get(i).end()).clear();
            out.addAll(hunks.get(i).start(), hunks.get(i).lines());
        }
        return out;
    }

    /** 이 줄 뒤가 아직 코드 블록 안인가. */
    private static boolean openAfter(List<String> lines, int i) {
        int[] fence = MdLines.fenceOpen(lines);
        return i >= 0 && fence[i] >= 0 && (fence[i] == i || !MdLines.fence(lines.get(i)));
    }

    // ── 지우기 ──────────────────────────────────────────────────────────────

    /**
     * 청크의 글을 MD 에서 지운다. 뒤에 남는 글이 기대는 줄 — 아직 이어지는 절의 제목, 나뉜 표의 머리글, 나뉜 코드 블록의 여는 줄 — 은 남기고, 계획이 그것을 다음
     * 청크로 옮긴다. 남기지 않으면 뒤 청크의 글이 앞 절의 내용이 되어 버린다.
     *
     * @param chapters 제목이 장 구조인 형식인가 — 슬라이드·쪽 단위 형식의 제목은 그 쪽 안에서만 이어진다
     * @throws IllegalArgumentException 지우면 남은 글의 구조가 깨지는 청크
     */
    static Hunk remove(List<String> md, DocumentLineMap map, int index, boolean chapters) {
        Entry e = map.entries().get(index);
        int[] fence = MdLines.fenceOpen(md);
        for (int i = e.start(); i < e.end(); i++) {
            if (fence[i] >= 0 && fence[i] < e.start() && MdLines.fence(md.get(i))) {
                throw new IllegalArgumentException("앞 청크에서 시작한 코드 블록이 이 청크에서 끝납니다. 문서 편집 화면에서 그 코드 블록을 고쳐 주세요");
            }
        }
        Set<Integer> stay = new TreeSet<>();
        int tail = e.end() - 1;
        if (openAfter(md, tail) && fence[tail] >= e.start()) stay.add(fence[tail]);
        if (fence[tail] < 0 && MdLines.table(md.get(tail)) && e.end() < md.size() && MdLines.table(md.get(e.end()))) {
            int t = tail;
            while (t > 0 && fence[t - 1] < 0 && MdLines.table(md.get(t - 1))) t--;
            for (int i = t; i < Math.min(t + 2, e.end()); i++) if (i >= e.start()) stay.add(i);
        }
        boolean structure = !stay.isEmpty();
        for (int i = e.start(); i < e.end(); i++) {
            if (fence[i] < 0 && MdLines.headingLevel(md.get(i)) > 0 && continues(md, fence, i, e.end(), chapters)) stay.add(i);
        }
        if (!stay.isEmpty() && !joinsNext(md, map, index, stay)) {
            if (structure) throw new IllegalArgumentException("이 청크의 표나 코드 블록이 다음 청크로 이어지는데, 다음 청크가 변환 MD 와 달라 머리글을 옮길 수 없습니다");
            stay.clear();
        }
        List<String> lines = new ArrayList<>();
        int last = -1;
        for (int i = e.start(); i < e.end(); i++) {
            if (!stay.contains(i) && (fence[i] >= 0 || !MdLines.marker(md.get(i)))) continue;
            if (last >= 0 && i > last + 1) lines.add("");
            lines.add(md.get(i));
            last = i;
        }
        return cut(md, e.start(), e.end(), List.copyOf(lines));
    }

    /** 이 제목의 절이 {@code end} 뒤에도 이어지는가. */
    private static boolean continues(List<String> md, int[] fence, int heading, int end, boolean chapters) {
        int level = MdLines.headingLevel(md.get(heading));
        for (int i = heading + 1; i < md.size(); i++) {
            if (fence[i] < 0 && MdLines.marker(md.get(i))) {
                if (!chapters) return false;
                continue;
            }
            if (md.get(i).isBlank()) continue;
            int l = fence[i] >= 0 ? 0 : MdLines.headingLevel(md.get(i));
            if (l > 0 && l <= level) return false;
            if (i >= end) return true;
        }
        return false;
    }

    /** 남기는 줄을 다음 청크가 받을 수 있는가 — 바로 뒤에 이어진 청크가 있고 그 사이에 쪽이 바뀌지 않을 때. */
    private static boolean joinsNext(List<String> md, DocumentLineMap map, int index, Set<Integer> stay) {
        if (index + 1 >= map.entries().size()) return false;
        Entry next = map.entries().get(index + 1);
        int first = map.entries().get(index).end();
        if (!next.aligned() || map.regions().stream().anyMatch(r -> r.start() >= first && r.start() <= next.start())) return false;
        int[] fence = MdLines.fenceOpen(md);
        for (int i = stay.iterator().next(); i < next.start(); i++) if (fence[i] < 0 && MdLines.marker(md.get(i))) return false;
        return true;
    }
}
