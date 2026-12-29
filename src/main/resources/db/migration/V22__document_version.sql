-- 문서 버전 (DOCUMENT_VERSION_DESIGN §9, 1단계).
--
-- 버전 이름은 doc_registry.version 에 적힌 글자일 뿐이고 목록이 없었다. 이름과 "기본 버전" 표시를 여기 둔다.
-- 기본 버전은 하나뿐이고 처음 이름은 latest 다 — 버전을 쓰지 않는 배포는 아무것도 달라지지 않는다.
CREATE TABLE doc_version (
    name       TEXT PRIMARY KEY,
    is_default INTEGER NOT NULL DEFAULT 0,
    note       TEXT,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE UNIQUE INDEX idx_doc_version_default ON doc_version(is_default) WHERE is_default = 1;

INSERT INTO doc_version(name, is_default) VALUES ('latest', 1);
INSERT OR IGNORE INTO doc_version(name) SELECT DISTINCT version FROM doc_registry
    WHERE version IS NOT NULL AND TRIM(version) <> '' AND LOWER(TRIM(version)) <> 'curated';

-- 문서의 판(v1.7) — 버전(9.0)과 다른 값이다. 목록 표시용.
ALTER TABLE doc_registry ADD COLUMN edition TEXT;

-- 이 턴의 답변을 어느 버전의 문서로 만들었는가. 이력·요약·답변 재사용이 같은 버전의 턴만 본다.
ALTER TABLE conversation_turns ADD COLUMN doc_version TEXT NOT NULL DEFAULT 'latest';

-- 영향도 분석·수정안 작업이 본 버전.
ALTER TABLE change_job ADD COLUMN doc_version TEXT NOT NULL DEFAULT 'latest';

-- 큐레이션 Q&A 의 적용 버전 — 한 줄에 이름 하나(버전 이름에는 쉼표가 들어갈 수 있다), NULL = 모든 버전.
ALTER TABLE curated_qa         ADD COLUMN doc_versions TEXT;
ALTER TABLE curated_submission ADD COLUMN doc_versions TEXT;

UPDATE conversation_turns SET doc_version = COALESCE(
    (SELECT NULLIF(TRIM(m.version), '') FROM thread_meta m WHERE m.thread_id = conversation_turns.thread_id), 'latest');

UPDATE curated_qa SET doc_versions = source_doc_version
    WHERE source_doc_version IS NOT NULL AND TRIM(source_doc_version) <> '';
