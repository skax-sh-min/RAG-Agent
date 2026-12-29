package com.example.ragagent.exception;

/** 이 문서에 다른 쓰기 작업(색인 · 재인덱싱 · 편집 저장 · 수정안 적용 · 이름 반영)이 진행 중이다 — 아무것도 바꾸지 않았다. 끝난 뒤 다시 하면 된다. */
public final class DocumentBusyException extends RagException {

    public DocumentBusyException(String message) {
        super("RAG-DOC-002", message);
    }

    @Override
    public int httpStatus() {
        return 409;
    }
}
