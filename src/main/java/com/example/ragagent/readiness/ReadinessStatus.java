package com.example.ragagent.readiness;

/**
 * 기능 하나의 준비 상태 — FIRST_RUN_SETUP_DESIGN §6.3. 선언 순서가 "할 일의 순서"는 아니다; 판정 순서는 {@link ReadinessRules}.
 */
public enum ReadinessStatus {
    /** 필수 요건이 다 되고 닿는다. */
    AVAILABLE,
    /** 필수는 됐지만 있으면 좋은(○) 요건이 빠졌다. */
    LIMITED,
    /** 필수 요건의 설정이 없다(문서 없음 포함) — 이때만 기능 자리를 끈다(§6.4). */
    NOT_CONFIGURED,
    /** 설정은 됐는데 닿지 않거나 모델이 없다 — 막지 않고 알린다. */
    UNREACHABLE,
    /** 필요한 값은 저장됐고 재시작하면 반영된다. */
    RESTART_PENDING;

    /** 사용자가 그 기능을 쓸 수 있는가 — 연결 안 됨도 시도는 된다(지나가는 장애일 수 있다). */
    public boolean usable() {
        return this == AVAILABLE || this == LIMITED || this == UNREACHABLE;
    }
}
