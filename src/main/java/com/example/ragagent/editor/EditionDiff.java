package com.example.ragagent.editor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 같은 문서의 두 판을 절로 견준다(DOCUMENT_VERSION_DESIGN §7.3) — 이전 판의 <b>지금 MD</b> 에서 무엇을 그대로 두고 무엇을 새 원본으로 바꿀지 정한다.
 *
 * <p>견주는 것은 LLM 교정 <b>전</b>의 원본 변환끼리다. 교정은 같은 원문에도 같은 결과를 보장하지 않아, 교정한 글끼리 견주면 바뀌지 않은 절도 달라 보인다. 그래서
 * 이전 판의 원본 변환({@code oldRaw})과 지금 MD({@code current})를 먼저 절끼리 짝지어, 원본이 그대로인 절은 지금 MD 의 글(교정 · 그림 설명 · 앱에서 고친
 * 내용)을 가져온다.
 *
 * <p>제목의 번호는 견주지 않고(위치이지 신원이 아니다), 그림은 경로가 아니라 내용으로 견준다(경로에는 원본 파일의 해시가 들어 있어 새 파일이면 모두 다르다).
 * 순수 클래스다.
 */
final class EditionDiff {

    enum Change { CHANGED, ADDED, REMOVED, MOVED }

    /**
     * 지금 MD 를 고칠 자리 하나.
     *
     * @param start   지금 MD 에서 바꿀 줄 구간 [start, end) — {@link Change#ADDED}·{@link Change#MOVED} 는 넣을 자리라 둘이 같다
     * @param lines   새로 쓸 글 — 새 원본 그대로이거나({@link Change#CHANGED}·{@link Change#ADDED}) 지금 MD 의 다른 자리에서 가져온 것({@link Change#MOVED})
     * @param heading 절의 제목(번호 없이), 제목이 없는 첫머리면 빈 문자열
     * @param count   이 자리의 절 수
     * @param key     새 원본에서 몇 번째 절인가 — 사람이 고른 것을 다시 찾는 이름. {@link Change#REMOVED} 는 -1
     * @param edited  이전 판의 이 절을 앱에서 고쳤는가. {@code null} 이면 알 수 없다(가져온 때의 글이 남아 있지 않다)
     */
    record Piece(Change change, int start, int end, List<String> lines, String heading, int count, int key, Boolean edited) {}

    /** 그대로 두는 절 — 지금 MD 의 줄 구간과, 그 절을 가져온 때의 글(모르면 {@code null}). */
    record Kept(int start, int end, List<String> imported) {}

    /**
     * @param pieces 줄 순서
     * @param kept   줄 순서
     * @param same   그대로인 절 수(새 원본 기준)
     */
    record Result(List<Piece> pieces, List<Kept> kept, int same) {
        int count(Change c) {
            return pieces.stream().filter(p -> p.change() == c).mapToInt(Piece::count).sum();
        }

        /**
         * 지금 MD 에 얹을 수정.
         *
         * @param texts 자리마다 쓸 글({@link #pieces} 의 순서) — 새 원본을 교정한 것
         * @param keep  지금 글을 그대로 둘 자리
         */
        List<EditPlanner.Hunk> hunks(List<String> current, List<List<String>> texts, Predicate<Piece> keep) {
            List<EditPlanner.Hunk> out = new ArrayList<>();
            for (int i = 0; i < pieces.size(); i++) {
                Piece p = pieces.get(i);
                if (keep.test(p)) continue;
                List<String> lines = new ArrayList<>(texts.get(i));
                // 같은 자리에 잇달아 넣는 절들은 한 번에 넣는다
                while (p.start() == p.end() && i + 1 < pieces.size() && pieces.get(i + 1).start() == p.start() && pieces.get(i + 1).end() == p.start()) {
                    lines.add("");
                    lines.addAll(texts.get(++i));
                }
                if (p.start() == p.end() && !lines.isEmpty()) {
                    if (p.start() > 0 && !current.get(p.start() - 1).isBlank()) lines.addFirst("");
                    if (p.start() < current.size()) lines.add("");
                }
                if (!current.subList(p.start(), p.end()).equals(lines)) out.add(new EditPlanner.Hunk(p.start(), p.end(), List.copyOf(lines)));
            }
            return out;
        }
    }

    /** 제목 한 줄과 다음 제목 전까지 — 첫 제목 앞의 글은 제목이 빈 절이다(비어 있어도 늘 하나 있다). */
    private record Section(int start, int end, int level, String title, Set<String> body, String key) {}

    /** 원본 절들 [first, last) 이 지금 MD 의 [start, end) 에 있다. */
    private record Group(int first, int last, int start, int end) {}

    private interface Score {
        /** 짝이 될 수 없으면 0, 될 수 있으면 클수록 좋다. */
        double of(int i, int j);
    }

    /** 이보다 글이 덜 닮은 짝은 제목만 같은 다른 절로 본다. */
    private static final double ALIKE = 0.5;
    /** 원본과 지금 MD 의 글이 이보다 덜 닮았으면 짝을 잘못 지은 것으로 보고 새 원본에서 다시 만든다. */
    private static final double UNRELATED = 0.2;

    /** 제목과 본문이 같은 짝의 점수 — 제목만 같으면 1 이고 본문이 닮은 만큼 더한다. */
    private static final double SAME = 3;
    private static final double SURE = 2.6;

    private static final Pattern IMAGE = Pattern.compile("(\\[이미지(?:\\([^)]*\\))?:\\s*)([^\\]]+)(])");

    private final UnaryOperator<String> imageKey;
    private final List<String> current;

    private EditionDiff(List<String> current, UnaryOperator<String> imageKey) {
        this.current = current;
        this.imageKey = imageKey;
    }

    /**
     * @param oldRaw   이전 판의 원본 변환
     * @param current  이전 판의 지금 MD
     * @param imported 이전 판을 가져온 때의 MD, 없으면 {@code null}
     * @param newRaw   새 판의 원본 변환
     * @param imageKey 그림 경로 → 내용을 나타내는 값
     */
    static Result compare(List<String> oldRaw, List<String> current, List<String> imported, List<String> newRaw, UnaryOperator<String> imageKey) {
        return new EditionDiff(current, imageKey).run(oldRaw, imported, newRaw);
    }

    private Result run(List<String> oldRaw, List<String> imported, List<String> newRaw) {
        List<Section> was = sections(oldRaw);
        List<Section> now = sections(newRaw);
        List<Group> groups = groups(was, sections(current));
        List<Group> before = imported == null ? null : groups(was, sections(imported));
        int[] match = align(was.size(), now.size(), (i, j) -> was.get(i).key().equals(now.get(j).key()) ? SAME : 0);

        List<Boolean> edited = new ArrayList<>();
        List<List<String>> origin = new ArrayList<>();
        int[] to = new int[groups.size()];          // 그대로인 묶음이 시작하는 새 절, 아니면 -1
        boolean[] covered = new boolean[now.size()];
        Map<String, List<Integer>> movable = new HashMap<>();
        for (int g = 0; g < groups.size(); g++) {
            Group x = groups.get(g);
            List<String> then = before == null ? null : slice(before, imported, x);
            origin.add(then);
            edited.add(edited(x, then, oldRaw, was));
            boolean same = true;
            for (int i = x.first(); i < x.last() && same; i++) same = match[i] >= 0 && match[i] == match[x.first()] + i - x.first();
            // 교정이 글을 통째로 잃은 절은 그대로 옮기지 않고 원본에서 다시 만든다. 첫머리는 예외다 — 교정이 일부러 버리는 문서 정보(--- 블록)가 거기 있다
            boolean lost = x.first() > 0 && !Boolean.TRUE.equals(edited.get(g)) && unrelated(x, was);
            to[g] = same && !lost ? match[x.first()] : -1;
            if (to[g] >= 0) for (int i = 0; i < x.last() - x.first(); i++) covered[to[g] + i] = true;
            else if (!lost) movable.computeIfAbsent(was.get(x.first()).key(), k -> new ArrayList<>()).add(g);
        }
        int[] from = new int[now.size()];           // 다른 자리에서 옮겨 온 묶음, 아니면 -1
        Arrays.fill(from, -1);
        Set<Integer> taken = new HashSet<>();
        for (int j = 0; j < now.size(); j++) {
            if (covered[j] || now.get(j).body().isEmpty()) continue;
            for (int g : movable.getOrDefault(now.get(j).key(), List.of())) {
                Group x = groups.get(g);
                int n = x.last() - x.first();
                boolean fits = !taken.contains(g) && j + n <= now.size();
                for (int i = 0; i < n && fits; i++) fits = !covered[j + i] && now.get(j + i).key().equals(was.get(x.first() + i).key());
                if (!fits) continue;
                taken.add(g);
                for (int i = 0; i < n; i++) covered[j + i] = true;
                from[j] = g;
                break;
            }
        }

        List<Piece> pieces = new ArrayList<>();
        List<Kept> kept = new ArrayList<>();
        int same = 0;
        int j = 0;
        int g = 0;
        while (g < groups.size() || j < now.size()) {
            int end = g;
            while (end < groups.size() && to[end] < 0) end++;
            int until = end < groups.size() ? to[end] : now.size();
            gap(groups.subList(g, end), g, j, until, end < groups.size() ? groups.get(end).start() : current.size(), was, now, newRaw, from, taken, groups, edited, pieces);
            if (end == groups.size()) break;
            Group x = groups.get(end);
            kept.add(new Kept(x.start(), x.end(), origin.get(end)));
            same += x.last() - x.first();
            j = until + x.last() - x.first();
            g = end + 1;
        }
        return new Result(List.copyOf(pieces), List.copyOf(kept), same);
    }

    /** 그대로인 두 묶음 사이 — 제목이 같은 절끼리 짝지어 고치고, 남은 것은 넣거나 뺀다. */
    private void gap(List<Group> old, int offset, int lo, int hi, int limit, List<Section> was, List<Section> now, List<String> newRaw, int[] from,
                     Set<Integer> taken, List<Group> groups, List<Boolean> edited, List<Piece> out) {
        List<Integer> fresh = new ArrayList<>();        // 새 원본에서 만들 절 — 옮겨 온 묶음은 첫 절 하나로 센다
        for (int j = lo; j < hi; j++) {
            fresh.add(j);
            if (from[j] >= 0) j += groups.get(from[j]).last() - groups.get(from[j]).first() - 1;
        }
        int[] pair = align(old.size(), fresh.size(), (i, k) -> {
            Section a = was.get(old.get(i).first());
            Section b = now.get(fresh.get(k));
            if (from[fresh.get(k)] >= 0 || taken.contains(offset + i) || a.level() != b.level() || !a.title().equals(b.title())) return 0;
            return 1 + 2 * alike(a.body(), b.body());
        });
        renamed(old, offset, fresh, pair, was, now, from, taken);

        int at = old.isEmpty() ? limit : old.get(0).start();
        int k = 0;
        for (int i = 0; i <= old.size(); i++) {
            int stop = i == old.size() ? fresh.size() : pair[i];
            if (stop >= 0) {
                k = insert(fresh, k, stop, at, now, newRaw, from, groups, out);
            }
            if (i == old.size()) break;
            Group x = old.get(i);
            Section a = was.get(x.first());
            int end = trimmed(x);
            if (pair[i] >= 0) {
                Section b = now.get(fresh.get(pair[i]));
                // 교정이 제목을 잃어 앞 절에 붙어 있던 절들 — 새 원본에도 그대로 이어지면 함께 바꾼다(따로 두면 생긴 절처럼 보인다)
                int limitOf = fresh.size();
                for (int n = i + 1; n < old.size(); n++) if (pair[n] >= 0) limitOf = Math.min(limitOf, pair[n]);
                int last = pair[i];
                for (int n = 1; x.first() + n < x.last() && last + 1 < limitOf; n++) {
                    int next = fresh.get(last + 1);
                    if (next != fresh.get(last) + 1 || from[next] >= 0 || !now.get(next).title().equals(was.get(x.first() + n).title())) break;
                    last++;
                }
                out.add(new Piece(Change.CHANGED, x.start(), end, text(newRaw, b.start(), now.get(fresh.get(last)).end()), heading(newRaw, b), 1, fresh.get(pair[i]),
                        edited.get(offset + i)));
                k = last + 1;
            } else {
                out.add(new Piece(Change.REMOVED, x.start(), x.end(), List.of(), heading(a), taken.contains(offset + i) ? 0 : x.last() - x.first(), -1,
                        taken.contains(offset + i) ? Boolean.FALSE : edited.get(offset + i)));
            }
            at = x.end();
        }
    }

    /** 제목까지 고친 절 — 같은 자리에 하나씩 남았거나 본문이 닮았으면 지우고 새로 만드는 대신 고친 것으로 본다. */
    private void renamed(List<Group> old, int offset, List<Integer> fresh, int[] pair, List<Section> was, List<Section> now, int[] from, Set<Integer> taken) {
        int k = 0;
        for (int i = 0; i < old.size(); ) {
            if (pair[i] >= 0) {
                k = pair[i++] + 1;
                continue;
            }
            int e = i;
            while (e < old.size() && pair[e] < 0) e++;
            int stop = e < old.size() ? pair[e] : fresh.size();
            boolean single = e - i == 1 && stop - k == 1;
            for (int x = i; x < e; x++) {
                if (taken.contains(offset + x)) continue;
                Section a = was.get(old.get(x).first());
                for (int y = k; y < stop; y++) {
                    Section b = now.get(fresh.get(y));
                    if (from[fresh.get(y)] >= 0 || a.level() != b.level() || !single && alike(a.body(), b.body()) < ALIKE) continue;
                    pair[x] = y;
                    k = y + 1;
                    break;
                }
            }
            i = e;
        }
    }

    /** 새로 생긴 절들을 한 덩어리로 넣는다 — 옮겨 온 절은 지금 MD 의 글을 쓰므로 따로 둔다. */
    private int insert(List<Integer> fresh, int k, int stop, int at, List<Section> now, List<String> newRaw, int[] from, List<Group> groups, List<Piece> out) {
        while (k < stop) {
            int j = fresh.get(k);
            if (from[j] >= 0) {
                Group x = groups.get(from[j]);
                out.add(new Piece(Change.MOVED, at, at, text(current, x.start(), x.end()), heading(newRaw, now.get(j)), x.last() - x.first(), j, Boolean.FALSE));
                k++;
                continue;
            }
            int e = k;
            while (e < stop && from[fresh.get(e)] < 0 && fresh.get(e) == j + e - k) e++;
            List<String> lines = text(newRaw, now.get(j).start(), now.get(fresh.get(e - 1)).end());
            if (!lines.isEmpty()) out.add(new Piece(Change.ADDED, at, at, lines, heading(newRaw, now.get(j)), e - k, j, Boolean.FALSE));
            k = e;
        }
        return k;
    }

    // ── 절 ───────────────────────────────────────────────────────────────────

    private List<Section> sections(List<String> lines) {
        int[] fence = MdLines.fenceOpen(lines);
        List<Integer> starts = new ArrayList<>(List.of(0));
        for (int i = 0; i < lines.size(); i++) if (fence[i] < 0 && MdLines.headingLevel(lines.get(i)) > 0) starts.add(i);
        starts.add(lines.size());
        List<Section> out = new ArrayList<>(starts.size());
        for (int s = 0; s + 1 < starts.size(); s++) {
            int start = starts.get(s);
            int level = s == 0 ? 0 : MdLines.headingLevel(lines.get(start));
            String title = level == 0 ? "" : HeadingPaths.normal(lines.get(start).substring(level));
            StringBuilder key = new StringBuilder().append(level).append(' ').append(title);
            Set<String> body = new HashSet<>();
            for (int i = level == 0 ? start : start + 1; i < starts.get(s + 1); i++) {
                if (MdLines.empty(lines.get(i))) continue;
                String t = comparable(lines.get(i));
                key.append('\n').append(t);
                body.add(t);
            }
            out.add(new Section(start, starts.get(s + 1), level, title, body, key.toString()));
        }
        return out;
    }

    private String comparable(String line) {
        String t = MdLines.norm(line);
        if (t.indexOf("[이미지") < 0) return t;
        return IMAGE.matcher(t).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + imageKey.apply(m.group(2).strip()) + m.group(3)));
    }

    private static double alike(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) return 1;
        Set<String> small = a.size() < b.size() ? a : b;
        Set<String> big = small == a ? b : a;
        long shared = small.stream().filter(big::contains).count();
        return (double) shared / big.size();
    }

    /**
     * 원본의 절을 교정된 MD 의 절과 짝짓는다. 교정이 제목을 없앴거나 만들었으면 앞 절에 붙는다. "참고" 처럼 같은 제목이 수백 번 나오는 문서가 있어 제목만으로는
     * 짝이 밀린다 — 본문이 닮은 쪽을 고른다.
     */
    private static List<Group> groups(List<Section> raw, List<Section> md) {
        int[] pair = align(raw.size(), md.size(), (i, j) -> {
            Section a = raw.get(i);
            Section b = md.get(j);
            return a.title().equals(b.title()) && a.level() == 0 == (b.level() == 0) ? 1 + 2 * alike(a.body(), b.body()) : 0;
        });
        List<Group> out = new ArrayList<>();
        for (int i = 0; i < raw.size(); ) {
            int e = i + 1;
            while (e < raw.size() && pair[e] < 0) e++;
            out.add(new Group(i, e, md.get(pair[i]).start(), e < raw.size() ? md.get(pair[e]).start() : md.get(md.size() - 1).end()));
            i = e;
        }
        return out;
    }

    private Boolean edited(Group g, List<String> then, List<String> oldRaw, List<Section> was) {
        List<String> now = plain(text(current, g.start(), g.end()));
        if (then != null) return !plain(then).equals(now);
        return plain(text(oldRaw, was.get(g.first()).start(), was.get(g.last() - 1).end())).equals(now) ? Boolean.FALSE : null;
    }

    private List<String> plain(List<String> lines) {
        int[] fence = MdLines.fenceOpen(lines);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (MdLines.empty(lines.get(i))) continue;
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            out.add(level > 0 ? level + " " + HeadingPaths.normal(lines.get(i).substring(level)) : comparable(lines.get(i)));
        }
        return out;
    }

    /** 가져온 때의 글에서 같은 원본 절들의 자리 — 경계가 맞지 않으면 {@code null}. */
    private static List<String> slice(List<Group> before, List<String> imported, Group x) {
        int start = -1;
        int end = -1;
        for (Group b : before) {
            if (b.first() == x.first()) start = b.start();
            if (b.last() == x.last()) end = b.end();
        }
        return start < 0 || end < start ? null : List.copyOf(imported.subList(start, end));
    }

    private boolean unrelated(Group g, List<Section> was) {
        Set<String> raw = new HashSet<>();
        for (int i = g.first(); i < g.last(); i++) raw.addAll(was.get(i).body());
        if (raw.size() < 3) return false;
        Set<String> words = words(raw);
        Set<String> now = words(text(current, g.start(), g.end()));
        return words.stream().filter(now::contains).count() < UNRELATED * words.size();
    }

    private static Set<String> words(Iterable<String> lines) {
        Set<String> out = new HashSet<>();
        for (String l : lines) out.addAll(Arrays.asList(l.split("[^\\p{L}\\p{N}_]+")));
        out.remove("");
        return out;
    }

    // ── 줄 ───────────────────────────────────────────────────────────────────

    /** 묶음의 끝 — 뒤에 남은 빈 줄은 다음 절과의 사이라 바꾸지 않는다. */
    private int trimmed(Group g) {
        int e = g.end();
        while (e > g.start() && current.get(e - 1).isBlank()) e--;
        return e;
    }

    private static List<String> text(List<String> lines, int start, int end) {
        while (end > start && lines.get(end - 1).isBlank()) end--;
        while (start < end && lines.get(start).isBlank()) start++;
        return List.copyOf(lines.subList(start, end));
    }

    private static String heading(Section s) {
        return s.title();
    }

    private static String heading(List<String> lines, Section s) {
        return s.level() == 0 ? "" : com.example.ragagent.service.MarkdownCorrectionService.withoutHeadingNumber(lines.get(s.start()).substring(s.level()).strip());
    }

    /**
     * 순서를 지키며 점수의 합이 가장 큰 짝 — {@code i} 의 짝, 없으면 -1. 앞뒤에서 확실한 짝은 미리 맞춰 표를 줄인다(절이 수천 개인 문서도 대부분은 그대로다).
     */
    private static int[] align(int n, int m, Score score) {
        int[] out = new int[n];
        Arrays.fill(out, -1);
        int lo = 0;
        while (lo < n && lo < m && sure(score.of(lo, lo))) out[lo] = lo++;
        int tail = 0;
        while (n - tail > lo && m - tail > lo && sure(score.of(n - 1 - tail, m - 1 - tail))) {
            out[n - 1 - tail] = m - 1 - tail;
            tail++;
        }
        int rows = n - tail - lo;
        int cols = m - tail - lo;
        if (rows == 0 || cols == 0) return out;
        float[][] best = new float[rows + 1][cols + 1];
        for (int i = rows - 1; i >= 0; i--) {
            for (int j = cols - 1; j >= 0; j--) {
                double s = score.of(lo + i, lo + j);
                best[i][j] = Math.max(Math.max(best[i + 1][j], best[i][j + 1]), s > 0 ? (float) (s + best[i + 1][j + 1]) : 0);
            }
        }
        for (int i = 0, j = 0; i < rows && j < cols; ) {
            double s = score.of(lo + i, lo + j);
            if (s > 0 && best[i][j] == (float) (s + best[i + 1][j + 1])) {
                out[lo + i] = lo + j;
                i++;
                j++;
            } else if (best[i][j] == best[i + 1][j]) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }

    /** 앞에서부터 그냥 맞춰도 되는 짝 — 제목이 같고 본문도 거의 같다. */
    private static boolean sure(double score) {
        return score >= SURE;
    }
}
