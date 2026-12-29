package com.example.ragagent.model;

import java.util.Map;

/**
 * 청크 메타데이터에서 읽는 문서의 이름 — 관리자가 정한 이름({@link MetaKey#DOC_NAME}), 없으면 원본 파일명. 답변 프롬프트 · 검색용 글의 첫 줄 · 작업
 * 리포트 · MCP 결과가 모두 이것을 쓴다(DOCUMENT_VERSION_DESIGN §5.2). 형식을 가르는 자리(확장자)와 파일을 찾는 자리는 원본 파일명을 직접 읽을 것.
 */
public final class DocName {

    private DocName() {}

    /** @param fallback 이름도 파일명도 없을 때 */
    public static String of(Map<String, ?> metadata, String fallback) {
        String name = text(metadata.get(MetaKey.DOC_NAME));
        if (!name.isBlank()) return name;
        String file = text(metadata.get(MetaKey.FILENAME));
        return file.isBlank() ? fallback : file;
    }

    private static String text(Object o) {
        return o == null ? "" : o.toString();
    }
}
