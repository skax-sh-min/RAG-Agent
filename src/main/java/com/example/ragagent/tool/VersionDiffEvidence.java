package com.example.ragagent.tool;

import com.example.ragagent.editor.DocumentDiffService;
import com.example.ragagent.editor.DocumentDiffService.Diff;
import com.example.ragagent.editor.DocumentDiffService.Section;
import com.example.ragagent.editor.DocumentDiffService.VersionDiff;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.ChunkDiff;
import com.example.ragagent.service.DocumentFamilyService;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 버전의 차이를 묻는 질문의 근거 — 두 버전을 검색하는 대신 문서끼리 견준 결과를 준다(DOCUMENT_VERSION_DESIGN §8). 검색으로는 "바뀌지 않았다"와 "없어졌다"를 알
 * 수 없다.
 *
 * <p>첫 문서는 전체 요약이고, 나머지는 질문의 낱말이 든 절부터 하나씩이다. 답변이 프롬프트를 줄여야 하면 뒤에서부터 빠진다.
 */
@Component
public class VersionDiffEvidence {

    private static final int MAX_SECTIONS = 10;
    private static final int MAX_SECTION_CHARS = 1_200;
    private static final int MAX_TOTAL_CHARS = 9_000;
    private static final int MAX_SUMMARY_CHARS = 4_000;
    private static final int HEADINGS = 8;

    private record Ranked(Diff doc, Section section, int score) {}

    private final DocumentDiffService diffs;

    public VersionDiffEvidence(DocumentDiffService diffs) {
        this.diffs = diffs;
    }

    /** 이은 문서가 하나도 없어 견줄 것이 없으면 빈 목록 — 그 턴은 평소처럼 검색한다. */
    public List<Document> of(VersionQuestion q) {
        VersionDiff d = diffs.versions(q.left(), q.right());
        if (d.documents().isEmpty()) return List.of();
        List<Ranked> ranked = new ArrayList<>();
        for (Diff doc : d.documents()) for (Section s : doc.sections()) ranked.add(new Ranked(doc, s, score(doc, s, q.topic())));
        List<Ranked> chosen = ranked.stream().filter(r -> q.topic().isEmpty() ? !r.section().sourceSame() : r.score() > 0)
                .sorted(Comparator.comparingInt(Ranked::score).reversed()).limit(MAX_SECTIONS).toList();
        List<Document> out = new ArrayList<>();
        List<String> missing = q.topic().stream().filter(k -> ranked.stream().allMatch(r -> score(r.doc(), r.section(), List.of(k)) == 0)).toList();
        out.add(document(q, 0, summary(d, missing)));
        int used = 0;
        for (Ranked r : chosen) {
            String text = section(d, r);
            if (used + text.length() > MAX_TOTAL_CHARS) break;
            used += text.length();
            out.add(document(q, out.size(), text));
        }
        return out;
    }

    private static Document document(VersionQuestion q, int n, String text) {
        return new Document("version-diff-" + n, text, Map.of(MetaKey.FILENAME, "버전 비교 " + q.left() + " → " + q.right(), MetaKey.PAGE_OR_SLIDE, "-"));
    }

    /** 제목에 있으면 크게, 바뀐 줄에 있으면 작게 친다. 원본이 같은 절은 뒤로. */
    private static int score(Diff doc, Section s, List<String> topic) {
        String heading = (doc.right().name() + " " + s.heading()).toLowerCase(Locale.ROOT);
        String body = (s.before() + "\n" + s.after()).toLowerCase(Locale.ROOT);
        int score = 0;
        for (String k : topic) score += heading.contains(k) ? 6 : body.contains(k) ? 2 : 0;
        return score == 0 ? 0 : s.sourceSame() ? 1 : score;
    }

    /** @param missing 질문의 낱말 가운데 바뀐 절 어디에도 없는 것 */
    private static String summary(VersionDiff d, List<String> missing) {
        StringBuilder sb = new StringBuilder("문서 버전 ").append(d.left()).append(" 과(와) ").append(d.right()).append(" 을(를) 견준 결과다. 두 버전에 모두 있는 문서 ")
                .append(d.documents().size()).append("개를 절끼리 견주었다.\n");
        List<Diff> changed = d.documents().stream().filter(x -> !x.identical()).toList();
        for (Diff x : changed) {
            sb.append("\n- ").append(x.right().name()).append(": 그대로인 절 ").append(x.same()).append("개");
            append(sb, x, "changed", "바뀐 절");
            append(sb, x, "added", d.right() + " 에서 새로 생긴 절");
            append(sb, x, "removed", d.right() + " 에서 없어진 절");
            if (sb.length() > MAX_SUMMARY_CHARS) {
                sb.append("\n(뒤의 문서는 줄였다)");
                break;
            }
        }
        List<String> same = d.documents().stream().filter(Diff::identical).map(x -> x.right().name()).toList();
        if (!same.isEmpty()) sb.append("\n\n내용이 같은 문서: ").append(some(same));
        if (!d.onlyLeft().isEmpty()) sb.append("\n\n").append(d.left()).append(" 에만 있는 문서: ").append(some(d.onlyLeft().stream().map(DocumentFamilyService.Doc::name).toList()));
        if (!d.onlyRight().isEmpty()) sb.append("\n\n").append(d.right()).append(" 에만 있는 문서: ").append(some(d.onlyRight().stream().map(DocumentFamilyService.Doc::name).toList()));
        if (!missing.isEmpty()) sb.append("\n\n질문의 낱말 가운데 바뀐 절 어디에도 없는 것: ").append(String.join(", ", missing));
        return sb.toString();
    }

    private static void append(StringBuilder sb, Diff x, String change, String label) {
        List<String> names = x.sections().stream().filter(s -> s.change().equals(change) && !s.sourceSame()).map(DocumentDiffService.Section::heading)
                .map(h -> h.isEmpty() ? "(첫머리)" : h).toList();
        if (!names.isEmpty()) sb.append(" · ").append(label).append(' ').append(names.size()).append("개(").append(names.stream().limit(HEADINGS).collect(Collectors.joining(", ")))
                .append(names.size() > HEADINGS ? " …)" : ")");
    }

    private static String some(List<String> names) {
        return names.stream().limit(20).collect(Collectors.joining(", ")) + (names.size() > 20 ? " 외 " + (names.size() - 20) + "개" : "");
    }

    private static String section(VersionDiff d, Ranked r) {
        Section s = r.section();
        StringBuilder sb = new StringBuilder("문서 ").append(r.doc().right().name()).append(" · 절 ").append(s.heading().isEmpty() ? "(첫머리)" : s.heading());
        switch (s.change()) {
            case "added" -> sb.append(" — ").append(d.right()).append(" 에서 새로 생겼다.\n\n").append(cut(s.after()));
            case "removed" -> sb.append(" — ").append(d.right()).append(" 에서 없어졌다. ").append(d.left()).append(" 의 글:\n\n").append(cut(s.before()));
            case "moved" -> sb.append(" — 글은 같고 자리만 옮겼다.");
            default -> {
                sb.append(" — 바뀌었다").append(s.sourceSame() ? "(원본 문서는 같고, 앱에서 고쳤거나 교정이 다르다)" : "").append(".\n");
                ChunkDiff.Result diff = ChunkDiff.compare(withoutHeading(s.before()), withoutHeading(s.after()));
                if (diff == null || diff.tooLarge()) {
                    sb.append("\n[").append(d.left()).append("]\n").append(cut(s.before())).append("\n\n[").append(d.right()).append("]\n").append(cut(s.after()));
                } else {
                    String gone = lines(diff, false), made = lines(diff, true);
                    if (!gone.isBlank()) sb.append("\n[").append(d.left()).append(" 에만 있는 글]\n").append(cut(gone)).append('\n');
                    if (!made.isBlank()) sb.append("\n[").append(d.right()).append(" 에만 있는 글]\n").append(cut(made));
                }
            }
        }
        return sb.toString();
    }

    /** 제목 줄을 뗀 글 — 앞에 장이 하나 생기기만 해도 제목의 번호가 모두 달라져, 그대로 두면 답변이 번호를 바뀐 내용으로 말한다. 제목은 이미 위에 적었다. */
    private static String withoutHeading(String text) {
        return text.startsWith("#") ? text.substring(text.indexOf('\n') < 0 ? text.length() : text.indexOf('\n') + 1) : text;
    }

    private static String lines(ChunkDiff.Result diff, boolean added) {
        return diff.lines().stream().filter(l -> added ? l.added() : l.removed()).map(ChunkDiff.Line::text).filter(t -> !t.isBlank()).collect(Collectors.joining("\n"));
    }

    private static String cut(String text) {
        return text.length() <= MAX_SECTION_CHARS ? text : text.substring(0, MAX_SECTION_CHARS) + " …";
    }
}
