# LLM_ROUTING — 멀티 LLM 라우팅 운영 참조 문서

> 구현 완료. 신규 프로바이더 추가, 운영 설정, 장애 대응을 위한 참조 가이드.

---

## 1. 아키텍처

```
┌──────────────────────────────────────────────────────────────────────┐
│  LlmRouter                                                           │
│                                                                      │
│  route(TaskType, RoutingMode) → 역할 순서 결정 → 프로바이더 선택      │
│                                                                      │
│  RoutingMode (UI 제어, 대화별 설정):                                  │
│    COST_FIRST    — LOCAL → NORMAL → PREMIUM (기본)                   │
│    QUALITY_FIRST — PREMIUM → NORMAL → LOCAL                         │
│    PROGRESSIVE   — COST_FIRST 시작 → 품질 임계값 미달 시 PREMIUM 재실행│
│    LOCAL_ONLY    — LOCAL 전용, 외부 API 호출 없음                    │
│                                                                      │
│  필터 체인 (각 역할 내):                                             │
│    1. TaskType 지원 여부                                             │
│    2. Circuit Breaker 미차단                                         │
│    3. API 키 유효성                                                  │
│    4. priority 순서 (낮을수록 우선, 동일 priority 후보는            │
│       잔여 permit 최다(least-in-flight)로 로드밸런싱)                │
│                                                                      │
│  동시성 게이트 (질의 경로 전용 — 프로바이더 선택과는 별개):           │
│    executeGated()/acquirePermit() → 프로바이더별 Semaphore로 서버    │
│    실제 --parallel 값을 초과해 보내지 않음. 대기 상한 초과 시 즉시   │
│    429(LlmBackpressureException) — 상세는 §6                        │
└──────────────────────────────────────────────────────────────────────┘
         ↕ ChatModel
┌──────────────────────────────────────────────────────────────────────┐
│ 프로바이더 역할(Role) × 유형(TaskType) 매트릭스                       │
│                                                                      │
│  LOCAL   (priority 0): local-fast       MICRO_TEXT — 잡무 전담 소형 모델(§6.21) │
│  LOCAL   (priority 1): local            BOTH       — 로컬 LLM 1 (범용, 무료)   │
│  LOCAL   (priority 1): local-2          BOTH       — 로컬 LLM 2 (로컬 1과 동일 priority → 로드밸런싱) │
│  LOCAL   (priority 0): local-vision     VISION     — Vision 전용 (선택, 기본 비활성) │
│  NORMAL  (priority 2): gemini-flash-lite TEXT       — 저비용(GEMINI_API_KEY1) — 아래와 동일 priority → 로드밸런싱 │
│  NORMAL  (priority 2): gemini-flash     TEXT       — 저비용(GEMINI_API_KEY2), 두 키로 처리량/쿼터 2배 │
│  NORMAL  (priority 3): openai-mini      TEXT       — 저비용 fallback │
│  PREMIUM (priority 4): gemma-4-31b-1    TEXT       — 고추론(GEMINI_API_KEY1) — 아래와 동일 priority → 로드밸런싱 │
│  PREMIUM (priority 4): gemma-4-31b-2    TEXT       — 동일 모델, 다른 키로 처리량/쿼터 2배 (name은 반드시 달라야 함) │
│  PREMIUM (priority 5): openai           TEXT       — 고추론 fallback │
│                                                                      │
│  AgentGraph 노드 → TaskType 기준:                                    │
│    ClassifierService        → TEXT   (품질 민감 — 큰 모델 유지)      │
│    RetrievalService (쿼리)  → MICRO_TEXT                             │
│    QuestionCondenser (독립화) → MICRO_TEXT  (§10.12, 확장과 여집합)   │
│    AnswerService            → TEXT   (답변 + 충분도·근거 통합 평가)  │
│    CriticService            → —      (LLM 호출 없음, S는 스킵·C는 창의 기준) │
│    DirectAnswerService      → TEXT   (사용자 노출 — 큰 모델 유지)    │
│    VisionDescriptionService → VISION                                 │
│    KeywordExtractor (키워드+맥락) → MICRO_TEXT                                  │
│    CuratedQuestionSuggester → MICRO_TEXT  (/admin 큐레이션 편집의 "본문으로 구체화", 배경 호출) │
│    PostAnswerService        → MICRO_TEXT  (답변 뒤 질문 다듬기·추가 질문, 턴마다 배경 호출) │
│    RerankerService (opt-in) → TEXT        (SEARCH_RERANK_ENABLED=true일 때만) │
│    SearchQueryRewriter      → MICRO_TEXT  (§6.33 재검색의 새 검색어 — 사이트 CONDENSE) │
│    ToolPlanService          → MICRO_TEXT  (§6.33 Tool 선택, AGENT_ENABLED 일 때만 — 사이트 CONDENSE) │
│    ImpactAnalysisWorkflow   → TEXT        (영향도 청크별 판정 — 사이트 RERANK, 백그라운드 작업) │
│    MaintenanceWorkflow      → TEXT / MICRO_TEXT (의미 변경 제안 = RERANK · from/to 추출 = CONDENSE) │
│    CrossEncoderReranker     → —  (LlmRouter 밖 — 임베딩처럼 전용 서버 직접 호출) │
│                                                                      │
│  ※ 생각(thinking) 수준은 호출 지점별 app.llm.thinking.* (§6.29)        │
│    ThinkingControlChatModel — auto: LOCAL 만 chat_template_kwargs      │
│    채팅 답변 스트리밍(체인 우회)은 AnswerStreamer 가 같은 규칙으로 싣는다 │
│    켬으로 나가면 max_tokens 에 생각 여유 — ThinkingBudget(창 25% 상한)  │
│    /settings 의 생각 수준 카드(관리자 전용)가 호출 지점마다 이 라우팅이  │
│    고른 프로바이더·dialect·창으로 예약·입력 예산을 미리 계산해 보인다   │
│    출하값은 21곳 전부 끔 — 실측(llama.cpp b11433 + gemma-4-E2B)은       │
│    응답 검증·응용(C) 답변에만 낮게를 권했다. 이 서버는 요청 단위        │
│    생각 토큰 예산(reasoning_budget_tokens)도 받지만 쓰지 않는다         │
│    (2026-10-12 측정: 예산을 줄인 만큼 검증의 탐지가 사라졌다)           │
│    측정 결과·재현 방법: docs/test/THINKING_EVALUATION.md              │
└──────────────────────────────────────────────────────────────────────┘
```

---

## 2. 타입 정의

### TaskType

```java
public enum TaskType {
    MICRO_TEXT,   // 키워드+맥락·요약·제목·쿼리 확장·질의 독립화 — 추론 불필요, 소형 모델로 오프로딩(§6.21 B안)
    LIGHT_TEXT,   // 경량 텍스트 전용 — 현재 실제 사용처는 문서 변환 백그라운드(MD 서식 교정·TXT 구조화)뿐
  TEXT,         // 답변 생성·통합 평가 + 분류·meta 직답 — 고추론 모델 선택 가능
    VISION,       // 이미지 설명 — 멀티모달 지원 필수
    LIGHT_BOTH,   // LIGHT_TEXT + VISION (로컬 범용 모델)
    BOTH          // TEXT + VISION 모두 처리 (외부 고성능 모델)
}
```

참고: `responseMode=S` turn은 AgentGraph가 ANSWER 뒤 CRITIC 노드를 건너뛰고 바로 FINALIZE로 종료한다.
`responseMode=C`(응용)는 반대로 검증을 **끄지 않고 바꿔 낀다** — 평가 프롬프트만 `prompt.answer.eval.creative`로
교체되고 라우팅(`TaskType.TEXT`)·호출 수는 그대로다. 또한 C는 검색 결과가 전제라 `"meta"`로 분류돼도
DIRECT_ANSWER로 가지 않고 RETRIEVAL을 탄다(`allowsDirect()=false`) — 라우팅 관점에서는 meta 턴 하나가
TEXT 1회에서 TEXT 2회(답변+평가) + 임베딩으로 늘어난다는 뜻이다.

`supports()` 매핑 — 텍스트 3종은 **사다리**(`MICRO_TEXT` ⊂ `LIGHT_TEXT` ⊂ `TEXT`)이고 무거운 타입이 가벼운 작업을 반드시 흡수한다: `MICRO_TEXT`→MICRO_TEXT만, `LIGHT_TEXT`→LIGHT_TEXT+MICRO_TEXT, `TEXT`→TEXT+LIGHT_TEXT+MICRO_TEXT, `LIGHT_BOTH`→LIGHT_TEXT·MICRO_TEXT·VISION, `BOTH`→전체. 덕분에 소형(`type=MICRO_TEXT`) 미등록 시 상위 모델이 그대로 흡수한다(회귀 0).  
`type=VISION` 프로바이더는 VISION task에서만 선택됨 — 범용 `LIGHT_BOTH` 모델과 공존 가능. **VISION은 사다리와 무관한 별도 축**이라 어떤 텍스트 타입도 흡수하지 않는다(mmproj 없는 모델로 이미지가 흘러가면 안 되므로).

> **`TEXT`가 아래 둘을 흡수하는 이유** — 예전에는 `TEXT`→TEXT만이었고, 그 결과 **텍스트 전용 모델 하나짜리 배포**(`LOCAL_LLM_TYPE=TEXT`)와 **클라우드 전용 배포**(출하되는 클라우드 프로바이더가 전부 `type=TEXT`)에서 `MICRO_TEXT`/`LIGHT_TEXT` 자격 프로바이더가 **0개**가 됐다. 키워드+맥락 추출·MD 서식 교정·TXT 구조화·스레드 제목·대화 요약이 통째로 죽는데, 채팅만은 `TEXT`로 라우팅돼 정상 동작하고 실패는 `All providers exhausted for task=MICRO_TEXT` DEBUG 한 줄이라 드러나지 않았다.
> 이 확장은 §6.21(잡무를 답변 모델에서 분리)을 되돌리지 않는다 — 그 분리는 **태스크 라벨링**으로 강제되고(분류·meta 직답이 `TEXT`인 이유가 그것), 소형이 등록돼 있으면 `priority=0`이 여전히 먼저 뽑힌다. 선택적 잡무가 답변 티어를 잠식하는 것을 막는 장치는 `supports()`가 아니라 `LlmRouter.hasMicroTextOffloadProvider()`다(아래 §9 "폴백/회귀 0" 참조).

**행(프로바이더 type)과 열(요청 task)은 서로 다른 축이다.** 6개 값이 양쪽에 다 등장하지만 요청으로 쓰이는 것은 5개뿐이다 — 앱은 **`BOTH`를 태스크로 요청하지 않는다**. `BOTH`는 프로바이더 설정값과 `LlmRouter.hasEnabledProviderFor()`류의 판정에만 등장하므로, 표의 `BOTH` 행(프로바이더 능력)과 태스크로서의 `BOTH`를 같은 것으로 읽으면 안 된다.

`LIGHT_BOTH`는 프로바이더 type이자 요청 타입이다 — "멀티모달이면 되고 대형일 필요는 없다"는 뜻이다. 그래서 `LIGHT_BOTH` 요청은 **`LIGHT_BOTH`와 `BOTH`가 받고**, 텍스트 전용 3종과 `VISION` 전용은 거부한다(이 요청은 경량 텍스트 + 이미지를 함께 요구한다). **지금은 이 요청을 내는 호출부가 없다** — 유일했던 이미지 유형 분류기(`ImageTypeClassifier`)를 2026-11-04 에 걷어냈다. 프로바이더 type 으로서의 `LIGHT_BOTH`(= `VISION` 요청도 받는 범용 로컬 모델)는 그대로 유효하다.

> **예전에는 `case LIGHT_BOTH` 분기가 자기 자신을 빼놓아 `BOTH`만 이 요청을 받을 수 있었다.** 즉 이 값이 존재하는 이유인 "범용 로컬 LLM"으로 등록하면, 이미지 설명(`VISION` 요청)은 되는데 `LIGHT_BOTH` 요청(당시의 이미지 유형 분류)만 그 모델에서 못 돌았다. `TEXT`가 사다리를 못 올라가던 것과 같은 모양의 구멍이었고 같은 방식으로 메웠다.

### RoutingMode

```java
public enum RoutingMode {
    COST_FIRST,    // LOCAL → NORMAL → PREMIUM
    QUALITY_FIRST, // PREMIUM → NORMAL → LOCAL
    PROGRESSIVE,   // COST_FIRST 먼저 → 검증 미충족 + 재시도 소진 시 PREMIUM 재실행
    LOCAL_ONLY     // LOCAL 전용 (미연결 시 LlmProviderExhaustedException)
}
```

### ProviderRole

`LOCAL` — 로컬 LLM (무료, 빠름), `NORMAL` — 저비용 외부 API, `PREMIUM` — 고추론 외부 API

---

## 3. 프로바이더 설정 (application.properties)

> ⚠️ 아래는 `src/main/resources/application.properties`의 **발췌**다. 값이 어긋나 보이면 항상 그 파일이
> 진실이고 이 문서가 뒤처진 것이다 — 특히 `base-url`의 폴백 기본값과 `priority` 숫자는 과거에 실제로 바뀐 적이 있다.

```properties
app.llm.default-routing-mode=${LLM_ROUTING_MODE:COST_FIRST}
app.llm.circuit-breaker-minutes=${LLM_CIRCUIT_BREAKER_MINUTES:4}
# §6.18 — sampling temperature + response cap (were dead/hardcoded before). All three temperatures
# are hot-editable via /settings (apply on the next call, no restart): temperature is read per-call
# by every interactive gated caller (ClassifierService/AnswerService/RerankerService) — still also
# baked into each provider bean at startup as the fallback for framework-internal callers that can't
# take a per-call override (e.g. multi-query expansion), which only pick up a change on restart.
# direct-temperature is read per-call by DirectAnswerService. creative-temperature is read per-call by
# AnswerService for the C (응용) response mode, on BOTH the blocking and the streaming path — it exists
# separately because temperature above is clamped to [0.0, 0.3], which makes creative generation
# impossible on it. indexing-temperature is read per-call
# by every ungated background/indexing caller (keyword extraction, MD correction, txt→md, vision
# description/classification, thread-title generation, conversation summarization) — kept near 0
# independently of temperature/direct-temperature since those are extraction/classification tasks,
# not conversational ones — hence its tight [0.0, 0.1] clamp, unlike the other temperatures.
# creative-mode-enabled is the on/off switch for the C mode itself (default true): the temperature
# says HOW C answers, this says WHETHER C is offered — it is the only mode that writes content the
# documents do not contain. max-tokens is hot-editable too (§6.26 A6, 8000~64000) and applies to blocking
# calls only — streaming chat answers are uncapped (bounded by app.sse-*-timeout-seconds).
app.llm.temperature=${LLM_TEMPERATURE:0.2}
app.llm.direct-temperature=${DIRECT_LLM_TEMPERATURE:0.5}
app.llm.indexing-temperature=${LLM_INDEXING_TEMPERATURE:0.0}
app.llm.creative-temperature=${CREATIVE_LLM_TEMPERATURE:0.7}
app.llm.creative-mode-enabled=${CREATIVE_MODE_ENABLED:true}
# 컨텍스트 초과로 프롬프트가 거절되면 재시도마다 덜어낼 문서 수 (§6.26-9, 기본 1, 범위 1~10).
# 사전 예산이 이미 창에 맞춰 놓은 뒤라 여기까지 오는 초과는 대개 아슬아슬하므로 반씩이 아니라
# 한두 개씩 줄인다. 재시도 상한 5회 × 이 값 = 도달 가능한 최대 축소폭.
app.llm.shrink-step=${LLM_SHRINK_STEP:1}

# 프로바이더별 상한/창 (둘 다 선택). max-tokens 미설정이면 전역 app.llm.max-tokens,
# context-size 미설정이면 기동 시 서버에 물어보고(llama.cpp /props · LM Studio /api/v0/models)
# 그래도 못 구하면 '모름'으로 둔다 — 두 서버가 노출하는 "모델 상한" 필드는 실제 로드된 크기와
# 무관하므로 일부러 쓰지 않는다.
# app.llm.providers[1].max-tokens=4000
# app.llm.providers[1].context-size=16384
app.llm.max-tokens=${LLM_MAX_TOKENS:12000}
# 질의 경로 동시성 게이트 기본값(서버의 실제 --parallel 값에 맞춘다) + 대기 상한
app.llm.default-provider-concurrency=${LLM_DEFAULT_PROVIDER_CONCURRENCY:3}
app.llm.permit-wait-timeout-seconds=${LLM_PERMIT_WAIT_TIMEOUT_SECONDS:60}

# 등장 순서 = 인덱스 순서(사람이 읽기 편하도록 맞춤; Spring 바인딩 자체는 파일 내 줄 순서와 무관하고
# "활성(비주석) 프로바이더의 번호가 0부터 연속"이기만 하면 된다): 소형 로컬(MICRO_TEXT) → 로컬 LLM 1
# → 로컬 LLM 2(로컬 1과 로드밸런싱) → 외부 NORMAL 3종 + PREMIUM 3종(gemma-4-31b-1/-2는 서로 다른
# Gemini 키로 로드밸런싱되는 2대) → Vision 전용(선택, 기본 비활성).

# ── [LOCAL] 소형 로컬 LLM 1 — MICRO_TEXT 잡무 전담(§6.21) ─────────
# 키워드+맥락·요약·제목·MultiQuery 쿼리확장을 500MB급 소형 모델로 분리. priority=0 → 아래
# 로컬 LLM 1/2(priority=1)보다 먼저 선택된다. 없어도 BOTH가 MICRO_TEXT를 흡수하므로 회귀 0 —
# 비활성화하려면 이 블록을 통째로 주석 처리.
# LOCAL_FAST_LLM_URL이 비면 이 프로바이더는 기동 시 통째로 제외된다(LlmConfig G2) — 기본 주소가 없어
# 정하지 않으면 꺼진 상태다. 아래 로컬 LLM 1/2 는 기본 주소가 있어 빈 값을 적어야 꺼진다.
app.llm.providers[0].name=local-fast
app.llm.providers[0].base-url=${LOCAL_FAST_LLM_URL:}
app.llm.providers[0].api-key=${LOCAL_FAST_LLM_KEY:no-key}
app.llm.providers[0].model=${LOCAL_FAST_LLM_MODEL:}
app.llm.providers[0].type=MICRO_TEXT
app.llm.providers[0].role=LOCAL
app.llm.providers[0].priority=0
app.llm.providers[0].stream=true
#app.llm.providers[0].concurrency=4

# ── [LOCAL] 로컬 LLM 1 — 범용 (TEXT/분류/직답/Vision) ──────────────
# type=BOTH → 소형이 처리하지 않는 모든 태스크 처리. 없으면 COST_FIRST 시 NORMAL부터 시작.
app.llm.providers[1].name=local
app.llm.providers[1].base-url=${LOCAL_LLM_URL:http://localhost:8090/v1}
app.llm.providers[1].api-key=${LOCAL_LLM_KEY:no-key}
app.llm.providers[1].model=${LOCAL_LLM_MODEL:gemma-4-e2b}
app.llm.providers[1].type=${LOCAL_LLM_TYPE:BOTH}
app.llm.providers[1].role=LOCAL
app.llm.providers[1].priority=1
app.llm.providers[1].stream=true
# app.llm.providers[1].concurrency=3

# ── [LOCAL] 로컬 LLM 2 — 로컬 LLM 1과 로드밸런싱 (처리량 확장) ────
# local과 동일 role(LOCAL)·동일 priority(1)·다른 base-url로 등록 — LlmRouter가 잔여 permit이
# 더 많은(least-in-flight) 쪽으로 자동 분산한다(§5.4 예제 5/7). 총 동시 처리량 = 등록 대수 × concurrency.
# 서버가 없으면 한 번 실패 후 같은 요청 안에서 로컬 LLM 1로 자동 폴백(사용자에게는 보이지 않음).
app.llm.providers[2].name=local-2
app.llm.providers[2].base-url=${LOCAL_LLM_URL_2:http://localhost:1234/v1}
app.llm.providers[2].api-key=${LOCAL_LLM_KEY_2:no-key}
app.llm.providers[2].model=${LOCAL_LLM_MODEL_2:${LOCAL_LLM_MODEL:gemma-4-e2b}}
app.llm.providers[2].type=${LOCAL_LLM_TYPE_2:BOTH}
app.llm.providers[2].role=LOCAL
app.llm.providers[2].priority=1
app.llm.providers[2].stream=true
# app.llm.providers[2].concurrency=3

# ── [NORMAL] Gemini Flash Lite — 저비용, GEMINI_API_KEY1 인스턴스 ──
# GEMINI_API_KEY1 미설정 시 시작 시 warn 로그 후 자동 비활성화.
# ⚠️ 아래 [4]와 priority(2)가 동일하다 — 순차 폴백이 아니라 §6 로드밸런싱 대상(두 Gemini 키로
# NORMAL 티어 처리량/쿼터를 두 배로 쓰는 구성, PREMIUM의 gemma-4-31b-1/-2와 같은 패턴).
# ⚠️ [3]/[4]는 현재 기본 모델까지 동일하다(둘 다 gemini-3.5-flash-lite) — 즉 GEMINI_MODEL을 설정하지
# 않아도 같은 모델을 두 키로 부르는 구성이다. 서로 다른 모델을 쓰려면 한쪽을 명시적으로 바꿔야 한다.
app.llm.providers[3].name=gemini-flash-lite
app.llm.providers[3].base-url=${GEMINI_BASE_URL:https://generativelanguage.googleapis.com/v1beta/openai/}
app.llm.providers[3].api-key=${GEMINI_API_KEY1:}
app.llm.providers[3].model=${GEMINI_MODEL:gemini-3.5-flash-lite}
app.llm.providers[3].type=TEXT
app.llm.providers[3].role=NORMAL
app.llm.providers[3].priority=2

# ── [NORMAL] Gemini Flash — 저비용, GEMINI_API_KEY2 인스턴스 ──────
# GEMINI_API_KEY2 미설정 시 시작 시 warn 로그 후 자동 비활성화
app.llm.providers[4].name=gemini-flash
app.llm.providers[4].base-url=${GEMINI_BASE_URL:https://generativelanguage.googleapis.com/v1beta/openai/}
app.llm.providers[4].api-key=${GEMINI_API_KEY2:}
app.llm.providers[4].model=${GEMINI_MODEL:gemini-3.5-flash-lite}
app.llm.providers[4].type=TEXT
app.llm.providers[4].role=NORMAL
app.llm.providers[4].priority=2

# ── [NORMAL] OpenAI Mini (fallback) ──────────────────────────────
# OPENAI_API_KEY 미설정 시 시작 시 warn 로그 후 자동 비활성화
app.llm.providers[5].name=openai-mini
app.llm.providers[5].base-url=${OPENAI_BASE_URL:https://api.openai.com}
app.llm.providers[5].api-key=${OPENAI_API_KEY:}
app.llm.providers[5].model=gpt-4o-mini
app.llm.providers[5].type=TEXT
app.llm.providers[5].role=NORMAL
app.llm.providers[5].priority=3

# ── [PREMIUM] Gemma 4 31B — 고추론, GEMINI_API_KEY1 인스턴스 ──────
# GEMINI_API_KEY1 미설정 시 시작 시 warn 로그 후 자동 비활성화
app.llm.providers[6].name=gemma-4-31b-1
app.llm.providers[6].base-url=${GEMINI_BASE_URL:https://generativelanguage.googleapis.com/v1beta/openai/}
app.llm.providers[6].api-key=${GEMINI_API_KEY1:}
app.llm.providers[6].model=gemma-4-31b-it
app.llm.providers[6].type=TEXT
app.llm.providers[6].role=PREMIUM
app.llm.providers[6].priority=4

# ── [PREMIUM] Gemma 4 31B — 고추론, GEMINI_API_KEY2 인스턴스 ──────
# [6]과 model/role/priority(4)가 동일 — API 키와 name만 다르므로 findFirst()가 동일 priority
# 그룹으로 묶어 잔여 permit이 더 많은(least-in-flight) 쪽으로 자동 분산한다(§6).
# 물리적으로 같은 Gemini gemma-4-31b 모델을 두 키로 나눠 호출해 PREMIUM 티어의 실질
# 처리량/쿼터를 두 배로 늘리는 구성 — 로컬 LLM 2(§3 "로컬 LLM 2" 참고)와 동일한 패턴을
# PREMIUM 클라우드 티어에 적용한 것.
# ⚠️ name은 반드시 서로 달라야 한다. 동시성 게이트 세마포어·서킷브레이커·/settings 토글·
# 호출 내 "이미 시도함" 집합·llm_usage 라벨이 모두 name을 키로 쓰기 때문에, 이름이 같으면
# 세마포어 하나를 나눠 쓰고(처리량 2배가 안 됨) 한쪽이 429로 차단될 때 다른 쪽도 함께 차단돼
# 두 키를 둔 목적 자체가 사라진다. 기동 시 중복 검사는 없다.
# GEMINI_API_KEY2 미설정 시 시작 시 warn 로그 후 자동 비활성화
app.llm.providers[7].name=gemma-4-31b-2
app.llm.providers[7].base-url=${GEMINI_BASE_URL:https://generativelanguage.googleapis.com/v1beta/openai/}
app.llm.providers[7].api-key=${GEMINI_API_KEY2:}
app.llm.providers[7].model=gemma-4-31b-it
app.llm.providers[7].type=TEXT
app.llm.providers[7].role=PREMIUM
app.llm.providers[7].priority=4

# ── [PREMIUM] OpenAI GPT-5o (fallback) ───────────────────────────
# OPENAI_API_KEY 미설정 시 시작 시 warn 로그 후 자동 비활성화
app.llm.providers[8].name=openai
app.llm.providers[8].base-url=${OPENAI_BASE_URL:https://api.openai.com}
app.llm.providers[8].api-key=${OPENAI_API_KEY:}
app.llm.providers[8].model=gpt-5o
app.llm.providers[8].type=TEXT
app.llm.providers[8].role=PREMIUM
app.llm.providers[8].priority=5

# ── [LOCAL] Vision 전용 로컬 모델 (선택, 기본 비활성) ─────────────
# type=VISION → VISION task에서 BOTH(로컬 LLM 1/2)보다 우선 선택됨. LLaVA, Qwen2-VL 등 권장.
# 다음 빈 인덱스 [9] 사용 — 로컬 LLM을 3대 이상으로 늘렸다면 그만큼 밀어서 조정.
# app.llm.providers[9].name=local-vision
# app.llm.providers[9].base-url=${LOCAL_LLM_URL:http://localhost:1235/v1}
# app.llm.providers[9].api-key=${LOCAL_LLM_KEY:}
# app.llm.providers[9].model=llava-1.6-34b
# app.llm.providers[9].type=VISION
# app.llm.providers[9].role=LOCAL
# app.llm.providers[9].priority=0

# ── 병렬 인덱싱 제어 ──────────────────────────────────────────────
# 인덱싱 LLM 동시 호출 피크 ≈ FILES × LLM (파일끼리 단계가 겹칠 수 있고, 교정/구조화 세마포어는
# 파일마다 별개로 생성됨). FILES=1이면 피크가 정확히 LLM 값으로 고정된다.
# /settings 에서 넣을 수 있는 범위는 FILES 1~4, LLM 1~8 이다. 온도들과 달리 indexingSafe() 에는 상한
# clamp 가 없어(<= 0 만 걸러낸다) 환경변수로 더 큰 값을 준 배포는 그대로 동작하되, 설정 화면에서
# 그 값을 다시 넣을 수는 없다.
app.indexing.max-concurrent-files=${INDEXING_MAX_FILES:1}
app.indexing.max-concurrent-llm-calls=${INDEXING_MAX_LLM:2}
# 키워드+맥락 추출 배치 크기(§10.8.2) — 청크 N개를 한 LLM 호출로 묶어 왕복을 ceil(청크수/N)로 절감.
# 1=배치 없음(청크당 1콜, 이전 동작). 배치가 클수록 응답도 길어지므로 로컬 모델에서 타임아웃이
# 잦으면 keyword-timeout-seconds도 함께 올린다.
app.indexing.keyword-batch-size=${INDEXING_KEYWORD_BATCH_SIZE:2}
```

---

## 4. 라우팅 시나리오

| 상황 | COST_FIRST | QUALITY_FIRST | PROGRESSIVE | LOCAL_ONLY |
|------|-----------|--------------|------------|-----------|
| 로컬 LLM 정상 | local→normal→premium | premium→normal→local | local/normal 먼저 | **local 단독** |
| 로컬 LLM 없음 | normal→premium | premium→normal | normal 먼저 | **exhausted** |
| gemini-flash 429 | openai-mini→premium | premium→openai-mini | openai-mini 먼저 | local 단독 |
| 모든 NORMAL 차단 | PREMIUM fallback | PREMIUM 정상 | PREMIUM 재실행 | local 단독 |
| 전체 소진 | `LlmProviderExhaustedException` | 동일 | 동일 | 동일 |

> **재시도가 무엇을 다시 부르는지는 실패한 게이트에 달렸다** (§6.27). `sufficient=false` 는 RETRIEVAL 부터 다시 도므로 임베딩 + MultiQuery 확장 호출(`MICRO_TEXT`)이 재시도마다 한 번씩 더 나가고, `grounded=false` 는 ANSWER 로 바로 돌아가므로 `TEXT` 호출(답변 + 평가)만 늘고 검색 계열 호출은 늘지 않는다. 예전에는 둘 다 RETRIEVAL 로 갔다 — 즉 근거 이탈 재시도가 사실상 같은 문서 집합을 다시 받아오려고 확장 호출을 태우고 있었다. 아래 §6 표의 "게이트 적용" 열에서 재시도가 소비하는 슬롯 수를 셀 때 이 차이를 감안할 것.

**PROGRESSIVE 흐름**:
1. COST_FIRST로 Answer 실행
2. 검증이 `sufficient=false` 를 내고(`needsRetry`) 재시도까지 소진했을 때(`retryCount >= max-retry-count`)
3. QUALITY_FIRST로 Answer 재실행 (동일 검색 결과 재사용)
4. 응답 메타에 `🔝 고추론 재분석 → {providerName}` 배지 표시

> **`qualityScore` 와 `app.llm.progressive-threshold` 는 존재하지 않는다** (2026-09-01 제거). 문서에만 있던 개념이고 코드에는 점수 계산이 없었다 — 프로퍼티는 `LlmRouter` 필드까지 실려 다녔지만 `getProgressiveThreshold()` 의 호출부가 하나도 없어, 0.0~1.0 어느 값으로 설정해도 동작이 같았다. 튜닝 손잡이처럼 보이는 죽은 설정이라 지웠다. 스칼라 점수를 도입한다면 그때 다시 넣되, **넣는 커밋에서 소비처까지 함께** 만들 것.
>
> **PROGRESSIVE 승격 조건** — 점수도 임계값도 없다. `AnswerService.checkSufficiencyAndMaybeUpgrade()` 의 조건 셋이 전부다: 라우팅 모드가 `PROGRESSIVE` 이고, 검증이 `sufficient=false` 를 냈고(`needsRetry`), 재시도를 이미 다 썼을 때(`retryCount >= max-retry-count`).

---

## 5. Circuit Breaker

- HTTP 429/402/503(과부하성 오류): `Retry-After` 헤더 파싱 → 해당 시간 차단. 헤더 없으면 **폴백 가능 여부**에 따라 분기:
  - 폴백 프로바이더가 있으면 `circuit-breaker-minutes`(기본값) 적용
  - 폴백이 전혀 없는 유일 프로바이더면 30초로 단축 차단(다중 분 단위 전면 다운 방지)
- 그 외 4xx/5xx 및 기타 예외(연결 거부·리셋 등): 차단 후 다음 프로바이더 시도. 여기도 **폴백 가능 여부로 갈린다**(`blockForFailure()`)
  — 폴백이 있으면 30초, 없으면 **5초**다. 프로바이더가 하나뿐이면 차단은 우회가 아니라 **전면 중단**이고, 로컬 LLM 재시작은 보통 몇 초로
  끝나므로 30초는 서버가 이미 올라온 뒤까지 남아 "재시작했는데도 계속 안 된다"가 된다. **차단을 없애지는 않는다** — 정말 죽어 있으면
  모든 요청이 각자 연결 타임아웃을 무는 편이 더 나쁘다.
- **연결 타임아웃은 차단하고 넘긴다**(`isConnectTimeout`) — 호스트 다운·방화벽 DROP 으로 TCP 연결을 못 맺고 `LLM_CONNECT_TIMEOUT_SECONDS`(기본 10초)가 지난 경우다. 응답을 기다리다 끊은 것이 아니라 서버에 **닿지도 못한** 것이라 읽기 타임아웃과 결론이 반대다 — 예전에는 둘 다 `SocketTimeoutException` 이라 "서버는 멀쩡하다"로 묶여, `LOCAL_LLM_URL_2` 가 살아 있어도 죽은 `LOCAL_LLM_URL` 로 매 요청이 가서 같은 오류로 끝났다. 클래스로는 못 가르고 메시지(JDK `Connect timed out` ↔ `Read timed out`)와 다른 HTTP 클라이언트의 전용 타입(`*ConnectTimeoutException`)으로 가른다(`LlmFailureClassificationTest`).
- **차단하지 않는 실패가 넷 있다** — 넷 다 "프로바이더가 아픈 게 아니다"라는 같은 이유다:
  - 클라이언트 측 **읽기** 타임아웃/인터럽트(`isTimeoutLike` 에서 연결 타임아웃을 뺀 것) — 연결은 됐으니 서버는 멀쩡할 수 있다. 예외를 그대로 던진다(다른 프로바이더로 넘기지도 않는다).
  - 이미지 입력 미지원(`isVisionUnsupported`, mmproj 부재) — 그 프로바이더의 **영구적** 한계라
    기억해 두고 이후 VISION/LIGHT_BOTH 를 건너뛴다. 텍스트 작업은 계속 그 프로바이더로 간다.
  - **컨텍스트 윈도우 초과**(`isContextOverflow`) — **이 요청 하나의 크기** 문제라 기억할 것이
    없다(다음 짧은 질문은 같은 프로바이더에서 통과해야 한다). 차단하지 않는 이유가 둘이다:
    ① 결정적 오류라 30초를 기다려도 같은 요청은 똑같이 실패하고, ② 유일한 LOCAL 프로바이더를
    막으면 그 사이 들어온 — 작아서 통과했을 — 요청까지 `All providers exhausted` 로 함께 죽는다.
    **이 요청 자체는 여전히 실패한다**; 얻는 것은 뒤따르는 요청이 말려들지 않는 것뿐이고, 근본
    해결은 프롬프트 크기 조정이다(`search-top-k` → `max-tokens` → 서버 `--ctx-size` 순, WARN 로그가
    그 순서를 안내한다). 판정은 메시지 부분 일치이며 서버마다 문구가 달라
    `CONTEXT_OVERFLOW_MARKERS` 에 모아 두었다 — LM Studio 의 `Context size has been exceeded.` 는
    HTTP 400 **본문 안에** 실려 오고 OpenAI Java SDK 가 `OpenAIServiceException` 으로 올리므로
    `HttpStatusCodeException` catch 가 아니라 일반 catch 로 떨어진다. `too many tokens` 류는
    일부러 제외했다 — 레이트리밋 문구(`Too many tokens per minute`)와 겹쳐, 진짜 429 를 여기로
    잘못 읽으면 `Retry-After` 처리를 건너뛰게 된다.
  - **서버가 요청을 끊음**(`isRequestTerminatedByServer`) — 재시작·모델 리로드 중에 진행 중이던 요청이 죽은 경우다
    (실측: 로컬 LLM 재시작 시 `400 - {"error":"terminated"}`). `isTimeoutLike` 의 **거울상**이라고 보면 된다 — 끊은
    주체가 클라이언트냐 서버냐만 다르고 "프로바이더는 멀쩡하다"는 결론은 같다. 차단이 특히 해로운 이유는 이 실패가
    서버가 **내려가는 순간**에만 나오는데 차단은 **이미 올라온 뒤**까지 남기 때문이다 — 실제로 차단 1회에 그 30초 창 안의
    재시도 3번이 전부 `All providers exhausted` 로 죽었다. 판정은 JSON 조각(`"error":"terminated"`)으로 하며 `terminated`
    라는 단어만으로는 통과시키지 않는다(`connection terminated by peer` 는 진짜 네트워크 장애라 차단해야 한다).
- **장애 전환이 닿는 범위** — 같은 로컬 서버 두 대(`LOCAL_LLM_URL`·`LOCAL_LLM_URL_2`) 중 한 대가 죽었을 때:

  | 경로 | 연결 거부·DNS·5xx·429/503 | 연결 타임아웃 | 읽기 타임아웃 |
  |---|---|---|---|
  | 블로킹 호출(분류·독립화·재순위·검증·요약·제목·인덱싱 chore, **질의 확장**) | 차단 + 같은 호출 안에서 다음 서버 | 같음 | 전환 없음, 예외 |
  | 채팅 답변 스트리밍(RAG·Direct·PROGRESSIVE 2차) | **첫 토큰 전이면** 차단 + 다음 서버로 스트림을 다시 연다(`StreamFailover`) | 같음 | 전환 없음 |

  스트리밍은 `executeGated` 의 순회를 우회하므로 `StreamFailover` 가 같은 규칙을 따로 건다(판정·차단은 `LlmRouter.failOver()` — 블로킹 경로와 같은 함수). **첫 토큰이 나간 뒤**·사용자 중단·컨텍스트 초과(축소 재시도 몫)·4xx·알 수 없는 오류는 어느 쪽에서도 차단·전환하지 않는다. 질의 확장은 `RoutedChatModel` 이 호출마다 라우터를 지나 블로킹 열과 같다(예전에는 기동 때 고른 프로바이더에 고정). **남는 한계**: 연결은 받고 응답이 없는(멈춘) 서버는 `LLM_READ_TIMEOUT_SECONDS` 까지 기다린 뒤 오류로 끝난다 — 느린 생성과 구분할 수 없다. 기동 시 검증(G3)은 복제본 중 한 대만 안 떠 있으면 그 서버를 차단한 채 기동하고, 둘 다 안 떠 있어야 앱이 시작되지 않는다. 임베딩은 이 경로 밖이고 자기 목록(`EMBED_BASE_URLS` 의 `,` 목록) 안에서 따로 전환한다 — 닿지 않는 엔드포인트를 30초 건너뛴다(`LoadBalancingEmbeddingModel`). 다른 서버를 그 목록에 적지 않았으면 `EMBED_BASE_URLS`(비우면 `LOCAL_LLM_URL`)이 죽었을 때 채팅 모델이 전환돼도 질문 임베딩에서 검색이 실패한다(기동 로그 `[EMBED CONFIG]` 경고).
- 차단 만료는 다음 라우팅 시 자동 해제.
- **차단으로 요청이 막히면 사용자에게 남은 초를 말한다** — `LlmProviderExhaustedException.retryAfterSeconds()` 로 실리고, REST 에는 예외 메시지
  (`AI 서버가 일시적으로 응답하지 않아 20초 후 다시 시도할 수 있습니다. (task=TEXT)`)와 같은 값의 `Retry-After` 헤더가 나간다. 채팅 화면(SSE·HTMX)은
  그 문장을 그대로 내보내지 않고 `LlmOutageMessages` 가 같은 사실로 현지화 문구를 고른다(`error.llm.exhausted.retry` — `AI 서버가 일시적으로
  응답하지 않습니다. 20초 후 다시 시도해 주세요.`). **시도했다가 실패해 후보가 없어진 경우엔 시간을 붙이지 않는다** — 기다린다고 풀리는 것이
  아니라 거짓말이 된다.
- **같은 프로바이더가 연속 3회 실패하면 문구가 바뀐다** — `CircuitBreaker` 가 `block()` 마다 연속 실패 횟수를 세고(성공이 있어야 0, 차단이 풀려도
  줄지 않는다) `exhausted()` 가 `REPEATED_FAILURE_THRESHOLD`(3)부터 `AI 서버가 연속 N회 응답하지 않습니다. 서버(모델) 상태를 확인해 주세요.` 로
  바꾸며 `[REPEATED-FAILURE]` WARN 을 남긴다. 유일 프로바이더의 5초 차단은 "4초 후 다시" 를 매번 참으로 만들지만, 서버 프로세스는 살았는데
  엔진이 죽은 경우(GPU 소실)에는 기다려도 같은 실패라서다 — `GET /api/v1/llm/ping?deep=true` 가 그 상태를 가른다.
- `/llm-usage` 페이지에서 차단 상태 + 남은 시간 카운트다운 확인 가능 (30초마다 자동 갱신).
- **동시성 백프레셔(§6, 아래)는 Circuit Breaker와 별개**다 — 용량 초과는 프로바이더 장애가 아니므로 차단하지 않는다.
- **차단 길이 상수는 둘이다** — 둘 다 `LlmRouter` 하드코딩이며, `app.llm.default-provider-concurrency`/`app.llm.permit-wait-timeout-seconds`와 달리 **프로퍼티로 외부화되어 있지 않다**(값을 바꾸려면 코드 수정).
  - `SHORT_BLOCK_SECONDS`("30") — **폴백이 있는** 일반 실패(`blockForFailure`)와, **폴백도 `Retry-After`도 없는** 과부하(`blockForOverload`)가 쓴다. `permit-wait-timeout-seconds`(기본 60초)와 비슷한 수준이라 재사용에 무리가 없던 기존 값이다.
  - `NO_FALLBACK_BLOCK_SECONDS`("5") — **폴백이 없는** 일반 실패. 프로바이더가 하나뿐이면 차단은 우회가 아니라 전면 중단이고 로컬 LLM 재시작은 보통 몇 초로 끝나므로, 30초는 서버가 이미 올라온 뒤까지 남아 "재시작했는데도 계속 안 된다"가 된다(위 항목 참고).
  - 두 값이 갈리는 축은 **길이가 아니라 "넘겨줄 상대가 있는가"**다. 폴백이 있으면 차단은 곧 우회이므로 길어도 손해가 없고, 없으면 차단이 곧 다운타임이라 짧아야 한다. 30초를 더 짧게(10~20초) 바꾸는 것은 그 축과 무관한 튜닝이며, 실제 서버 복구가 그보다 오래 걸리면 재시도만 잦아져(연결·요청·로그 비용 반복) 다운타임은 안 줄고 노이즈만 는다.
  - `SHORT_BLOCK_SECONDS`는 아직 두 갈래가 공유하므로, 그중 하나만 다르게 가져가려면 상수를 한 번 더 분리해야 한다.

---

## 6. 동시성 게이트 + 백프레셔

여러 사용자의 질문이 동시에 도착하면, 앱은 프로바이더별로 실제 서버가 처리 가능한 동시 요청 수(`llama-server --parallel` 등)를 절대 초과해 보내지 않는다.

```
┌────────────────────────────────────────────────────────────────────┐
│  LlmRouter.executeGated() / acquirePermit()                        │
│                                                                     │
│  각 LlmProvider마다 Semaphore(concurrency) 보유 (provider명 키)     │
│    크기 = providers[N].concurrency, 미설정 시 default-provider-    │
│           concurrency(기본 3)                                      │
│                                                                     │
│  요청 도착 → tryAcquire(permit-wait-timeout-seconds, 기본 60초)     │
│    ├─ 획득 성공 → LLM 호출 → 응답 후 permit 반환                    │
│    └─ 대기 상한 초과 → LlmBackpressureException                    │
│          → HTTP 429 + Retry-After (RAG-LLM-002)                    │
│          → Circuit Breaker 차단 없음, 다른 프로바이더 재시도도 없음  │
│             (용량 압박이지 프로바이더 장애가 아니므로 즉시 전파)     │
└────────────────────────────────────────────────────────────────────┘
```

**적용 범위 — 질의(채팅) 경로만, 인덱싱/백그라운드는 미적용**:

| 게이트 적용 (질의 경로) | 게이트 미적용 (인덱싱/백그라운드) |
|---|---|
| `ClassifierService` (분류) | `KeywordExtractor` (키워드+맥락 추출 — §10.8.2로 청크를 배치 묶음당 1콜로 호출, `app.indexing.keyword-batch-size`) |
| `AnswerService` (블로킹+스트리밍+PROGRESSIVE+평가) | `MarkdownCorrectionService` (MD 포맷 교정) |
| `DirectAnswerService` | `VisionDescriptionService` |
| `RerankerService` (opt-in) | |
| `RetrievalService`의 MultiQuery 확장 모델(`RoutedChatModel` — 호출마다 `executeGatedWithUsage` 경유) — 재검색 재시도에서만 다시 호출된다(근거 이탈 재시도는 RETRIEVAL 자체를 건너뛴다) | `TextToMarkdownService` (TXT 구조화) |
| `SearchQueryRewriter` · `ToolPlanService` (§6.33 — 둘 다 `executeGatedWithUsage`, 호출 지점 `CONDENSE` = `MICRO_TEXT` · `COST_FIRST` 고정. `ToolPlanService` 는 `app.agent.enabled` 일 때만, 분류와 병렬) | |
| `ImpactAnalysisWorkflow` · `MaintenanceWorkflow` (§6.33 4 — 백그라운드 **작업**이지만 사용자가 기다리는 화면이라 `executeGatedWithUsage` 를 탄다. 영향도는 호출 전에 대화형 게이트가 비기를 최대 30초 기다려 채팅에 양보한다. 호출 지점은 판정·의미 변경 = `RERANK`(`TEXT`), 바꿀 말 추출 = `CONDENSE`) | |
| `QuestionCondenser` (§10.12 짧은 후속 질문 독립화 — `executeGatedWithUsage`). 그래프 **바깥**(초기 상태 조립)에서 돌지만 사용자가 기다리는 턴 안이라 게이트 대상이다. MultiQuery 확장과 **여집합**이라 한 턴에 이 계층 호출이 둘이 되지 않는다 | |
| | `ConversationSummarizerService.precompute()`(fire-and-forget) |
| | `ThreadMetaService.generateTitleAsync()`(fire-and-forget) |
| | `CuratedQuestionSuggester.suggest()` (`/admin` 큐레이션 편집의 "본문으로 구체화" — 관리자가 버튼을 눌러야만 도는 `MICRO_TEXT` 1콜, 사용량은 `question:` 라벨) |
| | `PostAnswerService.afterTurn()` (답변 뒤 질문 다듬기 + 추가 질문 — 턴이 저장된 뒤 가상 스레드에서 `MICRO_TEXT` 1콜(둘이 켜져 있으면 한 번에), 사용량은 `postanswer:` 라벨, `/settings` 의 `llm.clarified-question-enabled`·`llm.follow-up-questions-enabled` 로 끈다) |
| | `CuratedSubmissionService.enrich()` → `KeywordExtractor.enrichSingle()` (지식 제안 폼의 "빈 칸 자동 생성" + 등록 시 자동 채움 — 게스트도 부를 수 있지만 `executeWithTracking()` 경로라 이 게이트는 타지 않는다, 아래 §6 참고) |

인덱싱 경로는 이미 자체 세마포어(`app.indexing.max-concurrent-llm-calls`)로 동시성을 제어하고 있고, 마감시한 있는 동기 HTTP 호출자가 없으므로 이중 게이팅을 피하기 위해 의도적으로 제외했다 — `LlmRouter.executeWithTracking()`(게이트 미적용, 기존 동작 그대로)을 그대로 사용한다.

**설정**:

| 프로퍼티 | 환경변수 | 기본값 | 설명 |
|---|---|---|---|
| `app.llm.default-provider-concurrency` | `LLM_DEFAULT_PROVIDER_CONCURRENCY` | `3` | 프로바이더별 동시 처리 상한 기본값(개별 프로바이더가 `concurrency`를 지정하지 않을 때) |
| `app.llm.providers[N].concurrency` | — (인덱스 프로퍼티) | 위 기본값 | 프로바이더별 개별 오버라이드 — 서버의 실제 `--parallel` 값에 맞춘다 |
| `app.llm.permit-wait-timeout-seconds` | `LLM_PERMIT_WAIT_TIMEOUT_SECONDS` | `60` | 슬롯 대기 상한(초). `LLM_READ_TIMEOUT_SECONDS`(기본 600)보다 훨씬 짧게 유지해 사용자가 오래 기다리지 않고 빠른 429를 받도록 함 |

SSE 스트리밍에서는 `error.llm.backpressure` 메시지("현재 요청이 몰려 있습니다. 잠시 후 다시 시도해 주세요.")로 우아하게 종료된다(`StreamingAgentService`). REST/HTMX 블로킹 경로는 `GlobalExceptionHandler`가 `RagException.retryAfterSeconds()`를 읽어 `Retry-After` 헤더를 자동 부착한다.

**인플라이트 single-flight (임베딩 전용)**: 위 세마포어 게이트와는 별개로, `CachingEmbeddingModel`(질의 임베딩 캐시, Phase 7-A)이 동시 요청 중복 계산까지 제거한다. 4명이 완전히 동일한 질문을 거의 동시에 물으면, 첫 호출(owner)만 실제로 임베딩 API를 호출하고 나머지(joiner)는 그 결과를 `CompletableFuture.join()`으로 공유한다(`ConcurrentHashMap<key, CompletableFuture<float[]>>` 기반) — thundering herd 방지.  
owner가 실패하면 joiner에도 동일 예외가 전파되고 in-flight 항목은 정리되어 다음 호출이 새로 재시도한다.  
완전 동일한(정규화 후) 텍스트만 병합되며, 근사 질문은 여전히 캐시 미스(§10.5 시맨틱 캐시 영역, 보류). CLASSIFIER 등 다른 텍스트 응답에는 적용되지 않는다 — 오늘 기준 그런 캐시 자체가 없다.

**동일 우선순위 프로바이더 로드밸런싱 (처리량 확장)**: 같은 `role`·같은 `priority`로 프로바이더를 여러 대 등록하면(§3 "LOCAL 로드밸런싱 예시" 참고) `LlmRouter.findFirst()`가 이제 그중 **잔여 permit이 가장 많은(least-in-flight) 프로바이더**를 선택한다 — 각 프로바이더가 위 동시성 게이트의 `Semaphore`를 하나씩 갖고 있으므로 잔여 permit 수를 즉시 조회할 수 있어 별도 상태 없이 "least-connections" 로드밸런싱이 된다.

```
findFirst(role, priority 오름차순 순회)
  → 그 role에서 가장 낮은 priority를 가진 후보 그룹 선택(우선순위는 그대로 tie-break/장애조치 순서)
    ├─ 후보가 1개 → 기존과 동일하게 그대로 선택
    └─ 후보가 여러 개(동일 priority) → 잔여 permit(availablePermits())이 가장 많은 쪽 선택
         · 둘 다 동일하면(예: 둘 다 유휴) 먼저 등록된 프로바이더로 결정적 tie-break
```

- **priority가 다르면 부하와 무관하게 낮은 priority가 항상 우선** — 로드밸런싱은 동일 priority 그룹 내부에서만 일어난다. 부하가 높다고 다음 priority(예: 외부 유료 API)로 자동 전환되지는 않는다 — 그건 프로바이더가 실제로 응답 실패(429/402/503/기타)할 때만 §5 Circuit Breaker가 처리하는 영역이다.
- **총 동시 처리량 = 등록 대수 × per-provider concurrency** (예: LOCAL 2대 × concurrency 3 = 6).
- 임베딩 프로바이더도 이제 로드밸런싱된다(§6.21 E1) — `EmbeddingModel` 체인이라 라우팅 지점은 LLM 경로와 다르지만, `LoadBalancingEmbeddingModel`이 다중 임베딩 엔드포인트(`app.embedding.base-url` 의 `,` 목록)를 least-in-flight로 분산한다. 인덱싱 시 병렬 서브배치(§6.21 E2, `app.embedding.max-concurrent-batches`)와 결합하면 단일 대용량 문서도 여러 엔드포인트를 동시에 채운다. 설정은 OPERATOR_MANUAL §3.2 "임베딩 병렬화" 참고.
- **큐레이션 Q&A 임베딩(§10.10 · §10.11)**은 이 표의 LLM 채팅 게이트(위 표)와 무관하다 — `VectorStoreFacade.add()`를 통해 인덱싱과 동일한 임베딩 파이프라인(uncached, §10.9.4)을 타므로 여기 §6의 임베딩 로드밸런싱·병렬 서브배치 대상에 자연히 포함된다. **§10.11 이후 이 호출은 관리자가 제안을 승인할 때만 발생한다** — 좋아요는 아무것도 임베딩하지 않으므로 채팅 경로에는 임베딩 비용이 없다(예전에는 3초 디바운스 후 배경 스레드에서 실행됐다). 긴 본문은 임베딩 시점에 여러 청크로 나뉘므로 **승인 1회가 청크 수만큼의 임베딩 호출을 만든다** — 모두 위 임베딩 로드밸런싱 대상이다. 별도의 라우팅/동시성 설정은 필요 없다.
  - **지식 제안의 요약·키워드 자동 생성**은 위 임베딩과 무관한 **채팅 LLM 호출 1회**다(`CuratedSubmissionService.enrich()` → `KeywordExtractor.enrichSingle()`, `MICRO_TEXT`/`COST_FIRST`). 인덱싱이 쓰는 것과 **같은** 추출기라 사용량도 `context:` 범주로 함께 잡히고 TF 폴백도 같다. 작성자가 폼의 버튼을 누르거나 칸을 비운 채 등록하면 돌고, **비어 있는 칸이 없으면 호출 자체가 없다**(서버 판정). 프롬프트에 실리는 것은 본문 전체가 아니라 **첫 청크**다 — `enrichSingle()` 의 계약이 청크 하나이고 입력 상한은 그 계약에만 있기 때문이다(제안 본문은 길이 제한이 없다). 배경 호출이라 §6 동시성 게이트(`executeGated`)를 타지 않는다(`executeWithTracking`) — 게스트도 부를 수 있는 경로지만 `RateLimitFilter` 의 `default` 버킷(분당 120)이 호출 빈도를 막고, 프로바이더 순회·서킷브레이커는 다른 배경 호출과 같이 적용된다.
  - **지식 제안 게시판(사용자 제안 → 관리자 승인, ADMIN_MANUAL §6.1)**도 승인 시점에 같은 경로(`CuratedQaService.createFromSubmission()` → `VectorStoreFacade.add()`)를 그대로 탄다. 차이는 두 가지다: (1) 디바운스가 없다 — 좋아요와 달리 관리자의 명시적 1회 동작이라 취소와 경합할 여지가 없기 때문. (2) 본문이 길면 `ChunkSplitter`로 나뉘므로 승인 1회가 **청크 수만큼의 임베딩 호출**을 만든다(청크마다 배경 가상 스레드 1개). 각 호출은 위 임베딩 로드밸런싱을 그대로 타고, 승인 요청 자체는 행 생성 직후 즉시 응답한다 — 그래서 응답 시점에는 임베딩 성공 여부를 알 수 없고, 실패는 `curated_qa.embed_status='failed'`로 남아 관리 화면 배지로 드러난다(하나라도 실패하면 표시).
    - **승인이 부르는 LLM 호출은 본문 이미지의 Vision 설명 생성뿐이다.** 텍스트만 있는 제안의 승인은 LLM을 부르지 않는다(요약·키워드는 등록할 때 빈 칸만 한 번 채운다). 본문에 `[이미지: ...]` 마커가 있으면 `approve()`가 **분할 전에** `CuratedImageStore.describeImages()` → `LazyVisionService`로 이미지당 1회 `TaskType.VISION` 호출을 낸다 — 설명이 임베딩되는 텍스트의 일부여야 그림 내용이 검색에 걸리기 때문. 라우팅은 §1 매트릭스의 VISION 규칙(`type=VISION` → `LIGHT_BOTH` → `BOTH`)을 그대로 따르고, **인덱싱 계열이므로 위 표대로 §6 동시성 게이트는 타지 않는다**(`executeWithTracking()`) — 채팅 슬롯을 잠식하지 않지만 로컬 LLM 서버 자원은 공유한다. 동시성은 `LazyVisionService` 자체의 `app.indexing.max-concurrent-llm-calls` 세마포어가 제한하며, 결과는 `image_descriptions` 캐시에 남아 질의 시점에 재분석되지 않는다.
    - 임베딩과 달리 이 Vision 호출은 **승인 요청 안에서 동기로 끝난다**(배경으로 미루면 마커와 설명이 서로 다른 청크로 갈라진다). 그래서 이미지가 있는 제안은 승인 응답 자체가 느리다 — 장수 상한은 `CuratedImageStore.MAX_IMAGES_PER_SUBMISSION`(기본 10, 프로퍼티 아님). `IMAGE_DESCRIPTION_ENABLED=false`면 `LazyVisionService` 빈이 없어 이 단계가 통째로 생략된다(이미지는 표시만 되고 검색 기여 없음).
  - 임베딩 입력 텍스트는 `제목 + 본문`이고 **제목은 모든 청크에 반복 부여**된다 — 2번째 청크부터 제목이 빠지면 질문형 질의와의 매칭이 급격히 나빠지기 때문(문서 인덱싱의 소제목 재주입과 같은 이유).
- `/llm-usage`에서 프로바이더별 사용량 집계로 실제 분산 여부를 확인할 수 있다.

---

## 7. 사용량 추적 (SQLite — memory.db 공유)

```sql
-- Flyway V1__baseline.sql (user_id 는 아래 설명 때문에 생략)
CREATE TABLE llm_usage (
    provider_name  TEXT    NOT NULL,
    usage_date     TEXT    NOT NULL,   -- 'YYYY-MM-DD'
    input_tokens   INTEGER NOT NULL DEFAULT 0,
    output_tokens  INTEGER NOT NULL DEFAULT 0,
    call_count     INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (provider_name, usage_date)
);
```

> 실제 테이블에는 `user_id TEXT NOT NULL DEFAULT 'anonymous'` 컬럼이 하나 더 있다(V1 부터 — 예전엔 저장소의 런타임 `ALTER TABLE`도 같은 컬럼을 더했다). **읽거나 쓰는 코드가 없어 모든 행이 기본값 그대로**이며(§6.5 사용자별 쿼터를 대비해 넣었으나, 권장 설계는 `conversation_turns.user_id`에서 집계하는 쪽이라 그대로 죽은 채 남을 수 있다), 그래서 위 DDL에서 뺐다 — 집계 쿼리는 이 컬럼을 보지 않는다.

모니터링: `GET /api/v1/llm/usage` (일간·주간·월간), `GET /api/v1/llm/usage/history?days=N` (Chart.js용)

---

## 8. 제약 및 주의사항

- **프로바이더 자동 비활성화**: `api-key`가 비어있으면 (`${GEMINI_API_KEY:}` 등 빈 기본값) 시작 시 warn 로그 출력 후 해당 프로바이더를 제외. 키 미설정만으로 providers 블록을 남겨둔 채 비활성화 가능. 그 이름의 키를 `/settings` 의 API 키 목록에 등록하면 재기동 뒤 켜진다(환경변수가 있으면 환경변수가 이긴다). 원격 프로바이더는 화면에서 추가할 수도 있다
- **LOCAL_ONLY**: LOCAL 미연결·차단 시 외부 API fallback 없이 즉시 exhausted — UI에서 오류 안내 필요
- **라우팅 전략 셀렉터 자체 숨김**: 위 항목은 LOCAL_ONLY "개별 옵션"을 `disabled` 처리하는 것과 달리, `app.llm.default-routing-mode`(=`LLM_ROUTING_MODE`)가 `LOCAL_ONLY`면 채팅 사이드바의 라우팅 전략 드롭다운 **전체**가 렌더링되지 않는다 — 이 배포에서는 프로바이더가 LOCAL 하나뿐이라 어떤 모드를 골라도 결과가 동일하므로, 선택지 자체를 없애는 편이 더 정확하다.
  - 판정 경로: `LlmRouter.getDefaultMode()` → `ChatController.populateChatModel()`의 `localOnlyDeployment` 모델 속성 → `chat.html`의 `th:if="${!localOnlyDeployment}"`.
  - 대화별 `routingMode`(스레드 메타에 저장된 현재 선택값)가 아니라 **배포 전체의 기본값**을 기준으로 판단한다 — 그렇지 않으면 사용자가 LOCAL_ONLY를 고르는 순간 셀렉터가 사라져 다시 못 바꾸는 UX 함정이 생긴다.
- **같은 Gemini API 키 공유**: `GEMINI_API_KEY1`은 gemini-flash-lite(NORMAL)·gemma-4-31b-1(PREMIUM, `providers[6]`)가, `GEMINI_API_KEY2`는 gemini-flash(NORMAL)·gemma-4-31b-2(PREMIUM, `providers[7]`)가 각각 공유한다 — 한 키에 Rate Limit이 걸리면 NORMAL과 PREMIUM 양쪽이 동시에 차단될 수 있음. OpenAI를 PREMIUM fallback(`providers[8]`)으로 유지 권장
- **classifyOnly() 토큰 미누적**: `AgentService`가 선행 분류 시 `AgentState` 토큰 집계에서 1회 누락 (허용된 MVP 트레이드오프)
- **tried 집합 순환 방지**: `executeWithTracking()` 내 tried 집합이 모든 프로바이더를 포함하면 exhausted — 최대 재귀 = 프로바이더 수
- **Vision 라우팅**: `type=VISION` 모델 미등록 시 `LIGHT_BOTH` → `BOTH` 순으로 fallback. Vision 문서 많으면 `local-vision` 등록 권장
  - (2026-11-04 이전에는 이미지 유형 분류가 `LIGHT_BOTH` 요청이라 `type=VISION` 전용 모델로 내려가지 못했다 — 그 호출부가 사라져 이제 이미지 호출은 전부 `VISION` 요청이다)
  - 문서 업로드 화면의 이미지 설명 가능 여부는 `DocumentController`가 `LlmRouter.hasEnabledProviderFor(VISION)`으로 판단한다 — `supports()`에서 능력을 파생하므로 화면 표시와 실제 라우팅 조건이 항상 일치한다. 예전에는 `hasEnabledProviderType(BOTH, VISION)`이라는 **타입 이름 목록** 검사였고 `LIGHT_BOTH`가 빠져 있어, 이미지 설명이 실제로 동작하는 배포에서 "이미지 설명 추가" 체크박스가 비활성화됐다
  - ⚠️ `local-vision` 예제는 `role=LOCAL, priority=0` — **소형(MICRO_TEXT) 오프로드 모델과 같은 role+priority**다. `hasMicroTextOffloadProvider()`가 `supports(MICRO_TEXT)`까지 확인하는 이유가 이것이다(§9): 타입을 안 보면 Vision 모델 하나 등록한 것만으로 "소형 모델 있음"으로 오판해, `findFirst`가 정작 그 프로바이더를 건너뛰고 요약 같은 잡무를 `priority=1` 답변 모델로 보낸다. 증상은 "소형 모델을 등록한 적 없는데 `/llm-usage`에 `summary:` 사용량이 답변 모델 이름으로 잡힌다"
- **동시성 게이트(§6) 크기 설정 실수**: `providers[N].concurrency`를 서버의 실제 `--parallel`보다 크게 잡으면 앱이 스스로 429/타임아웃을 유발할 수 있다(서버가 처리 못 할 요청까지 통과시킴). 반대로 너무 작게 잡으면 여유 용량을 못 씀 — 서버 설정값과 일치시키는 것이 원칙
- **동일 우선순위 프로바이더 다중 등록 시 자동 로드밸런싱**: `findFirst()`가 같은 role·같은 priority 후보 중 동시성 게이트의 잔여 permit이 가장 많은(least-in-flight) 프로바이더를 선택 — 여러 대 등록하면 실제로 부하가 분산된다. priority가 다르면 부하와 무관하게 낮은 priority가 항상 우선(동일 priority 그룹 내부에서만 분산). 설정 방법은 §3 "로컬 LLM 2 — 로컬 LLM 1과 로드밸런싱" 참고

---

## 9. 태스크별 모델 분리 — 소형(경량) LLM 오프로딩 (PLAN §6.21)

소형 모델(`local-fast`, priority 0)을 등록하지 않은 배포는 단일 LOCAL(`local`, `type=BOTH`, priority 1)이 답변부터 잡무까지 전부 처리한다. 추론이 필요 없는 고빈도 잡무를 별도 소형 모델로 내리면 (1) 큰 모델이 답변 생성에 전념하고 (2) 두 모델이 **독립 Semaphore**(§6)를 써 슬롯 경합이 사라진다 → 대화 응답 지연 감소.

**`TaskType.MICRO_TEXT`(§6.21 B안)**: 추론 불필요 잡무 전용 태스크 타입. `KeywordExtractor`·`ConversationSummarizerService`·`ThreadMetaService`·`RetrievalService`(MultiQuery 쿼리 확장, §6.21 작업2)·`QuestionCondenser`(짧은 후속 질문 독립화, §10.12)·`CuratedQuestionSuggester`(`/admin` 큐레이션 편집의 질문 구체화 제안) 6개 호출부가 이 타입으로 라우팅된다(`CuratedSubmissionService.enrich()` 는 `KeywordExtractor` 를 재사용하므로 별도 호출부로 세지 않는다). **`QuestionCondenser` 만 대화형 경로다** — 나머지와 달리 사용자가 기다리는 턴 안에서 돌고(그래서 `executeGated`), MultiQuery 확장과 **여집합**이라 한 턴에 이 계층 호출이 둘이 되지는 않는다.  
**분류(`ClassifierService`)·meta 직답(`DirectAnswerService`)은 품질 민감이라 답변과 같은 `TEXT`로 두어 큰 모델이 처리**한다 — 이름만 보면 `LIGHT_TEXT`가 어울리지만, 실제 코드는 `TaskType.TEXT`를 쓴다. 그래야 `type=TEXT`/`BOTH`(답변용 큰 모델)만 후보가 되어, 소형 모델이 어떤 타입으로 등록되든 이 두 호출로 새어 들어갈 수 없다.  
문서 변환 백그라운드(`MarkdownCorrectionService` MD 서식 교정·`TextToMarkdownService` TXT 구조화)는 `LIGHT_TEXT`를 쓴다 — 현재 이 타입의 유일한 사용처다.

**메커니즘 — `findFirst()` priority + 프로바이더별 Semaphore 재사용(§6)**. 소형을 `type=MICRO_TEXT`·`role=LOCAL`·`priority=0`, 큰 모델을 `type=BOTH`·`priority=1`로 등록하면:

| 태스크 (TaskType) | 담당 | 이유 |
|---|---|---|
| 키워드+맥락·요약·제목·MultiQuery 쿼리확장·질의 독립화 (`MICRO_TEXT`) | **소형** | MICRO_TEXT eligible=[소형(p0), 큰(p1)] → 최저 priority=소형 |
| 분류·meta 직답 (`TEXT`) | **큰 모델** | 답변과 같은 타입이라 `type=TEXT`/`BOTH`만 eligible |
| 답변·Critic·Rerank (`TEXT`) | **큰 모델** | 소형은 `supports(TEXT)=false` |
| MD 서식 교정·TXT 구조화 (`LIGHT_TEXT`) | **큰 모델** | 소형(MICRO_TEXT)은 `supports(LIGHT_TEXT)=false` → 큰 모델(`TEXT`/`BOTH`)만 eligible |
| 이미지 설명 (`VISION`) | **큰 모델** | 소형은 이미지 미지원 (`type=VISION`/`LIGHT_BOTH`/`BOTH`만 eligible) |

- **폴백/회귀 0**: `MICRO_TEXT`는 `LIGHT_TEXT`/`TEXT`/`LIGHT_BOTH`/`BOTH`가 모두 지원(부분집합)하므로, 소형 다운·미등록 시 큰 모델이 그대로 흡수한다. **예외: 대화 요약**(`ConversationSummarizerService`)만은 이 폴백을 타지 않는다 — 소형(`role=LOCAL`·`priority=0`이면서 **`MICRO_TEXT`를 실제로 지원하는 타입**)이 없으면(`LlmRouter.hasMicroTextOffloadProvider()=false`) **LLM 호출만** 생략한다(부가 기능이 답변용 모델의 동시성 슬롯을 잠식하지 않게 하려는 의도적 게이팅). 그렇다고 요약을 포기하지는 않는다: RAG 답변은 `prompt.answer.system`이 강제한 `## 요약` 섹션을 이미 갖고 있으므로 그것들을 그대로 이어 붙여 **LLM 0회로 요약을 조립**하고, 섹션이 없는 답변(Direct·meta)만 `UNSUMMARIZED_ANSWER_CAP`(300자)으로 잘라 담는다 — `LOCAL_FAST_LLM_URL`은 기본값이 없어 미설정이 흔한데, 예전처럼 `null`을 반환하면 Direct 턴 하나 때문에 이미 뽑아둔 요약 전부를 버리고 원본 history로 떨어졌다. 원본 history 폴백은 이제 요약할 턴이 아예 없을 때만 일어난다. `RetrievalService`는 `MICRO_TEXT→LIGHT_TEXT→TEXT` 순 폴백이라 cloud-only(LOCAL 없음)에서도 구성 실패가 없다 — `TEXT`가 `MICRO_TEXT`를 흡수하게 된 지금은 첫 항목에서 이미 해결되므로 이 목록은 이중 안전장치로만 남아 있다(제거해도 동작은 같지만, 라우팅 실패 시 생성자에서 앱이 기동조차 못 하는 자리라 그대로 둔다).
- **priority 필수**: 소형(0) < 큰(1). 동률이면 §6 로드밸런서가 둘 사이에 분산해 **절반만** 오프로딩된다.
- **인덱스 연속성**: `providers[N]`은 0부터 연속이어야 바인딩(파일 내 줄 순서 자체는 무관). 기본 파일은 `[0]`=소형·`[1]`=로컬 LLM 1·`[2]`=로컬 LLM 2·`[3]~[8]`=외부(PREMIUM gemma-4-31b-1/-2가 `[6]`·`[7]` 두 키로 로드밸런싱)·`[9]`=Vision(선택, §3 예시).

**더 공격적 오프로딩(A안)**: 소형을 `type=LIGHT_TEXT`로 등록하면 **MD 서식 교정·TXT 구조화**까지 소형이 처리한다(`LIGHT_TEXT`가 MICRO_TEXT도 지원하므로 둘 다 흡수). 구조 충실도가 떨어지면 청킹 품질에 그대로 반영되므로 채택 전 검색 품질 평가 하네스(OPERATOR_MANUAL §6.4)로 회귀를 측정할 것. 설정 예제는 OPERATOR_MANUAL §5.4 "예제 6 — 소형(경량) LLM 분리".

> ⚠️ **분류·직답은 A안으로도 내려가지 않는다** — 둘 다 `TaskType.TEXT`라서, 소형을 `LIGHT_TEXT`로 올려도 후보에 들지 못한다. 굳이 내리려면 소형을 `type=TEXT`/`BOTH`로 등록해야 하는데 그러면 **답변 생성까지 소형이 가져간다**(같은 타입이므로 분리 불가). 즉 "분류·직답만 소형으로"는 현재 타입 체계에서 표현할 수 없는 구성이며, 필요하다면 `ClassifierService`/`DirectAnswerService`를 `LIGHT_TEXT`로 바꾸는 코드 변경이 선행돼야 한다.
