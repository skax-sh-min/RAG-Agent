package com.example.ragagent.tool;

import com.example.ragagent.service.QuestionKeywords;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "9.0 과 10.0 의 차이는?" 같은 질문을 알아본다(DOCUMENT_VERSION_DESIGN §8) — 순수 클래스, 모델을 부르지 않는다.
 *
 * <p>버전 이름이 질문에 <b>글자 그대로</b> 있고 달라진 것을 묻는 말이 함께 있을 때만이다. "10.0 에서 포트를 변경하는 방법"처럼 하는 법을 묻는 말은 고르지 않는다 —
 * 그래서 "변경" 하나로는 부족하고 "변경된 · 변경 사항 · 바뀐" 처럼 이미 달라진 것을 가리키는 말을 본다.
 *
 * @param left  앞 버전, 질문에 버전이 하나뿐이면 {@code null}(대화의 버전으로 정한다)
 * @param topic 버전 이름과 "차이" 같은 말을 뺀 낱말 — 비어 있으면 전체를 묻는 것이다
 */
public record VersionQuestion(String left, String right, List<String> topic) {

    private static final Pattern CHANGED = Pattern.compile("바뀐|바뀌었|달라진|달라졌|변경된|변경되었|변경됐|변경\\s*(?:사항|점|내용|내역)|추가된|추가되었|추가됐|새로\\s*생긴|새로워진|"
            + "없어진|빠진\\s*(?:것|기능|내용)|삭제된|what'?s\\s+new|\\bnew\\s+in\\b|\\bchanged\\b|\\bchanges\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIFFERENT = Pattern.compile("차이|다른\\s*점|어떻게\\s*다르|무엇이\\s*다르|뭐가\\s*(?:다르|달라)|비교|달라|\\bdiffer|\\bcompar|\\bversus\\b|\\bvs\\b", Pattern.CASE_INSENSITIVE);
    /** 주제가 아니라 묻는 말. */
    private static final Pattern ASKING = Pattern.compile("차이|다른|다르|비교|바뀐|바뀌|달라|변경|추가|새로|생긴|없어|삭제|빠진|버전|version|differ|compar|chang|new|versus|vs|what|between|오면서|가면서|넘어|주요|전체|전반|정리|요약|설명|내용|기능|문서|부분|사항|document|feature|main|summar", Pattern.CASE_INSENSITIVE);

    /**
     * @param versions 있는 버전 이름들
     * @return 버전의 차이를 묻는 질문이 아니면 {@code null}
     */
    public static VersionQuestion of(String question, List<String> versions) {
        if (question == null || versions.size() < 2) return null;
        List<int[]> found = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String v : versions.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            // 9.0 이 19.0 이나 9.0.1 의 일부로 잡히지 않게
            Matcher m = Pattern.compile("(?<![\\p{Alnum}._-])" + Pattern.quote(v) + "(?![A-Za-z0-9_-]|\\.\\d)", Pattern.CASE_INSENSITIVE).matcher(question);
            while (m.find()) {
                int s = m.start(), e = m.end();
                if (found.stream().anyMatch(f -> s < f[1] && f[0] < e)) continue;
                found.add(new int[] {s, e, names.size()});
                names.add(v);
            }
        }
        if (found.isEmpty()) return null;
        found.sort(Comparator.comparingInt(f -> f[0]));
        List<String> asked = found.stream().map(f -> names.get(f[2])).distinct().toList();
        boolean changed = CHANGED.matcher(question).find();
        if (asked.size() == 1 ? !changed : !changed && !DIFFERENT.matcher(question).find()) return null;
        StringBuilder rest = new StringBuilder(question);
        for (int i = found.size() - 1; i >= 0; i--) rest.replace(found.get(i)[0], found.get(i)[1], " ");
        List<String> topic = QuestionKeywords.extract(rest.toString()).stream().filter(k -> !ASKING.matcher(k).find()).toList();
        if (asked.size() == 1) return new VersionQuestion(null, asked.getFirst(), topic);
        boolean inOrder = compare(asked.get(0), asked.get(1)) <= 0;
        return new VersionQuestion(asked.get(inOrder ? 0 : 1), asked.get(inOrder ? 1 : 0), topic);
    }

    /**
     * 버전을 하나만 말했을 때 견줄 앞 버전 — 대화의 버전이 다르면 그것, 같으면 바로 앞 버전.
     *
     * @return 정할 수 없으면 {@code null}
     */
    public VersionQuestion against(String conversation, List<String> versions) {
        if (left != null) return this;
        String other = conversation != null && !conversation.equals(right) && versions.contains(conversation) ? conversation
                : versions.stream().filter(v -> compare(v, right) < 0).max(VersionQuestion::compare).orElse(null);
        if (other == null) return null;
        return compare(other, right) <= 0 ? new VersionQuestion(other, right, topic) : new VersionQuestion(right, other, topic);
    }

    /** 숫자는 숫자로 견준다(9.0 &lt; 10.0). 숫자가 없는 이름끼리는 같다고 본다 — 질문에 나온 순서를 지킨다. */
    static int compare(String a, String b) {
        List<Integer> x = numbers(a), y = numbers(b);
        if (x.isEmpty() || y.isEmpty()) return 0;
        for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
            int c = Integer.compare(i < x.size() ? x.get(i) : 0, i < y.size() ? y.get(i) : 0);
            if (c != 0) return c;
        }
        return 0;
    }

    private static List<Integer> numbers(String s) {
        List<Integer> out = new ArrayList<>();
        Matcher m = Pattern.compile("\\d{1,9}").matcher(s);
        while (m.find()) out.add(Integer.parseInt(m.group()));
        return out;
    }
}
