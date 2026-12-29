-- 문서 이름 (DOCUMENT_VERSION_DESIGN §5)
--
-- 검색용 글(임베딩과 키워드 색인)의 첫 줄에는 문서 이름이 들어 있다. 이름은 바로 바뀌지만 검색용 글은 뒤에서 다시 임베딩하므로, 지금 색인이 어느 이름으로
-- 만들어졌는지를 적어 둔다. NULL = 원본 파일명. display_name 과 다르면 화면이 "검색용 글이 옛 이름입니다"라고 말하고 다시 만들게 한다.
-- 지금까지의 색인은 모두 원본 파일명으로 만들어졌다.
ALTER TABLE doc_registry ADD COLUMN search_name TEXT;
