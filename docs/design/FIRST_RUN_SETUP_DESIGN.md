# 첫 실행 설정 설계 — 설정 없이 띄우고, 최소한만 묻고, 나머지는 설정 화면에서

> 2026-12-24 설계 · **0~4단계 구현됨**(2026-12-28, 진행 상황과 설계와 다른 점은 §12). 지금 동작은 코드를 읽고, 빌드된 jar 를 설정 없이 한 번 띄워 확인했다(§2). 정할 것은 같은 날 모두 결정했다(§11).
> 답하는 물음은 둘이다 — **① 첫 실행에서 무엇을 물어야 하나(§4)** · **② 시작한 뒤 무엇이 아직 안 되는지 어떻게 보이나(§6)**.

## 1. 한눈에

지금은 환경변수(`.env`) 없이는 앱이 뜨지 않는다. 이 설계는 아무것도 없는 상태에서 앱을 띄우고, 브라우저에서 꼭 필요한 것만 물은 뒤, 나머지는 `/settings` 에서 마무리하게 한다.

1. **설정이 없어도 뜬다.** LLM·임베딩·벡터 저장소가 비었거나 닿지 않아도 기동을 멈추지 않고, 그 기능만 "설정 필요"로 둔다. 이미 있는 원칙 — "화면 값이 기동을 막아서는 안 된다"(`ProviderCatalog`), "기동을 막으면 고치는 화면에 닿을 수 없다"(`SqliteVecSchemaInitializer`) — 을 앱 전체로 넓힌 것이다.
2. **첫 실행 마법사가 `/setup` 을 대신한다.** 묻는 것은 필수 넷(설치 확인 코드 · 관리자 · 접속 방식 · 프록시 여부)과 건너뛸 수 있는 셋(답변 LLM · 임베딩 · 벡터 저장소)이다. 나머지는 묻지 않는다(§4.4).
3. **설치 확인 코드는 앱이 만든다.** `AUTH_SETUP_TOKEN` 이 없으면 무작위 코드를 콘솔과 `{DATA_DIR}/setup-code.txt` 에 남긴다. 서버 콘솔이나 파일에 닿는 사람만 관리자를 만들 수 있다. 지금은 그 환경변수가 없으면 관리자를 만들 방법이 아예 없다.
4. **화면에서 넣은 기동 설정은 `memory.db` 에 환경변수 이름 그대로 저장한다**(`boot_config`). 기동 전에 읽어 환경변수 바로 아래 우선순위로 넣으므로 **환경변수가 언제나 이긴다** — 지금 `.env` 로 운영하는 배포는 아무것도 바뀌지 않는다(§5.3).
5. **마법사를 마치면 한 번 다시 시작한다.** 런처가 있으면 런처가, 실행 스크립트·Docker 면 종료 코드로 다시 띄우고, 그 밖(IDE · 맨 `java -jar`)에는 다시 시작하라고 안내한다(§5.4).
6. **기능마다 준비 상태를 한 곳에서 계산한다**(`FeatureReadiness`). 설정 화면의 체크리스트 · 화면 위 알림줄 · 기능 자리(버튼·입력창) · API 오류가 같은 결과를 읽는다. 상태는 다섯 — 사용 가능 · 일부 제한 · 설정 필요 · 연결 안 됨 · 재시작 후 반영(§6).
7. **설정이 없을 때만 막고, 장애는 막지 않고 알린다.** "설정 필요"면 버튼을 끄고 이유를 쓰지만, "연결 안 됨"은 지나가는 장애일 수 있어 막지 않는다(§6.4).
8. **원격 서버에 설치하고 다른 PC 에서 처음 여는 경우와 app-launcher 와의 관계를 따라가 확인했다**(§5.8 · §5.9). SSH 화면에 열 주소와 확인 코드를 찍고, 연결 시험의 주소가 \"서버에서 본 주소\"임을 알린다. 세션 쿠키는 `auto`(D5)라 HTTP 로 열어도 로그인이 된다.

## 2. 지금 설정 없이 띄우면

2026-12-24, 빌드된 `target/rag-agent-0.6.1-SNAPSHOT.jar` 를 이 PC 에서 환경변수 없이 띄웠다(격리만을 위해 `DATA_DIR`=임시 폴더 · `SERVER_PORT`=18089 · `LAUNCHER_ENABLED=false`). **약 7초 뒤 종료 코드 1로 끝났다.**

| 지점 | 무엇이 일어나나 | 결과 |
|---|---|---|
| LLM 프로바이더 | 로컬 셋은 주소 기본값이 비어 G2 로, 원격 여섯은 키가 비어 G1 로 빠진다 — 로그 `LLM providers registered: []` | `LlmConfig.primaryChatModel()` 이 `No LLM provider available…` 을 던져 **기동 실패** (실측) |
| `memory.db` | 실패하기 전에 Flyway 가 파일과 스키마를 만든다 | 새 설치인지를 **파일이 있는지로 가르면 안 된다** (실측) |
| 임베딩 | `EMBED_BASE_URLS` → `EMBED_BASE_URL` → `LOCAL_LLM_URL` → `http://localhost:1234/v1` 로 떨어진다 | 이 PC 의 1234 포트에 떠 있던 다른 서버에 붙어 "모델이 없다" WARN (실측). "설정 안 함"과 "그 주소로 설정함"을 가를 수 없다 |
| 벡터 저장소 | 기본 `chroma`(`localhost:8001`) | 닿지 않으면 WARN 만 (실측). 업로드·검색 때 `RAG-VEC-001` |
| sqlite-vec 를 고르면 | `EMBED_DIMENSIONS` 가 없으면 `SqliteVecSchemaInitializer.resolveDimension()` 이, 확장이 안 올라가면 `SqliteVecVerifier` 가 던진다. 확장은 모든 커넥션의 init SQL 이라 실패하면 **DB 전체가 안 열린다** | 기동 실패 (코드) |
| 관리자 만들기 | `/setup` 은 `AUTH_SETUP_TOKEN`(32자 이상)이 없으면 안내만 보이고 POST 는 403. `/signup` 은 `ROLE_USER` 만 만든다 | 기본 모드(로그인 필수)에서 **관리자를 만들 수 없다** (코드) |
| 세션 쿠키 | `USE_CADDY_REVERSE_PROXY_HTTPS` 기본 `true` → `Secure` 쿠키 | 다른 PC 에서 `http://IP:포트` 로 열면 쿠키가 버려져 로그인과 CSRF 가 깨진다 — `/setup` 의 POST 도. localhost 에서는 드러나지 않는다([OPERATOR_MANUAL](../OPERATOR_MANUAL.md)) |
| 실행 스크립트 | `run_by_jar.cmd` 는 `.env` 가 없으면 오류로 끝난다 | docker-compose 주석의 ".env 없이도 기동 가능"은 위 LLM 이유로 지금은 사실이 아니다 |

## 3. 용어

| 말 | 뜻 |
|---|---|
| 기동 설정 | 빈을 만들 때 굳어서 바꾸면 재시작해야 하는 값 — 접속 방식, 임베딩 주소, 벡터 저장소 … 지금은 환경변수로만 정한다 |
| 핫 설정 | 지금의 `settings_override` 값. 다음 호출에 반영된다(PLAN §6.13) |
| 설치 확인 코드 | 관리자가 아직 없는 동안 마법사를 쓰려면 넣어야 하는 비밀 값 |
| 새 설치 | `users` 표가 빈 상태(§5.2) |
| 기능 | 사용자가 알아보는 단위 — 일반 답변, 문서 기반 답변, 문서 올리기 …(§6.1) |
| 요건 | 기능이 기대는 조건 — LLM, 임베딩, 벡터 저장소, 문서 …(§6.2) |
| 준비 상태 | 기능마다 매기는 다섯 값 중 하나(§6.3) |
| 고정됨 | 환경변수·명령줄·시스템 속성으로 정해져 화면에서 바꿀 수 없는 값 |

## 4. 최소 설정 항목 (물음 ①)

### 4.1 고르는 기준

마법사에 넣는 것은 아래 셋 중 하나에 해당하는 값뿐이다. 나머지는 설정 화면에서 한다.

- **보안** — 첫 사람이 정하지 않으면 같은 네트워크의 남이 정할 수 있다(관리자, 접속 방식).
- **되돌리기 비싸다** — 첫 문서를 넣은 뒤 바꾸면 재임베딩·재인덱싱이다(벡터 저장소, 임베딩 모델·차원).
- **없으면 핵심이 하나도 안 된다** — 답변 LLM.

둘째와 셋째는 건너뛸 수 있다. 건너뛰면 앱은 뜨고, 그 기능이 "설정 필요"로 남는다(§6).

### 4.2 필수 — 건너뛸 수 없다

| # | 항목 | 입력 | 기본값·자동 | 저장 | 지금 묻는 이유 |
|---|---|---|---|---|---|
| 1 | 설치 확인 코드 | 콘솔이나 `setup-code.txt` 의 코드 | 앱이 만든다. `AUTH_SETUP_TOKEN` 이 있으면 그 값 | 관리자를 만들면 지운다 | 관리자가 없는 동안에는 먼저 들어온 사람이 관리자가 된다 |
| 2 | 관리자 계정 | 이메일 · 이름(선택) · 비밀번호 · 확인 | — | `users` | 지금 `/setup` 규칙 그대로(10~72자, 영문·숫자·기호) |
| 3 | 접속 방식 | 로그인 필수 / 관리 기능만 로그인 / 로그인 없음 | 로그인 필수 — 나중에 관리자가 설정 화면에서 바꿀 수 있다(§7) | `AUTH_ENABLED` · `AUTH_MANAGEMENT_ONLY` | 보안 경계이고, 필터 체인이 기동 때 굳는다 |
| 3-1 | 방문자 구분 (로그인 없는 두 방식에서만) | 모두 한 사람 / 브라우저마다 | 브라우저마다(`hybrid`) | `AUTH_GUEST_IDENTITY` | `shared` 는 게스트 모두가 같은 대화 목록을 본다. 나중에 바꾸면 이전 게스트 대화가 주인을 잃는다 |
| 4 | 프록시 뒤인가 | 감지 결과를 확인(바꿀 수 있음) | 마법사 요청에서 감지 — 프록시 헤더가 있는가 | `TRUST_FORWARDED_FOR` | 틀리면 요청 제한·게스트 구분이 어긋난다 — 프록시 뒤인데 끄면 모든 방문자가 프록시 주소 하나로 보이고, 프록시가 없는데 켜면 방문자가 IP 를 꾸밀 수 있다 |

4번의 감지 규칙: `X-Forwarded-For` 가 있고 바로 앞 주소가 사설·루프백이면 프록시 뒤로 보고 신뢰 켬을 제안한다. 없으면 끔이다([PITFALLS](../PITFALLS.md#securityclientipresolverjava)).

세션 쿠키의 `Secure` 는 묻지 않는다. 기본값이 `auto`(D5)라 요청이 HTTPS 로 오면 붙고 HTTP 면 붙지 않는다(§5.7). 화면에는 지금 접속이 HTTP 인지 HTTPS 인지만 보여 준다.

같은 화면에 **데이터 위치**를 보여만 준다 — 절대 경로, 남은 공간, 쓰기 가능 여부. 기본값이 작업 폴더 기준 `./data` 라서 서비스로 띄우면 `C:\Windows\System32\data` 같은 곳이 될 수 있다. 그런 경로면 경고한다. 바꾸려면 `DATA_DIR` 를 정하고 다시 시작해야 한다 — 마법사가 이미 그 폴더 안에서 돌고 있으므로 화면에서 옮기지 않는다. 포트도 같은 이유로 보여만 준다.

### 4.3 권장 — 건너뛸 수 있다

| # | 항목 | 입력 | 기본값·자동 | 저장 | 건너뛰면 |
|---|---|---|---|---|---|
| 5 | 답변 LLM 1개 | **로컬 서버**: 주소 → [연결 시험] → 서버의 모델 목록에서 고름. **원격 API**: 서비스(OpenAI · Gemini) + 키 | 주소 칸 예시는 LM Studio 의 `http://localhost:1234/v1`. llama-server 의 기본 포트 8080 은 이 앱의 기본 포트와 같아 예시로 쓰지 않는다. 브라우저 PC 와 서버가 다르면 이 주소가 **서버에서 본 주소**임을 알리고 브라우저 PC 의 IP 로 만든 후보를 함께 보인다(§5.8) | 로컬: 프로바이더 `local` 의 주소·모델 편집(`llm_provider_override`, §5.3) · 원격: `OPENAI_API_KEY`·`GEMINI_API_KEY1`(비밀 값, D1) | 채팅이 하나도 안 된다 — 일반 답변·문서 기반 답변 모두 "설정 필요" |
| 6 | 임베딩 | 주소(기본: 5번과 같은 서버) → [연결 시험] → 모델 고름 | **차원은 시험 임베딩 한 번으로 잰다**(돌아온 벡터의 길이) | `EMBED_BASE_URLS` · `EMBED_MODEL` · `EMBED_DIMENSIONS` | 문서를 넣을 수도 찾을 수도 없다. 모델·차원을 첫 문서 뒤에 바꾸면 재임베딩이다 |
| 7 | 벡터 저장소 | 내장(sqlite-vec) / Chroma(주소) | 내장 — 단 이 환경에서 확장이 실제로 올라가는지 시험해 될 때만. 안 되면(Docker 의 Alpine 이미지 — musl) Chroma 를 기본으로 하고 컨테이너의 `CHROMA_HOST` 로 시험한다 | `VECTORSTORE_TYPE` · `CHROMA_HOST` · `CHROMA_PORT` | 문서 올리기·문서 기반 답변이 "설정 필요". 첫 문서 뒤에 바꾸면 전체 재인덱싱이다 |

[연결 시험]은 새 판정을 만들지 않고 이미 있는 것을 부른다.

- LLM: `LlmPing.reach()`(= `/settings` 상태 열의 "닿는다") → `ModelNameResolver` → 고른 모델로 `max_tokens=1` 한 번 → `ContextWindowProbe` 로 창을 재서 16K 미만이면 기존 경고(`ProviderContextWindows.warnIfBelowSupportedMinimum`)를 화면에도 보인다.
- 임베딩: `/v1/models` 와 시험 임베딩 한 번.
- sqlite-vec: `VecExtension.extractTo()` 뒤 메모리 DB 에서 `SELECT vec_version()`.
- Chroma: `/api/v2/heartbeat`.

새 설치에서는 7번이 `VECTORSTORE_TYPE` 을 **언제나 명시적으로** 저장한다. 속성 기본값은 2026-12-30 에 `chroma` 에서 `sqlite-vec` 로 바꿨다. 기본값에 기대는 기존 Chroma 배포가 빈 sqlite-vec 로 넘어가지 않게, 저장소를 정하지 않았고 색인한 문서가 있는데 sqlite-vec 의 청크가 없는 DB 는 계속 `chroma` 로 띄우고 로그로 알린다(`BootConfigEnvironmentPostProcessor`).

### 4.4 묻지 않는 것

| 항목 | 기본값으로 충분한 이유 / 하는 곳 |
|---|---|
| 빠른 보조 모델(MICRO_TEXT) · 복제본 서버 · 원격 프로바이더 추가 | 없어도 답변은 된다. `/settings` LLM 라우팅 표 |
| 리랭커 | 없으면 RRF 순서로 자른다(지금 기본). LLM 라우팅 카드 아래 표 |
| 그림 설명(Vision) · OCR(tessdata) | 없으면 그 기능만 빠진다. 업로드 화면은 이미 그림 설명 체크박스를 끈다(`imageDescriptionAvailable`) |
| 시간대(`APP_TIME_ZONE`) | 기본 `Asia/Seoul`. 로그 카드 |
| 백업 일정·보존 · 업로드 상한 · 요청 제한 · 감사 로그 | 기본값이 곧 운영값이다 |
| MCP · Agent | 기본 꺼짐. 켜는 순간 따로 판단할 일이다 |
| 런처 연결 | `/settings` 「앱 관리」에 이미 있다 |
| 검색·인덱싱 튜닝 · 로그 수준 | 이미 핫 설정이다 |
| 포트 · 데이터 위치 | 마법사가 이미 그 포트·폴더에서 돌고 있다. 보여만 준다(§4.2) |
| 세션 쿠키 Secure | 기본값 `auto` 라 요청이 HTTPS 면 저절로 붙는다(D5, §5.7) |

### 4.5 화면

주소는 `/setup`. 새 설치에서는 모든 화면이 여기로 온다(§5.2). 한 페이지 안의 단계이고 **마지막에 한 번만 저장한다**.

```text
┌ RAG Agent 첫 실행 설정 ────────────────────────────────────────────────┐
│ ① 확인 코드  ② 관리자  ③ 접속  ④ 답변 LLM  ⑤ 문서 검색  ⑥ 확인        │
├───────────────────────────────────────────────────────────────────────┤
│ ④ 답변 LLM (건너뛸 수 있음)                                             │
│   (●) 로컬 서버   ( ) 원격 API                                          │
│   주소  [ http://localhost:1234/v1         ] [연결 시험]                │
│         ✓ 닿음 · 모델 6개                                               │
│   모델  [ google/gemma-4-e4b           ▼ ]  ✓ 응답함 · 창 32,768        │
│                                                                       │
│                                       [이전]  [건너뛰기]  [다음]        │
└───────────────────────────────────────────────────────────────────────┘

⑥ 확인
   관리자      admin@example.com
   접속        로그인 필수 · 프록시 없음 · 지금 HTTP 로 접속 중(세션 쿠키 Secure 는 자동)
   답변 LLM    local → http://localhost:1234/v1 · google/gemma-4-e4b
   임베딩      http://localhost:1234/v1 · text-embedding-nomic-embed-text-v1.5 · 768차원
   벡터 저장소  내장(sqlite-vec)
   🔒 환경변수로 정해진 값: 없음
                                              [저장하고 다시 시작]
```

- **세션을 쓰지 않는다.** 단계는 화면 안에서만 넘어가고(입력은 `sessionStorage` — 비밀번호·키 제외), 연결 시험과 마지막 저장은 요청마다 확인 코드를 싣는다. 확인 코드가 CSRF 토큰 역할을 하므로 쿠키가 어떻게 설정돼 있든(환경변수로 `true` 를 정한 배포라도) 마법사는 동작한다.
- **한 번에 저장한다.** 관리자 · 기동 설정 · 프로바이더 편집을 한 트랜잭션으로 쓴다(셋 다 같은 `memory.db`). 중간에 창을 닫아도 반쯤 된 상태가 남지 않는다. 동시에 두 사람이 저장하면 한쪽만 이기고 다른 쪽은 "이미 설정되었습니다"를 받는다.
- **코드를 넣기 전에는 아무것도 보이지 않는다.** 데이터 위치·감지 결과도 코드를 확인한 뒤에 보인다.
- 환경변수로 정해진 항목은 잠긴 채 값만 보인다. `.env` 를 다 갖춘 Docker 배포라면 마법사에는 사실상 관리자 단계만 남는다 — 지금의 `/setup` 이 하던 일이다.
- 저장한 뒤는 다시 시작할 수단에 따라 갈린다(§5.4). 런처·감독 실행이면 "다시 시작하는 중" 화면이 `/api/v1/health` 를 2초마다 물어 **새 기동 id** 가 보이면 로그인 화면으로 보낸다(60초가 지나도 바뀌지 않으면 직접 다시 시작하는 방법을 보인다). 그 밖에는 곧바로 "앱을 다시 시작하세요"와 그 방법을 보인다 — 다시 시작하기 전에는 저장한 기동 설정이 반영되지 않는다.

## 5. 동작

### 5.1 설정이 없어도 뜨게

| 자리 | 지금 | 바꾼 뒤 |
|---|---|---|
| `LlmConfig.primaryChatModel()` | 프로바이더 0개면 `IllegalStateException` | "미설정" 모델을 돌려준다 — 부르면 `FeatureNotConfiguredException(LLM)` |
| `LlmRouter` 의 고르기 | 후보가 없으면 `LlmProviderExhaustedException` → 화면에는 "AI 서버가 일시적으로 응답하지 않아…" | **후보가 처음부터 0개**면 `FeatureNotConfiguredException`, 후보가 있었는데 모두 차단·실패했으면 지금처럼 소진 — "설정 안 됨"과 "장애"를 가른다 |
| 임베딩 주소 | 마지막 대체값 `http://localhost:1234/v1` | 대체값을 없앤다(`${EMBED_BASE_URLS:${EMBED_BASE_URL:${LOCAL_LLM_URL:}}}`). 비면 "미설정" 임베딩 모델(D6). 「구현:」 2026-12-30 부터 기본 주소가 있다 — 임베딩 `http://localhost:28091/v1`, 로컬 LLM `http://localhost:8090/v1` · `http://localhost:1234/v1`, 리랭커 `http://localhost:28095`. 정하지 않은 배포는 "설정 필요"가 아니라 "연결 안 됨"으로 보인다 |
| 화면에서 넣은 LOCAL 프로바이더(`ProviderCatalog`) | 기동 때 검증이 **어떤 이유로든** 실패하면 properties 정의로 되돌린다 — LLM 서버를 앱보다 늦게 켜면 다음 재시작까지 채팅이 안 된다 | **닿지 않음**은 차단된 채 등록한다(복제본 예외와 같은 처리 — 서버가 뜨면 저절로 쓴다). **모델 없음·모호함**만 되돌린다 |
| sqlite-vec 차원 없음 | `resolveDimension()` 이 던져 기동 실패 | 표를 만들지 않고 벡터 저장소를 "설정 필요"로 둔다 |
| sqlite-vec 확장 로드 실패 | 모든 커넥션의 init SQL 이 실패 → DB 전체 불통 → 기동 실패 | 기동 때 따로 한 번 로드해 보고, 실패하면 **확장 없이** 풀을 만들고 사유를 남긴다. 벡터 기능만 "연결 안 됨: 확장을 올리지 못함" |
| 관리자 없음 | no-auth 계열만 `/setup` 으로 302 | 새 설치면 모드와 무관하게 게이트(§5.2) |

환경변수로 들어온 값의 실패는 지금 그대로 둔다. 예를 들어 환경변수로 정한 LOCAL 서버가 기동 때 닿지 않으면 G3 가 기동을 멈춘다 — 그 동작에 기대는 운영이 있을 수 있어서다. **화면에서 넣은 값만** 기동을 막지 않는다([PITFALLS](../PITFALLS.md#serviceprovidercatalogjava) 의 원칙). 환경변수 쪽도 막지 않게 할지는 따로 정한다(§10 R4). 「구현:」 2026-12-28 에 막지 않는 쪽으로 정했다 — **닿지 않는** LOCAL 서버는 환경변수로 정했어도 차단된 채 등록되고 앱은 뜬다. 서버가 답했는데 모델이 없거나 응답이 모델 목록이 아니면 설정 오류라 여전히 기동을 멈춘다([OPERATOR_MANUAL §5.2](../OPERATOR_MANUAL.md#52-프로바이더-속성)).

### 5.2 새 설치 게이트

**새 설치 = `users` 가 비어 있다.** 파일이 있는지로 가르지 않는다 — 실패한 기동도 `memory.db` 를 만든다(§2). 사용자는 있는데 관리자가 없는 기존 배포에는 게이트를 걸지 않는다. 그런 배포에서 지금 채팅하는 사람들을 갑자기 막지 않기 위해서다. 그 배포에서도 `/setup` 은 열리고 확인 코드가 생기므로, 지금의 막다른 길은 풀린다(D7).

게이트(`SetupGateFilter`, 필터 맨 앞)는 새 설치인 동안:

- 화면 요청 → `/setup` 으로 302
- `/api/**` → 503 + `RAG-CFG-002`(setup_required)
- 그대로 통과 — `/setup/**` · 정적 자산(`/css/**` `/js/**` `/webjars/**` `/images/**` `/icons/**` `/favicon.ico` `/manifest.webmanifest` `/sw.js` `/offline.html`) · `/actuator/health` · `/api/v1/health` · `/internal/launcher/**`(런처가 설치 직후에도 상태를 물을 수 있어야 한다) · `/error`

`NoAuthAutoLoginFilter` 의 "관리자가 없으면 `/setup`" 은 그대로 둔다(no-auth 계열 기존 배포용).

### 5.3 저장소와 우선순위

```sql
-- V21__boot_config.sql
CREATE TABLE boot_config (
    key        TEXT PRIMARY KEY,           -- 환경변수 이름. BootSettingCatalog 에 있는 이름만
    value      TEXT NOT NULL,
    secret     INTEGER NOT NULL DEFAULT 0, -- 1 이면 value 는 암호문(D1)
    updated_at TEXT NOT NULL,              -- UTC, DbTimestamp.now()
    updated_by TEXT                        -- users.id
);
```

- **키를 환경변수 이름으로 쓰는 이유.** `application.properties` 가 이미 `${EMBED_BASE_URLS:…}` 처럼 환경변수 이름으로 값을 받는다. 그 이름의 값을 가진 PropertySource 를 `systemEnvironment` **바로 뒤**에 넣으면 우선순위가 저절로 이렇게 된다.

  `명령줄 · 시스템 속성 > 환경변수(.env) > 화면에서 저장한 값(boot_config) > application.properties 기본값`

  `application.properties` 는 한 줄도 바꾸지 않는다. 운영자 문서(OPERATOR_MANUAL 의 환경변수 표)와 화면이 같은 이름을 쓰고, "지금 기동 설정을 `.env` 로 내보내기"도 그대로 된다.
- **읽는 때.** `BootConfigEnvironmentPostProcessor` 가 읽는다. 등록은 `META-INF/spring.factories` 의 `org.springframework.boot.EnvironmentPostProcessor` 키다(Spring Boot 4.2 문서로 확인). 설정 파일 처리가 끝난 뒤 `app.data-dir` 로 DB 경로를 정하고(`SQLITE_VEC_DB_PATH` 가 있으면 `DataSourceConfig` 와 같은 규칙), 파일이 없으면 아무것도 하지 않으며, 있으면 **읽기 전용** 연결로 표를 읽고 닫는다. 표가 아직 없으면(Flyway 전) 빈 것으로 본다. 풀(1개)이 생기기 전의 짧은 연결이라 풀 크기 규칙과 부딪치지 않는다 — `DatabaseBackupService` 의 별도 연결과 같은 성격이다.
- **허용 목록.** `BootSettingCatalog` 에 있는 이름만 저장하고 읽는다. `SERVER_PORT`·`DATA_DIR`·`spring.*` 는 넣을 수 없다.
- **기동 때 다시 검증한다.** 저장할 때 검증했어도 기동 때 형식·범위를 한 번 더 보고, 틀린 값은 그 값만 버리고 WARN 과 함께 준비 상태에 "저장된 값을 쓰지 못함"으로 남긴다.
- **LLM 은 이 표가 아니라 기존 프로바이더 편집에 쓴다.** 마법사의 로컬 LLM 은 프로바이더 `local` 의 주소·모델 편집(`llm_provider_override`)으로 저장한다. 기동 때의 검증·되돌림·표의 사유 표시가 이미 거기 있다(§5.1 의 "닿지 않음" 개선만 더한다). 원격 API 키만 이 표의 비밀 값이다(D1).
- **출처 표시.** 기동할 때 기동 설정마다 실제로 쓴 값과 출처(🔒 환경변수 / 화면 / 기본값)를 한 번 떠 둔다. 화면은 이것을 지금 저장된 값과 비교해 "재시작 후 반영"을 가리고, 환경변수가 화면 값을 가리고 있으면 "가려짐 — 환경변수가 우선"을 보인다.
- **복구.** 화면 값으로 꼬이면 같은 이름의 환경변수로 덮어 띄우고 화면에서 고친다. 표를 비우는 SQL 한 줄은 OPERATOR_MANUAL 에 둔다.
- DB 백업(`db-backups/`)과 런처의 업데이트 전 백업이 이 표를 함께 담는다 — 백업으로 되돌리면 설정도 그 시점으로 돌아간다.

### 5.4 다시 시작

마법사의 저장과 설정 화면의 [다시 시작]이 같은 `AppRestarter` 를 부른다. 위에서부터 되는 것을 쓴다.

| 순서 | 조건 | 방법 |
|---|---|---|
| 1 | 런처가 관리하는 앱(`LauncherClient` 가 관리 중이고 `allow-restart`) | `LauncherClient.restart()` — 지금 「앱 관리」 카드의 재시작과 같다. 런처가 이미 재시작·중지·업데이트를 처리하는 중이라 거절하면 아래로 내려가지 않고 그것을 기다린다 |
| 2 | 감독되는 실행(`RAG_AGENT_SUPERVISED=1`) | 종료 코드 3으로 끝낸다. 실행 스크립트는 3이면 다시 띄우고(루프를 더한다), Docker 는 `restart: unless-stopped` 가 다시 띄운다 |
| 3 | 그 밖(IDE · 맨 `java -jar`) | 안내만 한다 — "앱을 다시 시작하세요"와 띄운 방식별 방법. [다시 시작] 버튼 대신 이 안내가 나온다(D3) |

프로세스 안에서 컨텍스트를 닫고 다시 띄우는 길은 쓰지 않는다(D3). 다시 시작하기 전까지는 저장한 값이 "재시작 후 반영"으로 남고(§6.3) 앱은 지금 값으로 계속 돈다. 첫 실행에서는 보통 1번이 안 된다 — 자동 등록만 된 앱에는 앱용 API 가 없다(§5.9). `AppRestarter` 는 그때그때 실제 상태를 보고 고르므로, 런처가 그 API 를 연 뒤에는 1번을 쓴다.

`/api/v1/health` 에 기동마다 새로 만드는 `bootId` 를 더한다(공개해도 되는 값). 재시작 화면은 이 값이 바뀌는 것으로 끝을 안다.

### 5.5 보안

- **확인 코드.** 무작위 160비트(32글자 — 지금 `AUTH_SETUP_TOKEN` 의 32자 규칙과 같다. 4글자씩 끊어 보인다). 관리자가 생길 때까지 같은 코드를 유지하고(재시작해도), 기동마다 콘솔에 다시 찍는다. 파일은 소유자만 읽게 만들고(POSIX 600, Windows 는 `DATA_DIR` 의 권한을 따른다) 관리자를 만들면 지운다. 감사 로그에는 남기지 않는다. 비교는 지금처럼 상수 시간이다.
- **요청 제한.** `/setup/**` 에 IP 당 분당 10회 버킷을 둔다(`RateLimitFilter`).
- **연결 시험은 사용자가 준 주소로 요청을 보낸다(SSRF).** 확인 코드를 가진 사람(마법사)과 관리자(설정 화면)만 부를 수 있고, `http`/`https` 만 받고, 리다이렉트는 따라가지 않고, 짧은 타임아웃(지금 `/api/v1/llm/ping` 의 3초·5초)을 쓰며, 응답은 해석한 결과(모델 id · 상태 · 차원)만 돌려준다 — 앱을 내부망 페이지를 읽는 프록시로 쓰지 못하게.
- **로그인 없음**을 고르면 "같은 네트워크의 누구나 관리 화면까지 쓸 수 있습니다 — 폐쇄망에서 혼자 쓸 때만"을 확인받는다.
- **비밀 값은 다시 보이지 않는다.** 화면은 `maskSecret()`(`abc***xyz`)과 [바꾸기]만 보인다. 감사 로그(`boot.update`)에는 키 이름만 남긴다.
- 기동 설정이 Environment 에 들어가므로 `/actuator/env` 를 열면 안 된다. 지금 노출은 `loggers,health` 뿐이고 그대로 둔다.

### 5.6 기존 배포에는 무엇이 바뀌나

| 배포 | 바뀌는 것 |
|---|---|
| `.env` 로 운영 · 관리자 있음 | 동작은 그대로다. 마법사는 뜨지 않고 `boot_config` 는 빈다. 새로 보이는 것은 준비 상태 카드와 알림줄뿐이다 |
| 사용자는 있고 관리자가 없음 | 게이트는 없다. 확인 코드가 생겨 `/setup` 으로 관리자를 만들 수 있게 된다 |
| 임베딩 주소를 비워 두고 `localhost:1234` 에 기대던 배포 | 임베딩이 "설정 필요"가 된다 — `EMBED_BASE_URLS` 를 적어야 한다(D6, 릴리즈 노트) |
| Docker | `.env` 없이 정말로 뜬다. Alpine 이미지에서는 내장 sqlite-vec 가 올라가지 않으므로 마법사가 Chroma 로 안내한다 |
| app-launcher | `/internal/launcher/**` 는 게이트를 지난다. `app-launcher.register.env`(`SERVER_PORT,DATA_DIR`)는 그대로다 — 기동 설정은 DB 에 있어 런처 설정에 평문으로 남지 않는다 |
| `USE_CADDY_REVERSE_PROXY_HTTPS` 를 정하지 않은 배포 | 기본값이 `true` 에서 `auto` 로 바뀐다. HTTPS 프록시 뒤에서는 지금처럼 `Secure` 가 붙고, HTTP 로 직접 열던 다른 PC 에서는 로그인이 되기 시작한다. `true`·`false` 를 정해 둔 배포는 그대로다 |

### 5.7 세션 쿠키 Secure — `auto` (D5)

환경변수 이름은 그대로 `USE_CADDY_REVERSE_PROXY_HTTPS` 이고, 받는 값이 셋이 된다. 기본값은 `auto` 다.

| 값 | 로그인 세션 쿠키의 `Secure` |
|---|---|
| `auto` (기본) | 요청이 HTTPS 로 왔으면 붙이고, HTTP 면 붙이지 않는다. HTTPS 판정은 직접 TLS 이거나 `X-Forwarded-Proto` 의 첫 값이 `https` 인 것 |
| `true` | 언제나 붙인다(지금의 기본 동작) |
| `false` | 붙이지 않는다 |

- **바인딩을 옮긴다.** 지금은 `server.servlet.session.cookie.secure=${USE_CADDY_REVERSE_PROXY_HTTPS:true}` 라서 `auto` 를 넣으면 boolean 변환에 실패해 기동이 멈춘다. 환경변수는 `app.session-cookie-secure` 로 받고(모르는 값은 WARN 뒤 `auto`), Tomcat 설정(`WebServerFactoryCustomizer`)이 그 값으로 세션 쿠키를 정한다.
- **`auto` 를 정하는 자리.** 세션 쿠키 설정(`SessionCookieConfig.setSecure()`)은 기동 뒤에 바꿀 수 없다. 그래서 Tomcat 컨텍스트에 `CookieProcessor` 를 하나 끼워 `generateHeader(Cookie, HttpServletRequest)` 에서 요청을 보고 정한다(둘 다 Tomcat 11 문서로 확인). 세션 쿠키는 Tomcat 이 만들어 Spring 의 `ForwardedHeaderFilter` 를 거치지 않을 수 있으므로 `request.isSecure()` 만 보지 않고 `X-Forwarded-Proto` 도 직접 읽는다. 세션 쿠키가 실제로 이 자리를 지나는지는 구현 첫 단계에서 테스트로 확인한다(R7).
- **헤더를 믿어도 되는 이유.** 클라이언트가 HTTP 로 `X-Forwarded-Proto: https` 를 꾸며 보내면 자기 쿠키에 `Secure` 가 붙어 자기 로그인만 깨진다. 프록시 뒤에서는 프록시가 그 헤더를 덮어쓴다. 그래서 이 판정은 `TRUST_FORWARDED_FOR` 와 묶지 않는다.
- 게스트 식별 쿠키(`GuestIdentityResolver`)는 이미 요청을 따른다(`.secure(req.isSecure())`) — 세션 쿠키가 같은 규칙으로 맞춰진다.
- `/settings` 보안 카드는 지금 이 값을 boolean 으로 읽어 보여 주므로(`SettingsService`) 세 값 중 하나로 보이고 고치게 바꾼다. 마법사의 접속 질문에서는 쿠키 항목이 빠진다(§4.2).
- 변수 이름이 Caddy 에 묶여 있는 문제(PLAN §9 의 "하위호환 별칭" 미착수 항목)는 이번 범위가 아니다.

### 5.8 리눅스 서버에 설치하고 다른 PC 에서 처음 열 때

SSH 로 리눅스 서버에 설치해 아무 설정 없이 띄우고, 윈도우 PC 의 브라우저로 `http://서버IP:포트` 를 처음 여는 경우를 단계별로 따라가 본 결과다. 지금 코드로는 기동부터 실패한다(§2). 이 설계대로면 아래처럼 되고, 따라가며 찾은 빈 곳을 설계에 더했다(★).

| 단계 | 일어나는 일 | 설계가 맡는 것 |
|---|---|---|
| 1. SSH 에서 띄우기 | `java -jar` 또는 `scripts/run_by_jar.sh`(지금은 `.env` 가 없으면 멈추고, 포트를 8081 로 고정한다). jar 에 든 sqlite-vec 는 glibc 리눅스(x86_64·aarch64)용이라 그대로 올라간다. SSH 를 끊으면 앞에서 띄운 프로세스가 함께 끝나므로 오래 둘 것이면 tmux·`nohup`·systemd 로 띄운다 | 스크립트가 `.env` 없이도 진행한다(§8). ★ **데이터 폴더 쓰기 검사** — systemd 서비스는 작업 폴더가 `/` 라 `./data` 가 `/data` 가 되어 DB 를 만들지 못한다. DataSource 를 만들기 전에 검사해 "어느 폴더에 못 쓰는지, `DATA_DIR` 또는 `WorkingDirectory` 를 정하라"를 한 줄로 말하고 멈춘다 |
| 2. 확인 코드 찾기 | SSH 화면(서비스면 `journalctl`, Docker 면 `docker compose logs app`)과 `data/setup-code.txt` | ★ **기동 배너**에 확인 코드와 열 주소(서버의 IP 주소들 × 실제 포트)를 함께 찍고, "다른 PC 에서 안 열리면 방화벽(ufw·firewalld·클라우드 보안 그룹)에서 이 포트를 여세요"를 한 줄 붙인다 |
| 3. 윈도우 브라우저로 열기 | 게이트가 `/setup` 으로 보낸다. 마법사는 세션을 쓰지 않아 쿠키와 무관하게 동작한다 | ★ 확인 코드 입력은 공백·하이픈·대소문자를 무시한다 — SSH 화면에서 복사하면 공백·줄바꿈이 섞인다. 환경변수 `AUTH_SETUP_TOKEN` 은 지금처럼 그대로 비교한다 |
| 4. 접속 방식·프록시 | 프록시 헤더가 없으니 신뢰 끔. 세션 쿠키는 `auto` 라 HTTP 에서 `Secure` 가 붙지 않아 로그인이 된다 | §4.2 · §5.7 |
| 5. LLM·임베딩 연결 시험 | **시험 요청은 리눅스 서버에서 나간다.** LLM 이 윈도우 PC 에서 돈다면 주소는 `localhost` 가 아니라 그 PC 의 IP 여야 하고, LM Studio 는 기본이 그 PC 안에서만 받으므로 "로컬 네트워크에서 제공"과 윈도우 방화벽 허용이 필요하다. 같은 리눅스에서 llama-server 를 기본 포트(8080)로 띄우면 앱의 기본 포트와 겹친다 | ★ 브라우저 PC 와 서버가 다르면 "주소는 이 서버에서 본 주소입니다"를 보이고 브라우저 PC 의 IP 로 만든 후보(`http://<PC IP>:1234/v1`)를 제시한다. 실패 사유를 나눠 말한다 — 연결 거부(서버가 꺼졌거나 그 PC 안에서만 받음) · 시간 초과(방화벽) · 모델 없음 |
| 6. 저장 뒤 다시 시작 | 터미널에서 띄웠으면 Ctrl+C 뒤 다시 실행, 서비스면 `systemctl restart`. 다시 시작하기 전에도 관리자는 이미 있고 쿠키가 `auto` 라 로그인은 된다 — 기동 설정만 알림줄에 "재시작 후 반영"으로 남는다 | 안내(D3)를 띄운 방식별로 쓴다(터미널 · `nohup` · systemd · Docker). ★ OPERATOR_MANUAL 에 systemd 예시를 더한다 — `WorkingDirectory`(또는 `DATA_DIR`) · `Restart=on-failure` · `Environment=RAG_AGENT_SUPERVISED=1` 이면 다시 시작이 자동이 된다 |
| 7. 그 뒤 HTTP 로 쓰기 | 채팅·업로드 등은 그대로 된다. HTTPS·localhost 에서만 있는 브라우저 기능 셋은 이미 대비돼 있다 — `crypto.randomUUID` 는 그 이유로 쓰지 않고(`chat-stream.js`), 복사 버튼은 예전 방식으로 대체하며(`chat.html`), 서비스 워커는 등록을 건너뛴다(`base.html`). 안 되는 것은 PWA(홈 화면 설치·오프라인 화면)뿐이다 | 비밀번호가 평문으로 오가므로 오래 쓸 배포는 HTTPS 프록시를 권한다(R8). 그때도 쿠키는 `auto` 라 설정을 바꿀 필요가 없다 |

Docker(compose)로 설치했다면 사정이 다르다. 앱은 `127.0.0.1:8080` 에만 묶이고 Caddy(80·443)가 앞에 서는데, `DOMAIN` 을 정하지 않으면 Caddy 의 사이트 주소가 `localhost` 라 윈도우 PC 에서 서버 IP 로 열면 그 사이트에 걸리지 않는다. `DOMAIN` 을 서버의 이름이나 IP 로 정해야 하고, 사설 IP 면 공인 인증서를 받을 수 없어 브라우저가 인증서 경고를 띄운다. 이미지가 Alpine 이라 내장 sqlite-vec 도 올라가지 않으므로 마법사는 Chroma(`docker compose --profile chroma`)로 안내한다(§4.3). 즉 Docker 경로는 앱 설정은 없어도 되지만 `DOMAIN` 하나는 정해야 한다 — OPERATOR_MANUAL 의 Docker 절과 docker-compose 주석에 적는다.

### 5.9 app-launcher 와 첫 실행

자동 등록은 초기 설정과 무관하게 **앱이 뜨자마자** 일어난다. `java -jar`(`run_by_jar` 포함)로 띄운 앱은 준비되면 런처(기본 `127.0.0.1:7070`)에 스스로 등록하고, 런처가 답하지 않으면 1·2·4·8분 뒤 다시 묻고(모두 5번, 약 15분) 그만둔다. 그 뒤에는 `/settings` 「앱 관리」의 [런처 접속]으로 다시 보낸다. 런처가 띄운 앱 · IDE · `mvn` · Docker 는 등록하지 않는다([OPERATOR_MANUAL](../OPERATOR_MANUAL.md#자동-등록--런처-밖에서-java--jar-로-띄웠을-때)). 그러니 설정 없이 띄운 첫 기동도 마법사보다 먼저 등록된다.

이 순서는 바꾸지 않는다. 등록이 보내는 것은 앱 id · 버전 · 작업 폴더 · pid · jar · JVM 옵션과 인자 · `SERVER_PORT`·`DATA_DIR` 값 · 상태 확인 주소이고, 마법사가 정하는 값은 하나도 들어 있지 않다. 마법사를 마치고 다시 띄우면 그때 다시 붙는다.

| 무엇 | 어떻게 |
|---|---|
| 마법사 중의 감시 | 런처는 `/internal/launcher/health` 로 살아 있는지 본다. 게이트가 `/internal/launcher/**` 를 통과시킨다(§5.2) — 막으면 302 를 받은 런처가 앱을 죽은 것으로 본다 |
| 첫 실행의 다시 시작 | 새로 등록된 앱은 승인 전이고 앱용 API 가 없다(`LauncherClient` 가 `UNMANAGED`). 런처는 설정에 `update.source` 나 `app-api.allow-restart` 가 있는 앱에만 그 API 를 여는데, 등록으로 막 생긴 런처 설정 파일에는 둘 다 없다. 그래서 첫 실행에서는 보통 §5.4 의 1번(런처 재시작)을 쓸 수 없고 2번(감독 실행)이나 3번(안내)으로 간다 |
| 종료 코드 3 과 런처 | 감독 실행이 종료 코드 3 으로 끝낼 때도 라이브러리가 런처에 종료 예고를 보낸다 — 런처가 장애로 알고 따로 다시 띄우지 않으므로, 실행 스크립트와 런처가 겹쳐 띄우지 않는다 |
| 승인할 때의 `.env` | 지금은 승인 전에 런처 설정에 `env-file=${home}/.env` 를 더해야 한다 — 앱이 `.env` 를 스스로 읽지 않아서다. 화면에서 넣은 기동 설정은 `memory.db` 에 있으므로 런처가 넘기는 `DATA_DIR` 하나로 그대로 이어진다. `.env` 없이 마법사로만 설정한 배포에는 그 줄이 필요 없다 |
| 준비 상태의 「새 버전」 | 판정은 지금 「앱 관리」 카드가 읽는 두 상태(`LauncherConnection` · `LauncherClient` 모드)를 그대로 쓴다 — 연동 꺼짐·Docker·IDE 는 해당 없음(흐리게), 런처에 닿지 않음은 연결 안 됨, 등록만 됨(앱용 API 없음)은 일부 제한("런처가 감시만 한다 — 업데이트·재시작은 런처에서 승인하고 `update.source`·`app-api.*` 를 적어야 한다"), 앱용 API 가 있으면 사용 가능 |

런처를 쓰는 서버에서 권하는 순서: jar 로 한 번 띄운다(자동 등록) → 마법사를 마치고 안내대로 다시 시작한다 → 런처에서 승인한다. 그 뒤로는 런처가 앱을 띄우고, 런처 설정에 `app-api.allow-restart=true` 를 적으면 설정 화면의 [다시 시작]도 런처로 된다.

## 6. 시작한 뒤 — 기능별 준비 상태 (물음 ②)

### 6.1 기능

| 구분 | 기능 | 사용자에게 보이는 자리 |
|---|---|---|
| 핵심 | 일반 답변 (Direct · 인사) | 채팅 입력창 |
| 핵심 | 문서 기반 답변 (RAG) | 채팅의 RAG/Direct 전환 |
| 핵심 | 문서 올리기·인덱싱 | 문서 관리의 [올리기] · 디렉터리 동기화 |
| 부가 | 그림 설명 | 업로드 옵션(이미 있음) |
| 부가 | 스캔 PDF 글자 인식(OCR) | 업로드 결과 |
| 부가 | 정밀 재정렬·재검색(리랭커) | 검색 품질 |
| 부가 | 대화 요약 분담(빠른 보조 모델) | 긴 대화의 이력 |
| 부가 | 지식 제안 등록 | 제안 승인 버튼 |
| 부가 | 영향도 분석·수정안(Agent) | 채팅 · 관리 |
| 부가 | 외부 에이전트 연결(MCP) | — |
| 부가 | 새 버전 알림·적용(런처) | 관리 |

알림줄(§6.5 ②)은 **핵심 기능만** 다룬다. 부가 기능은 체크리스트에만 나온다 — 쓰지 않는 부가 기능으로 매번 재촉하지 않기 위해서다.

### 6.2 요건

| 요건 | 설정됐나 (메모리에서 바로) | 닿나 (이미 있는 캐시) |
|---|---|---|
| LLM — 답변을 맡을 수 있는 프로바이더(`TEXT`·`LIGHT_TEXT`) 1개 이상 | `LlmRouter.hasEnabledProviderFor(type)` | `ProviderConnectivity.last()` · `CircuitBreaker` |
| Vision · 보조 모델(MICRO_TEXT) | 같은 함수, 다른 유형 | 같다 |
| 임베딩 | `app.embedding.base-url` 이 비지 않음 | 주소마다 `ServerModelResolver.State`(OK · UNREACHABLE · MODEL_MISSING) |
| 벡터 저장소 | 종류가 정해짐. sqlite-vec 는 확장 로드 + 차원 있음 + 표 차원 일치 | Chroma 하트비트 |
| 문서 | `doc_registry` 가 1건 이상 | — |
| 리랭커 | `rerankerEnabled()` | 주소마다 상태 |
| OCR | OCR 켬 + tessdata 경로 있음 | — |
| 재시작 대기 | 저장된 기동 설정 ≠ 기동 때 쓴 값(§5.3) | — |

기능별 요건 (● 없으면 안 됨 · ○ 없으면 일부 제한):

| 기능 | LLM | 임베딩 | 벡터 저장소 | 문서 | 그 밖 |
|---|---|---|---|---|---|
| 일반 답변 | ● | | | | |
| 문서 기반 답변 | ● | ● | ● | ● | |
| 문서 올리기 | ○ 키워드·맥락·MD 교정(없으면 단순 빈도 키워드 — `KeywordExtractor` 의 TF 대체가 이미 있다) | ● | ● | | ○ OCR(스캔 PDF) |
| 그림 설명 | | | | | ● Vision 을 받는 LLM |
| OCR | | | | | ● tessdata |
| 정밀 재정렬 | | | | | ● 리랭커 |
| 대화 요약 분담 | | | | | ● MICRO_TEXT 프로바이더 |
| 지식 제안 등록 | | ● | ● | | |
| Agent | ● | ● | ● | ● | ● `AGENT_ENABLED` |
| MCP | | | | | ● 켬 + 키 |
| 새 버전 | | | | | ● 런처 연결 |

### 6.3 상태와 판정 순서

| 상태 | 뜻 | 표시 | 할 일 |
|---|---|---|---|
| 사용 가능 | 필수 요건이 다 되고 닿는다 | 초록 ● | — |
| 일부 제한 | 필수는 됐지만 ○ 요건이 빠졌다 | 노랑 ◐ | 무엇이 빠져 어떻게 다른지 한 줄 |
| 설정 필요 | 필수 요건의 설정이 없다(문서 없음 포함) | 회색 ○ | [설정하기] — 그 값을 고치는 카드로 |
| 연결 안 됨 | 설정은 됐는데 닿지 않거나 모델이 없다 | 빨강 ✕ | 사유 한 줄(관리자에게만) · [다시 확인] |
| 재시작 후 반영 | 필요한 값은 저장됐고 재시작하면 반영된다 | 파랑 ↻ | [다시 시작] |
| (쓰지 않음) | 관리자가 이 기능을 쓰지 않는다고 표시했다 | 흐리게 | 알림에서 빠진다 |

필수 요건부터 차례로 본다.

1. 설정이 없는 요건이 있다 → 저장된 변경이 그것을 채우면 **재시작 후 반영**, 아니면 **설정 필요**
2. 닿지 않는 요건이 있다 → **연결 안 됨**
3. ○ 요건 중 빠진 것이 있다 → **일부 제한**
4. 아니면 **사용 가능**

설정을 연결보다 먼저 보는 이유는 할 일의 순서가 그렇기 때문이다 — 주소가 없는데 "닿지 않음"을 말하면 엉뚱한 곳을 보게 된다. 여러 요건이 걸리면 상태는 첫째 것으로 정하고 나머지는 같은 줄에 덧붙인다.

`/settings` 프로바이더 표의 상태 말(정상 · 접속불가 · 미설정)은 그대로 둔다 — 그쪽은 서버 하나의 상태이고 여기는 기능의 상태다. 대응은 정상↔사용 가능, 접속불가↔연결 안 됨, 미설정↔설정 필요.

### 6.4 막는 것과 알리는 것

- **설정 필요일 때만** 그 기능의 버튼·입력을 끈다. 숨기지 않는다 — 숨기면 그런 기능이 있는 줄도 모른다. 끈 자리에 이유를 쓴다(업로드 화면의 그림 설명 체크박스가 이미 이렇게 한다).
- **연결 안 됨은 막지 않는다.** 닿는지는 캐시라 늦고 장애는 지나간다 — 막으면 서버가 돌아온 뒤에도 화면이 한동안 막혀 있다. 대신 알리고, 요청이 실패하면 지금의 장애 문구(`LlmOutageMessages`)가 나온다.
- **서버도 거절한다.** 화면이 끈 것은 안내일 뿐이고 REST·손으로 만든 요청은 그대로 들어온다. 설정이 없는 기능에 요청이 오면 `FeatureNotConfiguredException` → 503 + `RAG-CFG-001`, 본문에 기능 id. 무엇이 빠졌는지는 관리자에게만 싣는다. 채팅(SSE·HTMX)은 장애 문구가 아니라 `error.feature.not-configured.<기능>` 을 보인다.
- **조용히 바꾸지 않는다.** REST 가 RAG 를 요청했는데 문서 검색이 설정 안 됐으면 Direct 로 바꿔 답하지 않고 거절한다. 화면은 전환을 Direct 로 **보이게** 돌려 둔다.

### 6.5 보이는 자리 넷

**① 설정 화면 맨 위 「준비 상태」 카드 (관리자)**

```text
┌ 준비 상태 ──────────────────────────────── 핵심 1/3 · [다시 확인] ┐
│ ● 일반 답변          local · google/gemma-4-e4b                    │
│ ○ 문서 기반 답변      임베딩 설정 필요 · 문서 없음      [설정하기]   │
│ ↻ 문서 올리기         임베딩 저장됨 — 재시작 후 반영    [다시 시작]  │
│ ── 부가 ───────────────────────────────────────────────            │
│ ○ 그림 설명          Vision 을 받는 LLM 없음           [설정하기]   │
│ ○ 정밀 재정렬        리랭커 없음(선택)                 [설정하기]   │
│ ✕ 새 버전 알림       런처에 닿지 않음                  [연결]      │
└──────────────────────────────────────────────────────────────────┘
```

- 핵심이 다 되면 한 줄로 접힌다("모든 핵심 기능을 쓸 수 있습니다").
- 마법사 뒤 첫 로그인은 여기로 온다(`/settings?welcome`). 맨 위에 다음 할 일 셋 — LLM 연결 · 문서 검색 연결 · 첫 문서 올리기.
- [설정하기]는 그 값을 고치는 카드로 간다. 한 값은 한 곳에서만 고친다(§7).
- 줄마다 [쓰지 않음]을 둔다 — 알림에서 빠지고 체크리스트에서 흐려진다(핫 설정 `ui.readiness-muted`).

**② 화면 위 알림줄 (모든 화면, `layout/base.html`)**

- 관리자: 핵심 기능 중 사용 가능·일부 제한이 아닌 것이 있으면 "설정이 끝나지 않았습니다 · 문서 기반 답변: 임베딩 설정 필요 [설정 마무리]". 재시작 대기가 있으면 "재시작하면 반영되는 변경 2개 [다시 시작]". 닫으면 그 탭에서는 상태가 바뀔 때까지 다시 뜨지 않는다(`sessionStorage`).
- 일반 사용자·게스트: **자기가 쓰는 기능이 막힐 때만**, 안쪽 사정 없이 — 일반 답변이 안 되면 "지금은 답변할 수 없습니다. 관리자가 설정을 마치는 중입니다", 문서 검색만 안 되면 "문서 검색을 아직 쓸 수 없어 일반 답변만 합니다". 서버 주소·모델 이름은 보이지 않는다.
- 페이지를 그릴 때 서버가 함께 그리고, 이미 60초마다 도는 헤더 배지 폴링에 실어 갱신한다 — 새 폴링을 만들지 않는다.

**③ 기능 자리**

| 화면 | 설정 필요일 때 | 연결 안 됨일 때 |
|---|---|---|
| 채팅 입력창 | 일반 답변이 설정 필요면 입력을 끄고 "답변 모델이 설정되지 않았습니다"(관리자에게는 [설정하기]) | 입력은 그대로, 알림줄만 |
| RAG/Direct 전환 | 문서 기반 답변이 설정 필요면 RAG 를 끄고 Direct 로 둔다 — 전환 아래 이유 한 줄. 문서만 없으면 RAG 는 켜 두고 관리자에게 [문서 올리기] | 그대로 |
| 문서 관리 [올리기]·동기화 | 끄고 이유 | 켜 두고 "지금 올리면 실패할 수 있습니다" |
| 업로드 옵션 | 그림 설명 체크박스(이미 있음). LLM 이 없으면 "키워드를 단순 빈도로 뽑습니다 — LLM 을 연결한 뒤 재인덱싱하면 좋아집니다" | — |
| 지식 제안 승인 | 끄고 이유 | 그대로 |
| `/admin` 카드 | 요건이 없는 카드(임베딩 재생성 등)는 끄고 이유 | — |

**④ API**

- `GET /api/v1/readiness` — 관리자에게는 전체(요건·사유 포함), 그 밖에는 기능 id 와 상태만. 스크립트·모니터링용이다.
- `/api/v1/health` 는 살아 있는지만 말한다(+ `bootId`). 준비 상태를 섞지 않는다 — 컨테이너 상태 검사가 "설정 안 됨"을 "죽었음"으로 읽고 재시작을 되풀이하지 않게.

### 6.6 계산하는 때

`FeatureReadinessService.snapshot()` 은 메모리의 불변 레코드를 돌려준다. **요청 스레드에서 네트워크를 쓰지 않는다** — 설정 여부는 메모리에서, 닿는지는 이미 있는 캐시(§6.2)에서 읽는다. 다시 계산하는 때는 기동 직후 · 설정 저장 · 문서 수 변화 · 연결 상태 갱신 · 관리자의 [다시 확인]이다 — 이때만 캐시를 무시하고 실제로 묻는다. 캐시를 채우는 일은 지금처럼 가상 스레드에서 돈다.

## 7. 설정 화면에서 마무리하기

지금 「연결」·「보안」 카드는 기동 설정을 **보여만** 준다. 그 줄들을 고칠 수 있게 바꾼다 — 새 카드를 만들지 않고 지금 그 값이 보이는 자리에서. 한 값을 두 곳에서 고칠 수 있으면 한쪽 화면이 낡는다(생각 수준 카드의 선례).

| 값 | 고치는 곳 |
|---|---|
| 접속 방식 · 방문자 구분 · X-Forwarded-For 신뢰 · 세션 쿠키 Secure(`auto`·`true`·`false`) · 요청 제한 · MCP | 보안 카드(관리자) |
| LLM 프로바이더(주소·모델·추가·삭제) | LLM 라우팅 표 — 지금 그대로 |
| 원격 API 키 | LLM 라우팅 표의 키 칸(D1) |
| 임베딩 · 리랭커의 주소·모델 | LLM 라우팅 카드 아래 표(지금 주소별 상태 배지가 있는 곳) |
| 벡터 저장소 | 벡터 DB 카드(LLM 라우팅 아래) — 첫 문서 뒤에는 "전체 재인덱싱이 필요합니다" 확인을 받는다 |
| 시간대 · 백업 일정 | 로그 카드 · 백업 카드 |
| OCR 경로 | 문서 변환 카드 |

줄마다 보이는 것: 지금 쓰는 값 · 저장된 값(다르면 "재시작 후 반영") · 출처(🔒 환경변수 / 화면 / 기본값) · [고치기] · 해당되면 [연결 시험] — 마법사와 같은 함수다. 환경변수로 고정된 줄은 잠기고 "환경변수 `EMBED_BASE_URLS` 로 정해짐"을 보인다. "재시작 필요" 배지는 지금 규칙대로 저장해도 바로 바뀌지 않는 칸에만 단다. 바뀐 것이 있으면 카드 위에 [다시 시작] 버튼을 둔다 — 런처·감독 실행이 아니면 버튼 대신 다시 시작하는 방법을 보인다(§5.4).

**접속 방식도 여기서 바꾼다(D2).** 마법사의 기본값은 로그인 필수이고, 그 뒤에는 관리자가 보안 카드에서 바꾼다(재시작 필요). 환경변수 `AUTH_ENABLED`·`AUTH_MANAGEMENT_ONLY` 로 정해져 있으면 잠긴다. 로그인 없음으로 바꿀 때는 마법사와 같은 경고를 확인받는다. 로그인 없음에서 로그인이 있는 방식으로 바꿀 때는 관리자 비밀번호를 한 번 넣게 한다 — 로그인 없이 쓰는 동안 비밀번호를 잊었다면, 바꾼 뒤에는 아무도 관리 화면에 들어오지 못하기 때문이다(그때의 복구는 같은 이름의 환경변수로 덮어 띄우는 것, §5.3).

임베딩 모델·차원을 바꿀 때 이미 벡터가 있으면 저장 전에 "임베딩 재생성이 필요합니다"를 확인받는다 — sqlite-vec 는 `/admin` 「임베딩 재생성」, Chroma 는 전체 재인덱싱. 차원은 [연결 시험]이 다시 잰다.

## 8. 구현 구조

| 자리 | 하는 일 |
|---|---|
| `setup/SetupCode` | 코드 만들기·파일·확인·폐기 |
| `setup/SetupGateFilter` | 새 설치 게이트(§5.2) |
| `setup/SetupWizardController` | `GET /setup` · `POST /setup/test/{llm,embedding,vector}` · `POST /setup/complete` |
| `setup/AccessDetector` | 요청에서 HTTPS·프록시 감지 |
| `setup/SetupBanner` | 기동 배너 — 확인 코드 · 열 주소(서버 IP × 실제 포트) · 방화벽 안내 한 줄(§5.8) |
| `config/DataDirCheck` | DataSource 를 만들기 전에 데이터 폴더 쓰기 검사(§5.8) |
| `web/AutoSecureCookieProcessor` · Tomcat 설정 | D5 — `app.session-cookie-secure` 로 세션 쿠키의 `Secure` 를 정한다(§5.7) |
| `config/boot/BootSettingCatalog` | 기동 설정 목록 — 이름(=환경변수) · 형식과 검증 · 그룹 · 비밀 여부 · 연결 시험 |
| `config/boot/BootConfigRepository` + `V21__boot_config.sql` | 저장 |
| `config/boot/BootConfigEnvironmentPostProcessor` | 기동 전에 읽기(§5.3) |
| `config/boot/BootSettingSources` | 출처 · 기동 때 쓴 값의 스냅샷 · 재시작 대기 판정 |
| `config/boot/SecretBox` | 비밀 값 암복호(D1) |
| `restart/AppRestarter` | §5.4 |
| `readiness/*` | 기능·요건·상태 계산, `GET /api/v1/readiness`, 알림줄 조각, `POST /admin/readiness/refresh` |
| `exception/FeatureNotConfiguredException` | 503 `RAG-CFG-001` · 새 설치 503 `RAG-CFG-002` |
| 기동 경로 | `LlmConfig` · `LlmRouter` · `EmbeddingBeanConfig` · `ProviderCatalog` · `DataSourceConfig` · `SqliteVecSchemaInitializer` · `SqliteVecVerifier` · `application.properties`(임베딩 대체값 · 세션 쿠키 바인딩) · `SettingsService`(보안 카드의 쿠키 줄을 세 값으로) |
| 화면 | `setup/wizard.html`(헤더 폴링이 있는 `layout/base.html` 을 쓰지 않는다) · `fragments/readiness :: banner`·`card` · 설정 카드들의 편집 줄 |
| 스크립트 | `run_by_jar.*` · `run_by_mvn.*` — `.env` 가 없어도 진행, 종료 코드 3이면 다시 실행, `RAG_AGENT_SUPERVISED=1` |
| 문서 | OPERATOR_MANUAL(첫 실행 · 복구 · systemd 예시 · Docker 의 `DOMAIN` · 런처 승인 때 `env-file` 이 필요 없는 경우) · ADMIN_MANUAL(준비 상태 · 기동 설정) · USER_MANUAL(사용자가 보는 알림) · DATABASE(새 표) · ERROR_CODES(`RAG-CFG-*`) · `.env.example*`(`USE_CADDY_REVERSE_PROXY_HTTPS` 의 세 값) · CLAUDE.md |

테스트로 고정할 것:

- 설정 없이 컨텍스트가 뜬다(벡터는 `chroma`, 서버 없음) — 준비 상태가 LLM·임베딩 "설정 필요"
- 우선순위가 환경변수 > `boot_config` > 기본값이고, 허용 목록 밖의 키는 무시된다
- 게이트: 새 설치의 화면은 302 · API 는 503 · 통과 목록은 통과 · 사용자가 있으면 게이트 없음
- 마법사 저장이 한 트랜잭션이고 코드가 폐기되며 두 번째 저장은 거절된다
- 상태 판정(§6.3)의 경우마다
- 새 기능 id 를 더하면 두 메시지 번들에 문구가 있어야 한다(`MessageBundleConventionTest` 선례)
- `BootSettingCatalog` 의 이름은 모두 `application.properties` 에 `${이름` 으로 있어야 한다 — 없는 이름은 저장해도 아무것도 바뀌지 않는 거짓 손잡이가 된다
- 다시 시작 수단 고르기: 런처 관리 · `RAG_AGENT_SUPERVISED=1` · 그 밖(안내)의 세 경우, 그리고 자동 등록만 된(`UNMANAGED`) 앱이 1번을 고르지 않음
- 세션 쿠키: `auto` 에서 HTTPS 요청(직접 · `X-Forwarded-Proto: https`)에는 `Secure`, HTTP 요청에는 없음 · `true`·`false` 는 고정 · `auto` 값으로 기동이 멈추지 않음
- 확인 코드 입력의 공백·하이픈·대소문자 무시 · 데이터 폴더에 못 쓰면 DataSource 전에 분명한 문장으로 멈춤

## 9. 단계

각 단계는 따로 내보낼 수 있다.

| 단계 | 내용 | 이것만으로 되는 것 |
|---|---|---|
| 0 | 설정 없이 뜨게(§5.1) + `FeatureNotConfiguredException` + 준비 상태 계산 | `.env` 없이 앱이 뜨고, 안 되는 기능이 장애가 아니라 "설정 안 됨"으로 거절된다 |
| 1 | 준비 상태 표시 넷(§6.5) | 무엇이 안 되고 왜인지 화면이 말한다 |
| 2 | `boot_config` + 우선순위 + 설정 화면 편집(비밀 제외) + 재시작 | 환경변수 없이 화면에서 설정을 마무리한다 |
| 3 | 마법사 + 확인 코드 + 게이트 + 실행 스크립트 | 첫 실행 경험이 완성된다 |
| 4 | 비밀 값(D1) — 원격 API 키 · MCP 키 · 임베딩/리랭커 키 | 로컬 서버 없이 원격만으로도 첫 실행이 된다 |
| 나중 | 재시작 없는 반영 — 임베딩 위임 교체부터, LLM 라우터 재구성은 그 뒤 | 재시작 횟수가 준다 |

0이 먼저인 이유: 나머지가 전부 "설정이 덜 된 채 떠 있는 앱"을 전제로 한다. 1을 2보다 앞에 두는 이유: 0만 내보내도 덜 된 앱이 생기는데, 그때 이유를 말하지 않으면 그냥 고장 난 앱으로 보인다.

## 10. 리스크

| # | 리스크 | 대응 |
|---|---|---|
| R1 | 런처·감독 없이 띄운 배포는 마법사 뒤에 사람이 다시 시작해야 하고, 그 전까지 저장한 기동 설정이 반영되지 않는다(D3) | 마법사 끝 화면과 알림줄이 "재시작 후 반영"과 방법을 계속 보인다. 실행 스크립트·systemd(`RAG_AGENT_SUPERVISED=1`)로 띄우면 자동이다(§5.4). 로그인은 재시작 전에도 된다 — 쿠키 기본값이 `auto`(D5) |
| R2 | 화면 값이 생기며 "이 값이 어디서 왔나"가 어려워진다 | 줄마다 출처 표시, `.env` 로 내보내기 |
| R3 | 임베딩의 `localhost:1234` 대체값에 기대던 배포 | 릴리즈 노트. 기동 때 "임베딩 주소가 없습니다 — 예전에는 localhost:1234 로 시도했습니다" WARN 한 줄(D6) |
| R4 | ~~환경변수로 정한 LOCAL 서버는 여전히 기동을 막는다(G3)~~ — **해결(2026-12-28)** | 닿지 않는 서버는 차단된 채 등록하고 앱은 뜬다(§5.1 「구현:」) |
| R5 | sqlite-vec 를 확장 없이 열거나 표 없이 띄울 때 `vec_*` 를 가정하는 코드 | 구현 전에 전수 확인 — `VectorStoreProvider` 밖에서 `vec_*` 를 읽는 곳(`QuestionReuseRepository.findSourcePreviewRows()` 의 교차 조인 등) |
| R6 | 게이트가 기존 배포를 막는다 | 기준이 "사용자 0명"이라 운영 중인 배포에는 걸리지 않는다 |
| R7 | `auto`(D5)의 `CookieProcessor` 를 세션 쿠키가 실제로 지나는지 | 구현 첫 단계에서 테스트로 확인한다. 지나지 않으면 마법사가 지금 접속(HTTP/HTTPS)을 보고 `true`·`false` 중 하나를 저장하는 안으로 물러난다 |
| R8 | HTTP 로 쓰면 비밀번호와 세션이 평문으로 오간다 | 마법사와 보안 카드가 지금 접속이 HTTP 임을 보이고 HTTPS 프록시(Caddy)를 권한다. 폐쇄망에서 혼자 쓰는 배포라면 받아들일 수 있는 위험이다 |

## 11. 정할 것 — 결정 (2026-12-24)

| # | 물음 | 결정 | 내용 |
|---|---|---|---|
| D1 | 원격 API 키를 화면에서 받을까 | **받는다** (권장안) | `boot_config` 에 암호화해 두고, 암호 키는 DB 밖의 `{DATA_DIR}/secret.key`(첫 기동에 만든다)에 둔다. DB 사본만으로는 풀리지 않는다. `ProviderCatalog` 의 "키는 받지 않는다" 규칙을 이 경로에 한해 바꾼다 |
| D2 | 접속 방식 기본값 | **로그인 필수**, 관리자가 설정 화면에서 바꿀 수 있다 | 마법사의 기본값이 로그인 필수. 그 뒤에는 보안 카드에서 바꾼다 — 재시작 필요, 환경변수로 정해져 있으면 잠김, 로그인 없음으로 갈 때 경고, 로그인 있는 방식으로 갈 때 관리자 비밀번호 확인(§7) |
| D3 | 런처·감독이 없을 때의 재시작 | **안내만** | 프로세스 안 재시작은 하지 않는다. IDE · 맨 `java -jar` 에는 "앱을 다시 시작하세요"와 방법을 보인다(§5.4) |
| D4 | 새 설치의 벡터 저장소 | **내장(sqlite-vec)** (권장안) | 확장이 안 올라가는 환경(Docker 의 Alpine 이미지 등)이면 Chroma 로 안내 |
| D5 | 세션 쿠키 Secure 를 '자동'(요청이 HTTPS 면 켬)으로 | **`auto` 를 더하고 기본값으로** | 대상은 `USE_CADDY_REVERSE_PROXY_HTTPS`(이름은 그대로, 값 `true`·`false`·`auto`). 바인딩을 `server.servlet.session.cookie.secure` 에서 `app.session-cookie-secure` 로 옮기고, `auto` 는 Tomcat `CookieProcessor` 가 요청마다 정한다(§5.7) |
| D6 | 임베딩의 `localhost:1234` 대체값 | **없앤다** (권장안) | 릴리즈 노트 + 기동 WARN 한 줄(§10 R3) |
| D7 | 사용자는 있고 관리자가 없는 기존 배포 | **게이트 없음, `/setup` 은 열림** (권장안) | §5.2 |

## 12. 구현 진행 (이어서 할 일)

2026-12-24 기준. 커밋은 `develop` 의 `76df61db` · `717da49b` · 0단계 마무리 커밋. 관련 단위 테스트만 돌렸고 **전체 테스트는 아직 돌리지 않았다** — 4단계까지 마친 뒤 한 번 돌린다.

### 12.1 된 것 (0단계 앞 두 항목)

| 항목 | 자리 | 테스트 |
|---|---|---|
| LLM 프로바이더 0개여도 기동 · "설정 안 됨" 예외 | `NotConfiguredChatModel` · `LlmConfig.primaryChatModel()` · `LlmRouter.exhausted()`/`anyCandidateConfigured()` · `exception/LlmNotConfiguredException`(소진의 하위 타입) · `FeatureNotConfiguredException` · `FeatureNotConfigured` · `readiness/Requirement` | `LlmRouterNotConfiguredTest` |
| 임베딩 주소 없음 → 미설정 모델, `localhost:1234` 대체값 삭제(D6) | `NotConfiguredEmbeddingModel` · `EmbeddingBeanConfig` · `application.properties` | — (기동 로그로만) |
| 채팅 문구 | `LlmOutageMessages` · 번들 `error.feature.not-configured.{llm,embedding,vector-store}` · ERROR_CODES `RAG-CFG-001` | `LlmOutageMessagesTest` |
| sqlite-vec 확장 실패·차원 없음에도 기동 | `SqliteVecStatus` · `DataSourceConfig.probeExtension()` · `SqliteVecSchemaInitializer`(청크 표는 만들고 `vec_embeddings` 만 건너뜀) · `SqliteVecVerifier`(던지지 않음) · `VectorStoreFacade.requireReady()`/`vectorsReady()`/`notReady()` | `SqliteVecSchemaInitializerTest` · `DataSourceExtensionProbeTest` |
| 화면에서 넣은 LOCAL 이 닿지 않으면 차단된 채 등록 | `LlmConfig.precheckEditedLocalProviders()` → 닿지 않음(장애 모양)만 `startedUnreachable`, 모델 없음·모호함은 예전처럼 되돌림 | `ProviderCatalogStartupTest.anUnreachableAddedProviderStartsBlocked` |
| 세션 쿠키 `auto`(D5) | `web/AutoSecureCookieProcessor` · `WebConfig.sessionCookieSecureCustomizer` · `app.session-cookie-secure` · `SettingsService` 보안 카드 표시 · OPERATOR_MANUAL | `AutoSecureCookieProcessorTest`(진짜 내장 Tomcat — **R7 확인됨**: Tomcat 이 만든 세션 쿠키가 처리기를 지난다) |

덤: `LlmConfigVerificationTest` 에 `@ResourceLock("global-state")` — `ProviderCatalogStartupTest` 의 프로바이더 겹침(정적)과 함께 돌면 서로의 프로바이더를 봤다.

### 12.2 0단계 마무리 (2026-12-28)

| 항목 | 자리 | 테스트 |
|---|---|---|
| 준비 상태 계산 | `readiness/Feature`(§6.1·§6.2 의 표) · `ReadinessStatus` · `RequirementState` · `ReadinessRules`(§6.3, 순수 함수) · `FeatureReadinessService.snapshot()`(5초 캐시, `invalidate()`) | `ReadinessRulesTest` · `FeatureReadinessServiceTest` |
| RAG 입구 거절 | `FeatureReadinessService.requireDocumentSearch()` — 임베딩·벡터 저장소가 **설정 필요**일 때만(문서 없음·연결 안 됨은 막지 않는다). `AgentService.chat()`·`StreamingAgentService.run()`(세터 주입), HTMX 는 `ChatController` 의 catch | 위 서비스 테스트 |
| 설정 없이 실제 기동 | jar 를 환경변수 없이(격리용 `DATA_DIR`·`SERVER_PORT`·`LAUNCHER_ENABLED=false` 만) 띄움 — chroma 기본: **약 9초에 기동**, health 200. sqlite-vec: 번들 확장 로드, 차원 없음 WARN 뒤 기동. sqlite-vec + 없는 확장 경로: ERROR 두 줄 뒤 기동. 셋 다 `/` 는 `/login` 으로 302(관리자는 3단계 전까지 만들 수 없다) | 수동 |

준비 상태에서 아직 비운 곳: 닿는지는 `ProviderConnectivity` 캐시만 읽는다(LLM·임베딩 — `/settings` 를 연 적이 없으면 "모름" = 막지 않음). Chroma 하트비트·리랭커 주소 상태·"재시작 후 반영"(2단계)·런처(「새 버전」 기능)는 아직 넣지 않았다. 기능 이름의 번들 키(`readiness.feature.<id>`)는 1단계에서 화면과 함께 만든다.

### 12.3 1단계 — 준비 상태 표시 (2026-12-28)

| 자리 | 구현 |
|---|---|
| ① 설정 화면 카드 | `fragments/readiness :: card` — `settings.html` 맨 위에 실제 관리자에게만 자리를 두고 `GET /admin/readiness` 가 채운다. [다시 확인] = `POST /admin/readiness/refresh`(LLM·임베딩·리랭커 서버에 실제로 묻고 캐시를 비운다). [설정하기] 는 `Requirement.fixHref()` |
| ② 알림줄 | `fragments/readiness :: banner` — `layout/base.html` 네트워크 배너 아래. 값은 `GlobalModelAdvice.readinessBanner`(`ReadinessBanner.of(snapshot, viewerIsAdmin())`). 관리자는 핵심 문제 목록, 그 밖은 일반 답변·문서 검색이 막혔을 때만 한 문장. 닫으면 같은 상태인 동안 그 탭에서 다시 뜨지 않는다(`sessionStorage`, 열쇠 = 상태) |
| ③ 기능 자리 | 채팅: 일반 답변이 설정 필요면 입력·보내기를 끄고 이유 · 문서 검색이 설정 필요면 RAG 토글을 Direct 로 돌리고 잠근다. 문서 관리: [업로드 & 인덱싱] 을 끄고 이유. 서버도 거절한다 — `DocumentController.requireUploadReady()`(업로드 둘 · 동기화) |
| ④ API | `GET /api/v1/readiness` — 관리자에게만 요건·사유, 그 밖에는 id·상태. 거절 예외의 본문에는 환경변수 이름을 싣지 않는다 |

확인: `ReadinessFragmentTest`(실제 템플릿·한/영 번들로 카드·알림줄을 그린다) 와 jar 를 로그인 없는 모드로 띄워 브라우저로 채팅·설정·문서 화면을 봤다. 아직 안 한 것: 알림줄을 헤더 배지 폴링(60초)에 실어 갱신하기(지금은 페이지를 그릴 때만), 줄마다 [쓰지 않음](`ui.readiness-muted`), 지식 제안 승인·`/admin` 카드(임베딩 재생성 등)의 기능 자리.

### 12.4 2단계 — 기동 설정 저장·편집·재시작 (2026-12-28)

| 자리 | 구현 |
|---|---|
| 저장 | `V21__boot_config.sql` · `config/boot/BootConfigRepository` |
| 허용 목록 | `config/boot/BootSettingCatalog`(처음 18개 — 접속·보안 5 · 문서 검색 8 · 운영 5. 뒤에 임베딩·Chroma·리랭커 타임아웃 6 · `LLM_CIRCUIT_BREAKER_MINUTES`, 그 뒤 조회 전용이던 13개(LLM 연결·동시성 3 · 리랭크 2 · 질문 임베딩 캐시 3 · 임베딩 사용량 추정 · 이미지 설명 · EMF/WMF · `DB_BACKUP_CRON`)를 더하고 묶음을 답변 LLM·문서 변환으로 나눴다) + `BootSetting.normalize()`(선택지·숫자 범위·http(s) 주소 목록·시간대·줄바꿈 금지). `PROPERTY_OF` 가 이름 → 받는 속성. `BootSettingCatalogTest` 가 이름마다 `application.properties` 의 그 속성이 `${이름` 을 담는지, 라벨·설명이 두 번들에 있는지 본다 |
| 기동 전 읽기 | `BootConfigEnvironmentPostProcessor`(`META-INF/spring.factories`, `ConfigDataEnvironmentPostProcessor.ORDER + 1`) — 읽기 전용 연결, 허용 목록 밖·틀린 값·비밀 값(4단계 전)은 버리고 WARN, `systemEnvironment` 바로 뒤 |
| 출처·대기 | `BootSettingSources` — 기동 때 값과 출처(ENV/SCREEN/DEFAULT)를 떠 두고 저장값과 비교해 줄마다 재시작 대기·잠김·가려짐 |
| 화면 | **설계와 다른 점**: 값을 그 값이 보이는 기존 카드마다 고치게 하지 않고 **「기동 설정」 카드 하나**(`fragments/boot-settings :: card`, `GET /admin/boot-settings` · `POST …/save` · `…/reset`)로 모았다. 기존 보안·연결 카드의 조회 줄은 그대로라 "한 값은 한 곳에서만 고친다"는 지켜진다. 카드마다 편집 줄을 넣는 것은 그 카드의 `SettingItem` 모델을 바꾸는 큰 일이라 미뤘다. **2026-12-30 에 §7 대로 고쳤다** — 46줄 중 36줄이 다른 카드와 겹쳐 있었다. `SettingItem` 을 바꾸는 대신 묶음 조각(`boot-settings :: section`)을 카드마다 불러오고, 겹치던 조회 줄과 조회 전용 카드 셋은 지웠다. 벡터 저장소는 인덱싱 카드가 아니라 LLM 라우팅 아래의 「벡터 DB」 카드에 두었다 |
| D2 | `BootSettingsController.checkAuthChange()` — 로그인 없음으로 가면 확인 체크, 로그인 없음에서 로그인 방식으로 가면 관리자 비밀번호 |
| 재시작 | `restart/AppRestarter`(런처 `OK` → 감독 실행 `RAG_AGENT_SUPERVISED=1` → 안내) · `POST /admin/boot/restart` · `/api/v1/health` 의 `bootId` · 카드의 [다시 시작] 이 새 `bootId` 를 기다렸다 새로 고침 |
| 준비 상태 | 임베딩 주소·차원이 저장돼 재시작을 기다리면 "재시작 후 반영", 관리자 알림줄에 "재시작하면 반영되는 변경 N개" |

실측: jar 를 감독 실행 흉내(종료 코드 3 이면 다시 띄우는 셸 루프)로 띄워 화면에서 `EMBED_BASE_URLS` 를 저장 → 다음 기동이 그 값을 읽었고(`[BOOT CONFIG] … 1개를 읽었다`), `POST /admin/boot/restart` → **종료 코드 3** → 루프가 다시 띄워 `bootId` 가 바뀌었다. 첫 시도는 종료 코드 0 이었다 — 가상 스레드에서 `SpringApplication.exit` 가 던져 `System.exit(3)` 에 닿지 못하고 컨텍스트만 닫힌 JVM 이 정상 종료했다. 플랫폼 스레드 + `finally` 의 `System.exit(3)` 으로 고쳤다.

### 12.5 3단계 — 첫 실행 마법사 (2026-12-28)

| 자리 | 구현 |
|---|---|
| 확인 코드 | `setup/SetupCode` — `AUTH_SETUP_TOKEN`(32자 이상)이 있으면 그 값 그대로, 없으면 Base32 32글자(헷갈리는 I·O·0·1 제외)를 `setup-code.txt`(POSIX 600)에 남기고 관리자가 생길 때까지 유지, 입력은 공백·하이픈·대소문자 무시, 상수 시간 비교, 관리자를 만들면 파일 삭제. 예전 `POST /setup`(관리자만 만드는 폼)도 이 코드를 받는다 |
| 게이트 | `setup/SetupGateFilter` + `SetupGateConfig`(보안 필터 앞) — 통과 목록 §5.2 그대로, 사용자가 생기면 다시 묻지 않고, DB 를 묻지 못하면 막지 않는다 |
| 마법사 | `templates/setup/wizard.html`(기본 레이아웃 없이, DOM 은 `textContent` 만) + `setup/SetupWizardController`(`/setup/verify` · `/setup/test/{llm,embedding,vector}` · `/setup/complete`). 이전 `auth/setup.html` 은 지웠다. 저장은 한 트랜잭션, 두 번째 저장은 409, 저장 뒤 `AppRestarter` → 새 `bootId` 가 보이면 로그인 화면으로 |
| 연결 시험 | `setup/SetupProbe` — `java.net.http` 클라이언트(리다이렉트 안 따름 · 연결 3초 · 읽기 5초), 실패를 refused · timeout · http · model-missing 으로 나눠 말한다. LLM 은 모델 목록 + `ContextWindowProbe`. **1토큰 추론 시험은 넣지 않았다**(모델 목록·창까지) |
| 접속 감지 | `setup/AccessDetector` — 사설·루프백 주소가 보낸 `X-Forwarded-For` 면 프록시 뒤 제안, 다른 PC 면 그 PC 의 IP 로 LLM 주소 후보 |
| 배너 · 데이터 폴더 | `setup/SetupBanner`(관리자가 없을 때 열 주소·코드·파일·방화벽 안내) · `DataSourceConfig.verifyWritable()`(DataSource 전에 써 보고 못 쓰면 `DATA_DIR`·`WorkingDirectory` 를 말하며 멈춤) |
| 보안 배선 | `SecurityConfig` — `/setup/**` CSRF 예외 · 정식 인증 체인의 permitAll · `NoAuthAutoLoginFilter` 통과 · `RateLimitFilter` 의 `setup` 버킷(쓰기만, 분당 10) |
| 실행 스크립트 | `run_by_jar.{sh,cmd}` — `.env` 가 없어도 진행, `RAG_AGENT_SUPERVISED=1` 로 띄우고 종료 코드 3 이면 다시 실행. `run_by_mvn.*` 는 `.env` 만 선택(Maven 이 종료 코드를 1 로 바꿔 감독 실행이 안 된다) |
| 문서 | OPERATOR_MANUAL §4.0(첫 실행 · 복구 SQL · systemd 예시 · Docker 의 `DOMAIN` · 런처 순서) · `.env.example*` 의 쿠키 값 `auto` · ERROR_CODES `RAG-CFG-002` · CLAUDE.md |

실측(2026-12-28, 이 PC): 빈 데이터 폴더 · 환경변수 없이 jar 를 감독 루프로 띄움 → 배너에 주소 셋과 코드 → `/` 302 `/setup`, `/api/v1/readiness` 503 `RAG-CFG-002` → 브라우저 마법사에 코드를 **소문자·공백으로** 넣어 통과 → 이 PC 의 llama-server(1234)를 시험해 모델 1개·창 16,384 → 임베딩 건너뜀 · 내장 sqlite-vec 정상 → 저장 → 종료 코드 3 → 다시 뜬 앱이 기동 설정 4개를 읽고 프로바이더 `local` 을 등록, `setup-code.txt` 삭제, 배너 없음 → 화면은 `/login` 으로. HTTP 요청의 세션 쿠키에는 `Secure` 가 없고 `X-Forwarded-Proto: https` 요청에는 있다.

### 12.6 4단계 — 비밀 값 (2026-12-28)

| 자리 | 구현 |
|---|---|
| 암복호 | `config/boot/SecretBox` — AES-256-GCM, 키는 **DB 밖**의 `{DATA_DIR}/secret.key`(무작위 32바이트, POSIX 600, 처음 암호화할 때 만든다). 암호문 `v1:<base64(iv + 암호문 + 태그)>`. 빈은 `SecretBoxConfig` |
| 목록 | `BootSettingCatalog` 에 「키·비밀 값」 칸 — `OPENAI_API_KEY` · `GEMINI_API_KEY1` · `GEMINI_API_KEY2`(뒤에 더함) · `EMBED_API_KEY` · `RERANK_API_KEY` · `MCP_SERVER_ENABLED`(비밀 아님) · `MCP_READ_API_KEY` · `MCP_ADMIN_API_KEY`(16자 이상, 둘이 같으면 저장 거절 — MCP 서버가 기동을 멈추므로). `Kind.SECRET` 은 공백 금지·최소 길이 |
| 기동 전 | `BootConfigEnvironmentPostProcessor.read(db, dataDir)` 가 `secret=1` 행을 풀어 넣는다. 키 파일이 없거나 바뀌었으면 그 값만 버리고 WARN(값은 로그에 싣지 않는다) |
| 화면 | 「기동 설정」 카드 — 비밀 줄은 비밀번호 칸(새 값을 넣을 때만), 지금 값은 가린 모양(`abc***xyz`), 저장값은 `•••`. 재시작 대기 판정은 저장된 암호문을 풀어 비교(`BootSettingSources`) |
| 마법사 | ④ 답변 LLM 에 **로컬 서버 / 원격 API** — 원격은 OpenAI·Gemini + 키, [연결 시험]은 그 키로 모델 목록을 받아 본다(401·403 이면 "키가 받아들여지지 않았습니다"). 저장 때 같은 트랜잭션에서 암호화해 비밀 행으로 |
| 준비 상태 | 원격 키가 저장돼 재시작을 기다리면 답변 LLM 이 "재시작 후 반영" |

> **바뀜(V26):** LLM 키 셋은 `boot_config` 에서 이름을 붙여 등록하는 `llm_api_key` 로 옮겼다. 마법사도 거기에 쓰고, 프로바이더는 편집 창에서 키를 이름으로 고른다([DATABASE §6.3.3](DATABASE.md)). 임베딩·리랭커·MCP 키는 그대로 여기 있다. 아래 실측은 옮기기 전의 것이다.

실측: 앞 단계의 인스턴스에서 카드로 가짜 `OPENAI_API_KEY` 저장 → `boot_config` 에 `secret=1` 암호문, `secret.key` 생성 → [다시 시작](종료 코드 3) → 다음 기동이 2개를 읽고 `openai-mini`·`openai` 프로바이더가 등록됐다. 평문 키는 로그·카드 HTML 어디에도 없었다.

### 12.7 남은 일

- 전체 테스트(`./mvnw test`, 2026-12-28 4단계 커밋 뒤 한 번): **3,972개 통과 · 실패 0 · 건너뜀 45**. 릴리즈 빌드의 오래 걸리는 테스트(`-Pall-tests`)는 돌리지 않았다 — 실행 스크립트를 고쳤으므로 릴리즈 스크립트 테스트와는 무관하지만 `run_by_*` 는 테스트가 없어 손으로만 확인했다.
- 설계와 다르게 한 것: 기동 설정을 기존 카드마다가 아니라 「기동 설정」 카드 하나에서 고친다(§12.4). "설정을 `.env` 로 내보내기"(R2)는 그대로 미뤘다. 환경변수 LOCAL 의 기동 실패(R4)는 이 뒤에 해결했다(§5.1 「구현:」).

### 12.8 미룬 항목 마무리 (2026-12-28)

| 항목 | 구현 |
|---|---|
| 알림줄 갱신 | `layout/base.html` 의 `#readiness-banner-slot` 이 `hx-get="/ui/readiness/banner" hx-trigger="every 60s"`(헤더 배지와 같은 주기) — 조각은 `fragments/readiness :: bannerFromModel`. 다시 그린 뒤에도 닫기(`sessionStorage`) 규칙을 다시 건다 |
| [쓰지 않음] | 핫 설정 `ui.readiness-muted`(`SettingsKeys.UI_READINESS_MUTED`, 기능 id 쉼표 목록) — `SettingsService` 의 `Kind.ID_SET`(허용 id 만, 목록 순서·중복 없이 저장, 빈 값은 `reset`). 생각 수준 키처럼 일반 항목 격자·`HOT_EDITABLE` 에 넣지 않고 고치는 자리는 카드의 버튼(`POST /admin/readiness/mute`) 하나. 알림줄의 핵심 문제에서 빠지고 카드에서 흐려질 뿐, 기능 자리를 막는 판정은 그대로 |
| 남은 기능 자리 | `/admin` 지식 제안의 [임베딩 실행] · 「임베딩 재생성」의 시작 버튼 둘 — 임베딩·벡터 저장소가 설정 필요면 끄고 이유(`SEARCH_SETUP_MISSING`). 서버도 거절한다(`AdminController.approveSubmission` · `EmbeddingRebuildController.start` → `requireDocumentSearch`) |
| 입력 보강 | 리랭커 주소별 상태(`ProviderConnectivity.lastEndpoint(RERANKER_KEY, …)`) · Chroma 하트비트 · 「새 버전 알림·적용」 기능(`Feature.NEW_VERSION`, 요건 `LAUNCHER`·`LAUNCHER_API` — §5.9 표: 연동 꺼짐·설정 오류 → 설정 필요, 닿지 않음 → 연결 안 됨, 등록만 됨 → 일부 제한). **네트워크가 필요한 둘(Chroma · `LauncherClient.status()` — 캐시가 낡으면 런처에 묻는다)은 `FeatureReadinessService.Background` 가 가상 스레드에서 묻고 지난 답을 쓴다** — 아직 답이 없으면 "모름"이라 막지 않는다 |
| 1토큰 추론 | `SetupProbe.infer()` — 모델을 고르면 `max_tokens=1` 한 번(30초 — 첫 요청에 모델을 올리는 서버), 200 이면 내용이 비어도 통과, 아니면 `inference` 실패. 원격 API 시험에는 하지 않는다(키 확인은 모델 목록으로) |

실측: 앞 단계 인스턴스에서 Chroma 가 꺼져 있어 첫 계산은 "모름", 5초 뒤 "연결 안 됨"으로 바뀌었다. 카드에서 OCR 줄을 [쓰지 않음] → 흐려지고 [다시 쓰기], 핵심 기능 `rag` 를 쓰지 않음으로 두면 `/ui/readiness/banner` 에서 빠지고 되돌리면 다시 나왔다.
