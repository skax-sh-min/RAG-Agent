package com.example.ragagent.readiness;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 판정 규칙 — FIRST_RUN_SETUP_DESIGN §6.3. 순수 함수라 경우마다 테스트한다.
 *
 * <ol>
 *   <li>설정이 없는 필수 요건 → 모두 저장된 변경으로 채워지면 <b>재시작 후 반영</b>, 아니면 <b>설정 필요</b></li>
 *   <li>닿지 않는 필수 요건 → <b>연결 안 됨</b></li>
 *   <li>빠진 ○ 요건 → <b>일부 제한</b></li>
 *   <li>아니면 <b>사용 가능</b></li>
 * </ol>
 * 설정을 연결보다 먼저 보는 이유: 주소가 없는데 "닿지 않음"을 말하면 엉뚱한 곳을 보게 된다.
 */
public final class ReadinessRules {

    private ReadinessRules() {}

    public static FeatureReadiness evaluate(Feature feature, Map<Requirement, RequirementState> states) {
        List<RequirementState> unconfigured = new ArrayList<>();
        List<RequirementState> unreachable = new ArrayList<>();
        for (Requirement r : feature.required()) {
            RequirementState s = states.getOrDefault(r, RequirementState.missing(r, null));
            if (!s.configured()) unconfigured.add(s);
            else if (Boolean.FALSE.equals(s.reachable())) unreachable.add(s);
        }
        List<Requirement> missingOptional = feature.optional().stream()
                .filter(r -> !states.getOrDefault(r, RequirementState.missing(r, null)).usable())
                .toList();
        if (!unconfigured.isEmpty()) {
            boolean allPending = unconfigured.stream().allMatch(RequirementState::restartPending);
            List<RequirementState> blocking = new ArrayList<>(unconfigured);
            blocking.addAll(unreachable);
            return new FeatureReadiness(feature, allPending ? ReadinessStatus.RESTART_PENDING : ReadinessStatus.NOT_CONFIGURED,
                    List.copyOf(blocking), missingOptional);
        }
        if (!unreachable.isEmpty()) {
            return new FeatureReadiness(feature, ReadinessStatus.UNREACHABLE, List.copyOf(unreachable), missingOptional);
        }
        if (!missingOptional.isEmpty()) {
            return new FeatureReadiness(feature, ReadinessStatus.LIMITED, List.of(), missingOptional);
        }
        return new FeatureReadiness(feature, ReadinessStatus.AVAILABLE, List.of(), List.of());
    }
}
