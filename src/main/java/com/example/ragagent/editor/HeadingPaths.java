package com.example.ragagent.editor;

import com.example.ragagent.service.MarkdownCorrectionService;

import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 문서의 소제목 경로({@code 설치 > 필수 조건}) — 다른 버전의 같은 문서를 찾는 재료다(DOCUMENT_VERSION_DESIGN §7.1).
 *
 * <ul>
 *   <li><b>번호는 뺀다.</b> 번호는 위치이지 신원이 아니다 — 앞에 챕터 하나만 더해도 뒤의 번호가 모두 바뀐다.</li>
 *   <li><b>문서 전체를 감싸는 맨 위 제목은 뺀다.</b> "NEXCORE 9.0 개발가이드" 처럼 버전이 들어가기 쉬운 줄인데, 넣으면 그 한 줄이 바뀐 것만으로 모든
 *       경로가 달라진다(로컬 문서 23개가 모두 그런 제목을 하나씩 갖고, 제목을 바꾼 개정판 흉내에서 겹침이 0% 가 됐다).</li>
 * </ul>
 */
public final class HeadingPaths {

    private record Heading(int level, String text) {}

    private HeadingPaths() {}

    /** 코드 블록 안의 {@code #} 은 제목이 아니다. 제목이 맨 위 하나뿐이면 빈 집합이다. */
    public static Set<String> of(String md) {
        List<String> lines = MdLines.split(md);
        int[] fence = MdLines.fenceOpen(lines);
        List<Heading> headings = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            if (level == 0) continue;
            String text = normal(lines.get(i).substring(level));
            if (!text.isEmpty()) headings.add(new Heading(level, text));
        }
        int top = headings.stream().mapToInt(Heading::level).min().orElse(0);
        if (!headings.isEmpty() && headings.getFirst().level() == top && headings.stream().filter(h -> h.level() == top).count() == 1) {
            headings.removeFirst();
        }
        Set<String> out = new LinkedHashSet<>();
        Deque<Heading> open = new ArrayDeque<>();
        for (Heading h : headings) {
            while (!open.isEmpty() && open.peekLast().level() >= h.level()) open.removeLast();
            open.addLast(h);
            out.add(open.stream().map(Heading::text).collect(Collectors.joining(" > ")));
        }
        return out;
    }

    /** 비교용 제목 — 번호와 꾸밈 글자를 뺀다. */
    static String normal(String heading) {
        String t = Normalizer.normalize(heading, Normalizer.Form.NFC).replaceAll("[*`\\\\]", "").strip();
        return MdLines.norm(MarkdownCorrectionService.withoutHeadingNumber(t)).toLowerCase(Locale.ROOT);
    }
}
