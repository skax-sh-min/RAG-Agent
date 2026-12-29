package com.example.ragagent.exception;

/**
 * 문서를 다른 버전으로 옮기는 중이라 지금은 할 수 없다(DOCUMENT_VERSION_DESIGN §4.3) — 업로드 · 동기화 · 삭제 · 새 질문. 몇 초면 끝나므로 다시 하면 된다.
 */
public final class DocumentsMovingException extends RagException {

    public DocumentsMovingException(String message) {
        super("RAG-DOC-001", message);
    }

    @Override
    public int httpStatus() {
        return 503;
    }

    @Override
    public int retryAfterSeconds() {
        return 10;
    }
}
