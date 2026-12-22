-- V20__document_edit.sql
-- Document editor (docs/DOCUMENT_EDITOR_DESIGN.md section 6): one row per save, kept so that the last save can be undone.
-- document_edit:
--   status          - saving (nothing written yet) -> stored (chunks committed, converted Markdown not yet moved into place)
--                     -> applied -> undoing (previous chunks restored, Markdown not yet moved back) -> undone, or failed. The step from saving to stored commits together with the chunks on the
--                     sqlite-vec backend, so on startup a leftover "saving" row means nothing changed and a leftover "stored"
--                     row means only the Markdown file still has to be moved.
--   md_file         - file name of the converted Markdown under {DATA_DIR}/converted
--   md_hash_before / md_hash_after - SHA-256 of that file before and after the save
--   token_after     - hash of the Markdown plus every chunk right after the save; undo is allowed only while it still matches
--   backup_name     - DB backup that precedes this save (one backup per day is shared by all saves of that day)
--   summary_json    - how many chunks were edited / added / removed / followed
--   before_json     - previous text and metadata of every chunk the save touched, plus the ids it added
--   md_before_json  - replaced Markdown line ranges with their previous lines
-- Only the most recent rows per document are kept; rows go away with the document (DocRegistry.remove).

CREATE TABLE document_edit (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    doc_id         TEXT NOT NULL,
    editor         TEXT NOT NULL,
    created_at     TEXT NOT NULL DEFAULT (datetime('now')),
    status         TEXT NOT NULL,
    md_file        TEXT NOT NULL,
    md_hash_before TEXT NOT NULL,
    md_hash_after  TEXT NOT NULL,
    token_after    TEXT,
    backup_name    TEXT,
    summary_json   TEXT,
    before_json    TEXT,
    md_before_json TEXT
);
CREATE INDEX idx_document_edit_doc ON document_edit(doc_id, id);
