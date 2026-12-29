-- 문서 이력 — 찍기 (DOCUMENT_VERSION_DESIGN §8)
--
-- doc_snapshot 한 줄이 문서 하나를 어느 때 굳힌 모습이다. 검색은 이 표들을 읽지 않는다.
--   doc_id     지금 이 이력을 가진 문서. 새 판으로 바뀌어 문서 id 가 달라지면 새 id 로 따라간다
--   origin_id  찍을 때의 문서 id — 파일 이름이 들어 있어 되돌릴 때 이 id 로 돌아간다
--   kind       manual(사람이 찍음, 지울 때까지 남는다) · auto(바꾸기 직전, 문서마다 최근 것만)
--   reason     auto 의 까닭 — replace · reindex · restore
--   state      변환 MD 와 청크를 합친 지문. 같으면 같은 모습이다
--   md_*       doc_snapshot_text 의 hash
CREATE TABLE doc_snapshot (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    doc_id        TEXT NOT NULL,
    origin_id     TEXT NOT NULL,
    kind          TEXT NOT NULL,
    reason        TEXT,
    label         TEXT,
    note          TEXT,
    created_by    TEXT,
    created_at    TEXT NOT NULL DEFAULT (datetime('now')),
    sha256        TEXT NOT NULL,
    edition       TEXT,
    chunk_overlap INTEGER,
    search_name   TEXT,
    chunks        INTEGER NOT NULL,
    state         TEXT NOT NULL,
    md_raw        TEXT,
    md_current    TEXT,
    md_imported   TEXT
);
CREATE INDEX idx_doc_snapshot_doc ON doc_snapshot(doc_id, id);
CREATE INDEX idx_doc_snapshot_sha ON doc_snapshot(sha256);

CREATE TABLE doc_snapshot_chunk (
    snapshot_id INTEGER NOT NULL,
    seq         INTEGER NOT NULL,
    chunk_id    TEXT NOT NULL,
    body        TEXT NOT NULL,
    metadata    TEXT NOT NULL,
    PRIMARY KEY (snapshot_id, seq)
) WITHOUT ROWID;
CREATE INDEX idx_doc_snapshot_chunk_body ON doc_snapshot_chunk(body);

-- 청크의 글 · 맥락 · 키워드 · 벡터 — 내용이 같으면 여러 번 찍어도 한 벌이다
CREATE TABLE doc_snapshot_body (
    hash     TEXT PRIMARY KEY,
    content  TEXT NOT NULL,
    context  TEXT,
    keywords TEXT,
    model    TEXT,
    vector   BLOB
);

-- 변환 MD(gzip)
CREATE TABLE doc_snapshot_text (
    hash TEXT PRIMARY KEY,
    gz   BLOB NOT NULL
);
