package com.example.ragagent.ingestion;

/** 글 하나가 임베딩 모델이 한 번에 받는 길이를 넘는다 — 서버가 아픈 것이 아니라, 나누거나 줄이기 전에는 몇 번을 다시 해도 같다. */
public class InputTooLongException extends IllegalArgumentException {
    public InputTooLongException(Throwable cause) {
        super("임베딩 모델이 받는 길이를 넘는 글이 있습니다", cause);
    }
}
