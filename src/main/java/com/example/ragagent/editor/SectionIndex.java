package com.example.ragagent.editor;

import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.DocumentLoaderService;
import org.springframework.ai.document.Document;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MD 의 줄마다 그 줄이 속한 절의 정보(제목 · 장 번호 · 쪽) — 인덱싱이 쓰는 {@link DocumentLoaderService} 로 절을 나눈 뒤 줄에 되짚는다. 장 번호 규칙을 따로
 * 만들지 않으므로 재인덱싱과 어긋나지 않는다.
 */
final class SectionIndex {

    /** 청크에 붙는 절 정보 중 문서를 고치면 달라질 수 있는 것. */
    static final List<String> KEYS = List.of(MetaKey.HEADING, MetaKey.CHAPTER_NO, MetaKey.PAGE_OR_SLIDE, MetaKey.HEADING_PAGE);

    private final List<Document> sections;
    private final int[] of;

    private SectionIndex(List<Document> sections, int[] of) {
        this.sections = sections;
        this.of = of;
    }

    static SectionIndex of(DocumentLoaderService loader, List<String> md, boolean pageStructured) {
        List<Document> sections = loader.loadFromMarkdown(String.join("\n", md), pageStructured);
        int[] of = new int[md.size()];
        Arrays.fill(of, -1);
        int line = 0;
        for (int s = 0; s < sections.size(); s++) {
            for (String t : MdLines.split(sections.get(s).getText())) {
                if (t.isBlank()) continue;
                int k = line;
                while (k < md.size() && !md.get(k).strip().equals(t.strip())) k++;
                if (k == md.size()) continue;       // 절에는 있는데 MD 에 없는 줄은 없지만, 있어도 뒤 줄을 놓치지 않는다
                of[k] = s;
                line = k + 1;
            }
        }
        return new SectionIndex(sections, of);
    }

    /**
     * 줄 구간 [{@code start}, {@code end}) 을 가진 청크의 절 정보 — 첫 줄의 절을 따르고, 장 번호가 아직 없으면({@code "0"}) 구간 안에서 처음 나오는
     * 번호를 쓴다({@code ChunkSplitter} 의 합치기와 같은 규칙).
     */
    Map<String, Object> meta(int start, int end) {
        Map<String, Object> out = new HashMap<>();
        int first = -1;
        for (int i = Math.max(0, start); i < Math.min(end, of.length); i++) {
            if (of[i] < 0) continue;
            Map<String, Object> m = sections.get(of[i]).getMetadata();
            if (first < 0) {
                first = of[i];
                for (String k : KEYS) if (m.get(k) != null) out.put(k, m.get(k));
            }
            Object chapter = m.get(MetaKey.CHAPTER_NO);
            if ("0".equals(out.get(MetaKey.CHAPTER_NO)) && chapter != null && !"0".equals(chapter)) out.put(MetaKey.CHAPTER_NO, chapter);
            if (!"0".equals(out.get(MetaKey.CHAPTER_NO))) break;
        }
        return out;
    }
}
