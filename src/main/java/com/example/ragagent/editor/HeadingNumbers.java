package com.example.ragagent.editor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 제목 번호 다시 매기기(DOCUMENT_EDITOR_DESIGN §5.5) — 제목을 넣거나 지우면 뒤 제목의 번호가 어긋난다. 번호를 정하는 규칙은 재인덱싱이 쓰는 것을 그대로 받아
 * 쓴다: 여기서 따로 매기면 다음 재인덱싱이 그 번호를 또 바꾼다.
 *
 * <p>이미 세운 계획이 만들 MD 를 보고, 틀린 제목 줄만 원래 수정에 얹는다. 순수 클래스다.
 */
final class HeadingNumbers {

    /**
     * @param edits     번호까지 고친 수정 — 화면이 보낸 수정의 순번은 그대로고, 번호만 고치는 수정이 뒤에 붙는다
     * @param numbering 그 가운데 번호만 고치는 수정(같은 객체인지로 가린다)
     * @param count     고친 제목 수
     */
    record Fixed(BlockEdits.Resolved edits, Set<EditPlanner.Hunk> numbering, int count) {}

    private HeadingNumbers() {}

    /** 번호가 없거나 순서와 다른 제목 — 줄 번호 → 바른 줄. */
    static SortedMap<Integer, String> wrong(List<String> lines, UnaryOperator<String> rule) {
        SortedMap<Integer, String> out = new TreeMap<>();
        List<String> right = MdLines.split(rule.apply(String.join("\n", lines)));
        if (right.size() != lines.size()) return out;
        int[] fence = MdLines.fenceOpen(lines);
        for (int i = 0; i < right.size(); i++) {
            if (fence[i] < 0 && MdLines.headingLevel(lines.get(i)) > 0 && !lines.get(i).equals(right.get(i))) out.put(i, right.get(i));
        }
        return out;
    }

    /**
     * @param plan   번호를 고치기 전의 계획
     * @param wrong  {@code plan} 이 만든 MD 에서 틀린 제목들
     * @param fixable 이 어긋난 구간의 MD 를 고쳐도 되는가 — 청크를 MD 대로 다시 만들기로 한 구간만이다. 나머지는 MD 를 고치면 청크와 더 어긋난다
     */
    static Fixed fix(EditorDocument d, BlockEdits.Resolved edits, EditPlanner.Plan plan, SortedMap<Integer, String> wrong, Predicate<DocumentLineMap.Region> fixable) {
        List<EditPlanner.Hunk> hunks = new ArrayList<>(edits.hunks());
        List<BlockEdits.Placed> placed = new ArrayList<>(edits.placed());
        Set<EditPlanner.Hunk> numbering = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Integer> starts = d.blocks().stream().map(MarkdownBlocks.Block::start).collect(Collectors.toSet());
        int count = 0;
        int k = 0;
        int shift = 0;
        for (var e : wrong.entrySet()) {
            int line = e.getKey();
            for (; k < plan.hunks().size(); k++) {
                EditPlanner.Hunk h = plan.hunks().get(k);
                if (line < h.start() + shift + h.lines().size()) break;
                shift += h.lines().size() - (h.end() - h.start());
            }
            EditPlanner.Hunk in = k < plan.hunks().size() && line >= plan.hunks().get(k).start() + shift ? plan.hunks().get(k) : null;
            if (in != null) {
                int mine = -1;
                for (int i = 0; i < edits.hunks().size() && mine < 0; i++) if (edits.hunks().get(i) == in) mine = i;
                if (mine < 0) continue;         // 청크 내용으로 맞춘 구간 — 청크는 그대로 두기로 했다
                List<String> lines = new ArrayList<>(hunks.get(mine).lines());
                lines.set(line - in.start() - shift, e.getValue());
                hunks.set(mine, new EditPlanner.Hunk(in.start(), in.end(), List.copyOf(lines)));
            } else {
                int old = line - shift;
                DocumentLineMap.Region r = d.map().regionAt(old);
                if (r != null && !fixable.test(r)) continue;
                EditPlanner.Hunk h = new EditPlanner.Hunk(old, old + 1, List.of(e.getValue()));
                if (starts.contains(old)) placed.add(new BlockEdits.Placed(hunks.size(), 0, 1, old, -1));       // 제목은 언제나 한 줄짜리 블록이다
                hunks.add(h);
                numbering.add(h);
            }
            count++;
        }
        return new Fixed(new BlockEdits.Resolved(List.copyOf(hunks), List.copyOf(placed)), numbering, count);
    }
}
