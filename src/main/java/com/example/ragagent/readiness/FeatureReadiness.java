package com.example.ragagent.readiness;

import java.util.List;

/**
 * 기능 하나의 판정 결과.
 *
 * @param blocking 상태를 정한 요건부터 — 첫째가 상태를 정하고 나머지는 같은 줄에 덧붙인다(§6.3)
 * @param missingOptional 빠진 ○ 요건 — 일부 제한의 이유
 */
public record FeatureReadiness(Feature feature, ReadinessStatus status, List<RequirementState> blocking,
                               List<Requirement> missingOptional) {

    public boolean usable() {
        return status.usable();
    }
}
