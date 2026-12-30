package com.example.ragagent.llm;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.web.MdcPropagation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * 헤더 표시기가 읽는 "지금 쓸 수 있는가" — 답변용 로컬 LLM(표시기와 같은 {@link LlmRouter#localTier1Providers})과 임베딩 서버.
 *
 * <p>결과는 {@link ProviderConnectivity} 의 것을 그대로 읽어 {@code /settings} 의 상태 칸과 다른 말을 하지 않는다. 다만 그쪽은 설정 화면을
 * 열 때만 묻는다 — 헤더는 모든 화면에 있으므로, 폴링이 오는 동안({@code = 누가 화면을 보고 있는 동안}) 결과가 낡았으면 <b>뒤에서</b> 다시
 * 묻는다. 요청은 기다리지 않고 지난 결과를 받는다. 아무도 보지 않으면 묻지 않는다.
 */
@Component
public class ModelServerWatch {

    /** 닿던 서버를 다시 묻는 간격. */
    static final Duration RECHECK_OK = Duration.ofSeconds(30);
    /** 닿지 않던 서버를 다시 묻는 간격 — 돌아온 것을 빨리 알린다. */
    static final Duration RECHECK_DOWN = Duration.ofSeconds(10);

    public enum State { UNKNOWN, OK, DOWN, NOT_CONFIGURED }

    private final LlmRouter router;
    private final AppProperties props;
    private final ProviderConnectivity connectivity;
    private final Clock clock;
    private final Executor background;
    private final AtomicBoolean asking = new AtomicBoolean();

    @Autowired
    public ModelServerWatch(LlmRouter router, AppProperties props, ProviderConnectivity connectivity) {
        this(router, props, connectivity, Clock.systemUTC(),
                task -> Thread.ofVirtual().name("model-server-watch").start(MdcPropagation.wrap(task)));
    }

    /** 테스트용 — 시계와 뒤에서 돌리는 방법을 바꿔 끼운다. */
    ModelServerWatch(LlmRouter router, AppProperties props, ProviderConnectivity connectivity, Clock clock, Executor background) {
        this.router = router;
        this.props = props;
        this.connectivity = connectivity;
        this.clock = clock;
        this.background = background;
    }

    /** 낡은 결과가 있으면 뒤에서 다시 묻는다. 묻는 중이면 아무것도 하지 않는다. */
    public void refreshIfStale() {
        List<AppProperties.ProviderConfig> llm = localServers();
        List<String> embed = embeddingUrls();
        boolean stale = Stream.concat(llm.stream().map(c -> connectivity.last(c.name())),
                embed.stream().map(u -> connectivity.lastEndpoint(ProviderConnectivity.EMBEDDING_KEY, u))).anyMatch(this::isStale);
        if (!stale || !asking.compareAndSet(false, true)) return;
        try {
            background.execute(() -> {
                try {
                    connectivity.refresh(llm);
                    AppProperties.EmbeddingConfig e = props.embeddingSafe();
                    connectivity.refreshEndpoints(List.of(new ProviderConnectivity.Endpoint(
                            ProviderConnectivity.EMBEDDING_KEY, embed, e.apiKey(), e.model())));
                } finally {
                    asking.set(false);
                }
            });
        } catch (RuntimeException e) {
            asking.set(false);
            throw e;
        }
    }

    /** 쓸 수 없는 것으로 확인된 프로바이더인가 — 아직 모르면 거짓이다(모르는 서버를 셈에서 빼지 않는다). */
    public boolean isDown(String providerName) {
        return connectivity.last(providerName).map(r -> !usable(r)).orElse(false);
    }

    /** 답변용 로컬 서버 — 하나라도 쓸 수 있으면 {@code OK}. */
    public State localLlm() {
        return combine(localServers().stream().map(c -> connectivity.last(c.name())).toList());
    }

    /** 임베딩 서버 — 주소가 여럿이면 하나라도 쓸 수 있으면 {@code OK}. */
    public State embedding() {
        return combine(embeddingUrls().stream().map(u -> connectivity.lastEndpoint(ProviderConnectivity.EMBEDDING_KEY, u)).toList());
    }

    private static State combine(List<Optional<ProviderConnectivity.Result>> results) {
        if (results.isEmpty()) return State.NOT_CONFIGURED;
        if (results.stream().flatMap(Optional::stream).anyMatch(ModelServerWatch::usable)) return State.OK;
        return results.stream().anyMatch(Optional::isEmpty) ? State.UNKNOWN : State.DOWN;
    }

    /** 닿고, 설정한 모델이 없다고 확인되지 않았다(목록을 읽지 못한 것은 없는 것이 아니다). */
    private static boolean usable(ProviderConnectivity.Result r) {
        return r.reachable() && !Boolean.FALSE.equals(r.modelListed());
    }

    private boolean isStale(Optional<ProviderConnectivity.Result> last) {
        return last.map(r -> Duration.between(r.checkedAt(), clock.instant())
                .compareTo(r.reachable() ? RECHECK_OK : RECHECK_DOWN) >= 0).orElse(true);
    }

    private List<AppProperties.ProviderConfig> localServers() {
        List<String> names = router.localTier1Providers().stream().map(LlmProvider::name).toList();
        return props.llmSafe().providers().stream().filter(c -> c.isEnabled() && names.contains(c.name())).toList();
    }

    private List<String> embeddingUrls() {
        AppProperties.EmbeddingConfig e = props.embeddingSafe();
        List<String> urls = new ArrayList<>();
        if (e.baseUrl() != null && !e.baseUrl().isBlank()) urls.add(e.baseUrl());
        if (e.additionalBaseUrls() != null) urls.addAll(e.additionalBaseUrls());
        return urls;
    }
}
