package com.example.ragagent.ingestion;

/**
 * 색인이 문서를 바꾸기 전에 지금 모습을 남기는 자리(DOCUMENT_VERSION_DESIGN §8) — 구현은 {@code service/DocumentSnapshotService}. 부르는 쪽이 이미 그
 * 문서의 잠금을 쥐고 있다.
 */
public interface DocumentHistory {

    enum Reason { REPLACE, REINDEX, RESTORE }

    /**
     * 바꾸기 직전에 찍는다. 마지막으로 찍은 것과 같은 모습이면 다시 찍지 않는다. 저장하지 못하면 예외이고 부르는 쪽은 아무것도 바꾸지 않는다 — 다만 청크를 읽을 수
     * 없는 문서는 찍지 않고 지나간다.
     */
    void beforeChange(String docId, Reason reason);

    /** 이 원본 파일의 그림을 이력이 아직 쓰는가 — 쓰면 문서가 바뀌거나 없어져도 그림을 지우지 않는다. */
    boolean keepsImagesOf(String sha256);

    /** 문서를 지웠다 — 이력도 함께 지운다. */
    void forget(String docId);
}
