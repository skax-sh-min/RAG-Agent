package com.example.ragagent.model;

/** Vector Store / Document 메타데이터 키. 모든 메타 접근은 이 상수를 사용. */
public final class MetaKey {
    // 현재 사용
    public static final String DOC_ID        = "doc_id";
    public static final String FILENAME      = "filename";
    public static final String DOC_NAME      = "doc_name";          // 관리자가 정한 문서 이름의 사본(출처는 doc_registry.display_name, 쓰는 길은 DocumentRenameService 와 색인). 없으면 원본 파일명이 이름이다 — 읽기는 DocName.of()
    public static final String VERSION       = "version";
    public static final String PAGE_OR_SLIDE = "page_or_slide";
    public static final String IMAGE_PATHS   = "image_paths";
    public static final String SOURCE_TYPE   = "source_type";
    public static final String DOC_TYPE      = "doc_type";
    public static final String SHA256        = "sha256";
    public static final String COLLECTED_AT  = "collected_at";
    public static final String CHUNK_INDEX     = "chunk_index";       // 안정적 청크 식별자 (0-based)
    public static final String EXCERPT_KEYWORDS = "excerpt_keywords"; // 청크 키워드 (하이브리드 검색)
    public static final String TAGS            = "tags";              // 문서 태그 (검색 스코프, 쉼표 결합 문자열)
    public static final String HEADING_PAGE    = "heading_page";      // DOCX 헤딩 시작 페이지(명시적 page break 기준)
    public static final String HEADING         = "heading";           // 청크가 속한 섹션 제목 (DocumentLoaderService)
    public static final String CHAPTER_NO      = "chapter_no";        // 계층적 챕터 번호("1","1.1","1.5.3", H2~H6 기준). 헤딩 이전 구간·PPTX는 "0"
    public static final String CHUNK_CONTEXT   = "chunk_context";     // 임베딩/FTS용 맥락 헤더 (EXCERPT_KEYWORDS와 동일하게 영속 저장 — 관리자 청크 편집에서 확인/수정 가능, §10.1)
    public static final String CURATED_ORIGIN  = "curated_origin"; // 큐레이션 벡터의 출처: like(좋아요 출신 제안) | manual(직접 작성 제안) — 감사·통계용이며 검색 분기에는 쓰지 않는다(§10.11: 큐레이션은 축 하나)
    public static final String EDITED_AT       = "edited_at";         // 관리자가 /admin에서 이 청크의 변환 MD 에 담기지 않는 것(요약·키워드, 청크에만 저장한 본문)을 손으로 고친 시각(ISO-8601). 문서 전체 재인덱싱은 MD 파일에서 청크를 다시 만들므로 이 편집이 사라진다 — 재인덱싱 사전 확인에서 "편집된 청크 N개" 경고의 근거이자, 재인덱싱 후 자연히 없어지는 값
    public static final String SEARCH_TEXT     = "search_text";       // SearchTextBuilder 결과 캐시 (transient — 영속 전 제거, §10.8.5)

    // 미래 확장 — 멀티유저/권한
    public static final String OWNER_ID  = "owner_id";   // 'anonymous' 기본
    public static final String TENANT_ID = "tenant_id";  // B2B 분리
    public static final String VISIBILITY = "visibility"; // private | shared | public

    private MetaKey() {}
}
