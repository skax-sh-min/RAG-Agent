package com.example.ragagent.config;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** 이 데이터 폴더로는 뜨지 않는다 — 다른 앱이 쓰고 있거나({@link DataDirLock}) 데이터를 옮긴 뒤다({@link HomeMover}). */
public class DataDirException extends IllegalStateException {

    private final String action;

    /** @param action 사용자가 할 일 한 문장 */
    public DataDirException(String message, String action) {
        super(message);
        this.action = action;
    }

    /** 긴 스택 대신 무엇을 하면 되는지만 — {@code META-INF/spring.factories} 에 등록한다. */
    public static class Analyzer extends AbstractFailureAnalyzer<DataDirException> {
        @Override
        protected FailureAnalysis analyze(Throwable rootFailure, DataDirException cause) {
            return new FailureAnalysis(cause.getMessage(), cause.action, cause);
        }
    }
}
