package com.example.ragagent.config;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

import java.nio.file.Path;

/** 다른 앱이 이 데이터 폴더를 쓰고 있다 — {@link DataDirLock}. 기동을 멈춘다. */
public class DataDirInUseException extends IllegalStateException {

    public DataDirInUseException(Path dataDir, String pid) {
        super("데이터 폴더를 다른 RAG Agent 가 쓰고 있습니다: " + dataDir + (pid == null || pid.isEmpty() ? "" : " (프로세스 " + pid + ")"));
    }

    /** 긴 스택 대신 무엇을 하면 되는지만 — {@code META-INF/spring.factories} 에 등록한다. */
    public static class Analyzer extends AbstractFailureAnalyzer<DataDirInUseException> {
        @Override
        protected FailureAnalysis analyze(Throwable rootFailure, DataDirInUseException cause) {
            return new FailureAnalysis(cause.getMessage(),
                    "먼저 띄운 앱을 끄거나, 따로 쓰려면 환경변수 DATA_DIR 로 다른 폴더를 정하세요.", cause);
        }
    }
}
