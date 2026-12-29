package com.example.ragagent.model;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 파일 이름만 보고 "이 파일이 저 문서의 새 판인가"를 어림한다 — 올리기 화면이 <b>묻는</b> 데만 쓴다. 맞는지는 사람이 정하고, 답하지 않으면 따로 올린다.
 *
 * <p>판을 나타내는 말(v1.7 · 2판 · 날짜 · (1) · 최종 · 수정본)을 떼고 남은 낱말이 같으면 같은 이름이다. 글자가 비슷한 정도로 재지 않는다: 서로 다른 문서인
 * {@code …-appbase-fio.md} 와 {@code …-appbase-mem.md} 가 91% 비슷하다. 표시 없는 숫자는 떼지 않는다 — {@code 1장} 과 {@code 2장}, {@code 9.0} 과 {@code 10.0} 은
 * 다른 문서다.
 */
public final class EditionName {

    public enum Match { NONE, LOOSE, SAME, IDENTICAL }

    /** {@code guide (1)} — 올릴 때 괄호와 공백을 {@code _} 로 바꾸므로({@code UploadValidator.sanitizeFilename}) 끝의 {@code __1_} 도 같은 것이다. */
    private static final Pattern COPY = Pattern.compile("\\(\\d{1,3}\\)|_{1,2}\\d{1,3}_$");
    private static final Pattern DATE = Pattern.compile("(?<!\\d)(?:(?:19|20)\\d{2}(?:[.\\-_ ]?(?:0[1-9]|1[0-2])(?:[.\\-_ ]?(?:0[1-9]|[12]\\d|3[01]))?)?|\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01]))(?!\\d)");
    private static final Pattern EDITION = Pattern.compile("(?<![\\p{L}\\p{N}])(?:v|ver|version|rev|버전|개정)[ ._-]?\\d+(?:[._]\\d{1,3})*(?![\\p{L}\\p{N}])|(?<![\\p{L}\\p{N}])(?:제 ?|개정 ?)?\\d+판(?![\\p{L}\\p{N}])");
    /** 낱말 전체가 이것이면 판을 나타내는 말이다. */
    private static final Pattern WORD = Pattern.compile("(?:최종|수정|개정|final|rev|ver|version|버전)\\d{0,2}(?:본|판)?|최신본?|사본|복사본|초안|draft|copy|latest|updated|revised");
    /** 붙여 쓴 것 — {@code 가이드최종}. */
    private static final Pattern GLUED = Pattern.compile("(?<=[\\p{L}\\p{N}]{2})(?:최종본?|수정본|개정판)$");

    /** 낱말이 하나 더 있어도 같은 이름으로 볼 때 최소한 같아야 하는 낱말 수. */
    private static final int MIN_SHARED = 3;

    /** @param marked 판이나 날짜를 적은 이름인가 */
    private record Name(String full, String extension, List<String> words, boolean marked) {}

    private EditionName() {}

    /** 확장자가 다르면 새 판으로 보지 않는다. */
    public static Match compare(String filename, String other) {
        Name a = parse(filename), b = parse(other);
        if (a.full().equals(b.full())) return Match.IDENTICAL;
        if (!a.extension().equals(b.extension()) || a.words().isEmpty() || b.words().isEmpty()) return Match.NONE;
        if (a.words().equals(b.words())) return Match.SAME;
        // 둘 다 판을 적어 관리하는 이름이면 낱말 하나(담당자 · 용도 표시)가 붙거나 빠진 것까지 — 판 표시가 없는 이름에서는 그 낱말이 문서를 가른다
        Set<String> small = new HashSet<>(a.words().size() < b.words().size() ? a.words() : b.words());
        Set<String> big = new HashSet<>(a.words().size() < b.words().size() ? b.words() : a.words());
        boolean loose = a.marked() && b.marked() && small.size() >= MIN_SHARED && big.size() == small.size() + 1 && big.containsAll(small);
        return loose ? Match.LOOSE : Match.NONE;
    }

    private static Name parse(String filename) {
        String full = Normalizer.normalize(filename == null ? "" : filename, Normalizer.Form.NFC).strip().toLowerCase(Locale.ROOT);
        int dot = full.lastIndexOf('.');
        String stem = dot > 0 ? full.substring(0, dot) : full;
        String rest = COPY.matcher(stem).replaceAll(" ");
        boolean marked = false;
        for (Pattern p : List.of(EDITION, DATE)) {
            Matcher m = p.matcher(rest);
            marked |= m.find();
            rest = m.replaceAll(" ");
        }
        List<String> words = new ArrayList<>();
        for (String w : rest.split("[^\\p{L}\\p{N}]+")) {
            if (w.isEmpty() || WORD.matcher(w).matches()) continue;
            words.add(GLUED.matcher(w).replaceFirst(""));
        }
        return new Name(full, dot > 0 ? full.substring(dot + 1) : "", List.copyOf(words), marked);
    }
}
