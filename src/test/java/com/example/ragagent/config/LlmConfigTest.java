package com.example.ragagent.config;

import com.example.ragagent.llm.BackgroundLlmConcurrencyTracker;
import com.example.ragagent.llm.CircuitBreaker;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.llm.ProviderToggle;
import com.example.ragagent.llm.ProviderThinkingDialects;
import com.example.ragagent.llm.ThinkingObservations;
import com.example.ragagent.llm.TokenEstimateCalibration;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.TaskType;
import com.example.ragagent.repository.LlmUsageRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 키리스 LOCAL 프로바이더(G1) + 폐쇄망 라우팅(G5) 단위 테스트.
 *
 * <p>G1: {@code LlmConfig.llmRouter()}는 api-key가 빈 클라우드 프로바이더를 드롭하되,
 * LOCAL role 프로바이더는 유지하고 플레이스홀더로 대체해 라우팅 가능 상태를 보장한다
 * ({@code LlmRouter.findFirst}는 {@code LlmProvider.hasValidApiKey()}로 필터링).
 * G5: 모든 외부 키가 비어 있으면 어떤 라우팅 모드에서도 외부 프로바이더가 선택되지 않는다
 * (라우팅 계층의 "외부 호출 없음" 보장).
 */
class LlmConfigTest {

    /** 기동 검증(G3)을 끈 설정 — 이 테스트는 가짜 주소·HTTP 서버로 라우터를 만든다(검증 자체는 LlmConfigVerificationTest). */
    private static LlmConfig unverified() {
        LlmConfig c = new LlmConfig();
        c.skipStartupVerificationForTests();
        return c;
    }


    private static final LlmUsageRepository USAGE = mock(LlmUsageRepository.class);

    private AppProperties propsWith(AppProperties.ProviderConfig... providers) {
        return propsWith("COST_FIRST", providers);
    }

    private AppProperties propsWith(String routingMode, AppProperties.ProviderConfig... providers) {
        // 검증은 unverified() 가 끈다 — 이 테스트는 가짜 주소를 써서 실제로 묻지 않아야 한다(검증 동작은 LlmConfigVerificationTest).
        var llm = new AppProperties.LlmConfig(List.of(providers), 2, 10, 180, routingMode, 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1);
        return new AppProperties(
            "./data", 2, 800, 100, 100, 7, 0.0, true, 0, false, true, false, 3,
                null, llm, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private AppProperties.ProviderConfig provider(String name, String role, String type, String apiKey) {
        return new AppProperties.ProviderConfig(
                name, "http://localhost:1234/v1", apiKey, "test-model", type, role, 0, true, null, null, null);
    }

    @Test
    @DisplayName("G1: api-key 없는 LOCAL 프로바이더도 등록되고 라우팅된다")
    void localProviderRegisteredWithoutApiKey() {
        AppProperties props = propsWith(provider("local", "LOCAL", "BOTH", ""));

        LlmRouter router = unverified().llmRouter(props, USAGE, new CircuitBreaker(2), new ProviderToggle(), new BackgroundLlmConcurrencyTracker(), new ProviderContextWindows(), new TokenEstimateCalibration(),
                new ProviderThinkingDialects(), new ThinkingObservations());

        assertThat(router.hasLocalProvider()).isTrue();
        assertThat(router.findProviderName(TaskType.TEXT, RoutingMode.COST_FIRST)).isEqualTo("local");
    }

    @Test
    @DisplayName("G1: api-key 없는 NORMAL(클라우드) 프로바이더는 여전히 드롭된다")
    void cloudProviderStillDroppedWithoutApiKey() {
        AppProperties props = propsWith(provider("gemini", "NORMAL", "TEXT", ""));

        LlmRouter router = unverified().llmRouter(props, USAGE, new CircuitBreaker(2), new ProviderToggle(), new BackgroundLlmConcurrencyTracker(), new ProviderContextWindows(), new TokenEstimateCalibration(),
                new ProviderThinkingDialects(), new ThinkingObservations());

        assertThat(router.hasLocalProvider()).isFalse();
        assertThat(router.findProviderName(TaskType.TEXT, RoutingMode.COST_FIRST)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("G1: 비공백 api-key는 그대로 유지된다 (회귀 방지)")
    void explicitApiKeyPreserved() {
        AppProperties props = propsWith(provider("local", "LOCAL", "BOTH", "real-key"));

        LlmRouter router = unverified().llmRouter(props, USAGE, new CircuitBreaker(2), new ProviderToggle(), new BackgroundLlmConcurrencyTracker(), new ProviderContextWindows(), new TokenEstimateCalibration(),
                new ProviderThinkingDialects(), new ThinkingObservations());

        assertThat(router.findProviderName(TaskType.TEXT, RoutingMode.COST_FIRST)).isEqualTo("local");
    }

    @Test
    @DisplayName("G5: 폐쇄망 — 외부 키 전부 비우면 어떤 라우팅 모드에서도 외부 provider가 선택되지 않는다")
    void airGappedNeverRoutesToExternal() {
        AppProperties props = propsWith("LOCAL_ONLY",
                provider("local",  "LOCAL",   "BOTH", ""),   // 키리스 로컬 (G1) → 등록됨
                provider("gemini", "NORMAL",  "TEXT", ""),   // 빈 클라우드 키 → 드롭
                provider("openai", "PREMIUM", "TEXT", ""));  // 빈 클라우드 키 → 드롭

        LlmRouter router = unverified().llmRouter(props, USAGE, new CircuitBreaker(2), new ProviderToggle(), new BackgroundLlmConcurrencyTracker(), new ProviderContextWindows(), new TokenEstimateCalibration(),
                new ProviderThinkingDialects(), new ThinkingObservations());

        assertThat(router.hasLocalProvider()).isTrue();
        // 외부 provider는 애초에 등록되지 않으므로 어떤 라우팅 모드에서도 선택될 수 없다.
        for (RoutingMode mode : RoutingMode.values()) {
            assertThat(router.findProviderName(TaskType.TEXT, mode))
                    .as("routing mode %s must never select an external provider", mode)
                    .isIn("local", "unknown");
        }
        assertThat(router.findProviderName(TaskType.TEXT, RoutingMode.LOCAL_ONLY)).isEqualTo("local");
    }

    private static LlmRouter build(AppProperties props, CircuitBreaker breaker) {
        return unverified().llmRouter(props, USAGE, breaker, new ProviderToggle(), new BackgroundLlmConcurrencyTracker(), new ProviderContextWindows(), new TokenEstimateCalibration(),
                new ProviderThinkingDialects(), new ThinkingObservations());
    }

    @Test
    @DisplayName("LOCAL_ONLY 배포 — 클라우드 키가 있어도 외부 프로바이더를 만들지 않고, 로컬이 막혀도 밖으로 나가지 않는다")
    void localOnlyDeploymentNeverRegistersExternalProviders() {
        for (String configured : List.of("LOCAL_ONLY", "local-only", " local_only ")) {
            CircuitBreaker breaker = new CircuitBreaker(2);
            LlmRouter router = build(propsWith(configured,
                    provider("local", "LOCAL", "BOTH", ""),
                    provider("gemini", "NORMAL", "BOTH", "real-key"),
                    provider("openai", "PREMIUM", "BOTH", "real-key")), breaker);

            assertThat(router.allProviders()).as(configured).extracting(p -> p.name()).containsExactly("local");
            breaker.block("local", null);
            for (RoutingMode mode : RoutingMode.values()) {
                assertThat(router.findProviderName(TaskType.TEXT, mode)).as(configured + " / " + mode).isEqualTo("unknown");
            }
        }
    }

    @Test
    @DisplayName("모르는 라우팅 모드 이름이면 COST_FIRST 로 동작한다")
    void unknownRoutingModeFallsBackToCostFirst() {
        assertThat(build(propsWith("LOCALONLY", provider("local", "LOCAL", "BOTH", "")), new CircuitBreaker(2)).getDefaultMode())
                .isEqualTo(RoutingMode.COST_FIRST);
        assertThat(build(propsWith((String) null, provider("local", "LOCAL", "BOTH", "")), new CircuitBreaker(2)).getDefaultMode())
                .isEqualTo(RoutingMode.COST_FIRST);
    }
}
