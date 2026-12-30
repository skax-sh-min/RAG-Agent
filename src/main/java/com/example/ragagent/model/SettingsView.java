package com.example.ragagent.model;

import java.util.List;

/**
 * Backend-agnostic model for the {@code /settings} page. Built by
 * {@code SettingsService.buildView()} from the effective {@code AppProperties} values (overrides
 * already applied), the registered LLM providers, and the circuit-breaker state.
 */
public record SettingsView(
        List<ProviderRow> providers,
        String defaultRoutingMode,
        String temperature,
        String maxTokens,
        String embeddingModel,
        String embeddingBaseUrl,
        String embeddingDimensions,
        String vectorStoreType,
        List<SettingGroup> groups,
        String rerankerModel,
        String rerankerBaseUrl,
        List<EndpointRow> embeddingEndpoints,   // 임베딩 서버의 주소별 접속 확인 — 주소가 없으면 "-" 한 줄(미설정)
        List<EndpointRow> rerankerEndpoints     // 리랭커 서버의 주소별 접속 확인
) {

    /** 리랭커 필드가 없던 시절의 생성자 — 리랭커 줄은 꺼짐("-")으로 그려진다. */
    public SettingsView(List<ProviderRow> providers, String defaultRoutingMode, String temperature, String maxTokens,
                        String embeddingModel, String embeddingBaseUrl, String embeddingDimensions,
                        String vectorStoreType, List<SettingGroup> groups) {
        this(providers, defaultRoutingMode, temperature, maxTokens, embeddingModel, embeddingBaseUrl,
                embeddingDimensions, vectorStoreType, groups, "-", "-", List.of(), List.of());
    }

    /**
     * 관리자에게만 보이는 그룹 — 문서 처리 · 접속·보안 · 운영 메뉴의 카드 전부. {@code /settings} 는
     * 게스트에게도 열리지만 이들은 운영자의 관심사이고, 배포의 내부 주소·방어 설정을 드러낸다. 템플릿이 숨기는 것이 아니라 컨트롤러가
     * {@link #forViewer(boolean)} 로 <b>모델에서 뺀다</b> — 그래야 HTML 에도 실리지 않는다.
     */
    public static final java.util.Set<String> ADMIN_ONLY_GROUPS =
            java.util.Set.of("indexing", "conversion", "backup", "logging", "storage", "launcher", "security", "rate_limit");

    /**
     * 관리자에게만 보이는 줄 — 키(가린 값이라도). 지금은 모두 관리자 전용 그룹(app-launcher)에 있지만
     * 그 그룹이 바뀌어도 새지 않게 줄 단위로도 적는다.
     */
    public static final java.util.Set<String> ADMIN_ONLY_ITEMS = java.util.Set.of(
            "settings.item.launcher-token");

    /** 보는 사람에게 맞춘 화면 — 관리자면 그대로, 아니면 {@link #ADMIN_ONLY_GROUPS} 와 {@link #ADMIN_ONLY_ITEMS} 를 뺀 사본. */
    public SettingsView forViewer(boolean admin) {
        if (admin) return this;
        List<SettingGroup> visible = groups.stream()
                .filter(g -> !ADMIN_ONLY_GROUPS.contains(g.id()))
                .map(g -> new SettingGroup(g.id(), g.title(),
                        g.items().stream().filter(i -> !ADMIN_ONLY_ITEMS.contains(i.label())).toList(), g.note()))
                .toList();
        return new SettingsView(providers, defaultRoutingMode, temperature, maxTokens, embeddingModel, embeddingBaseUrl,
                embeddingDimensions, vectorStoreType, visible, rerankerModel, rerankerBaseUrl, embeddingEndpoints,
                rerankerEndpoints);
    }

    /** 임베딩·리랭커 표의 주소 한 줄 — 주소와 그 주소의 마지막 접속 확인. */
    public record EndpointRow(String url, ProviderConnection connection) {}

    /** 이 메뉴에 놓이는 그룹 — 순서는 {@link #groups()} 그대로. 비관리자의 사본({@link #forViewer})에서는 빌 수 있고, 그러면 메뉴도 나오지 않는다. */
    public List<SettingGroup> groupsIn(String menu) {
        return groups.stream().filter(g -> menu.equals(g.menu())).toList();
    }

    /**
     * One registered chat/vision LLM provider. API keys are never included.
     *
     * @param baseUrl    the configured endpoint address (not a secret — safe to display)
     * @param configured true when this provider passes {@code AppProperties.ProviderConfig#isEnabled()}
     *                   (LlmConfig's actual G1+G2 registration gate) — false means it was never wired
     *                   up as a live {@code LlmProvider} regardless of what its api-key/toggle look like
     * @param enabled    false when an operator has disabled this provider at runtime (§A) — routing skips
     *                   it until re-enabled or the app restarts (the toggle is in-memory/volatile)
     * @param contextWindow 이 프로바이더의 컨텍스트 창 표시 문자열 — {@code "8,192 (탐지됨)"} /
     *                   {@code "16,384 (설정됨)"} / {@code "미탐지 (입력 제한 없음)"}(모름).
     *                   <b>미탐지가 정보다</b>: 숫자를 지어 보이지 않는다 — 선언도 탐지도 없다는 뜻이고, 그 상태에서는 입력 예산을 짤 근거가 없어
     *                   {@code max-tokens} 보정도 돌지 않는다. 기동 로그의 {@code ctx=?} 와 같은 값이다
     * @param thinking   "생각 제어" 열의 재료 — 등록되지 않은 프로바이더는 {@code null}(= {@link ThinkingControl#UNKNOWN})
     * @param connection "상태" 열 — 설정(미설정)과 서버에 실제로 물어본 결과(접속불가 · 정상). {@code null} 이면 설정이 갖춰졌느냐로 정한다
     * @param edit       화면의 프로바이더 편집({@code ProviderCatalog})이 이 행에 대해 아는 것 — 출처·재기동 대기·기동 검증 실패.
     *                   {@code null} = 편집 기능이 없는 구성(테스트)이라 properties 그대로로 그린다
     */
    public record ProviderRow(
            String name,
            String role,
            int priority,
            String model,
            String baseUrl,
            boolean configured,
            boolean blocked,
            String blockedUntil,
            boolean enabled,
            String contextWindow,
            ProviderThinking thinking,
            ProviderConnection connection,
            ProviderEdit edit
    ) {
        /** 접속 확인 없이 만드는 호출부(테스트 포함)는 설정이 갖춰졌으면 "확인 중", 아니면 "미설정" 이다. */
        public ProviderRow {
            if (connection == null) {
                connection = configured ? ProviderConnection.pending() : ProviderConnection.notConfigured();
            }
            if (edit == null) edit = ProviderEdit.untouched();
        }

        /** 편집 열이 생기기 전부터 있던 호출부(테스트 포함)를 위한 편의 생성자. */
        public ProviderRow(String name, String role, int priority, String model, String baseUrl,
                           boolean configured, boolean blocked, String blockedUntil, boolean enabled,
                           String contextWindow, ProviderThinking thinking, ProviderConnection connection) {
            this(name, role, priority, model, baseUrl, configured, blocked, blockedUntil, enabled, contextWindow,
                    thinking, connection, null);
        }

        /** 접속 확인 열이 생기기 전부터 있던 호출부(테스트 포함)를 위한 편의 생성자. */
        public ProviderRow(String name, String role, int priority, String model, String baseUrl,
                           boolean configured, boolean blocked, String blockedUntil, boolean enabled,
                           String contextWindow, ProviderThinking thinking) {
            this(name, role, priority, model, baseUrl, configured, blocked, blockedUntil, enabled, contextWindow,
                    thinking, null, null);
        }

        /** 생각 제어 열 없이 만드는 형태 — 이 열이 생기기 전부터 있던 호출부(테스트 포함)를 위한 편의 생성자. */
        public ProviderRow(String name, String role, int priority, String model, String baseUrl,
                           boolean configured, boolean blocked, String blockedUntil, boolean enabled,
                           String contextWindow) {
            this(name, role, priority, model, baseUrl, configured, blocked, blockedUntil, enabled, contextWindow,
                    null, null, null);
        }

        /** 지금 돌고 있지 않은 행인가(재기동하면 추가될 것 · 화면에서 삭제한 것) — 토글·상태·생각 제어 칸이 그 행에는 의미가 없다. */
        public boolean notRunning() {
            return edit.pending() == ProviderEdit.Pending.ADD || removed();
        }

        /** 화면에서 삭제한 행인가 — 할 수 있는 것은 [되돌리기] 뿐이다. */
        public boolean removed() {
            return edit.pending() == ProviderEdit.Pending.REMOVED;
        }

        /** "생각 제어" 열의 3단계 — 호출 지점별 생각 수준 설정이 이 프로바이더로 가는 요청에 실리는가. */
        public ThinkingControl thinkingControl() {
            return thinking == null ? ThinkingControl.UNKNOWN : thinking.control();
        }
    }

    /**
     * 화면의 프로바이더 편집({@code ProviderCatalog})이 표의 한 행에 대해 아는 것.
     *
     * @param origin         이 정의가 어디서 왔는가 — properties 그대로 · 화면에서 고침 · 화면에서 추가
     * @param pending        다음 기동에 일어날 일 — 없음 · 바뀜 · 추가 · 삭제. {@code REMOVED} 는 이미 삭제돼 돌지 않는 것
     * @param pendingFields  바뀌는 칸({@code pending == CHANGE}) — {@code base-url}·{@code model}·{@code type}·{@code role}·{@code priority}
     * @param startupFailure 지난 기동에서 화면 값으로 검증에 실패해 properties 값으로 떨어졌다면 그 사유, 아니면 {@code null}
     * @param manualContext  화면에서 넣은 컨텍스트(토큰, 저장 즉시 반영 중) — 없으면 {@code null}
     * @param keyName        쓰는 API 키의 이름(다음 기동 기준) — 관리자에게만 그린다. 키를 쓰지 않으면 {@code null}
     */
    public record ProviderEdit(Origin origin, Pending pending, List<String> pendingFields, String startupFailure,
                               Integer manualContext, String keyName) {

        public ProviderEdit(Origin origin, Pending pending, List<String> pendingFields, String startupFailure,
                            Integer manualContext) {
            this(origin, pending, pendingFields, startupFailure, manualContext, null);
        }

        public enum Origin { PROPERTIES, EDITED, ADDED }

        public enum Pending { NONE, CHANGE, ADD, DELETE, REMOVED }

        public ProviderEdit {
            pendingFields = pendingFields == null ? List.of() : List.copyOf(pendingFields);
        }

        /** properties 그대로, 대기도 실패도 없다. */
        public static ProviderEdit untouched() {
            return new ProviderEdit(Origin.PROPERTIES, Pending.NONE, List.of(), null, null);
        }

        /** [되돌리기] 를 보일까 — 화면에 남긴 것이 있을 때만. */
        public boolean revertible() {
            return origin != Origin.PROPERTIES;
        }
    }

    /**
     * 프로바이더 표의 "상태" 열 — 설정(미설정)과 서버에 실제로 물어본 결과(접속불가 · 정상)를 합친 3단계에, 아직 묻지 않았거나
     * 묻는 중인 "확인 중" 이 하나 더 있다. 화면을 열 때는 늘 "확인 중" 으로 시작하고, 확인이 끝나면 칸만 바꿔 끼운다
     * ({@code GET /settings/llm-status}) — 죽은 서버의 연결 타임아웃이 페이지 전체를 붙잡지 않게.
     *
     * @param latencyMs   모델 목록 API 가 응답하기까지 걸린 시간 — 정상일 때 설명에 쓴다
     * @param modelListed 설정한 모델이 서버의 목록에 있는가({@code null} = 목록을 읽지 못했다). 3단계를 바꾸지 않고 설명에만 쓴다
     * @param error       접속하지 못한 사유 한 줄 — 접속불가일 때 설명에 쓴다
     */
    public record ProviderConnection(State state, Long latencyMs, Boolean modelListed, String error, String servedModel) {

        /** 서버의 실제 모델 id 를 모르는 상태(확인 중·접속 불가·이전 호출부). */
        public ProviderConnection(State state, Long latencyMs, Boolean modelListed, String error) {
            this(state, latencyMs, modelListed, error, null);
        }

        /** 같은 상태에 서버가 보고한 실제 모델 id 를 얹는다 — 모델 칸의 풍선이 읽는다. */
        public ProviderConnection withServedModel(String model) {
            return new ProviderConnection(state, latencyMs, modelListed, error, model);
        }

        public enum State {
            /** 주소나 키가 없어 등록되지 않았다 — 물어볼 곳이 없다. */
            NOT_CONFIGURED,
            /** 아직 묻지 않았거나 묻는 중이다. */
            CHECKING,
            /** 모델 목록 API 가 응답하지 않았다(연결 거부 · 타임아웃 · HTTP 오류). */
            UNREACHABLE,
            /** 모델 목록 API 가 응답했다. */
            OK
        }

        private static final ProviderConnection NOT_CONFIGURED_CONNECTION = new ProviderConnection(State.NOT_CONFIGURED, null, null, null);
        private static final ProviderConnection PENDING_CONNECTION = new ProviderConnection(State.CHECKING, null, null, null);

        public static ProviderConnection notConfigured() {
            return NOT_CONFIGURED_CONNECTION;
        }

        public static ProviderConnection pending() {
            return PENDING_CONNECTION;
        }

        public static ProviderConnection reachable(Long latencyMs, Boolean modelListed) {
            return new ProviderConnection(State.OK, latencyMs, modelListed, null);
        }

        /** 주소가 여럿인 서버(임베딩·리랭커)에서 일부만 닿은 경우 — {@code partialFailure} 는 안 닿은 주소와 사유. */
        public static ProviderConnection reachable(Long latencyMs, Boolean modelListed, String partialFailure) {
            return new ProviderConnection(State.OK, latencyMs, modelListed, partialFailure);
        }

        public static ProviderConnection unreachable(String error) {
            return new ProviderConnection(State.UNREACHABLE, null, null, error);
        }

        public boolean isChecking() {
            return state == State.CHECKING;
        }

        /** 서버는 응답했는데 설정한 모델이 목록에 없다 — "정상" 칸의 설명에 덧붙는다. */
        public boolean isModelMissing() {
            return Boolean.FALSE.equals(modelListed);
        }
    }

    /**
     * "생각 제어" 열의 3단계 — 호출 지점별 생각 수준({@code app.llm.thinking.*})이 이 프로바이더로 가는 요청에 <b>실리는가</b>.
     * 서버가 그 필드를 알아듣는지는 이 앱이 알 수 없다(알아듣는 서버에 실었다는 것까지가 이 열의 말이다).
     */
    public enum ThinkingControl {
        /** 요청마다 생각 제어 필드를 실어 호출 지점별 설정을 서버에 알린다. */
        APPLIED,
        /** 아무것도 싣지 않는다(지정하지 않은 원격 서버이거나, 서버가 필드를 거부해 뺐다) — 생각 여부는 서버의 자체 설정이 정한다. */
        SERVER,
        /** 알 수 없다 — 등록되지 않은 프로바이더라 요청 자체가 가지 않는다. */
        UNKNOWN
    }

    /**
     * 한 프로바이더가 생각 수준을 어떻게 받는가(PLAN §6.29 ⑦-나) — 관리자에게만 보이는 "생각 제어" 열의 재료다.
     *
     * @param configured 설정에 적힌 값. {@code AUTO} 면 화면이 "자동(AUTO)" 이라고 함께 적는다 — 어느 쪽을 골랐는지가 곧 운영자의 의도다
     * @param resolved   실제로 쓰는 값({@code AUTO} 가 풀린 것)
     * @param support    그 서버가 구분해서 알아듣는 수준의 폭
     * @param field      싣는 본문 필드 — 싣지 않으면 {@code null}
     * @param rejected   서버가 거부해 이 프로세스가 다시는 싣지 않기로 한 필드 — 재시작하면 초기화된다
     */
    public record ProviderThinking(com.example.ragagent.llm.ThinkingDialect configured,
                                   com.example.ragagent.llm.ThinkingDialect resolved,
                                   com.example.ragagent.llm.ThinkingDialect.Support support,
                                   String field, java.util.Set<String> rejected) {

        public boolean auto() {
            return configured == com.example.ragagent.llm.ThinkingDialect.AUTO;
        }

        public boolean hasRejected() {
            return rejected != null && !rejected.isEmpty();
        }

        /**
         * 실제 전송과 같은 함수로 가른다 — dialect 가 만드는 값에서 서버가 거부한 필드를 뺀 뒤({@code ProviderThinkingDialects#wireFor}
         * 와 같은 식) 아무것도 남지 않으면 서버가 정하고, 남으면 우리가 정한다. 필드 이름을 문자열로 비교하는 두 번째 규칙을
         * 두지 않는다.
         */
        public ThinkingControl control() {
            var wire = resolved.wire(com.example.ragagent.llm.ThinkingLevel.OFF)
                    .without(rejected == null ? java.util.Set.of() : rejected);
            return wire.sent() == com.example.ragagent.llm.ThinkingWire.Sent.NOTHING
                    ? ThinkingControl.SERVER : ThinkingControl.APPLIED;
        }

        /** 메시지 키 — {@code settings.thinking.support.on-off} 처럼. */
        public String supportKey() {
            return "settings.thinking.support." + support.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    /**
     * A titled group of settings on the page (e.g. "검색 튜닝 (핫 수정)").
     *
     * @param note 제목 옆에 붙이는 표시의 메시지 키(nullable) — "재기동 필요" 처럼 그룹 전체에 해당하는 말. 예전에는 항목마다
     *             붙였는데, 같은 말이 줄마다 반복돼 오히려 어느 값이 그런지 읽히지 않았다
     */
    public record SettingGroup(String id, String title, List<SettingItem> items, String note) {
        public SettingGroup(String id, String title, List<SettingItem> items) {
            this(id, title, items, null);
        }

        /** 이 그룹이 놓이는 메뉴({@code settings.html} 의 {@code data-menu}). 모르는 그룹은 어디에도 그려지지 않는다. */
        public String menu() {
            return switch (id) {
                case "llm_hot" -> "llm";
                case "search_hot", "rerank" -> "search";
                case "indexing", "conversion" -> "documents";
                case "security", "rate_limit" -> "security";
                case "backup", "logging", "storage", "launcher" -> "operations";
                case "ui_hot" -> "screen";
                default -> "";
            };
        }

        /** 이 카드 아래에 놓을 기동 설정 묶음({@code BootSettingCatalog.GROUPS}) — 없으면 {@code null}. */
        public String bootSection() {
            return switch (id) {
                case "llm_hot" -> "llm";
                case "search_hot" -> "search";
                case "conversion", "security", "rerank", "backup", "logging" -> id;
                default -> null;
            };
        }

    }

    /**
     * A single setting row.
     *
     * @param key        override key ({@link com.example.ragagent.config.SettingsKeys}) when editable, else null
     * @param label      human-readable label
     * @param value      effective value as a string (override applied)
     * @param type       input type hint: {@code "number"} | {@code "bool"} | {@code "text"}
     * @param editable   true → hot-editable (renders an input); false → read-only
     * @param overridden true → a persisted override is currently active for this key
     * @param note       restart-required reason or other note (nullable)
     * @param min        numeric lower bound (nullable / number type only)
     * @param max        numeric upper bound (nullable / number type only)
     * @param step       numeric input step (nullable / number type only)
     * @param tooltip    i18n key for a hover explanation (nullable) — 값 열이 좁아 한 줄로는
     *                   담을 수 없는 계산 근거·적용 범위를 여기에 둔다
     * @param choices    {@code "choice"} 행의 허용 값(그 순서로 선택 상자에 그린다). 다른 행은 빈 목록
     */
    public record SettingItem(
            String key,
            String label,
            String value,
            String type,
            boolean editable,
            boolean overridden,
            String note,
            Double min,
            Double max,
            Double step,
            String tooltip,
            List<String> choices
    ) {
        public SettingItem {
            choices = choices == null ? List.of() : List.copyOf(choices);
        }

        /** 선택지가 없는 행(대다수) — 선택지 필드를 더하면서 기존 호출부를 흔들지 않게. */
        public SettingItem(String key, String label, String value, String type,
                           boolean editable, boolean overridden, String note,
                           Double min, Double max, Double step, String tooltip) {
            this(key, label, value, type, editable, overridden, note, min, max, step, tooltip, List.of());
        }

        /**
         * 툴팁 없는 행(대다수)을 위한 편의 생성자 — {@code SourceRef} 의 5/8/11-인자 생성자와 같은
         * 선례다. 툴팁은 값 열에 담을 수 없는 긴 설명이 있을 때만 붙으므로, 그 필드를 추가하면서
         * 기존 호출부 전부에 {@code null} 을 흩뿌리는 대신 여기서 한 번 채운다.
         */
        public SettingItem(String key, String label, String value, String type,
                           boolean editable, boolean overridden, String note,
                           Double min, Double max, Double step) {
            this(key, label, value, type, editable, overridden, note, min, max, step, null);
        }

        /**
         * 허용 범위 툴팁이 쓰는 경계값 — {@code 1.0} 이 아니라 {@code 1} 로 보이게 다듬는다.
         *
         * <p>레코드 컴포넌트가 아니라 <b>일반 메서드</b>다({@code SourceRef.staleBadge()} 선례):
         * 저장·전송되는 값이 아니라 {@code min}/{@code max}/{@code step} 에서 그때그때 파생되는
         * 표시 형태라, 생성자에 실어 나르면 호출부마다 같은 계산을 복제하게 된다. 템플릿이 SpEL
         * ({@code ${item.minLabel}}) 로 읽으므로 실제 렌더로 접근 가능 여부를
         * {@code SettingsControllerRenderTest} 가, 다듬는 규칙 자체를 {@code SettingsRangeLabelTest} 가
         * 고정한다 — 이름이나 형식이 어긋나도 화면에는 예외가 아니라 <b>어긋난 툴팁</b>으로만
         * 드러난다({@code 1.0 ~ 1000.0} 처럼).
         *
         * <p>{@code SettingsService.trimNum()} 과 같은 모양이지만 합치지 않는다: 저쪽은 저장·검증에
         * 쓰이는 <b>값</b>의 정규화(원시 double)이고 이쪽은 <b>경계</b>의 표시(nullable Double,
         * 읽기 전용 행에서는 셋 다 null)다. 둘이 갈라져도 결과는 툴팁에 {@code 1.0} 이 보이는
         * 정도이지 저장되는 값이 달라지지 않는다.
         */
        public String minLabel() { return trimBound(min); }

        /** @see #minLabel() */
        public String maxLabel() { return trimBound(max); }

        /** @see #minLabel() */
        public String stepLabel() { return trimBound(step); }

        private static String trimBound(Double d) {
            if (d == null) return "";
            if (d == Math.rint(d) && !Double.isInfinite(d)) return Long.toString((long) (double) d);
            return Double.toString(d);
        }
    }
}
