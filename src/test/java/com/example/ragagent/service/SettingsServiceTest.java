package com.example.ragagent.service;

import org.junit.jupiter.api.parallel.ResourceLock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SettingsKeys;
import com.example.ragagent.llm.CircuitBreaker;
import com.example.ragagent.llm.ProviderConnectivity;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.llm.ProviderThinkingDialects;
import com.example.ragagent.llm.ProviderToggle;
import com.example.ragagent.model.SettingsView;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SettingsService: validation, persistence, reset-to-default, audit, and the effective
 * value flowing back through {@code AppProperties.xxxSafe()} (so the page shows what the next
 * search will use).
 */
@ResourceLock("global-state")
class SettingsServiceTest {

    /** §6.15 — the storage row is read-only, and this points the service at a directory that does
     *  not exist so {@code buildView()} reports 0 bytes without walking anything. {@code base()}'s
     *  {@code "./data"} would make every buildView test recurse the repository's real data
     *  directory — environment-dependent and slow in proportion to whatever is sitting there. */
    private static StorageQuotaService quotaService() {
        return new StorageQuotaService(withDataDir("target/test-no-such-data-dir"));
    }

    private static AppProperties base() {
        return withDataDir("./data");
    }

    private static AppProperties withDataDir(String dataDir) {
        return new AppProperties(
                dataDir, 2, 800, 100, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                null, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private SettingsOverrideRepositoryStub repo;
    private AuditLogger audit;
    private CircuitBreaker circuitBreaker;
    private ProviderToggle toggle;
    private AppProperties props;
    private SettingsService service;

    /** AppProperties with LLM providers (base() has none) — for the enable/disable tests. */
    private static AppProperties propsWithProviders(String... names) {
        java.util.List<AppProperties.ProviderConfig> pcs = new java.util.ArrayList<>();
        for (String n : names) {
            pcs.add(new AppProperties.ProviderConfig(
                    n, "http://x/v1", "key", "model", "BOTH", "LOCAL", 1, true, null, null, null));
        }
        AppProperties.LlmConfig llm = new AppProperties.LlmConfig(
                pcs, 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1);
        return new AppProperties(
                "./data", 2, 800, 100, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                llm, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** AppProperties with LLM providers of specific roles under a given default routing mode. */
    private static AppProperties propsWithProvidersOfRoles(String routingMode, Map<String, String> nameToRole) {
        List<AppProperties.ProviderConfig> pcs = new java.util.ArrayList<>();
        nameToRole.forEach((name, role) -> pcs.add(new AppProperties.ProviderConfig(
                name, "http://x/v1", "key", "model", "BOTH", role, 1, true, null, null, null)));
        AppProperties.LlmConfig llm = new AppProperties.LlmConfig(
                pcs, 2, 10, 180, routingMode, 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1);
        return new AppProperties(
                "./data", 2, 800, 100, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                llm, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** Lightweight in-memory stand-in for the SQLite repository. */
    private static final class SettingsOverrideRepositoryStub
            extends com.example.ragagent.repository.SettingsOverrideRepository {
        final Map<String, String> store = new LinkedHashMap<>();
        SettingsOverrideRepositoryStub() { super(null); }
        @Override public Map<String, String> findAll() { return new LinkedHashMap<>(store); }
        @Override public void upsert(String key, String value) { store.put(key, value); }
        @Override public int delete(String key) { return store.remove(key) != null ? 1 : 0; }
    }

    @BeforeEach
    void setup() {
        repo = new SettingsOverrideRepositoryStub();
        audit = mock(AuditLogger.class);
        circuitBreaker = mock(CircuitBreaker.class);
        when(circuitBreaker.getBlockedProviders()).thenReturn(Map.<String, Instant>of());
        toggle = new ProviderToggle();
        props = base();
        service = new SettingsService(repo, props, audit, circuitBreaker, toggle, new ProviderContextWindows(), quotaService());
        service.init(); // loads (empty) overrides + binds the static override source to this service
    }

    @AfterEach
    void tearDown() {
        AppProperties.unbindOverrides();
    }

    @Test
    @DisplayName("update — 유효 값 저장 후 effective 값·프로퍼티 접근자에 즉시 반영 + 감사 로그")
    void update_persistsAndReflectsAndAudits() {
        String after = service.update(SettingsKeys.SEARCH_RRF_K, "80");

        assertThat(after).isEqualTo("80");
        assertThat(repo.store).containsEntry(SettingsKeys.SEARCH_RRF_K, "80");
        assertThat(props.searchRrfKSafe()).isEqualTo(80);          // pull-side (RetrievalService) sees it
        assertThat(service.get(SettingsKeys.SEARCH_RRF_K)).isEqualTo("80");
        verify(audit).log(eq("settings.update"), eq(SettingsKeys.SEARCH_RRF_K), anyMap());
    }

    /** 답변 뒤 질문 다듬기 — 기본 켬, 관리자가 끄면 다음 턴부터 꺼지고, 오버라이드를 지우면 다시 켜진다. */
    @Test
    @DisplayName("llm.clarified-question-enabled — 기본 켬, update 로 끄고 reset 으로 되돌린다")
    void clarifiedQuestionToggle_defaultsOnAndIsHotEditable() {
        assertThat(service.clarifiedQuestionEnabled()).isTrue();

        assertThat(service.update(SettingsKeys.LLM_CLARIFIED_QUESTION_ENABLED, "false")).isEqualTo("false");
        assertThat(service.clarifiedQuestionEnabled()).isFalse();

        service.reset(SettingsKeys.LLM_CLARIFIED_QUESTION_ENABLED);
        assertThat(service.clarifiedQuestionEnabled()).isTrue();
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_CLARIFIED_QUESTION_ENABLED, "maybe"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 답변 아래 추가 질문 — 질문 다듬기와 따로 끄고 켠다(둘 다 켜져 있으면 호출은 하나다). */
    @Test
    @DisplayName("llm.follow-up-questions-enabled — 기본 켬, 질문 다듬기와 따로 update/reset 된다")
    void followUpQuestionsToggle_defaultsOnAndIsIndependent() {
        assertThat(service.followUpQuestionsEnabled()).isTrue();

        assertThat(service.update(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_ENABLED, "false")).isEqualTo("false");
        assertThat(service.followUpQuestionsEnabled()).isFalse();
        assertThat(service.clarifiedQuestionEnabled()).as("다른 스위치는 그대로").isTrue();

        service.reset(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_ENABLED);
        assertThat(service.followUpQuestionsEnabled()).isTrue();
    }

    @Test
    @DisplayName("추가 질문 개수 — 기본 3, 2~5 만 저장되고 다음 턴부터 읽힌다")
    void followUpQuestionsCount_defaultsToThreeWithinTwoToFive() {
        assertThat(service.followUpQuestionsCount()).isEqualTo(3);

        assertThat(service.update(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_COUNT, "5")).isEqualTo("5");
        assertThat(service.followUpQuestionsCount()).isEqualTo(5);
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_COUNT, "6"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_COUNT, "1"))
                .isInstanceOf(IllegalArgumentException.class);

        service.reset(SettingsKeys.LLM_FOLLOW_UP_QUESTIONS_COUNT);
        assertThat(service.followUpQuestionsCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("청크 오버랩은 청크 크기의 절반까지 — 어느 칸을 고치든 저장 전에 막고, 설정 파일의 값이 넘치면 눌러 쓴다")
    void chunkOverlapStaysWithinHalfOfTheChunkSize() {
        assertThatThrownBy(() -> service.update(SettingsKeys.CHUNK_OVERLAP, "800")).hasMessageContaining("절반 이하");
        assertThatThrownBy(() -> service.update(SettingsKeys.CHUNK_SIZE, "150")).hasMessageContaining("오버랩을 먼저");
        assertThat(props.chunkSizeSafe()).isEqualTo(800);
        assertThat(props.chunkOverlapSafe()).isEqualTo(100);

        assertThat(service.update(SettingsKeys.CHUNK_OVERLAP, "400")).isEqualTo("400");
        AppProperties file = new AppProperties(
                "target/x", 2, 500, 900, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                null, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        service.reset(SettingsKeys.CHUNK_OVERLAP);      // 오버라이드는 전역이라 지우고 본다
        assertThat(file.chunkOverlapSafe()).isEqualTo(250);
    }

    @Test
    @DisplayName("reset — 오버라이드 삭제 시 프로퍼티 기본값으로 정확히 복귀")
    void reset_revertsToPropertyDefault() {
        service.update(SettingsKeys.SEARCH_RRF_K, "80");
        assertThat(props.searchRrfKSafe()).isEqualTo(80);

        service.reset(SettingsKeys.SEARCH_RRF_K);

        assertThat(repo.store).doesNotContainKey(SettingsKeys.SEARCH_RRF_K);
        assertThat(service.get(SettingsKeys.SEARCH_RRF_K)).isNull();
        assertThat(props.searchRrfKSafe()).isEqualTo(60);          // back to application.properties default
        verify(audit).log(eq("settings.reset"), eq(SettingsKeys.SEARCH_RRF_K), anyMap());
    }

    @Test
    @DisplayName("update — 범위를 벗어난 값은 거부(예외)하고 저장하지 않는다")
    void update_outOfRange_rejected() {
        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_RRF_K, "0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(repo.store).doesNotContainKey(SettingsKeys.SEARCH_RRF_K);
        assertThat(props.searchRrfKSafe()).isEqualTo(60);
    }

    @Test
    @DisplayName("인덱싱 3종의 허용 범위 — 경계값은 통과, 한 칸 넘으면 거부")
    void indexingKeys_enforceTheirNarrowedRanges() {
        // 하한은 셋이 다르다 — 동시성은 1(0개 워커는 무의미), 온도는 0(완전 결정적이 기본값이다).
        record Bound(String key, String atMax, String overMax, String underMin) {}
        List<Bound> bounds = List.of(
                new Bound(SettingsKeys.INDEXING_MAX_CONCURRENT_FILES, "4", "5", "0"),
                new Bound(SettingsKeys.INDEXING_MAX_CONCURRENT_LLM, "8", "9", "0"),
                new Bound(SettingsKeys.LLM_INDEXING_TEMPERATURE, "0.1", "0.2", "-0.1"));

        for (Bound b : bounds) {
            assertThat(service.update(b.key(), b.atMax()))
                    .as("%s 의 상한값 자체는 저장돼야 한다", b.key()).isEqualTo(b.atMax());
            assertThatThrownBy(() -> service.update(b.key(), b.overMax()))
                    .as("%s = %s 는 거부돼야 한다", b.key(), b.overMax())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.update(b.key(), b.underMin()))
                    .as("%s = %s 는 하한 아래라 거부돼야 한다", b.key(), b.underMin())
                    .isInstanceOf(IllegalArgumentException.class);
            // 거부된 값이 저장되지 않았는지 — 상한값이 그대로 남아 있어야 한다
            assertThat(repo.store).containsEntry(b.key(), b.atMax());
        }
    }

    @Test
    @DisplayName("indexing-temperature 는 /settings 스펙 상한과 llmSafe() clamp 상한이 같다")
    void indexingTemperature_specMaxMatchesClamp() {
        // 한쪽만 좁으면 화면이 거부하는 값이 환경변수로는 그대로 적용된다 — 두 파일에 나뉘어 있어
        // 컴파일러가 잡아주지 못하는 짝이다.
        service.update(SettingsKeys.LLM_INDEXING_TEMPERATURE, "0.1");
        assertThat(props.llmSafe().indexingTemperature()).isEqualTo(0.1);
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_INDEXING_TEMPERATURE, "0.2"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("update — 알 수 없는/비-핫 키는 거부")
    void update_unknownKey_rejected() {
        // rerank-enabled is surfaced read-only (structural @ConditionalOnProperty bean), never hot
        assertThatThrownBy(() -> service.update("search-rerank-enabled", "true"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update("nonsense", "1"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("update — boolean 키는 true/false만 허용, 그 외는 거부")
    void update_boolValidation() {
        service.update(SettingsKeys.SEARCH_RETRY_ESCALATE, "false");
        assertThat(props.searchRetryEscalateSafe()).isFalse();
        assertThat(repo.store).containsEntry(SettingsKeys.SEARCH_RETRY_ESCALATE, "false");

        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_RETRY_ESCALATE, "yes"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("update — double 값은 정규화되어 저장(60.0 → 60, 0.50 → 0.5)")
    void update_doubleCanonicalization() {
        service.update(SettingsKeys.SEARCH_RRF_KEYWORD_WEIGHT, "2.50");
        assertThat(repo.store).containsEntry(SettingsKeys.SEARCH_RRF_KEYWORD_WEIGHT, "2.5");

        service.update(SettingsKeys.SEARCH_SIMILARITY_THRESHOLD, "0.50");
        assertThat(repo.store).containsEntry(SettingsKeys.SEARCH_SIMILARITY_THRESHOLD, "0.5");
    }

    @Test
    @DisplayName("update — RRF 축 가중치 둘은 0 을 받지 않는다(접근자가 0 이하를 1.0 으로 읽어 '끄기'가 '올리기'가 된다), 0.1 은 받는다")
    void update_axisWeightsRejectZero() {
        for (String key : java.util.List.of(SettingsKeys.SEARCH_RRF_KEYWORD_WEIGHT, SettingsKeys.SEARCH_CURATED_QA_WEIGHT)) {
            assertThatThrownBy(() -> service.update(key, "0"))
                    .as(key).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.update(key, "0.0"))
                    .as(key).isInstanceOf(IllegalArgumentException.class);
            assertThat(repo.store).as(key).doesNotContainKey(key);

            service.update(key, "0.1");
            assertThat(repo.store).as(key).containsEntry(key, "0.1");
        }
    }

    @Test
    @DisplayName("update — 검증 실패 시 감사 로그를 남기지 않는다")
    void update_invalid_notAudited() {
        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_RRF_K, "abc"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(audit, never()).log(eq("settings.update"), eq(SettingsKeys.SEARCH_RRF_K), anyMap());
    }

    @Test
    @DisplayName("buildView — llm_hot/ui_hot/search_hot/indexing/conversion/operations/connection/security/search_fixed/cache 10그룹, 모든 핫 키가 편집 가능 항목으로 노출")
    void buildView_structure() {
        SettingsView view = service.buildView();

        assertThat(view.groups()).hasSize(10);
        // 화면 순서 — 편집 가능한 그룹(LLM 튜닝 → UI → 검색 튜닝 → 인덱싱/청킹), 그 뒤 조회 전용(템플릿이 사이에 생각 수준 카드를 끼운다)
        assertThat(view.groups()).extracting(SettingsView.SettingGroup::id).containsExactly(
                "llm_hot", "ui_hot", "search_hot", "indexing", "conversion", "operations", "connection", "security", "search_fixed", "cache");
        assertThat(view.editableGroups()).extracting(SettingsView.SettingGroup::id)
                .containsExactly("llm_hot", "ui_hot", "search_hot", "indexing", "conversion", "operations", "security");
        assertThat(view.readOnlyGroups()).extracting(SettingsView.SettingGroup::id)
                .containsExactly("connection", "search_fixed", "cache");
        // indexing + llm_hot groups exist (chunk/file-concurrency + direct-temperature knobs live here)
        assertThat(view.groups()).anyMatch(g -> g.id().equals("indexing"));
        assertThat(view.groups()).anyMatch(g -> g.id().equals("llm_hot"));
        assertThat(view.groups()).anyMatch(g -> g.id().equals("ui_hot"));
        // 운영 카드의 조회 전용 행 — 상한 둘은 고칠 수 있는 줄이고 사용량·백업 시각·런처만 남는다
        assertThat(view.groups()).filteredOn(g -> g.id().equals("operations")).singleElement()
                .satisfies(g -> assertThat(g.items()).filteredOn(i -> !i.editable()).extracting(SettingsView.SettingItem::label)
                        .containsExactly("settings.item.db-backup-cron", "settings.item.storage-used",
                                "settings.item.launcher-enabled", "settings.item.launcher-url",
                                "settings.item.launcher-app-id", "settings.item.launcher-token"));
        // every hot-editable key is rendered as an editable row somewhere (search_hot + indexing + llm_hot + ui_hot)
        long editableCount = view.groups().stream()
                .flatMap(g -> g.items().stream())
                .filter(SettingsView.SettingItem::editable)
                .count();
        assertThat(editableCount).isEqualTo(SettingsKeys.HOT_EDITABLE.size());
        assertThat(view.vectorStoreType()).isEqualTo("chroma");
        assertThat(view.defaultRoutingMode()).isEqualTo("COST_FIRST");
        assertThat(view.providers()).isEmpty();
    }

    @Test
    @DisplayName("buildView — LLM 튜닝 그룹에 creative-temperature 행이 뜨고 현재값이 채워진다 (§6.24 Step 2-b)")
    void buildView_llmGroupRendersCreativeTemperature() {
        // 배선이 한 곳이라도 빠지면 '조용히' 실패한다 — 값은 반영되는데 화면에 안 뜨거나(②③),
        // 화면엔 뜨는데 현재값이 비거나(④), 라벨 자리에 키 문자열이 그대로 나온다(⑦).
        SettingsView.SettingItem item = service.buildView().groups().stream()
                .filter(g -> g.id().equals("llm_hot"))
                .flatMap(g -> g.items().stream())
                .filter(i -> i.key().equals(SettingsKeys.LLM_CREATIVE_TEMPERATURE))
                .findFirst()
                .orElseThrow(() -> new AssertionError("llm_hot 그룹에 creative-temperature 행이 없다"));

        assertThat(item.editable()).isTrue();
        assertThat(item.value()).isEqualTo("0.7");                       // ④ 현재값
        assertThat(item.max()).isEqualTo(1.0);                           // ③ clamp 범위
        assertThat(item.label()).isEqualTo("settings.item.creative-temperature"); // ⑦ 라벨 키
    }

    @Test
    @DisplayName("update — creative-temperature 는 [0.0, 1.0] 범위로 검증된다 (일반 temperature의 0.3 상한과 무관)")
    void update_creativeTemperature_range() {
        service.update(SettingsKeys.LLM_CREATIVE_TEMPERATURE, "0.9");
        assertThat(props.llmSafe().creativeTemperature()).isEqualTo(0.9);

        // 0.9 는 일반 temperature 였다면 거부됐을 값이다 — 두 knob 이 실제로 갈려 있는지 확인.
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_TEMPERATURE, "0.9"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.LLM_CREATIVE_TEMPERATURE, "1.4"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("init — env/properties와 다른 SQLite 오버라이드는 시작 시 WARN 로그로 알린다 (일치하는 오버라이드는 조용히)")
    void init_warnsWhenPersistedOverrideDivergesFromEnv() {
        // The @BeforeEach already bound the (empty-store) service. Unbind so the fresh service below
        // captures its base values while nothing is bound — mirroring a real first-boot.
        AppProperties.unbindOverrides();

        SettingsOverrideRepositoryStub seeded = new SettingsOverrideRepositoryStub();
        seeded.store.put(SettingsKeys.SEARCH_RRF_K, "80");  // application.properties default = 60 → diverges → WARN
        seeded.store.put(SettingsKeys.SEARCH_TOP_K, "7");   // default = 7 → identical → must NOT warn
        SettingsService fresh = new SettingsService(seeded, base(), audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(), quotaService());

        Logger settingsLogger = com.example.ragagent.LogbackTestSupport.logger(SettingsService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        settingsLogger.addAppender(appender);
        try {
            fresh.init();
        } finally {
            settingsLogger.detachAppender(appender);
        }

        List<ILoggingEvent> warns = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warns).hasSize(1);                       // only the diverging key, not the matching one
        String msg = warns.getFirst().getFormattedMessage();
        assertThat(msg)
                .contains(SettingsKeys.SEARCH_RRF_K)
                .contains("80")                             // effective (override) value
                .contains("60")                             // env/properties value
                .doesNotContain(SettingsKeys.SEARCH_TOP_K); // identical override is not flagged
    }

    @Test
    @DisplayName("setProviderEnabled — 비활성화/재활성화가 ProviderToggle·row·감사로그에 반영된다")
    void setProviderEnabled_disablesThenEnables() {
        ProviderToggle tg = new ProviderToggle();
        SettingsService svc = new SettingsService(repo, propsWithProviders("a", "b"), audit, circuitBreaker, tg,
                new ProviderContextWindows(), quotaService());

        List<SettingsView.ProviderRow> afterDisable = svc.setProviderEnabled("a", false);
        assertThat(tg.isDisabled("a")).isTrue();
        assertThat(afterDisable.stream().filter(r -> r.name().equals("a")).findFirst().orElseThrow().enabled())
                .isFalse();
        assertThat(afterDisable.stream().filter(r -> r.name().equals("b")).findFirst().orElseThrow().enabled())
                .isTrue();
        verify(audit).log(eq("settings.provider.toggle"), eq("a"), anyMap());

        svc.setProviderEnabled("a", true);
        assertThat(tg.isEnabled("a")).isTrue();
    }

    @Test
    @DisplayName("setProviderEnabled — 알 수 없는 프로바이더 이름은 거부")
    void setProviderEnabled_unknownName_rejected() {
        SettingsService svc = new SettingsService(repo, propsWithProviders("a"), audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(), quotaService());
        assertThatThrownBy(() -> svc.setProviderEnabled("nope", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("setProviderEnabled — 마지막으로 활성화된 프로바이더는 비활성화할 수 없다")
    void setProviderEnabled_lastEnabled_rejected() {
        ProviderToggle tg = new ProviderToggle();
        SettingsService svc = new SettingsService(repo, propsWithProviders("a", "b"), audit, circuitBreaker, tg,
                new ProviderContextWindows(), quotaService());
        svc.setProviderEnabled("a", false);   // one left enabled (b)

        assertThatThrownBy(() -> svc.setProviderEnabled("b", false))  // would disable the last one
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(tg.isEnabled("b")).isTrue();                       // still enabled — guard held
    }

    @Test
    @DisplayName("setProviderEnabled — 키가 없어 등록되지 않은 프로바이더는 '남은 것'으로 세지 않는다")
    void setProviderEnabled_unconfiguredProviderDoesNotCount() {
        List<AppProperties.ProviderConfig> pcs = List.of(
                new AppProperties.ProviderConfig("local", "http://x/v1", null, "m", "BOTH", "LOCAL", 1, true, null, null, null),
                new AppProperties.ProviderConfig("openai", "https://y/v1", "", "m", "BOTH", "PREMIUM", 1, true, null, null, null));
        AppProperties p = mock(AppProperties.class);
        when(p.llmSafe()).thenReturn(new AppProperties.LlmConfig(pcs, 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1));
        ProviderToggle tg = new ProviderToggle();
        SettingsService svc = new SettingsService(repo, p, audit, circuitBreaker, tg, new ProviderContextWindows(), quotaService());

        assertThatThrownBy(() -> svc.setProviderEnabled("local", false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(tg.isEnabled("local")).isTrue();
    }

    @Test
    @DisplayName("providerRows — LOCAL_ONLY 배포에서는 LOCAL 역할 프로바이더만 노출된다")
    void providerRows_localOnlyDeployment_showsOnlyLocalRoleProviders() {
        Map<String, String> nameToRole = new LinkedHashMap<>();
        nameToRole.put("local", "LOCAL");
        nameToRole.put("gemini-flash", "NORMAL");
        nameToRole.put("openai", "PREMIUM");
        SettingsService svc = new SettingsService(
                repo, propsWithProvidersOfRoles("LOCAL_ONLY", nameToRole), audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(), quotaService());

        List<SettingsView.ProviderRow> rows = svc.providerRows();

        assertThat(rows).extracting(SettingsView.ProviderRow::name).containsExactly("local");
    }

    @Test
    @DisplayName("providerRows — LOCAL_ONLY 가 아니면 모든 역할의 프로바이더가 그대로 노출된다")
    void providerRows_nonLocalOnlyDeployment_showsAllRoles() {
        Map<String, String> nameToRole = new LinkedHashMap<>();
        nameToRole.put("local", "LOCAL");
        nameToRole.put("gemini-flash", "NORMAL");
        SettingsService svc = new SettingsService(
                repo, propsWithProvidersOfRoles("COST_FIRST", nameToRole), audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(), quotaService());

        List<SettingsView.ProviderRow> rows = svc.providerRows();

        assertThat(rows).extracting(SettingsView.ProviderRow::name)
                .containsExactlyInAnyOrder("local", "gemini-flash");
    }

    @Test
    @DisplayName("setProviderEnabled — LOCAL_ONLY 배포에서는 숨겨진 비-LOCAL 프로바이더 토글이 거부된다")
    void setProviderEnabled_localOnlyDeployment_rejectsHiddenNonLocalProvider() {
        Map<String, String> nameToRole = new LinkedHashMap<>();
        nameToRole.put("local", "LOCAL");
        nameToRole.put("gemini-flash", "NORMAL");
        SettingsService svc = new SettingsService(
                repo, propsWithProvidersOfRoles("LOCAL_ONLY", nameToRole), audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(), quotaService());

        assertThatThrownBy(() -> svc.setProviderEnabled("gemini-flash", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("editableItem — 오버라이드 후 overridden=true, value=오버라이드 값")
    void editableItem_reflectsOverride() {
        assertThat(service.editableItem(SettingsKeys.SEARCH_RRF_K).overridden()).isFalse();

        service.update(SettingsKeys.SEARCH_RRF_K, "77");

        SettingsView.SettingItem item = service.editableItem(SettingsKeys.SEARCH_RRF_K);
        assertThat(item.overridden()).isTrue();
        assertThat(item.value()).isEqualTo("77");
        assertThat(item.editable()).isTrue();
    }

    // ── 프로바이더 표의 상태 열: 미설정 · 확인 중 · 접속불가 · 정상 ───────────────────────────────

    private static AppProperties propsWithProviderConfigs(List<AppProperties.ProviderConfig> pcs) {
        AppProperties.LlmConfig llm = new AppProperties.LlmConfig(
                pcs, 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 6000, 1);
        return new AppProperties(
                "./data", 2, 800, 100, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                llm, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static AppProperties.ProviderConfig localConfig(String name, String baseUrl) {
        return new AppProperties.ProviderConfig(name, baseUrl, "", "model", "BOTH", "LOCAL", 1, true, null, null, null);
    }

    private SettingsService serviceWith(AppProperties props, ProviderConnectivity connectivity) {
        return new SettingsService(repo, props, audit, circuitBreaker, new ProviderToggle(), new ProviderContextWindows(),
                quotaService(), new ProviderThinkingDialects(), connectivity);
    }

    private static ProviderConnectivity.Result checked(boolean reachable, Long latencyMs, Boolean modelListed, String error) {
        return new ProviderConnectivity.Result(reachable, latencyMs, modelListed, error, Instant.now());
    }

    @Test
    @DisplayName("buildView — 화면을 열 때 상태 열은 늘 '확인 중'으로 시작한다(미설정은 그대로): 마지막 확인이 있어도 새로 묻고, 열면서 서버를 부르지 않는다")
    void buildView_providerStatusAlwaysStartsChecking() {
        ProviderConnectivity connectivity = mock(ProviderConnectivity.class);
        when(connectivity.last("a")).thenReturn(Optional.of(checked(true, 12L, true, null)));
        SettingsService svc = serviceWith(propsWithProviderConfigs(List.of(
                localConfig("a", "http://a/v1"), localConfig("b", ""))), connectivity);

        List<SettingsView.ProviderRow> rows = svc.buildView().providers();

        assertThat(rows).extracting(r -> r.connection().state()).containsExactly(
                SettingsView.ProviderConnection.State.CHECKING, SettingsView.ProviderConnection.State.NOT_CONFIGURED);
        verify(connectivity, never()).refresh(any());
    }

    @Test
    @DisplayName("providerRows — 토글·재탐지 뒤의 표는 마지막 확인을 그대로 보여 준다(정상 · 접속불가), 한 번도 안 물었으면 확인 중, 미설정은 묻지 않는다")
    void providerRows_showTheLastCheck() {
        ProviderConnectivity connectivity = mock(ProviderConnectivity.class);
        when(connectivity.last("up")).thenReturn(Optional.of(checked(true, 12L, false, null)));
        when(connectivity.last("down")).thenReturn(Optional.of(checked(false, 3000L, null, "models: ConnectException")));
        when(connectivity.last("never")).thenReturn(Optional.empty());
        SettingsService svc = serviceWith(propsWithProviderConfigs(List.of(
                localConfig("up", "http://a/v1"), localConfig("down", "http://b/v1"),
                localConfig("never", "http://c/v1"), localConfig("unset", " "))), connectivity);

        List<SettingsView.ProviderRow> rows = svc.providerRows();

        SettingsView.ProviderConnection up = rows.get(0).connection();
        assertThat(up.state()).isEqualTo(SettingsView.ProviderConnection.State.OK);
        assertThat(up.latencyMs()).isEqualTo(12L);
        assertThat(up.isModelMissing()).isTrue();
        SettingsView.ProviderConnection down = rows.get(1).connection();
        assertThat(down.state()).isEqualTo(SettingsView.ProviderConnection.State.UNREACHABLE);
        assertThat(down.error()).isEqualTo("models: ConnectException");
        assertThat(rows.get(2).connection().isChecking()).isTrue();
        assertThat(rows.get(3).connection().state()).isEqualTo(SettingsView.ProviderConnection.State.NOT_CONFIGURED);
        verify(connectivity, never()).last("unset");
    }

    @Test
    @DisplayName("refreshProviderConnections — 설정이 갖춰진 프로바이더에게만 묻고, 결과를 반영한 행을 돌려준다")
    void refreshProviderConnections_asksOnlyTheConfiguredProviders() {
        ProviderConnectivity connectivity = mock(ProviderConnectivity.class);
        when(connectivity.last("a")).thenReturn(Optional.of(checked(true, 5L, true, null)));
        SettingsService svc = serviceWith(propsWithProviderConfigs(List.of(
                localConfig("a", "http://a/v1"), localConfig("unset", ""))), connectivity);

        List<SettingsView.ProviderRow> rows = svc.refreshProviderConnections();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AppProperties.ProviderConfig>> targets = ArgumentCaptor.forClass(List.class);
        verify(connectivity).refresh(targets.capture());
        assertThat(targets.getValue()).extracting(AppProperties.ProviderConfig::name).containsExactly("a");
        assertThat(rows.get(0).connection().state()).isEqualTo(SettingsView.ProviderConnection.State.OK);
        assertThat(rows.get(1).connection().state()).isEqualTo(SettingsView.ProviderConnection.State.NOT_CONFIGURED);
    }

    @Test
    @DisplayName("refreshProviderConnections — LOCAL_ONLY 배포에서 화면에 없는 프로바이더는 묻지도 않는다")
    void refreshProviderConnections_followsTheVisibilityRule() {
        ProviderConnectivity connectivity = mock(ProviderConnectivity.class);
        Map<String, String> nameToRole = new LinkedHashMap<>();
        nameToRole.put("local", "LOCAL");
        nameToRole.put("gemini-flash", "NORMAL");
        SettingsService svc = serviceWith(propsWithProvidersOfRoles("LOCAL_ONLY", nameToRole), connectivity);

        svc.refreshProviderConnections();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AppProperties.ProviderConfig>> targets = ArgumentCaptor.forClass(List.class);
        verify(connectivity).refresh(targets.capture());
        assertThat(targets.getValue()).extracting(AppProperties.ProviderConfig::name).containsExactly("local");
    }

    // ── 그룹 제목 옆 표시 · 사라진 응답 예산 행 ────────────────────────────────────────────────────

    @Test
    @DisplayName("buildView — 조회 전용 줄·그룹에는 '재기동 필요' 배지가 없다(고칠 수 없는 값이라 뜻이 없다) — 항목 배지는 리랭커 상태 둘뿐")
    void buildView_readOnlyRowsCarryNoRestartBadge() {
        SettingsView view = service.buildView();

        assertThat(view.groups()).allSatisfy(g -> assertThat(g.note()).as(g.id()).isNull());
        assertThat(view.groups().stream().flatMap(g -> g.items().stream())
                .filter(item -> item.note() != null))
                .allSatisfy(item -> {
                    assertThat(item.label()).isIn("settings.item.rerank-candidates", "settings.item.rerank-top-k");
                    assertThat(item.note()).startsWith("settings.note.reranker-");
                });
    }

    @Test
    @DisplayName("buildView — 연결 카드와 보안 카드의 인증·MCP 줄은 조회 전용이고(요청 제한만 편집 가능), MCP 키는 가린 값만 보인다")
    void buildView_connectionAndSecurityRows() {
        service.setEnvironment(new org.springframework.mock.env.MockEnvironment()
                .withProperty("app.mcp.read-api-key", "secret-read-key-0123456789")
                .withProperty("app.trust-forwarded-for", "true"));
        SettingsView view = service.buildView();
        Map<String, String> security = new LinkedHashMap<>();
        view.groups().stream().filter(g -> g.id().equals("security")).findFirst().orElseThrow()
                .items().forEach(i -> security.put(i.label(), i.value()));

        assertThat(security).containsEntry("settings.item.mcp-read-api-key", "sec***789")
                .containsEntry("settings.item.mcp-admin-api-key", "미설정")
                .containsEntry("settings.item.trust-forwarded-for", "true")
                .containsEntry("settings.item.auth-enabled", Boolean.toString(props.authSafe().enabled()));
        assertThat(security.values()).noneMatch(v -> v.contains("secret-read-key"));
        assertThat(security).containsEntry("settings.item.rate-limit-enabled", Boolean.toString(props.rateLimitSafe().enabled()));
        assertThat(view.groups()).filteredOn(g -> g.id().equals("connection")).singleElement()
                .satisfies(g -> assertThat(g.items()).noneMatch(SettingsView.SettingItem::editable));
        assertThat(view.groups()).filteredOn(g -> g.id().equals("security")).singleElement()
                .satisfies(g -> assertThat(g.items()).filteredOn(SettingsView.SettingItem::editable)
                        .hasSize(7).allMatch(i -> i.key().startsWith("rate-limit.")));
        assertThat(view.groups()).filteredOn(g -> g.id().equals("connection")).singleElement()
                .satisfies(g -> assertThat(g.items()).extracting(SettingsView.SettingItem::label).containsExactly(
                        "settings.item.llm-connect-timeout", "settings.item.llm-read-timeout",
                        "settings.item.llm-default-provider-concurrency",
                        "settings.item.embed-usage-fallback",
                        "settings.item.rerank-max-concurrent", "settings.item.embed-api-key", "settings.item.rerank-api-key",
                        "settings.item.sqlite-vec-entrypoint", "settings.item.chroma-host", "settings.item.chroma-port"));
    }

    @Test
    @DisplayName("buildView — 리랭크 후보 수·최종 컷은 search-top-k 바로 아래 조회 전용으로, 검색이 쓰는 파생값과 같다 (§6.33)")
    void buildView_derivedRerankItemsSitUnderTopKAndMatchWhatSearchUses() {
        List<SettingsView.SettingItem> items = service.buildView().groups().stream()
                .filter(g -> g.id().equals("search_hot")).findFirst().orElseThrow().items();
        int topKIdx = -1;
        for (int i = 0; i < items.size(); i++) if (SettingsKeys.SEARCH_TOP_K.equals(items.get(i).key())) topKIdx = i;
        assertThat(topKIdx).isGreaterThanOrEqualTo(0);

        SettingsView.SettingItem candidates = items.get(topKIdx + 1);
        SettingsView.SettingItem cut = items.get(topKIdx + 2);
        assertThat(candidates.label()).isEqualTo("settings.item.rerank-candidates");
        assertThat(cut.label()).isEqualTo("settings.item.rerank-top-k");
        assertThat(candidates.editable()).isFalse();
        assertThat(cut.editable()).isFalse();
        // 값은 검색이 쓰는 메서드의 값 그대로 — 본문을 따로 계산하지 않았음을 고정한다(top-k 7 → 14 / 5).
        assertThat(candidates.value()).isEqualTo(Integer.toString(props.effectiveRerankCandidates())).isEqualTo("14");
        assertThat(cut.value()).isEqualTo(Integer.toString(props.effectiveRerankTopK())).isEqualTo("5");
        // 리랭커가 꺼져 있다(base() 는 주소가 없다) — 값은 보이되 적용되지 않음을 배지로 알린다.
        assertThat(candidates.note()).isEqualTo("settings.note.reranker-off");
        assertThat(cut.note()).isEqualTo("settings.note.reranker-off");
    }

    @Test
    @DisplayName("buildView — 파생 항목은 search-top-k 를 바꾸면 따라 바뀌고, 리랭커가 동작 중이면 배지가 없다")
    void buildView_derivedRerankItemsFollowTopKAndDropBadgeWhenRerankerRuns() {
        AppProperties.RerankerConfig on = new AppProperties.RerankerConfig("http://h:28095", null, null, null, null);
        AppProperties withReranker = new AppProperties(
                "target/test-no-such-data-dir", 2, 800, 100, 100, 7, 0.0, true, 5, false,
                true, false, 3, null,
                null, null, null, null, null, null, null, null, null, null, null, 2,
                null, 1.0, 60, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, on);
        SettingsService s = new SettingsService(repo, withReranker, audit, circuitBreaker, toggle,
                new ProviderContextWindows(), quotaService());
        s.init();
        s.update(SettingsKeys.SEARCH_TOP_K, "20");

        List<SettingsView.SettingItem> derived = s.buildView().groups().stream()
                .filter(g -> g.id().equals("search_hot")).flatMap(g -> g.items().stream())
                .filter(i -> i.label().equals("settings.item.rerank-candidates")
                        || i.label().equals("settings.item.rerank-top-k")).toList();
        assertThat(derived).extracting(SettingsView.SettingItem::value).containsExactly("40", "14");
        assertThat(derived).allMatch(i -> i.note() == null);
    }

    @Test
    @DisplayName("update — 재검색 문턱은 음수도 받고(-20~20), 검색 횟수는 1~5 만 받는다 (§6.33)")
    void update_searchLoopKeys() {
        service.update(SettingsKeys.SEARCH_RERANK_MIN_SCORE, "-1.5");
        assertThat(props.searchRerankMinScoreSafe()).isEqualTo(-1.5);
        service.update(SettingsKeys.SEARCH_MAX_ATTEMPTS, "2");
        assertThat(props.searchMaxAttemptsSafe()).isEqualTo(2);

        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_RERANK_MIN_SCORE, "25"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_MAX_ATTEMPTS, "0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.SEARCH_MAX_ATTEMPTS, "6"))
                .isInstanceOf(IllegalArgumentException.class);

        service.reset(SettingsKeys.SEARCH_MAX_ATTEMPTS);
        assertThat(props.searchMaxAttemptsSafe()).isEqualTo(3);
    }

    @Test
    @DisplayName("buildView — 'LLM 튜닝' 그룹에는 읽기 전용 '응답 예산' 파생 행이 없다(생각 수준 카드의 계산 근거로 옮겼다)")
    void buildView_llmTuningHasNoAnswerBudgetRows() {
        SettingsView.SettingGroup llm = service.buildView().groups().stream()
                .filter(g -> g.id().equals("llm_hot")).findFirst().orElseThrow();

        // 조회 전용 행은 기동 때 굳는 Tool 선택 하나뿐이다(배지 없음 — 바꾸는 곳은 「기동 설정」 카드)
        assertThat(llm.items()).filteredOn(i -> !i.editable()).extracting(SettingsView.SettingItem::label)
                .containsExactly("settings.item.agent-enabled");
        assertThat(llm.items()).extracting(SettingsView.SettingItem::label)
                .noneMatch(label -> label.contains("mode-budget"));
    }

    // ── 운영 카드: 로그 수준 · DB 백업 · 조회 전용 대화 설정 ─────────────────────────────────────────

    @Test
    @DisplayName("로그 수준 — 저장하면 두 로거에 즉시 걸리고(대소문자 무관, 대문자로 저장), 기본값으로 되돌리면 각 로거의 설정값으로 돌아간다")
    void logLevel_appliesToTheThreeLoggersAndResetsToConfigured() {
        org.springframework.mock.env.MockEnvironment env = new org.springframework.mock.env.MockEnvironment()
                .withProperty("logging.level.com.example.ragagent", "INFO")
                .withProperty("logging.level.org.springframework.ai.openai", "WARN");
        service.setEnvironment(env);
        Logger app = com.example.ragagent.LogbackTestSupport.logger("com.example.ragagent");
        Logger openai = com.example.ragagent.LogbackTestSupport.logger("org.springframework.ai.openai");
        Level appBefore = app.getLevel();
        Level openaiBefore = openai.getLevel();
        try {
            assertThat(service.editableItem(SettingsKeys.LOGGING_LEVEL).value()).isEqualTo("INFO");
            assertThat(service.editableItem(SettingsKeys.LOGGING_LEVEL).choices())
                    .containsExactly("TRACE", "DEBUG", "INFO", "WARN", "ERROR");

            assertThat(service.update(SettingsKeys.LOGGING_LEVEL, "debug")).isEqualTo("DEBUG");
            assertThat(repo.store).containsEntry(SettingsKeys.LOGGING_LEVEL, "DEBUG");
            assertThat(app.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(openai.getLevel()).isEqualTo(Level.DEBUG);
            assertThatThrownBy(() -> service.update(SettingsKeys.LOGGING_LEVEL, "verbose"))
                    .isInstanceOf(IllegalArgumentException.class);

            service.reset(SettingsKeys.LOGGING_LEVEL);
            assertThat(app.getLevel()).isEqualTo(Level.INFO);
            assertThat(openai.getLevel()).isEqualTo(Level.WARN);
            assertThat(service.editableItem(SettingsKeys.LOGGING_LEVEL).value()).isEqualTo("INFO");
        } finally {
            app.setLevel(appBefore);
            openai.setLevel(openaiBefore);
        }
    }

    @Test
    @DisplayName("DB 백업 — 켜기·보관 개수는 저장 즉시 AppProperties.hotBool/hotInt 로 읽히고, 없으면 설정값(app.backup.*)")
    void backupKnobs_areHot() {
        service.setEnvironment(new org.springframework.mock.env.MockEnvironment()
                .withProperty("app.backup.enabled", "true").withProperty("app.backup.keep", "9"));
        assertThat(service.editableItem(SettingsKeys.BACKUP_KEEP).value()).isEqualTo("9");

        service.update(SettingsKeys.BACKUP_ENABLED, "false");
        service.update(SettingsKeys.BACKUP_KEEP, "3");
        assertThat(AppProperties.hotBool(SettingsKeys.BACKUP_ENABLED, true)).isFalse();
        assertThat(AppProperties.hotInt(SettingsKeys.BACKUP_KEEP, 7)).isEqualTo(3);
        assertThatThrownBy(() -> service.update(SettingsKeys.BACKUP_KEEP, "0")).isInstanceOf(IllegalArgumentException.class);

        service.reset(SettingsKeys.BACKUP_KEEP);
        assertThat(AppProperties.hotInt(SettingsKeys.BACKUP_KEEP, 7)).isEqualTo(7);
        assertThat(service.editableItem(SettingsKeys.BACKUP_KEEP).value()).isEqualTo("9");
    }

    @Test
    @DisplayName("요청 제한 — 일곱 값 모두 저장 즉시 rateLimitSafe() 에 반영되고, 기본 한도는 관리자가 되돌리러 들어올 수 있게 60 아래로 못 낮춘다")
    void rateLimitKnobs_areHot() {
        AppProperties.RateLimitConfig before = props.rateLimitSafe();

        service.update(SettingsKeys.RATE_LIMIT_ENABLED, "true");
        service.update(SettingsKeys.RATE_LIMIT_CHAT, "11");
        service.update(SettingsKeys.RATE_LIMIT_UPLOAD, "12");
        service.update(SettingsKeys.RATE_LIMIT_SYNC, "13");
        service.update(SettingsKeys.RATE_LIMIT_IMAGE, "140");
        service.update(SettingsKeys.RATE_LIMIT_DEFAULT, "150");
        service.update(SettingsKeys.RATE_LIMIT_MCP, "16");
        assertThat(props.rateLimitSafe()).isEqualTo(new AppProperties.RateLimitConfig(true, 11, 12, 13, 140, 150, 16));
        assertThat(service.editableItem(SettingsKeys.RATE_LIMIT_MCP).value()).isEqualTo("16");

        assertThatThrownBy(() -> service.update(SettingsKeys.RATE_LIMIT_DEFAULT, "59")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.RATE_LIMIT_CHAT, "0")).isInstanceOf(IllegalArgumentException.class);

        for (String key : SettingsKeys.HOT_EDITABLE) if (key.startsWith("rate-limit.")) service.reset(key);
        assertThat(props.rateLimitSafe()).isEqualTo(before);
    }

    @Test
    @DisplayName("SSE 타임아웃 둘과 문서 백업 보관 일수 — 저장 즉시 소비자가 읽는 접근자에 반영되고, 되돌리면 설정값")
    void timeoutsAndRetention_areHot() {
        long idle = props.sseIdleTimeoutMs(), total = props.sseTimeoutMs();
        int days = props.uploadSafe().backupRetentionDaysOrZero();

        service.update(SettingsKeys.SSE_IDLE_TIMEOUT, "600");
        service.update(SettingsKeys.SSE_TIMEOUT, "9600");
        service.update(SettingsKeys.BACKUP_RETENTION_DAYS, "0");
        assertThat(props.sseIdleTimeoutMs()).isEqualTo(600_000L);
        assertThat(props.sseTimeoutMs()).isEqualTo(9_600_000L);
        assertThat(props.uploadSafe().backupRetentionDaysOrZero()).isZero();   // 0 = 기간으로는 지우지 않음
        assertThat(service.editableItem(SettingsKeys.SSE_TIMEOUT).value()).isEqualTo("9600");

        assertThatThrownBy(() -> service.update(SettingsKeys.SSE_IDLE_TIMEOUT, "0")).isInstanceOf(IllegalArgumentException.class);

        service.reset(SettingsKeys.SSE_IDLE_TIMEOUT);
        service.reset(SettingsKeys.SSE_TIMEOUT);
        service.reset(SettingsKeys.BACKUP_RETENTION_DAYS);
        assertThat(props.sseIdleTimeoutMs()).isEqualTo(idle);
        assertThat(props.sseTimeoutMs()).isEqualTo(total);
        assertThat(props.uploadSafe().backupRetentionDaysOrZero()).isEqualTo(days);
    }

    @Test
    @DisplayName("감사 로그 — 끄는 변경은 스위치와 무관하게 남기고(logAlways), 다시 켜는 변경은 보통의 기록이다")
    void auditSwitch_recordsItsOwnTurningOff() {
        assertThat(props.auditSafe().enabled()).isTrue();

        service.update(SettingsKeys.AUDIT_ENABLED, "false");
        assertThat(props.auditSafe().enabled()).isFalse();
        verify(audit).logAlways("settings.update", SettingsKeys.AUDIT_ENABLED, Map.of("from", "true", "to", "false"));
        verify(audit, never()).log(any(), eq(SettingsKeys.AUDIT_ENABLED), anyMap());

        service.reset(SettingsKeys.AUDIT_ENABLED);
        assertThat(props.auditSafe().enabled()).isTrue();
        verify(audit).log("settings.reset", SettingsKeys.AUDIT_ENABLED, Map.of("from", "false", "to", "true"));
    }

    @Test
    @DisplayName("대화 설정 — 저장 즉시 소비자가 읽는 접근자에 반영된다(재시도 · 이력 턴 · 요약 셋 · 자리 대기)")
    void chatKnobs_areHot() {
        service.update(SettingsKeys.MAX_RETRY_COUNT, "0");
        service.update(SettingsKeys.MEMORY_FETCH_LIMIT_TURNS, "30");
        service.update(SettingsKeys.SUMMARY_MAX_CACHED_THREADS, "20");
        service.update(SettingsKeys.SUMMARY_MAX_SUMMARY_CHARS, "3000");
        service.update(SettingsKeys.SUMMARY_RECENT_RAW_TURNS, "4");
        service.update(SettingsKeys.LLM_PERMIT_WAIT_TIMEOUT, "90");

        assertThat(props.maxRetryCountSafe()).isZero();
        assertThat(props.memorySafe().fetchLimitTurns()).isEqualTo(30);
        assertThat(props.summarySafe()).satisfies(c -> {
            assertThat(c.maxCachedThreads()).isEqualTo(20);
            assertThat(c.maxSummaryChars()).isEqualTo(3000);
            assertThat(c.recentRawTurns()).isEqualTo(4);
        });
        assertThat(props.llmSafe().permitWaitTimeoutSeconds()).isEqualTo(90);
        assertThatThrownBy(() -> service.update(SettingsKeys.MAX_RETRY_COUNT, "5")).isInstanceOf(IllegalArgumentException.class);

        service.reset(SettingsKeys.MAX_RETRY_COUNT);
        assertThat(props.maxRetryCountSafe()).isEqualTo(props.maxRetryCount());
    }

    @Test
    @DisplayName("질문 최대 글자 수 — 화면 값은 QuestionLimit 과 같은 범위로 누른 값이고, 저장하면 QuestionLimit 이 바로 그 값을 쓴다")
    void maxQuestionChars_isWhatQuestionLimitUses() {
        service.setEnvironment(new org.springframework.mock.env.MockEnvironment().withProperty("app.chat.max-question-chars", "200"));
        assertThat(service.editableItem(SettingsKeys.CHAT_MAX_QUESTION_CHARS).value()).isEqualTo("500");
        QuestionLimit limit = new QuestionLimit(200, null, null, null, props);
        assertThat(limit.configuredMax()).isEqualTo(500);

        service.update(SettingsKeys.CHAT_MAX_QUESTION_CHARS, "20000");
        assertThat(limit.configuredMax()).isEqualTo(20_000);
    }

    @Test
    @DisplayName("용량 — 단위를 붙여 받고(20gb → 20GB), 0 은 무제한, 단위 없는 숫자는 거절한다(20바이트 상한이 되어 업로드가 다 막힌다)")
    void sizeSettings() {
        assertThat(service.update(SettingsKeys.UPLOAD_MAX_TOTAL_SIZE, " 20 gb ")).isEqualTo("20GB");
        assertThat(props.uploadSafe().maxTotalBytes()).isEqualTo(20L << 30);
        assertThat(service.update(SettingsKeys.UPLOAD_MAX_TOTAL_SIZE, "0")).isEqualTo("0");
        assertThat(props.uploadSafe().hasLimit()).isFalse();
        assertThat(service.update(SettingsKeys.BACKUP_MAX_SIZE, "512MB")).isEqualTo("512MB");
        assertThat(props.uploadSafe().backupMaxBytes()).isEqualTo(512L << 20);
        for (String bad : new String[] {"20", "20KB", "1.5GB", "-1GB", "1234567GB", "GB"}) {
            assertThatThrownBy(() -> service.update(SettingsKeys.UPLOAD_MAX_TOTAL_SIZE, bad)).as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(service.editableItem(SettingsKeys.BACKUP_MAX_SIZE).type()).isEqualTo("size");

        service.reset(SettingsKeys.BACKUP_MAX_SIZE);
        assertThat(service.editableItem(SettingsKeys.BACKUP_MAX_SIZE).value()).isEqualTo("2GB");   // 출하 기본값
        assertThat(SettingsService.sizeText(1536L << 20)).isEqualTo("1536MB");
        assertThat(SettingsService.sizeText(500)).isEqualTo("500B");
    }

    @Test
    @DisplayName("코드 블록 기본 언어 — java·bash·sql 만 받고 저장 즉시 반영")
    void codeLanguage_isHot() {
        assertThat(service.update(SettingsKeys.MD_DEFAULT_CODE_LANGUAGE, "SQL")).isEqualTo("sql");
        assertThat(props.mdCorrectionDefaultCodeLanguageSafe()).isEqualTo("sql");
        assertThatThrownBy(() -> service.update(SettingsKeys.MD_DEFAULT_CODE_LANGUAGE, "python")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("maskSecret — 앞뒤 3글자만 보이고 가운데 ***, 6글자 이하는 *** 만, 없으면 미설정")
    void maskSecret_showsOnlyTheEnds() {
        assertThat(SettingsService.maskSecret("abcdefghijklmnop")).isEqualTo("abc***nop");
        assertThat(SettingsService.maskSecret("  abcdefg  ")).isEqualTo("abc***efg");
        assertThat(SettingsService.maskSecret("abcdef")).isEqualTo("***");
        assertThat(SettingsService.maskSecret("")).isEqualTo("미설정");
        assertThat(SettingsService.maskSecret(null)).isEqualTo("미설정");
    }

    @Test
    @DisplayName("forViewer — 비관리자에게는 관리자 전용 그룹(외부 서버 연결 포함)과 키 줄이 빠진다")
    void forViewer_dropsKeyRowsForNonAdmins() {
        service.setEnvironment(new org.springframework.mock.env.MockEnvironment()
                .withProperty("app.embedding.api-key", "embed-key-123456"));
        SettingsView full = service.buildView();
        SettingsView guest = full.forViewer(false);

        assertThat(full.forViewer(true)).isSameAs(full);
        assertThat(guest.groups()).extracting(SettingsView.SettingGroup::id)
                .doesNotContain("indexing", "conversion", "operations", "connection", "security")
                .contains("search_fixed", "cache");
        assertThat(guest.groups().stream().flatMap(g -> g.items().stream()))
                .extracting(SettingsView.SettingItem::label)
                .doesNotContain("settings.item.embed-api-key", "settings.item.rerank-api-key", "settings.item.chroma-host");
        assertThat(full.groups().stream().flatMap(g -> g.items().stream())
                .filter(i -> i.label().equals("settings.item.embed-api-key")).findFirst().orElseThrow().value())
                .isEqualTo("emb***456");
    }

    @Test
    @DisplayName("ui.readiness-muted — 기능 id 집합: 목록 순서·중복 없이 저장, 모르는 id·빈 값은 400, 지우면 빈 값")
    void readinessMutedIdSet() {
        assertThat(service.update(SettingsKeys.UI_READINESS_MUTED, " rag, chat ,rag")).isEqualTo("chat,rag");
        assertThat(AppProperties.hotString(SettingsKeys.UI_READINESS_MUTED, "")).isEqualTo("chat,rag");
        assertThatThrownBy(() -> service.update(SettingsKeys.UI_READINESS_MUTED, "chat,bogus"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.update(SettingsKeys.UI_READINESS_MUTED, " , "))
                .isInstanceOf(IllegalArgumentException.class);
        service.reset(SettingsKeys.UI_READINESS_MUTED);
        assertThat(AppProperties.hotString(SettingsKeys.UI_READINESS_MUTED, "")).isEmpty();
    }
}
