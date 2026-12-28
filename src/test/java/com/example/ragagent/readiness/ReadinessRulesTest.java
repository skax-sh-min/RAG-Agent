package com.example.ragagent.readiness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §6.3 의 판정 순서를 경우마다. */
class ReadinessRulesTest {

    private static Map<Requirement, RequirementState> allOk() {
        Map<Requirement, RequirementState> m = new EnumMap<>(Requirement.class);
        for (Requirement r : Requirement.values()) m.put(r, RequirementState.ok(r));
        return m;
    }

    @Test
    @DisplayName("모두 됨 — 사용 가능")
    void available() {
        assertThat(ReadinessRules.evaluate(Feature.RAG, allOk()).status()).isEqualTo(ReadinessStatus.AVAILABLE);
    }

    @Test
    @DisplayName("설정 없음이 연결 안 됨보다 먼저 — 첫째가 상태를 정하고 나머지는 덧붙는다")
    void configurationBeforeReachability() {
        var m = allOk();
        m.put(Requirement.LLM, RequirementState.unreachable(Requirement.LLM, "down"));
        m.put(Requirement.EMBEDDING, RequirementState.missing(Requirement.EMBEDDING, "no url"));
        FeatureReadiness r = ReadinessRules.evaluate(Feature.RAG, m);
        assertThat(r.status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(r.blocking()).extracting(RequirementState::requirement)
                .containsExactly(Requirement.EMBEDDING, Requirement.LLM);
    }

    @Test
    @DisplayName("문서 없음 — 설정 필요")
    void noDocuments() {
        var m = allOk();
        m.put(Requirement.DOCUMENTS, RequirementState.missing(Requirement.DOCUMENTS, "none"));
        assertThat(ReadinessRules.evaluate(Feature.RAG, m).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(ReadinessRules.evaluate(Feature.CHAT, m).status()).isEqualTo(ReadinessStatus.AVAILABLE);
    }

    @Test
    @DisplayName("닿지 않음 — 연결 안 됨(쓸 수는 있다: 막지 않는다)")
    void unreachable() {
        var m = allOk();
        m.put(Requirement.LLM, RequirementState.unreachable(Requirement.LLM, "down"));
        FeatureReadiness r = ReadinessRules.evaluate(Feature.CHAT, m);
        assertThat(r.status()).isEqualTo(ReadinessStatus.UNREACHABLE);
        assertThat(r.usable()).isTrue();
    }

    @Test
    @DisplayName("○ 요건만 빠짐 — 일부 제한")
    void limited() {
        var m = allOk();
        m.put(Requirement.LLM, RequirementState.missing(Requirement.LLM, "none"));
        FeatureReadiness r = ReadinessRules.evaluate(Feature.UPLOAD, m);
        assertThat(r.status()).isEqualTo(ReadinessStatus.LIMITED);
        assertThat(r.missingOptional()).containsExactly(Requirement.LLM);
    }

    @Test
    @DisplayName("빠진 필수가 모두 재시작하면 채워진다 — 재시작 후 반영, 하나라도 아니면 설정 필요")
    void restartPending() {
        var m = allOk();
        m.put(Requirement.EMBEDDING, new RequirementState(Requirement.EMBEDDING, false, null, true, null));
        assertThat(ReadinessRules.evaluate(Feature.UPLOAD, m).status()).isEqualTo(ReadinessStatus.RESTART_PENDING);
        m.put(Requirement.VECTOR_STORE, RequirementState.missing(Requirement.VECTOR_STORE, null));
        assertThat(ReadinessRules.evaluate(Feature.UPLOAD, m).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
    }
}
