package com.example.ragagent.editor;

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

/**
 * 문서를 다시 나눴을 때 새 청크가 옛 청크 가운데 무엇인가 — 그 id 를 이어받아 과거 답변의 출처 · 신고 · 수정안이 끊기지 않게 한다. 순수 클래스다.
 *
 * <ol>
 *   <li><b>글이 같은 것</b>({@link #key}) — 제목 번호와 공백은 보지 않는다. 번호는 위치이지 내용이 아니다.</li>
 *   <li><b>글이 옮겨 간 것</b> — 나누는 설정이나 규칙이 바뀌면 경계만 달라진다. 옛 글의 절반 이상이 한 새 청크에 있으면 가장 많이 가진 청크가 잇는다.</li>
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

    /** 글이 같은 청크를 찾는 열쇠 — 제목 번호와 공백은 보지 않는다. */
    static String key(String text) {
        return String.join("\n", lines(text, true));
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
