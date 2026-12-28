package com.example.ragagent.exception;

import com.example.ragagent.readiness.Requirement;

/**
 * "설정 안 됨" 예외들이 함께 지는 표지 — 장애(소진·연결 실패)와 갈라 사용자에게 다른 문장을 보이기 위해서다
 * (FIRST_RUN_SETUP_DESIGN §6.4). 오류 코드는 둘 다 {@code RAG-CFG-001}.
 */
public interface FeatureNotConfigured {

    String ERROR_CODE = "RAG-CFG-001";

    Requirement requirement();
}
