package com.example.ragagent.service;

import com.example.ragagent.ingestion.MarkdownNoiseNormalizer;
import com.example.ragagent.model.MetaKey;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 답변 · 검증 프롬프트에 싣는 청크의 글 — {@link MarkdownNoiseNormalizer#normalizeForPrompt} 에 더해 <b>제목의 번호를 뗀다</b>. 저장된 글과 검색용 글은
 * 그대로다.
 *
 * <p>번호는 위치라서 문서가 고쳐지면 바뀐다(2.1.3 → 2.1.4). 모델이 답변에 옮겨 적으면 그 답변만 옛 번호로 남는다. 답변에는 소제목의 이름이 남고, 번호는 출처
 * 목록이 지금 것으로 보인다. 번호로 물은 질문({@link #asksByNumber})에는 떼지 않는다 — 떼면 모델이 어느 절을 묻는지 모른다.
 *
 * <p>앱이 매긴 번호만 뗀다. {@code ### 404 Not Found} · {@code ### 9.0 변경 사항} 의 숫자는 제목의 내용이다. 앱의 번호는 단계의 수만큼 자리가 있고(H3 은 두
 * 자리) 0 이 없으며, 청크의 장 번호와 많아야 한 자리만 다르다. 한 자리의 차이를 허용하는 것은 앱에서 절을 더한 뒤 [번호 다시 매기기]를 누르지 않은 문서
 * 때문이다 — 장 번호만 밀려 제목의 글자와 어긋나 있다.
 */
final class PromptDocText {

    private static final Pattern HEADING = Pattern.compile("^(#{2,6})\\s+(\\d+(?:\\.\\d+)*)(\\.?)\\s+(\\S.*)$");
    private static final Pattern LEADING_NUMBER = Pattern.compile("^(\\d+(?:\\.\\d+)*)\\.?\\s+\\S");

    /** 번호로 묻거나 번호를 묻는 말. 점이 둘 이상인 번호는 버전이나 IP 일 수도 있지만, 잘못 알아봐도 번호를 떼지 않을 뿐이다. */
    private static final Pattern BY_NUMBER = Pattern.compile("(?<![\\w.])\\d{1,3}(?:\\.\\d{1,3}){2,}(?![\\w])"
            + "|(?<![\\w.])\\d{1,2}(?:\\.\\d{1,2})*\\s*(?:번\\s*)?(?:절|장|항|챕터|섹션|소제목)"
            + "|(?:챕터|섹션|소제목|§|\\bchapter|\\bsection|\\bch\\.?|\\bsec\\.?)\\s*\\d"
            + "|(?:몇|어느)\\s*(?:번째?\\s*)?(?:절|장|항|챕터|섹션)|목차|\\bwhich\\s+(?:chapter|section)|\\btable\\s+of\\s+contents", Pattern.CASE_INSENSITIVE);

    private PromptDocText() {}

    static String of(Document doc, boolean keepNumbers) {
        String text = doc.getText();
        return MarkdownNoiseNormalizer.normalizeForPrompt(keepNumbers || text == null ? text : withoutNumbers(doc, text));
    }

    static boolean asksByNumber(String question) {
        return question != null && BY_NUMBER.matcher(question).find();
    }

    private static String withoutNumbers(Document doc, String text) {
        Object chapter = doc.getMetadata().get(MetaKey.CHAPTER_NO);
        if (chapter == null || text.indexOf('#') < 0) return text;
        String[] lines = text.split("\n", -1);
        List<Integer> at = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        boolean near = near(chapter.toString(), leadingNumber(doc.getMetadata().get(MetaKey.HEADING)));
        boolean fence = false;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].strip();
            if (t.startsWith("```") || t.startsWith("~~~")) fence = !fence;
            Matcher m = fence ? null : HEADING.matcher(t);
            if (m == null || !m.matches() || !ours(m.group(1).length(), m.group(2), !m.group(3).isEmpty())) continue;
            at.add(i);
            titles.add(m.group(1) + " " + m.group(4));
            near |= near(chapter.toString(), m.group(2));
        }
        if (!near) return text;
        for (int k = 0; k < at.size(); k++) lines[at.get(k)] = titles.get(k);
        return String.join("\n", lines);
    }

    /** 앱이 매기는 모양인가 — H2 는 {@code 3.}, H3 은 {@code 3.1}, H4 는 {@code 3.1.2}. */
    private static boolean ours(int level, String number, boolean dot) {
        String[] parts = number.split("\\.");
        if (parts.length != level - 1 || dot != (level == 2)) return false;
        for (String p : parts) if (p.startsWith("0")) return false;
        return true;
    }

    private static boolean near(String chapter, String number) {
        if (number == null) return false;
        String[] a = chapter.strip().split("\\."), b = number.split("\\.");
        if (a.length != b.length || a[0].equals("0")) return false;
        int different = 0;
        for (int i = 0; i < a.length; i++) if (!a[i].equals(b[i])) different++;
        return different <= 1;
    }

    private static String leadingNumber(Object heading) {
        if (heading == null) return null;
        Matcher m = LEADING_NUMBER.matcher(heading.toString());
        return m.find() ? m.group(1) : null;
    }
}
