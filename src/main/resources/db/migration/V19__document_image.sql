-- V19__document_image.sql
-- Document images stored in the database instead of {DATA_DIR}/images/ (app.image-storage=db, /settings "인덱싱").
-- document_image:
--   image_dir  - the same directory key a local image lives under: a document's imageId (first 16 hex chars of the
--                document's SHA-256). A marker "[이미지: images/db/{image_dir}/{file_name}]" points here, while
--                "[이미지: images/{image_dir}/{file_name}]" points at {DATA_DIR}/images/{image_dir}/{file_name}. Keeping
--                the key identical in both stores is what lets one document mix the two and lets a later
--                "move this document's images" feature be a byte copy plus a marker prefix rewrite.
--   file_name  - the extracted file name (p3_2.png, slide4_1.png ...), unchanged from the local layout.
--   content    - the image bytes.
--   byte_size  - length(content), kept so the storage quota and the admin screens can sum sizes without reading BLOBs.
--   created_at - UTC, DbTimestamp shape.
-- Content-identical documents share one image_dir by design (same as the local directory), so rows are inserted
-- "if absent" and only deleted when the last document with that SHA-256 goes away.

CREATE TABLE document_image (
    image_dir  TEXT    NOT NULL,
    file_name  TEXT    NOT NULL,
    content    BLOB    NOT NULL,
    byte_size  INTEGER NOT NULL,
    created_at TEXT    NOT NULL DEFAULT (datetime('now')),
    PRIMARY KEY (image_dir, file_name)
);
