package com.example.ragagent.llm;

import com.example.ragagent.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelServerWatchTest {

    private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");
    private static final String EMBED = "http://e:1/v1";

    private final LlmRouter router = mock(LlmRouter.class);
    private final AppProperties props = mock(AppProperties.class);
    private final ProviderConnectivity connectivity = mock(ProviderConnectivity.class);
    private final Deque<Runnable> queued = new ArrayDeque<>();
    private ModelServerWatch watch;

    @BeforeEach
    void setUp() {
        List<LlmProvider> tier = List.of(provider("local"), provider("local-2"));
        when(router.localTier1Providers()).thenReturn(tier);
        when(props.llmSafe()).thenReturn(new AppProperties.LlmConfig(List.of(cfg("local", "LOCAL"), cfg("local-2", "LOCAL"), cfg("gpt", "NORMAL")),
                2, 2, 2, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 12_000, 1));
        embedding(EMBED);
        when(connectivity.last(any())).thenReturn(Optional.empty());
        when(connectivity.lastEndpoint(any(), any())).thenReturn(Optional.empty());
        watch = new ModelServerWatch(router, props, connectivity, Clock.fixed(NOW, ZoneOffset.UTC), queued::add);
    }

    private static LlmProvider provider(String name) {
        LlmProvider p = mock(LlmProvider.class);
        when(p.name()).thenReturn(name);
        return p;
    }

    private static AppProperties.ProviderConfig cfg(String name, String role) {
        return new AppProperties.ProviderConfig(name, "http://" + name + "/v1", "k", "m", "BOTH", role, 1, true, null, null, null);
    }

    private void embedding(String url) {
        when(props.embeddingSafe()).thenReturn(new AppProperties.EmbeddingConfig(url, null, "bge-m3", 1024, 10, 120, true, 0, List.of(), 1));
    }

    private void llm(String name, boolean reachable, Duration age) {
        when(connectivity.last(name)).thenReturn(Optional.of(new ProviderConnectivity.Result(reachable, 1L, true, null, NOW.minus(age))));
    }

    private void embed(boolean reachable, Boolean listed, Duration age) {
        when(connectivity.lastEndpoint(ProviderConnectivity.EMBEDDING_KEY, EMBED))
                .thenReturn(Optional.of(new ProviderConnectivity.Result(reachable, 1L, listed, null, NOW.minus(age))));
    }

    @Test
    @DisplayName("모르는 동안은 꺼진 것으로 치지 않는다 · 하나라도 닿으면 LLM 은 정상 · 모두 안 닿아야 연결 안 됨")
    void llmState() {
        assertThat(watch.isDown("local")).isFalse();
        assertThat(watch.localLlm()).isEqualTo(ModelServerWatch.State.UNKNOWN);

        llm("local-2", false, Duration.ZERO);
        assertThat(watch.isDown("local-2")).isTrue();
        assertThat(watch.localLlm()).as("나머지 하나를 아직 모른다").isEqualTo(ModelServerWatch.State.UNKNOWN);
        llm("local", true, Duration.ZERO);
        assertThat(watch.localLlm()).isEqualTo(ModelServerWatch.State.OK);
        llm("local", false, Duration.ZERO);
        assertThat(watch.localLlm()).isEqualTo(ModelServerWatch.State.DOWN);
    }

    @Test
    @DisplayName("임베딩은 모델이 없으면 닿아도 쓸 수 없다 · 주소가 없으면 미설정")
    void embeddingState() {
        embed(true, true, Duration.ZERO);
        assertThat(watch.embedding()).isEqualTo(ModelServerWatch.State.OK);
        embed(true, null, Duration.ZERO);
        assertThat(watch.embedding()).as("목록을 읽지 못한 것은 없는 것이 아니다").isEqualTo(ModelServerWatch.State.OK);
        embed(true, false, Duration.ZERO);
        assertThat(watch.embedding()).isEqualTo(ModelServerWatch.State.DOWN);
        embedding("");
        assertThat(watch.embedding()).isEqualTo(ModelServerWatch.State.NOT_CONFIGURED);
    }

    @Test
    @DisplayName("낡았을 때만, 한 번에 하나만 뒤에서 묻는다 — 원격 프로바이더에는 묻지 않는다")
    void asksInTheBackgroundOnlyWhenStale() {
        llm("local", true, Duration.ofSeconds(29));
        llm("local-2", false, Duration.ofSeconds(9));
        embed(true, true, Duration.ofSeconds(29));
        watch.refreshIfStale();
        assertThat(queued).isEmpty();

        llm("local-2", false, Duration.ofSeconds(10));   // 닿지 않던 서버는 더 자주
        watch.refreshIfStale();
        watch.refreshIfStale();
        assertThat(queued).hasSize(1);
        verify(connectivity, never()).refresh(any());    // 요청 스레드에서는 묻지 않는다

        queued.poll().run();
        verify(connectivity).refresh(org.mockito.ArgumentMatchers.argThat(l -> l.stream().map(AppProperties.ProviderConfig::name).toList()
                .equals(List.of("local", "local-2"))));
        verify(connectivity).refreshEndpoints(any());
        watch.refreshIfStale();
        assertThat(queued).as("끝났으면 다시 물을 수 있다").hasSize(1);
    }
}
