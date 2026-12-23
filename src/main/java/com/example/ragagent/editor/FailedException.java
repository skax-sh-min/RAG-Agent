package com.example.ragagent.editor;

/** 시작한 저장을 끝내지 못했다 — 무엇이 바뀌었고 무엇을 하면 되는지는 까닭이 말한다. */
public class FailedException extends IllegalStateException implements Reason.Explained {

    private final Reason reason;

    public FailedException(String key, Object... args) {
        super(Reason.of(key, args).korean());
        this.reason = Reason.of(key, args);
    }

    @Override
    public Reason reason() {
        return reason;
    }
}
