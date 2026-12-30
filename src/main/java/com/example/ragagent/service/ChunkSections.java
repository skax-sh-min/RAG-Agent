package com.example.ragagent.service;

import com.example.ragagent.model.UsedSection;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 청크 하나에 든 절들과, 그 가운데 답변이 쓴 것 — 청크의 장 번호는 첫 절의 것뿐인데 청크 대부분에 절이 여럿이라, 출처를 따라가면 엉뚱한 절이 나온다.
 *
 * <p>쓴 절은 어림이다. 답변의 문장을 가장 닮은 청크에 맡기는 계산({@link AnswerAttribution})을 청크 안의 절에 한 번 더 한다. LLM 은 부르지 않는다.
 *
 * <p>번호는 제목의 글자가 아니라 청크의 장 번호에서 센다. 앱에서 절을 더하고 번호를 다시 매기지 않은 문서는 글자가 옛 번호이고, 번호를 쓰지 않는 문서는 글자에
 * 번호가 없다. 순수 클래스다.
 */
public final class ChunkSections {

    private record Part(String no, String title, StringBuilder text) {}

    private record Heading(int line, int level, String no, String title) {}

    /** 이보다 많으면 이름이 길어질 뿐 어디를 볼지 알려 주지 못한다. */
    static final int MAX = 3;
    /** 이 청크에서 온 답변 가운데 이만큼은 그 절에서 와야 한다 — 스친 문장 하나로 절을 늘리지 않게. */
    static final double MIN_SHARE = 0.2;

    private static final Pattern HEADING = Pattern.compile("^(#{2,6})\\s+(?:(\\d+(?:\\.\\d+)*)\\.?\\s+)?(\\S.*)$");

    private ChunkSections() {}

    /**
     * 답변이 쓴 절, 문서 순서로. 가리지 못하면 빈 목록이다.
     *
     * @param chapterNo 청크의 장 번호(첫 절의 번호)
     * @param sentences 이 청크에 맡겨진 답변의 문장({@link AnswerAttribution#sentencesByChunk})
     */
    public static List<UsedSection> used(String text, Object chapterNo, List<String> sentences) {
        if (text == null || chapterNo == null || sentences == null || sentences.isEmpty()) return List.of();
        List<Part> units = units(parts(text, chapterNo.toString().strip()), chapterNo.toString().strip());
        if (units.isEmpty()) return List.of();
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) docs.add(new Document(String.valueOf(i), units.get(i).text().toString(), Map.of()));
        Map<String, Double> shares = AnswerAttribution.compute(String.join("\n", sentences), docs, null).sharesByChunkId();
        List<UsedSection> out = shares.entrySet().stream().filter(e -> e.getValue() >= MIN_SHARE).sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder())).limit(MAX)
                .map(e -> Integer.parseInt(e.getKey())).sorted().map(units::get).map(p -> new UsedSection(p.no(), p.title())).toList();
        // 큰 절을 썼으면 그 안의 절은 따로 적지 않는다 — "11.7, 11.7.1" 의 뒤는 대개 "매개변수" 다
        return out.stream().filter(s -> out.stream().noneMatch(o -> s.no().startsWith(o.no() + "."))).toList();
    }

    /**
     * 지금 번호가 {@code no} 인 절의 예전 번호 — 청크의 장 번호가 {@code then} 에서 {@code now} 로 밀렸을 때. 청크의 글이 그대로면 그 안의 절도 같은 만큼 밀렸다.
     *
     * @return 두 번호가 두 자리 넘게 달라 어디가 밀렸는지 모르면 {@code null}
     */
    static String before(String no, String now, String then) {
        String[] a = now.split("\\."), b = then.split("\\."), n = no.split("\\.");
        if (a.length != b.length) return null;
        int at = -1;
        for (int i = 0; i < a.length; i++) {
            if (a[i].equals(b[i])) continue;
            if (at >= 0) return null;
            at = i;
        }
        if (at < 0 || n.length <= at) return no;
        for (int i = 0; i < at; i++) if (!n[i].equals(a[i])) return no;     // 다른 장의 절 — 밀린 것과 상관없다
        n[at] = String.valueOf(Integer.parseInt(n[at]) - Integer.parseInt(a[at]) + Integer.parseInt(b[at]));
        return String.join(".", n);
    }

    /**
     * 보일 단위로 묶는다 — 첫 절과 같은 깊이로(26.20.1 은 26.20 에). "매개변수" · "예외" 처럼 어느 절에나 있는 소제목을 가리키지 않게 한다. 그렇게 묶어 하나뿐이면
     * 한 단계 더 들어간다.
     */
    private static List<Part> units(List<Part> parts, String chapterNo) {
        int depth = chapterNo.split("\\.").length;
        List<Part> out = grouped(parts, depth);
        return out.size() == 1 ? grouped(parts, depth + 1) : out;
    }

    private static List<Part> grouped(List<Part> parts, int depth) {
        Map<String, Part> out = new LinkedHashMap<>();
        for (Part p : parts) {
            String[] n = p.no().split("\\.");
            String key = n.length <= depth ? p.no() : String.join(".", List.of(n).subList(0, depth));
            out.computeIfAbsent(key, k -> new Part(k, p.title(), new StringBuilder())).text().append(p.text()).append('\n');
        }
        return List.copyOf(out.values());
    }

    /** 첫 절부터의 절들. 번호를 정할 수 없으면 빈 목록이다. */
    private static List<Part> parts(String text, String chapterNo) {
        String[] lines = text.replace("\r\n", "\n").split("\n", -1);
        int[] counters = counters(chapterNo);
        if (counters == null) return List.of();
        int first = chapterNo.split("\\.").length + 1;          // H2 는 한 자리, H3 은 두 자리
        List<Heading> headings = headings(lines);
        int at = 0;
        String[] open = new String[7];                          // 깊이마다 지금 열려 있는 제목
        while (at < headings.size() && headings.get(at).level() != first) open[headings.get(at).level()] = headings.get(at++).title();
        if (at == headings.size()) return List.of();
        boolean written = chapterNo.equals(headings.get(at).no());      // 제목에 적힌 번호가 지금 번호인 문서 — 센 것보다 그쪽이 정확하다
        Map<String, Part> out = new LinkedHashMap<>();
        for (int i = at; i < headings.size(); i++) {
            Heading h = headings.get(i);
            int idx = h.level() - 2;
            boolean again = h.title().equals(open[h.level()]);          // 분할기가 되풀이해 적은 상위 제목 — 새 절이 아니다
            if (written && h.no() != null) {
                counters = counters(h.no());
                if (counters == null) return List.of();
            } else if (i > at && !again) {
                if (h.level() < first && open[h.level()] == null) return List.of();     // 처음 보는 상위 제목이 되풀이인지 다음 장인지 알 수 없다
                counters[idx]++;
                for (int k = idx + 1; k < counters.length; k++) counters[k] = 0;
            }
            if (!again) for (int k = h.level() + 1; k < open.length; k++) open[k] = null;
            open[h.level()] = h.title();
            StringBuilder no = new StringBuilder();
            for (int k = 0; k <= idx; k++) no.append(k == 0 ? "" : ".").append(Math.max(counters[k], 1));
            Part p = out.computeIfAbsent(no.toString(), k -> new Part(k, h.title(), new StringBuilder()));
            p.text().append(h.title()).append('\n');
            int end = i + 1 < headings.size() ? headings.get(i + 1).line() : lines.length;
            for (int l = h.line() + 1; l < end; l++) p.text().append(lines[l]).append('\n');
        }
        return List.copyOf(out.values());
    }

    private static List<Heading> headings(String[] lines) {
        List<Heading> out = new ArrayList<>();
        boolean fence = false;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("```") || t.startsWith("~~~")) fence = !fence;
            Matcher m = fence ? null : HEADING.matcher(t);
            if (m != null && m.matches()) out.add(new Heading(i, m.group(1).length(), m.group(2), m.group(3).replaceAll("[*`\\\\]", "").replaceAll("\\s+", " ").strip()));
        }
        return out;
    }

    /** {@code 26.20} → 깊이마다의 순번. 장 번호가 없거나(0) 번호가 아니면 {@code null}. */
    private static int[] counters(String no) {
        String[] n = no.split("\\.");
        if (n.length > 5) return null;
        int[] out = new int[5];
        try {
            for (int i = 0; i < n.length; i++) out[i] = Integer.parseInt(n[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return out[0] == 0 ? null : out;
    }
}
