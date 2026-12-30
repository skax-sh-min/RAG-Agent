package com.example.ragagent.editor;

import com.example.ragagent.service.ChunkImageEditor;
import com.example.ragagent.service.MarkdownCorrectionService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 문서를 다시 나눴을 때 새 청크가 옛 청크 가운데 무엇인가 — 그 id 를 이어받아 과거 답변의 출처 · 신고 · 수정안이 끊기지 않게 한다. 순수 클래스다.
 *
 * <ol>
 *   <li><b>글이 같은 것</b>({@link #key}) — 제목 번호와 공백은 보지 않는다. 번호는 위치이지 내용이 아니다.</li>
 *   <li><b>글이 옮겨 간 것</b> — 나누는 설정이나 규칙이 바뀌면 경계만 달라진다. 옛 글의 절반 이상이 한 새 청크에 있으면 가장 많이 가진 청크가 잇는다.</li>
 *   <li><b>고쳐 쓴 것</b> — 한 문장짜리 슬라이드는 몇 글자만 고쳐도 같은 줄이 하나도 없다. 제목이 모두 같고 낱말의 절반 이상이 남았으면 잇는다. 제목을 보는 것은
 *       API 문서처럼 어느 절이나 낱말이 비슷한 글에서 다른 절을 잇지 않으려는 것이다.</li>
 * </ol>
 * 옛 청크 하나는 새 청크 하나에만 이어진다 — 여럿이 하나로 합쳐졌으면 가장 많이 보탠 것이 잇고 나머지는 없어진 것이다.
 */
public final class ChunkMatch {

    /** 옛 글이 이만큼은 한 청크에 남아 있어야 그 청크가 옛 청크다. */
    private static final double MOST = 0.5;

    /**
     * @param from  새 청크마다 이어받을 옛 청크의 순번, 없으면 -1
     * @param whole 옛 글이 빠짐없이 들어 있는가 — 아니면 그 청크를 근거로 한 답변은 다시 확인해야 한다
     */
    public record Result(int[] from, boolean[] whole) {
        public long kept() {
            return Arrays.stream(from).filter(i -> i >= 0).count();
        }
    }

    private ChunkMatch() {}

    /** 제목의 번호만 바뀌었는가 — 다른 글자는 공백까지 같다(앞뒤 공백만 빼고, 저장하며 다듬는다). 바뀐 것이 없으면 거짓이다. */
    static boolean renumbered(String was, String now) {
        List<String> a = MdLines.split(was.strip()), b = MdLines.split(now.strip());
        if (a.size() != b.size() || a.equals(b)) return false;
        int[] fence = MdLines.fenceOpen(a);
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).equals(b.get(i))) continue;
            int level = fence[i] < 0 ? MdLines.headingLevel(a.get(i)) : 0;
            if (level == 0 || level != MdLines.headingLevel(b.get(i)) || !unnumbered(a.get(i)).equals(unnumbered(b.get(i)))) return false;
        }
        return true;
    }

    private static String unnumbered(String heading) {
        return MarkdownCorrectionService.withoutHeadingNumber(heading.strip().substring(MdLines.headingLevel(heading)).strip());
    }

    /** 글이 같은 청크를 찾는 열쇠 — 제목 번호와 공백은 보지 않는다. */
    static String key(String text) {
        return String.join("\n", lines(text, true));
    }

    /**
     * 새 파일로 바꾼 문서 — 그림은 경로가 아니라 내용으로 견준다. 경로에는 원본 파일의 해시가 들어 있어 새 파일이면 모두 다르다. 그림 설명은 보지 않는다:
     * 색인할 때마다 모델이 새로 써서 같은 그림에도 글이 다르다.
     *
     * @param imageKey 그림 경로 → 내용을 나타내는 값. 두 판의 경로를 모두 받는다
     */
    public static Result pair(List<String> was, List<String> now, UnaryOperator<String> imageKey) {
        return pair(was.stream().map(t -> byContent(t, imageKey)).toList(), now.stream().map(t -> byContent(t, imageKey)).toList());
    }

    private static String byContent(String text, UnaryOperator<String> imageKey) {
        StringBuilder out = new StringBuilder(text);
        List<ChunkImageEditor.Marker> markers = ChunkImageEditor.markers(text);
        for (int i = markers.size() - 1; i >= 0; i--) {
            ChunkImageEditor.Marker m = markers.get(i);
            out.replace(m.start(), m.hasDescription() ? m.descEnd() : m.end(), "[이미지: " + imageKey.apply(m.path()) + "]");
        }
        return out.toString();
    }

    public static Result pair(List<String> was, List<String> now) {
        int[] from = new int[now.size()];
        boolean[] whole = new boolean[now.size()];
        Arrays.fill(from, -1);
        Map<String, Deque<Integer>> same = new HashMap<>();
        for (int i = 0; i < was.size(); i++) same.computeIfAbsent(key(was.get(i)), k -> new ArrayDeque<>()).add(i);
        Set<Integer> taken = new HashSet<>();
        for (int j = 0; j < from.length; j++) {
            Deque<Integer> left = same.get(key(now.get(j)));
            if (left == null || left.isEmpty()) continue;
            from[j] = left.poll();
            whole[j] = true;
            taken.add(from[j]);
        }
        moved(was, now, from, whole, taken);
        rewritten(was, now, from, taken);
        return new Result(from, whole);
    }

    private record Shared(int was, int now, int chars, int of) {}

    private static void moved(List<String> was, List<String> now, int[] from, boolean[] whole, Set<Integer> taken) {
        Map<String, List<Integer>> holders = new HashMap<>();
        for (int j = 0; j < from.length; j++) {
            if (from[j] >= 0) continue;
            for (String line : new HashSet<>(lines(now.get(j), true))) holders.computeIfAbsent(line, k -> new ArrayList<>()).add(j);
        }
        List<Shared> found = new ArrayList<>();
        for (int i = 0; i < was.size(); i++) {
            if (taken.contains(i)) continue;
            // 분할기가 덧붙인 상위 제목은 이웃 청크마다 있다 — 제목뿐인 청크가 아니면 본문으로만 견준다
            List<String> text = lines(was.get(i), false);
            if (text.isEmpty()) text = lines(was.get(i), true);
            int of = 0;
            Map<Integer, Integer> chars = new HashMap<>();
            for (String line : text) {
                of += line.length();
                for (int j : holders.getOrDefault(line, List.of())) chars.merge(j, line.length(), Integer::sum);
            }
            for (var e : chars.entrySet()) if (e.getValue() >= MOST * of) found.add(new Shared(i, e.getKey(), e.getValue(), of));
        }
        // 많이 나눠 가진 짝부터. 같으면 앞의 것끼리 — 되풀이되는 글("참고: 없음")의 순서가 뒤섞이지 않게
        found.sort(Comparator.comparingInt(Shared::chars).reversed().thenComparingInt(Shared::was).thenComparingInt(Shared::now));
        for (Shared s : found) {
            if (from[s.now()] >= 0 || !taken.add(s.was())) continue;
            from[s.now()] = s.was();
            whole[s.now()] = s.chars() == s.of();
        }
    }

    private static void rewritten(List<String> was, List<String> now, int[] from, Set<Integer> taken) {
        Map<String, List<Integer>> titled = new HashMap<>();
        for (int j = 0; j < from.length; j++) if (from[j] < 0) titled.computeIfAbsent(titles(now.get(j)), k -> new ArrayList<>()).add(j);
        List<Shared> found = new ArrayList<>();
        for (int i = 0; i < was.size(); i++) {
            String titles = titles(was.get(i));
            if (taken.contains(i) || titles.isEmpty()) continue;
            Map<String, Integer> old = words(was.get(i));
            int of = old.entrySet().stream().mapToInt(e -> e.getKey().length() * e.getValue()).sum();
            for (int j : titled.getOrDefault(titles, List.of())) {
                Map<String, Integer> made = words(now.get(j));
                int chars = old.entrySet().stream().mapToInt(e -> e.getKey().length() * Math.min(e.getValue(), made.getOrDefault(e.getKey(), 0))).sum();
                if (of > 0 && chars >= MOST * of) found.add(new Shared(i, j, chars, of));
            }
        }
        found.sort(Comparator.comparingInt(Shared::chars).reversed().thenComparingInt(Shared::was).thenComparingInt(Shared::now));
        for (Shared s : found) if (from[s.now()] < 0 && taken.add(s.was())) from[s.now()] = s.was();
    }

    /** 청크 안의 제목들(번호 없이, 순서대로) — 분할기가 덧붙인 상위 제목도 들어 있어 어느 장의 절인지까지 견준다. */
    private static String titles(String text) {
        List<String> all = new ArrayList<>(lines(text, true));
        for (String body : lines(text, false)) all.remove(body);
        return String.join("\n", all);
    }

    private static Map<String, Integer> words(String text) {
        Map<String, Integer> out = new HashMap<>();
        for (String line : lines(text, false)) for (String w : line.split("[^\\p{L}\\p{N}_]+")) if (!w.isEmpty()) out.merge(w, 1, Integer::sum);
        return out;
    }

    private static List<String> lines(String text, boolean headings) {
        List<String> lines = MdLines.split(text);
        int[] fence = MdLines.fenceOpen(lines);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (MdLines.empty(lines.get(i))) continue;
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            if (level == 0) out.add(MdLines.norm(lines.get(i)));
            else if (headings) out.add(level + " " + HeadingPaths.normal(lines.get(i).substring(level)));
        }
        return out;
    }
}
