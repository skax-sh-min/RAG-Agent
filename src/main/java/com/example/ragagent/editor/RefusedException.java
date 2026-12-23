package com.example.ragagent.editor;

/** 쓸 수 없는 수정 — 아무것도 저장하지 않았다. 화면에는 422 와 까닭으로 나간다. */
public class RefusedException extends IllegalArgumentException implements Reason.Explained {

    private final Reason reason;

    public RefusedException(String key, Object... args) {
        super(Reason.of(key, args).korean());
        this.reason = Reason.of(key, args);
    }

    @Override
    public Reason reason() {
        return reason;
    }
}
