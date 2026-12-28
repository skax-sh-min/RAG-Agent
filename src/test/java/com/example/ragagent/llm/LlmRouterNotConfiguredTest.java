package com.example.ragagent.llm;

import com.example.ragagent.exception.LlmNotConfiguredException;
import com.example.ragagent.exception.LlmProviderExhaustedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIRST_RUN_SETUP_DESIGN §5.1 — 후보가 처음부터 없으면 "설정 안 됨", 있었는데 막혔으면 예전처럼 소진. */
class LlmRouterNotConfiguredTest {

    private static LlmProvider p(String name, ProviderRole role, TaskType type) {
        return new LlmProvider(name, type, role, 1, "k", null, null, true, (ChatModel) null, null);
    }

    @Test
    @DisplayName("프로바이더 0개 — LlmNotConfiguredException (소진의 하위 타입이라 기존 물러나기는 그대로)")
    void noProviders() {
        var router = new LlmRouter(List.of(), null, new CircuitBreaker(2), RoutingMode.COST_FIRST);
        assertThatThrownBy(() -> router.routeProvider(TaskType.TEXT, RoutingMode.COST_FIRST))
                .isInstanceOf(LlmNotConfiguredException.class)
                .isInstanceOf(LlmProviderExhaustedException.class)
                .extracting(e -> ((LlmNotConfiguredException) e).errorCode()).isEqualTo("RAG-CFG-001");
    }

    @Test
    @DisplayName("로컬 전용인데 원격만 있다 — 설정 안 됨")
    void localOnlyWithRemoteOnly() {
        var router = new LlmRouter(List.of(p("openai", ProviderRole.NORMAL, TaskType.BOTH)), null,
                new CircuitBreaker(2), RoutingMode.LOCAL_ONLY);
        assertThatThrownBy(() -> router.routeProvider(TaskType.TEXT, RoutingMode.COST_FIRST))
                .isInstanceOf(LlmNotConfiguredException.class);
    }

    @Test
    @DisplayName("있었는데 차단됐다 — 예전 소진(RAG-LLM-001), 설정 안 됨이 아니다")
    void blockedIsStillExhausted() {
        var breaker = new CircuitBreaker(2);
        var router = new LlmRouter(List.of(p("local", ProviderRole.LOCAL, TaskType.BOTH)), null, breaker, RoutingMode.COST_FIRST);
        breaker.block("local", "30");
        assertThatThrownBy(() -> router.routeProvider(TaskType.TEXT, RoutingMode.COST_FIRST))
                .isInstanceOf(LlmProviderExhaustedException.class)
                .isNotInstanceOf(LlmNotConfiguredException.class);
    }

    @Test
    @DisplayName("미설정 ChatModel — 부르면 LlmNotConfiguredException")
    void notConfiguredChatModel() {
        assertThatThrownBy(() -> new NotConfiguredChatModel().call(new org.springframework.ai.chat.prompt.Prompt("x")))
                .isInstanceOf(LlmNotConfiguredException.class);
    }
}
