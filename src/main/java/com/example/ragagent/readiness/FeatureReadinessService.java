package com.example.ragagent.readiness;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SqliteVecStatus;
import com.example.ragagent.exception.FeatureNotConfiguredException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.llm.LlmProvider;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ProviderConnectivity;
import com.example.ragagent.llm.TaskType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 기능별 준비 상태를 한 곳에서 계산한다 — FIRST_RUN_SETUP_DESIGN §6. 설정 화면의 체크리스트 · 알림줄 · 기능 자리 · API 가
 * 모두 {@link #snapshot()} 하나를 읽는다.
 *
 * <p><b>요청 스레드에서 네트워크를 쓰지 않는다</b>(§6.6). 설정 여부는 메모리에서, 닿는지는 이미 있는 캐시({@link ProviderConnectivity} —
 * {@code /settings} 상태 열이 채운다)에서 읽고, 아직 묻지 않았으면 "모름" = 막지 않는다. 문서 수는 로컬 DB 한 번이라
 * {@link #TTL} 동안 같은 결과를 쓴다; 설정을 저장하거나 관리자가 다시 확인하면 {@link #invalidate()}.
 *
 * <p>"재시작 후 반영"은 아직 계산하지 않는다 — 저장된 기동 설정({@code boot_config}, 2단계)이 생기면 그것과 기동 때 쓴 값을 비교해 채운다.
 */
@Service
public class FeatureReadinessService {

    static final Duration TTL = Duration.ofSeconds(5);

    private final AppProperties props;
    private final LlmRouter router;
    private final DocRegistry docRegistry;
    private final Environment env;
    private final ObjectProvider<ProviderConnectivity> connectivity;
    private final ObjectProvider<SqliteVecStatus> sqliteVecStatus;
    private final Clock clock;

    private volatile Snapshot cached;

    /** 런처 연동 — 없으면(연동 꺼짐·테스트) "꺼짐". */
    private ObjectProvider<com.applauncher.client.LauncherClient> launcher;

    @Autowired(required = false)
    public void setLauncher(ObjectProvider<com.applauncher.client.LauncherClient> launcher) {
        this.launcher = launcher;
    }

    /**
     * 네트워크가 필요한 확인(런처 상태 · Chroma 하트비트)은 <b>요청 스레드에서 하지 않는다</b>(§6.6) — 계산할 때 뒤에서 한 번 묻게 하고
     * 지난번 답을 쓴다. 아직 답이 없으면 "모름"(막지 않는다). 한 번에 하나만 묻는다.
     */
    static final class Background<T> {
        private volatile T last;
        private final java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();

        T peek(java.util.function.Supplier<T> asker) {
            if (busy.compareAndSet(false, true)) {
                Thread.ofVirtual().name("readiness-probe").start(com.example.ragagent.web.MdcPropagation.wrap(() -> {
                    try {
                        last = asker.get();
                    } catch (RuntimeException ignored) {
                        // 묻지 못했으면 지난 답을 둔다
                    } finally {
                        busy.set(false);
                    }
                }));
            }
            return last;
        }
    }

    private final Background<com.applauncher.client.LauncherClient.Status> launcherSeen = new Background<>();
    private final Background<Boolean> chromaSeen = new Background<>();

    /** 버전 이름을 푸는 곳 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private com.example.ragagent.service.DocumentVersions versions = com.example.ragagent.service.DocumentVersions.latestOnly();

    @Autowired(required = false)
    public void setDocumentVersions(com.example.ragagent.service.DocumentVersions versions) {
        this.versions = versions;
    }

    /** 저장된 기동 설정 — "재시작 후 반영"을 가린다. 없으면(테스트) 그 상태를 쓰지 않는다. */
    private com.example.ragagent.config.boot.BootSettingSources bootSources;

    @Autowired(required = false)
    public void setProviderCatalog(com.example.ragagent.service.ProviderCatalog providerCatalog) {
        this.providerCatalog = providerCatalog;
    }

    /** 프로바이더 편집·API 키의 "재시작 후 반영" — 세터 주입(생성자를 테스트가 직접 부른다). */
    private com.example.ragagent.service.ProviderCatalog providerCatalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBootSources(com.example.ragagent.config.boot.BootSettingSources bootSources) {
        this.bootSources = bootSources;
    }

    @Autowired
    public FeatureReadinessService(AppProperties props, LlmRouter router, DocRegistry docRegistry, Environment env,
                                   ObjectProvider<ProviderConnectivity> connectivity,
                                   ObjectProvider<SqliteVecStatus> sqliteVecStatus) {
        this(props, router, docRegistry, env, connectivity, sqliteVecStatus, Clock.systemUTC());
    }

    FeatureReadinessService(AppProperties props, LlmRouter router, DocRegistry docRegistry, Environment env,
                            ObjectProvider<ProviderConnectivity> connectivity,
                            ObjectProvider<SqliteVecStatus> sqliteVecStatus, Clock clock) {
        this.props = props;
        this.router = router;
        this.docRegistry = docRegistry;
        this.env = env;
        this.connectivity = connectivity;
        this.sqliteVecStatus = sqliteVecStatus;
        this.clock = clock;
    }

    /** 계산한 때와 기능별 판정. 순서는 {@link Feature} 선언 순서(핵심 먼저). */
    public record Snapshot(Instant computedAt, Map<Requirement, RequirementState> requirements,
                           Map<Feature, FeatureReadiness> features, long pendingRestart, java.util.Set<Feature> muted) {

        public Snapshot(Instant computedAt, Map<Requirement, RequirementState> requirements,
                        Map<Feature, FeatureReadiness> features) {
            this(computedAt, requirements, features, 0, java.util.Set.of());
        }

        public Snapshot(Instant computedAt, Map<Requirement, RequirementState> requirements,
                        Map<Feature, FeatureReadiness> features, long pendingRestart) {
            this(computedAt, requirements, features, pendingRestart, java.util.Set.of());
        }

        /** 관리자가 "쓰지 않음"으로 표시했는가 — 알림에서 빠지고 카드에서 흐려진다(기능 자리를 막는 판정은 바꾸지 않는다). */
        public boolean isMuted(Feature f) {
            return muted.contains(f);
        }

        public FeatureReadiness of(Feature f) {
            return features.get(f);
        }

        public List<FeatureReadiness> core() {
            return features.values().stream().filter(r -> r.feature().core()).toList();
        }

        public List<FeatureReadiness> optional() {
            return features.values().stream().filter(r -> !r.feature().core()).toList();
        }

        /** 핵심 기능 중 쓸 수 있는(사용 가능·일부 제한) 수 — 카드 제목의 "핵심 n/m". */
        public long coreReady() {
            return core().stream().filter(r -> r.status() == ReadinessStatus.AVAILABLE
                    || r.status() == ReadinessStatus.LIMITED).count();
        }

        /** 핵심 기능 중 쓸 수 없는 것 — 알림줄이 읽는다(§6.5 ②). "쓰지 않음"으로 표시한 것은 빠진다. */
        public List<FeatureReadiness> coreProblems() {
            return features.values().stream()
                    .filter(r -> !muted.contains(r.feature()))
                    .filter(r -> r.feature().core() && r.status() != ReadinessStatus.AVAILABLE
                            && r.status() != ReadinessStatus.LIMITED)
                    .toList();
        }
    }

    public Snapshot snapshot() {
        Snapshot s = cached;
        Instant now = clock.instant();
        if (s == null || s.computedAt().plus(TTL).isBefore(now)) {
            s = compute(now);
            cached = s;
        }
        return s;
    }

    /** 다음 {@link #snapshot()} 이 다시 계산한다 — 설정 저장·문서 수 변화·[다시 확인] 뒤. */
    public void invalidate() {
        cached = null;
    }

    /**
     * 문서 기반 답변을 요청했는데 <b>검색 자체가 설정되지 않았으면</b> 거절한다(§6.4 — Direct 로 몰래 바꾸지 않는다). 문서가
     * 없는 것은 거절하지 않는다: 그 턴은 "문서 없음" 정형 답으로 끝난다. LLM 이 없는 것은 라우터가 따로 거절한다.
     */
    public void requireDocumentSearch() {
        Snapshot s = snapshot();
        for (Requirement r : List.of(Requirement.EMBEDDING, Requirement.VECTOR_STORE)) {
            RequirementState st = s.requirements().get(r);
            if (st != null && !st.configured()) {
                // 무엇이 빠졌는지(환경변수 이름·주소)는 관리자에게만 — 그 사유는 준비 상태 카드·API 가 보인다(§6.4).
                throw new FeatureNotConfiguredException(r, "document search is not configured (" + r.id() + ")");
            }
        }
    }

    Snapshot compute(Instant now) {
        Map<Requirement, RequirementState> req = new EnumMap<>(Requirement.class);
        req.put(Requirement.LLM, llm());
        req.put(Requirement.EMBEDDING, embedding());
        req.put(Requirement.VECTOR_STORE, vectorStore());
        req.put(Requirement.DOCUMENTS, documents());
        req.put(Requirement.VISION, flag(Requirement.VISION,
                props.imageDescriptionSafe().enabled() && router.hasEnabledProviderFor(TaskType.VISION),
                "그림 설명이 꺼져 있거나 Vision 을 받는 LLM 이 없다"));
        req.put(Requirement.MICRO_TEXT, flag(Requirement.MICRO_TEXT, router.hasMicroTextOffloadProvider(),
                "빠른 보조 모델(LOCAL_FAST_LLM_URL)이 없다"));
        req.put(Requirement.OCR, flag(Requirement.OCR, ocrConfigured(), "OCR 이 꺼져 있거나 tessdata 경로가 없다"));
        req.put(Requirement.AGENT, flag(Requirement.AGENT, bool("app.agent.enabled"), "AGENT_ENABLED 가 꺼져 있다"));
        req.put(Requirement.RERANKER, reranker());
        launcherRequirements(req);
        req.put(Requirement.MCP, flag(Requirement.MCP, bool("spring.ai.mcp.server.enabled")
                && (notBlank(env.getProperty("app.mcp.read-api-key")) || notBlank(env.getProperty("app.mcp.admin-api-key"))),
                "MCP_SERVER_ENABLED 가 꺼져 있거나 키가 없다"));
        Map<Feature, FeatureReadiness> features = new LinkedHashMap<>();
        for (Feature f : Feature.values()) {
            features.put(f, ReadinessRules.evaluate(f, req));
        }
        long pending = 0;
        if (bootSources != null) {
            try {
                pending = bootSources.pendingCount() + (providerCatalog == null ? 0 : providerCatalog.pendingCount());
            } catch (RuntimeException ignored) {
                // 표를 읽지 못하면 0 — 알림이 화면을 깨뜨리면 안 된다
            }
        }
        java.util.Set<Feature> muted = Feature.parseSet(
                com.example.ragagent.config.AppProperties.hotString(com.example.ragagent.config.SettingsKeys.UI_READINESS_MUTED, ""));
        return new Snapshot(now, Map.copyOf(req), java.util.Collections.unmodifiableMap(features), pending,
                java.util.Set.copyOf(muted));
    }

    private RequirementState llm() {
        List<LlmProvider> answering = router.allProviders().stream()
                .filter(p -> p.supports(TaskType.TEXT) || p.supports(TaskType.LIGHT_TEXT))
                .toList();
        if (answering.isEmpty() || !(router.hasEnabledProviderFor(TaskType.TEXT) || router.hasEnabledProviderFor(TaskType.LIGHT_TEXT))) {
            // 화면에서 넣은 키·프로바이더가 재시작을 기다리면 "재시작 후 반영"(D1)
            boolean pending = providerCatalog != null && providerCatalog.gainsProviderAfterRestart();
            return new RequirementState(Requirement.LLM, false, null, pending, "답변을 맡을 LLM 프로바이더가 없다");
        }
        ProviderConnectivity c = connectivity.getIfAvailable();
        if (c != null) {
            List<Boolean> known = new ArrayList<>();
            for (LlmProvider p : answering) {
                c.last(p.name()).ifPresent(r -> known.add(r.reachable()));
            }
            if (known.size() == answering.size() && known.stream().noneMatch(Boolean::booleanValue)) {
                return RequirementState.unreachable(Requirement.LLM, "답변 LLM 서버에 닿지 않는다");
            }
        }
        return RequirementState.ok(Requirement.LLM);
    }

    private RequirementState embedding() {
        AppProperties.EmbeddingConfig e = props.embeddingSafe();
        if (e == null || !notBlank(e.baseUrl())) {
            return new RequirementState(Requirement.EMBEDDING, false, null, pendingValue("EMBED_BASE_URLS"),
                    "임베딩 주소(EMBED_BASE_URLS)가 없다");
        }
        List<String> urls = new ArrayList<>();
        urls.add(e.baseUrl());
        if (e.additionalBaseUrls() != null) urls.addAll(e.additionalBaseUrls());
        ProviderConnectivity c = connectivity.getIfAvailable();
        if (c != null) {
            List<ProviderConnectivity.Result> known = urls.stream()
                    .map(u -> c.lastEndpoint(ProviderConnectivity.EMBEDDING_KEY, u))
                    .flatMap(Optional::stream)
                    .toList();
            if (known.size() == urls.size() && known.stream().noneMatch(ProviderConnectivity.Result::reachable)) {
                return RequirementState.unreachable(Requirement.EMBEDDING, "임베딩 서버에 닿지 않는다");
            }
        }
        return RequirementState.ok(Requirement.EMBEDDING);
    }

    /** 리랭커 — 설정됐고, {@code /settings} 가 물어 둔 주소별 결과가 모두 "닿지 않음"이면 연결 안 됨. */
    private RequirementState reranker() {
        if (!props.rerankerEnabled()) return RequirementState.missing(Requirement.RERANKER, "RERANK_BASE_URLS 가 없다");
        ProviderConnectivity c = connectivity.getIfAvailable();
        List<String> urls = props.rerankerBaseUrls();
        if (c != null && urls != null && !urls.isEmpty()) {
            List<ProviderConnectivity.Result> known = urls.stream()
                    .map(u -> c.lastEndpoint(ProviderConnectivity.RERANKER_KEY, u)).flatMap(Optional::stream).toList();
            if (known.size() == urls.size() && known.stream().noneMatch(ProviderConnectivity.Result::reachable)) {
                return RequirementState.unreachable(Requirement.RERANKER, "리랭커 서버에 닿지 않는다");
            }
        }
        return RequirementState.ok(Requirement.RERANKER);
    }

    /** 런처 — §5.9 표: 연동 꺼짐 · 설정 오류 → 설정 필요, 닿지 않음 → 연결 안 됨, 등록만 됨 → 앱용 API 없음(일부 제한). */
    private void launcherRequirements(Map<Requirement, RequirementState> req) {
        com.applauncher.client.LauncherClient c = launcher == null ? null : launcher.getIfAvailable();
        if (c == null) {
            req.put(Requirement.LAUNCHER, RequirementState.missing(Requirement.LAUNCHER, "런처 연동이 꺼져 있다(LAUNCHER_ENABLED)"));
            req.put(Requirement.LAUNCHER_API, RequirementState.missing(Requirement.LAUNCHER_API, null));
            return;
        }
        com.applauncher.client.LauncherClient.Status st = launcherSeen.peek(c::status);
        if (st == null) {   // 아직 모른다 — 막지 않는다
            req.put(Requirement.LAUNCHER, RequirementState.ok(Requirement.LAUNCHER));
            req.put(Requirement.LAUNCHER_API, RequirementState.ok(Requirement.LAUNCHER_API));
            return;
        }
        String msg = st.message();
        switch (st.mode()) {
            case OFF -> req.put(Requirement.LAUNCHER, RequirementState.missing(Requirement.LAUNCHER, "런처 연동이 꺼져 있다"));
            case CONFIG_ERROR -> req.put(Requirement.LAUNCHER, RequirementState.missing(Requirement.LAUNCHER,
                    "런처 설정 오류" + (msg == null ? "" : ": " + msg)));
            case UNREACHABLE -> req.put(Requirement.LAUNCHER, RequirementState.unreachable(Requirement.LAUNCHER, "런처에 닿지 않는다"));
            default -> req.put(Requirement.LAUNCHER, RequirementState.ok(Requirement.LAUNCHER));
        }
        req.put(Requirement.LAUNCHER_API, st.mode() == com.applauncher.client.LauncherClient.Mode.OK
                ? RequirementState.ok(Requirement.LAUNCHER_API)
                : RequirementState.missing(Requirement.LAUNCHER_API,
                        "런처가 감시만 한다 — 업데이트·재시작은 런처에서 승인하고 update.source · app-api.* 를 적어야 한다"));
    }

    private RequirementState vectorStore() {
        String type = env.getProperty("app.vectorstore.type", "chroma").trim();
        if ("chroma".equalsIgnoreCase(type)) {
            // 하트비트는 뒤에서 묻는다 — 닿지 않으면 연결 안 됨(막지 않는다)
            String host = env.getProperty("spring.ai.vectorstore.chroma.client.host", "http://localhost");
            int port;
            try {
                port = Integer.parseInt(env.getProperty("spring.ai.vectorstore.chroma.client.port", "8001").trim());
            } catch (NumberFormatException e) {
                port = 8001;
            }
            final int p = port;
            Boolean up = chromaSeen.peek(() -> com.example.ragagent.setup.SetupProbe.chroma(host, p).ok());
            if (Boolean.FALSE.equals(up)) {
                return RequirementState.unreachable(Requirement.VECTOR_STORE, "Chroma(" + host + ":" + port + ")에 닿지 않는다");
            }
            return RequirementState.ok(Requirement.VECTOR_STORE);
        }
        if ("sqlite-vec".equalsIgnoreCase(type)) {
            SqliteVecStatus st = sqliteVecStatus.getIfAvailable();
            if (st != null && st.extensionError().isPresent()) {
                return RequirementState.unreachable(Requirement.VECTOR_STORE,
                        "sqlite-vec 확장을 올리지 못했다: " + st.extensionError().get());
            }
            if (st != null && st.isDimensionMissing()) {
                return new RequirementState(Requirement.VECTOR_STORE, false, null, pendingValue("EMBED_DIMENSIONS"),
                        "벡터 차원(EMBED_DIMENSIONS)이 없다");
            }
        }
        return RequirementState.ok(Requirement.VECTOR_STORE);
    }

    private RequirementState documents() {
        boolean any;
        try {
            any = docRegistry.hasDocuments(versions.defaultName());
        } catch (RuntimeException e) {
            any = false;
        }
        return any ? RequirementState.ok(Requirement.DOCUMENTS) : RequirementState.missing(Requirement.DOCUMENTS, "문서가 없다");
    }

    /** 이 이름에 저장된 값이 있고 다시 시작하면 반영되는가. */
    private boolean pendingValue(String name) {
        try {
            return bootSources != null && bootSources.pendingValue(name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean ocrConfigured() {
        AppProperties.ImageDescriptionProperties img = props.imageDescriptionSafe();
        return img.ocrEnabled() && (notBlank(img.tessdataPath()) || notBlank(System.getenv("TESSDATA_PREFIX")));
    }

    private static RequirementState flag(Requirement r, boolean on, String whyNot) {
        return on ? RequirementState.ok(r) : RequirementState.missing(r, whyNot);
    }

    private boolean bool(String key) {
        return Boolean.parseBoolean(env.getProperty(key, "false").trim());
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
