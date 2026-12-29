package com.example.ragagent.readiness;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecStatus;
import com.example.ragagent.exception.FeatureNotConfiguredException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.llm.CircuitBreaker;
import com.example.ragagent.llm.LlmProvider;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ProviderConnectivity;
import com.example.ragagent.llm.ProviderRole;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.TaskType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 설정이 하나도 없는 배포와 다 갖춘 배포 — 입력을 제대로 읽는가. */
class FeatureReadinessServiceTest {

    private static AppProperties props(String embedUrl) {
        AppProperties props = mock(AppProperties.class);
        when(props.embeddingSafe()).thenReturn(
                new AppProperties.EmbeddingConfig(embedUrl, null, "m", 768, 10, 120, true, 0, List.of(), 1));
        when(props.imageDescriptionSafe()).thenReturn(new AppProperties.ImageDescriptionProperties(false, false, null, false, false));
        return props;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private static DocRegistry docs(Set<String> ids) {
        DocRegistry d = mock(DocRegistry.class);
        when(d.hasDocuments("latest")).thenReturn(!ids.isEmpty());   // 기본 버전만 본다
        return d;
    }

    @Test
    @DisplayName("설정 없음 — 일반 답변·문서 기반 답변·문서 올리기 모두 설정 필요, RAG 요청은 거절")
    void nothingConfigured() {
        var router = new LlmRouter(List.of(), null, new CircuitBreaker(2), RoutingMode.COST_FIRST);
        var svc = new FeatureReadinessService(props(""), router, docs(Set.of()), new MockEnvironment(),
                provider((ProviderConnectivity) null), provider((SqliteVecStatus) null));
        var snap = svc.snapshot();
        assertThat(snap.of(Feature.CHAT).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(snap.of(Feature.RAG).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(snap.of(Feature.UPLOAD).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(snap.coreProblems()).hasSize(3);
        assertThatThrownBy(svc::requireDocumentSearch).isInstanceOf(FeatureNotConfiguredException.class)
                .extracting(e -> ((FeatureNotConfiguredException) e).requirement()).isEqualTo(Requirement.EMBEDDING);
    }

    @Test
    @DisplayName("sqlite-vec 차원 없음 — 벡터 저장소 설정 필요, 확장 실패 — 연결 안 됨")
    void sqliteVec() {
        var router = new LlmRouter(List.of(new LlmProvider("local", TaskType.BOTH, ProviderRole.LOCAL, 1, "k", null, null, true,
                (ChatModel) null, null)), null, new CircuitBreaker(2), RoutingMode.COST_FIRST);
        var env = new MockEnvironment().withProperty("app.vectorstore.type", "sqlite-vec");
        var status = new SqliteVecStatus();
        status.dimensionMissing();
        var svc = new FeatureReadinessService(props("http://e/v1"), router, docs(Set.of("d")), env,
                provider((ProviderConnectivity) null), provider(status));
        assertThat(svc.snapshot().of(Feature.UPLOAD).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
        assertThat(svc.snapshot().of(Feature.CHAT).status()).isEqualTo(ReadinessStatus.AVAILABLE);

        var broken = new SqliteVecStatus();
        broken.extensionFailed("musl");
        var svc2 = new FeatureReadinessService(props("http://e/v1"), router, docs(Set.of("d")), env,
                provider((ProviderConnectivity) null), provider(broken));
        assertThat(svc2.snapshot().of(Feature.RAG).status()).isEqualTo(ReadinessStatus.UNREACHABLE);
        assertThatCode(svc2::requireDocumentSearch).as("연결 안 됨은 막지 않는다").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("런처 — 상태는 뒤에서 묻고(요청 스레드에서 묻지 않는다) 다음 계산에 쓴다: 등록만 됨이면 새 버전 일부 제한")
    void launcherAskedInBackground() throws Exception {
        var router = new LlmRouter(List.of(), null, new CircuitBreaker(2), RoutingMode.COST_FIRST);
        var svc = new FeatureReadinessService(props(""), router, docs(Set.of()), new MockEnvironment(),
                provider((ProviderConnectivity) null), provider((SqliteVecStatus) null));
        com.applauncher.client.LauncherClient client = mock(com.applauncher.client.LauncherClient.class);
        when(client.status()).thenReturn(new com.applauncher.client.LauncherClient.Status(
                com.applauncher.client.LauncherClient.Mode.UNMANAGED, null, "rag-agent", "http://127.0.0.1:7070",
                java.time.Instant.now(), null));
        svc.setLauncher(provider(client));
        assertThat(svc.compute(java.time.Instant.now()).of(Feature.NEW_VERSION).status())
                .as("처음에는 모른다 — 막지 않는다").isEqualTo(ReadinessStatus.AVAILABLE);
        FeatureReadiness later = null;
        for (int i = 0; i < 50; i++) {
            later = svc.compute(java.time.Instant.now()).of(Feature.NEW_VERSION);
            if (later.status() != ReadinessStatus.AVAILABLE) break;
            Thread.sleep(20);
        }
        assertThat(later.status()).isEqualTo(ReadinessStatus.LIMITED);
        assertThat(later.missingOptional()).containsExactly(Requirement.LAUNCHER_API);
    }

    @Test
    @DisplayName("런처 연동이 없으면 새 버전은 설정 필요")
    void noLauncher() {
        var router = new LlmRouter(List.of(), null, new CircuitBreaker(2), RoutingMode.COST_FIRST);
        var svc = new FeatureReadinessService(props(""), router, docs(Set.of()), new MockEnvironment(),
                provider((ProviderConnectivity) null), provider((SqliteVecStatus) null));
        assertThat(svc.snapshot().of(Feature.NEW_VERSION).status()).isEqualTo(ReadinessStatus.NOT_CONFIGURED);
    }
}
