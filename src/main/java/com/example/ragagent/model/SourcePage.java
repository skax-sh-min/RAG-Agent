package com.example.ragagent.model;

import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 청크가 온 쪽(슬라이드) 번호 — 원본에 쪽이 정해져 있는 형식(pptx · pdf)만 갖는다. 답변 프롬프트 · 출처 · 관리 화면 · 작업 리포트 · MCP 결과가 모두
 * 이것을 쓴다.
 *
 * <p><b>{@link MetaKey#PAGE_OR_SLIDE} 를 바로 읽어 보이지 말 것.</b> docx · md · txt 는 변환 MD 로 색인해 쪽이 없는데 메타데이터에는 값이 있다(절을
 * 나누는 곳의 처음 값 1, 없으면 청크 순번). 그대로 쓰면 모든 청크가 "p.1" 이 되고, 모델은 그것을 답변에 옮겨 적는다.
 */
public final class SourcePage {

    private SourcePage() {}

    /** @return 저장된 모양 그대로(숫자 또는 글자), 쪽이 없거나 모르면 {@code null} */
    public static Object raw(Map<String, ?> metadata) {
        if ("curated_qa".equals(metadata.get(MetaKey.DOC_TYPE)) || flowing(metadata.get(MetaKey.FILENAME))) return null;
        Object page = metadata.get(MetaKey.PAGE_OR_SLIDE);
        String text = page == null ? "" : page.toString().strip();
        return text.isEmpty() || text.equals("?") || text.equals("-") || text.equalsIgnoreCase("null") ? null : page;
    }

    /** @return 보일 글자, 쪽이 없거나 모르면 {@code null} */
    public static String of(Map<String, ?> metadata) {
        Object page = raw(metadata);
        return page == null ? null : page.toString().strip();
    }

    /** 쪽 없이 글이 이어지는 형식인가 — 자리는 소제목으로 말한다. 관리자가 정한 이름이 아니라 원본 파일명으로 가린다. */
    public static boolean flowing(Object filename) {
        String f = filename == null ? "" : filename.toString().toLowerCase(Locale.ROOT);
        return Stream.of(".docx", ".md", ".txt").anyMatch(f::endsWith);
    }
}
