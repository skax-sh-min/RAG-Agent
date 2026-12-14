# RAG Agent — Spring AI / Java 21

내 문서를 근거로 답하는 자체 호스팅 Q&A 도우미입니다. 매뉴얼·설계서·발표 자료(PDF, PPTX, DOCX, TXT, Markdown)를 올리고 채팅으로 물으면, 검색된 문단을 근거로 답변을 쓰고 출처를 함께 보여 주며 그 답이 문서에 근거하는지 확인합니다. 폐쇄망 안에서 로컬 LLM만으로도 동작합니다.

- **근거 있는 답변** — 분류 → 검색 → 답변 → 검증의 에이전트 파이프라인. 근거가 부족하면 다시 검색하고 답이 문서를 벗어나면 고쳐 쓰며, 그래도 검증하지 못한 답변에는 미검증 표시를 붙입니다.
- **하이브리드 검색** — 벡터 유사도·BM25 키워드 검색·공유 큐레이션 지식을 RRF로 합칩니다.
- **문서 속 이미지까지** — 문서의 이미지를 추출해 Vision 모델로 설명을 붙여 그 내용도 검색되게 하고, 스캔 PDF는 OCR로 읽을 수 있습니다.
- **로컬 우선** — OpenAI 호환 서버(LM Studio, llama.cpp)나 클라우드 프로바이더를 라우팅·장애 전환·동시성 제한과 함께 씁니다. 완전한 오프라인 구성은 Docker 없이 SQLite + sqlite-vec로 돌아갑니다.
- **함께 키우는 지식** — 사용자가 잘못된 내용을 신고하고 새 지식을 제안하면 관리자가 검토해 검색 코퍼스에 반영합니다.

Spring Boot 4.1 + Spring AI 2.0, Java 21 기반이며 Thymeleaf + HTMX 웹 UI(한국어/영어)와 REST API를 제공합니다.

## 지원 환경

앱은 **64비트 JDK/JRE 21 이 있는 OS** 면 실행됩니다. 네이티브 부품(sqlite-vec · Tesseract OCR)과 `scripts/` 의 스크립트에 따라 OS 마다 사정이 다릅니다:

| OS / 아키텍처 | 앱(jar) | sqlite-vec — jar 에 번들 | `scripts/` 의 스크립트 |
|---|---|---|---|
| Windows 10 이상, x64 | 지원 | 번들 | `run_by_jar.cmd`, `run_by_mvn.cmd`, `release.cmd` |
| macOS arm64(Apple Silicon) | 지원 | 번들 | `run_by_jar.sh`, `run_by_mvn.sh`, `macos_*` (Apple Container) |
| macOS x64(Intel) | 지원 | 번들 | `run_by_jar.sh`, `run_by_mvn.sh` |
| Linux x64 · arm64, glibc(Ubuntu · Debian · RHEL 계열 등) | 지원 | 번들 | `run_by_jar.sh`, `run_by_mvn.sh`, `ubuntu_*` (Docker) |
| Docker 이미지(Alpine / musl) | 지원 | **번들 사용 불가** — 직접 준 `vec0` 마운트 | `docker-compose.yml` |
| 그 밖(Windows ARM · 32비트 OS/JVM · BSD 등) | JVM 이 있으면 실행은 되나 미검증 | 번들 없음 — chroma 백엔드 또는 직접 준 `vec0` | — |

OS 별 자동 검증(CI)은 없습니다(GitHub Actions 미사용): 테스트(`mvn test -Pall-tests`)와 릴리즈 스크립트는 **Windows** 에서 실제로 돌려 확인했고, macOS·Linux 는 여기의 스크립트와 절차를 따르며, Windows 외 플랫폼의 번들 sqlite-vec 파일은 체크섬만 확인했고 실제 로드는 확인하지 못했습니다. 로컬(비 Docker) 실행에서 스캔 PDF OCR 을 쓰려면 호스트에 Tesseract(kor + eng)가 필요하고, 아니면 `IMAGE_OCR_ENABLED=false` 로 끕니다. 자세한 내용은 [OPERATOR_MANUAL.md §3.1](docs/OPERATOR_MANUAL.md#31-필수-소프트웨어).

## 실행 방법

### Docker Compose (권장)

```bash
cp .env.example .env   # 환경변수 설정
docker-compose up --build
```

### 로컬 빌드

```bash
# git 훅 설치 (클론 후 1회 실행)
sh scripts/install-hooks.sh

# 테스트 포함 빌드 (평소 묶음 — 오래 걸리는 테스트는 빠진다, 아래 참고)
mvn clean package

# 오래 걸리는 테스트까지 전부 포함한 빌드 (릴리즈 빌드가 하는 것)
mvn clean package -Pall-tests

# 테스트 생략 빌드 (빠름)
mvn clean package -DskipTests

# Exploded 빌드 — fat JAR로 묶지 않고 계층화된 디렉터리로 추출
mvn clean package -DskipTests
java -Djarmode=tools -jar target/rag-agent-*.jar extract --destination target/extracted
```

빌드 완료 후 `target/rag-agent-*.jar` 파일이 생성됩니다.

**테스트 묶음** — 실제 프로세스를 수십 번 띄우는 테스트 클래스 몇 개(릴리즈 스크립트 테스트, `@Tag("long-running")`, 합쳐 10분 안팎)는 혼자 빌드 시간을 정해서 평소 `mvn test`·`mvn package` 에서는 빠집니다. 릴리즈 빌드는 전부 돌립니다.

| 명령 | 도는 테스트 |
|---|---|
| `mvn test` | 평소 묶음 — `long-running` 제외 |
| `mvn test -Pall-tests` | 전부 (`scripts/release.sh` 가 이것으로 빌드) |
| `mvn test -Plong-running-tests` | 오래 걸리는 것만 — 릴리즈 스크립트를 고친 뒤 돌린다 |

> **Exploded 실행** — 위 `extract` 단계 완료 후, 풀어진 레이아웃에서 바로 실행합니다. JVM이 런타임에 JAR을 해제할 필요가 없어 기동이 빠릅니다:
> ```bash
> java -jar target/extracted/rag-agent-*.jar
> ```
> `--destination target/extracted`는 최초 1회만 실행하면 되며, 이후에는 `java -jar` 명령만 사용합니다.

### 로컬 실행

> **벡터 스토어 백엔드** — 기본은 ChromaDB. `VECTORSTORE_TYPE=sqlite-vec`로 설정하면 벡터를 SQLite 파일에 저장하고 아래 **"Chroma 서버" 단계를 생략**할 수 있습니다 (`vec0` 네이티브 확장은 jar 에 들어 있습니다 — Windows x64 · macOS arm64/x64 · Linux x64/arm64(glibc). 그 밖의 플랫폼·Docker/Alpine 은 직접 준비 — [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md) 참조). 인터넷·Docker 없이 sqlite-vec + 로컬 llama-server로만 돌리는 폐쇄망 구성은 [OPERATOR_MANUAL.md §4.5](docs/OPERATOR_MANUAL.md#45-폐쇄망air-gapped--노-도커-실행) 참조.

> **Chroma 버전 — v2 API 필수.** Spring AI 2.0.2의 `ChromaApi`는 `/api/v2/tenants/{tenant}/databases/{database}/…` 경로만 호출하는데 tenant/database 개념은 Chroma v1 API에 존재하지 않으므로, **v1 시절 서버(0.5.x 이하)와는 호환되지 않습니다**. 아래 명령과 `docker-compose.yml`은 `:latest` 대신 `chromadb/chroma:1.0.21`로 태그를 고정합니다 — Chroma는 메이저 업그레이드에서 HTTP API를 바꾼 전례가 있어 `:latest`는 어느 날 조용히 앱을 깨뜨릴 수 있습니다. 버전을 올릴 땐 의도적으로 이 태그를 바꾸세요.

#### 개발 모드 (소스 직접 실행)

```bash
# 1. Chroma 서버 (별도 터미널)
docker run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 2. 환경변수 설정
cp .env.example .env

# 3. 애플리케이션 실행
mvn spring-boot:run
```

#### JAR 실행 (빌드 후)

```bash
# 1. Chroma 서버 (별도 터미널)
docker run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 2. 환경변수 로드 후 JAR 실행
export $(grep -v '^#' .env | xargs)
java -jar target/rag-agent-*.jar
```

> **업데이트** — 새 버전 확인·받기·검증·설치·롤백은 **app-launcher**(이 앱과 같은 PC 의 다른 앱을 띄우고 감독하는 JDK 전용 작은 서비스, 별도 저장소)가 합니다. app-launcher 로 띄우면 `/admin` 「새 버전」 카드가 그 상태를 보이고 업데이트를 맡길 수 있고, 다른 방법으로 띄우면 앱은 업데이트 요청을 하지 않습니다. 설정은 [OPERATOR_MANUAL.md §6.2.3](docs/OPERATOR_MANUAL.md#623-새-버전과-업데이트-app-launcher).

#### macOS — Apple Container (Apple Silicon 대안)

```bash
# 0. 설치 (최초 1회): https://github.com/apple/container/releases 에서 .pkg 다운로드

# 1. 컨테이너 시스템 시작 (설치 후 또는 재부팅 후 1회)
container system start

# 2. Chroma 시작 (별도 터미널)
container run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 3. 환경변수 로드 후 실행
export $(grep -v '^#' .env | xargs)
mvn spring-boot:run

# 종료
container stop <CONTAINER_ID>
container system stop
```

> 편의 스크립트 `scripts/macos_run_by_apple_container.sh`를 사용하면 위 단계를 자동으로 수행합니다.

접속: http://localhost:8080

채팅·문서 사용법은 [USER_MANUAL.md](docs/USER_MANUAL.md)를, `/admin`·`/settings` 관리 작업은 [ADMIN_MANUAL.md](docs/ADMIN_MANUAL.md)를, 배포·LLM 설정은 [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md)를 참고하세요.

> 코드를 고칠 때: [CLAUDE.md](CLAUDE.md)가 안정적인 지도(스택·파일 역할·규약·하드 제약)이고, [docs/PITFALLS.md](docs/PITFALLS.md)에 각 규칙의 근거와 **실제로 깨졌던 기록**이 있습니다 — 거기 이름이 나온 파일을 고치기 전에 해당 항목을 읽으세요. 테이블·컬럼과 벡터 저장 구조는 [docs/DATABASE.md](docs/DATABASE.md)에 정리돼 있습니다. 호출 지점별 생각 수준의 출하값을 어떻게 쟀는지는 [docs/THINKING_EVALUATION.md](docs/THINKING_EVALUATION.md)에 있습니다.

## 릴리즈 방법 (스크립트)

릴리즈 스크립트를 상황별로 쓰는 절차입니다. 아래 예시는 `pom.xml`이 `0.5.7-SNAPSHOT`일 때 `0.5.7`을 릴리즈합니다. 명령은 저장소 루트에서 실행합니다.

| 환경 | 명령 |
|---|---|
| Windows (cmd · PowerShell) | `scripts\release.cmd [옵션]` — Git for Windows 의 bash 로 `release.sh` 를 실행합니다 |
| Linux · macOS · Git Bash | `sh scripts/release.sh [옵션]` — 아래 예시의 `scripts\release.cmd` 를 이것으로 바꿔 읽으세요 |

### 어느 경우인가

| | **gh 있음** (`gh auth status` 가 로그인됨) | **gh 없음** |
|---|---|---|
| **`main` 에 직접 push 가능** | [경우 1](#경우-1--main-직접-push--gh-있음) — 명령 하나로 게시까지 | [경우 2](#경우-2--main-직접-push--gh-없음) — 푸시와 게시를 손으로 |
| **`main` 은 PR 로만 받음** | [경우 3](#경우-3--main-은-pr-만--gh-있음) — PR 병합 뒤 게시 명령 하나 | [경우 4](#경우-4--main-은-pr-만--gh-없음) — 푸시·PR·게시를 손으로 |

- **gh 확인:** `gh auth status` 가 `Logged in to github.com` 을 출력하면 "gh 있음"입니다. 설치는 `winget install GitHub.cli`, 로그인은 `gh auth login`(처음 한 번)입니다.
- **`main` 이 PR 만 받는지 확인:** GitHub 저장소의 *Settings → Branches*(또는 *Rules*)에서 `main` 에 "Require a pull request before merging" 이 켜져 있으면 PR 만 받습니다. 모르겠으면 경우 1·2 로 해 보세요. 푸시가 거절되면 원격에는 아무것도 올라가지 않으니, [문제가 생겼을 때](#문제가-생겼을-때)의 "`main` 푸시가 거절됨" 줄을 따라 PR 로 이어 가면 됩니다.

### 모든 경우에 공통 — 시작 전 준비

1. 최신 `main` 에서 시작하고, 작업 트리가 깨끗해야 합니다(새 파일도 없어야 합니다 — 스크립트가 거절합니다):
   ```bash
   git switch main
   git pull
   git status          # "nothing to commit, working tree clean"
   ```
2. `pom.xml` 의 버전이 `0.5.7-SNAPSHOT` 인지 확인합니다. 스크립트는 `-SNAPSHOT` 을 뗀 `0.5.7` 을 릴리즈하고, 끝나면 `0.5.8-SNAPSHOT` 으로 올려 둡니다. 다른 버전으로 하려면 `scripts\release.cmd 0.6.0` 처럼 버전을 줍니다.
3. (선택) 먼저 시험 빌드를 해 봅니다. git 은 건드리지 않고 `target\release\` 에 jar 와 체크섬만 만듭니다:
   ```bash
   scripts\release.cmd --build-only
   ```

**스크립트가 묻는 질문은 세 번이고, 모두 `y` 로 답합니다.** 다른 답은 전부 "아니오"이며, 그때까지 한 일을 되돌리고 멈춥니다.

| 언제 | 질문 | 뜻 |
|---|---|---|
| 빌드 전 | `Make a release now? (…)` | 괄호 안이 이번 실행이 할 일입니다 — 푸시·게시 여부를 확인하세요 |
| 빌드 전 | `Release version 0.5.7 (tag v0.5.7; …) - is this the right version?` | 버전·태그·다음 SNAPSHOT 확인 |
| 빌드·검증 뒤, 커밋 전 | `Commit, tag …?` / `Create branch release/0.5.7 …?` | 여기서 `y` 를 해야 git 에 커밋이 생깁니다 |

빌드는 오래 걸리는 테스트까지 전부 돌려 15분 안팎 걸립니다. 방금 같은 커밋으로 테스트를 다 돌렸다면 `-st` 를 붙여 테스트를 건너뛸 수 있습니다(예: `scripts\release.cmd -st`).

### 경우 1 — main 직접 push + gh 있음

1. 실행합니다:
   ```bash
   scripts\release.cmd
   ```
2. 질문 셋에 `y`.
3. 스크립트가 나머지를 다 합니다: `main` 에 `release: v0.5.7` 커밋 → 태그 `v0.5.7` → `chore: begin 0.5.8-SNAPSHOT` 커밋 → `main` 과 태그 푸시 → 초안 릴리즈에 두 파일 업로드 → 게시. 마지막 줄이 `release: published v0.5.7: …` 이면 끝입니다.
4. [확인](#게시-확인)으로 갑니다.

### 경우 2 — main 직접 push + gh 없음

1. 로컬에서 커밋·태그까지만 하도록 실행합니다:
   ```bash
   scripts\release.cmd --no-publish
   ```
2. 질문 셋에 `y`. 로컬 `main` 에 커밋 둘과 태그 `v0.5.7` 이 생기고, 스크립트가 남은 명령을 출력하고 멈춥니다. 출력되는 `gh …` 명령은 gh 가 없으니 건너뜁니다.
3. 푸시합니다:
   ```bash
   git push origin main
   git push origin v0.5.7
   ```
4. GitHub 에서 게시합니다 — 저장소의 *Releases → Draft a new release*:
   1. *Choose a tag* 에서 방금 푸시한 `v0.5.7` 을 고릅니다(새 태그를 만들지 마세요).
   2. 제목은 `0.5.7`, *Generate release notes* 를 누릅니다.
   3. `target\release\` 의 `rag-agent-0.5.7.jar` 와 `rag-agent-0.5.7.jar.sha256` 두 파일을 끌어다 놓고, **업로드가 둘 다 끝날 때까지** 기다립니다.
   4. *Set as a pre-release* 는 체크하지 않은 채 *Publish release*.
5. [확인](#게시-확인)으로 갑니다.

### 경우 3 — main 은 PR 만 + gh 있음

1. PR 모드로 실행합니다:
   ```bash
   scripts\release.cmd --pr
   ```
2. 질문 셋에 `y`. 스크립트가 하는 일: 새 브랜치 `release/0.5.7` 에 커밋 둘과 태그 `v0.5.7` → 브랜치와 태그 푸시 → **초안** 릴리즈에 두 파일 업로드 → `release/0.5.7` → `main` PR 생성 → 로컬은 `main` 으로 돌아옵니다. **이 시점의 릴리즈는 초안이라 아직 아무 설치에도 알려지지 않습니다.**
3. 출력된 PR 을 GitHub 에서 열어 **"Create a merge commit"** 으로 병합합니다. 병합 버튼 옆 ▾ 에서 고르고, *Squash and merge* 나 *Rebase and merge* 는 쓰지 않습니다(태그가 붙은 커밋이 `main` 이력에서 빠집니다). 이 항목이 없으면 *Settings → General → Pull Requests* 에서 "Allow merge commits" 를 켜야 합니다.
4. 병합된 뒤 릴리즈를 게시합니다:
   ```bash
   gh release edit v0.5.7 --draft=false
   ```
5. 로컬을 정리합니다:
   ```bash
   git switch main
   git pull
   git branch -d release/0.5.7
   git push origin --delete release/0.5.7     # PR 화면에서 "Delete branch" 를 눌렀다면 생략
   ```
   **`release/0.5.7` 브랜치는 지워야 합니다** — 남아 있으면 같은 버전으로 `--pr` 을 다시 실행할 때 스크립트가 거절합니다(다음 버전에는 영향 없음).
6. [확인](#게시-확인)으로 갑니다.

### 경우 4 — main 은 PR 만 + gh 없음

1. PR 모드 + 로컬 전용으로 실행합니다:
   ```bash
   scripts\release.cmd --pr --no-publish
   ```
2. 질문 셋에 `y`. 로컬에 브랜치 `release/0.5.7`(커밋 둘)과 태그 `v0.5.7` 이 생기고, 로컬은 `main` 으로 돌아옵니다(`main` 은 그대로). 출력되는 `gh …` 명령은 건너뜁니다.
3. 브랜치와 태그를 푸시합니다:
   ```bash
   git push origin release/0.5.7
   git push origin v0.5.7
   ```
4. GitHub 에서 PR 을 만듭니다: 저장소 첫 화면의 *Compare & pull request*(또는 *Pull requests → New pull request*, base `main` ← compare `release/0.5.7`). 제목은 `release: v0.5.7`.
5. PR 을 **"Create a merge commit"** 으로 병합합니다(경우 3 의 3번과 같은 주의).
6. 병합된 뒤 릴리즈를 게시합니다 — 경우 2 의 4번과 같습니다(*Releases → Draft a new release* → 태그 `v0.5.7` → 두 파일 업로드 → *Publish release*). 이 경우는 병합 뒤에 릴리즈를 처음 만드므로 초안 단계를 거칠 필요가 없습니다.
7. 로컬을 정리합니다 — 경우 3 의 5번과 같습니다.
8. [확인](#게시-확인)으로 갑니다.

### 게시 확인

릴리즈 페이지의 `v0.5.7` 이 **Latest** 표시를 달고 있고 두 파일이 붙어 있어야 합니다. app-launcher 가 보는 응답은 다음과 같이 확인합니다:

```bash
curl -s https://api.github.com/repos/skax-sh-min/RAG-Agent/releases/latest
# "tag_name": "v0.5.7" 이고, 첨부 파일 둘이 모두 "state": "uploaded"
```

### 문제가 생겼을 때

| 상황 | 상태 | 할 일 |
|---|---|---|
| 빌드 전 질문에서 아니오 · 사전 점검 실패(`working tree is not clean` · `behind origin` · `tag … already exists` · `branch release/… already exists` 등) | **아무것도 바뀌지 않음** | 메시지의 원인을 고치고 처음부터 다시 실행합니다(뒤처짐은 `git pull`, 남은 `release/…` 브랜치는 경우 3 의 5번처럼 삭제) |
| 빌드·테스트 실패, 또는 커밋 전 질문에서 아니오 | `pom.xml` 이 되돌려짐, git 불변 | 원인을 고치고 다시 실행합니다 |
| 경우 1·2 에서 `git push origin main` 이 거절됨(보호된 `main`) | 로컬 `main` 에 커밋 둘 + 태그, 원격은 그대로 | `git branch release/0.5.7` 뒤 `git push origin release/0.5.7 v0.5.7` → 경우 4 의 4번부터 이어서 합니다. 병합 뒤 `git pull` 하면 로컬 `main` 이 원격과 맞춰집니다 |
| 경우 1·3 에서 `creating the draft release failed` | 브랜치·태그는 푸시됨 | 스크립트가 출력한 `gh release create …` 를 다시 실행하거나, 경우 2 의 4번처럼 웹에서 만듭니다 |
| 경우 1 에서 `… was created with its files but not published` | 초안이 있음 | `gh release edit v0.5.7 --draft=false` 또는 GitHub *Releases* 의 초안에서 *Publish release* |
| 잘못된 릴리즈를 이미 게시함 | — | 태그를 옮기거나 파일을 바꾸지 말고 고친 다음 버전을 게시합니다 — 아래 수작업 절차의 「잘못됐을 때」 표 |

옵션 전체와 스크립트의 정확한 동작은 [OPERATOR_MANUAL.md §6.2.4](docs/OPERATOR_MANUAL.md#624-릴리즈-만들기-로컬-스크립트)에 있습니다.

## 릴리즈 방법 (수작업)

**app-launcher** 로 실행하는 설치는 **GitHub의 최신 릴리즈**로 새 버전을 알아채고 그 릴리즈로 업데이트합니다([OPERATOR_MANUAL.md §6.2.3](docs/OPERATOR_MANUAL.md#623-새-버전과-업데이트-app-launcher) 참조). 릴리즈가 아래 모양이어야 인식합니다.

| 항목 | 규칙 |
|---|---|
| 태그 | `vX.Y.Z` — 예: `v0.5.7`, 릴리즈 커밋에 붙입니다 |
| jar 안의 버전 | `X.Y.Z` — 태그에서 `v`를 뗀 값. jar에는 빌드 때의 `pom.xml` 버전(`build.version`)이 들어 있고, 이것이 태그와 다르면 app-launcher 가 **업데이트를 거절**합니다 |
| 첨부 파일 1 | `rag-agent-X.Y.Z.jar` — Maven이 만든 파일 그대로 |
| 첨부 파일 2 | `rag-agent-X.Y.Z.jar.sha256` — `sha256sum` 형식, `<해시 64자>  rag-agent-X.Y.Z.jar`. 없으면 app-launcher 가 설치하지 않습니다 |
| 상태 | **게시됨** — 초안(draft)도, 시험판(pre-release)도 아니어야 합니다. jar가 첨부되지 않은 릴리즈는 아예 알리지 않습니다 |

> 보통은 스크립트가 아래 1~7단계를 대신 합니다 — 위 [「릴리즈 방법 (스크립트)」](#릴리즈-방법-스크립트)를 따르세요. 이 절차는 스크립트를 쓸 수 없을 때, 또는 스크립트가 무엇을 하는지 볼 때 씁니다.

아래는 `pom.xml`이 `0.5.7-SNAPSHOT`일 때 `0.5.7`을 릴리즈하는 순서입니다. 저장소 루트에서 실행하세요.

**1. 준비** — 최신 `main`에서, 작업 트리가 깨끗해야 합니다:

```bash
git switch main && git pull
git status          # "nothing to commit, working tree clean" 이어야 함
```

**2. 릴리즈 버전 설정** — `pom.xml`에서 프로젝트 자신의 `<version>`(`<artifactId>rag-agent</artifactId>` 바로 다음 줄이며, Spring Boot 부모의 버전이 *아닙니다*)을 `0.5.7-SNAPSHOT`에서 `0.5.7`로 바꿉니다.

**3. 테스트 포함 빌드**

```bash
mvn clean package -Pall-tests   # → target/rag-agent-0.5.7.jar (오래 걸리는 테스트까지 전부)
```

jar에 올바른 버전이 들어갔는지 확인합니다:

```bash
# Linux / macOS / Git Bash
unzip -p target/rag-agent-0.5.7.jar META-INF/build-info.properties | grep build.version     # build.version=0.5.7
```
```bat
:: Windows 10 이상 cmd
tar -xOf target\rag-agent-0.5.7.jar META-INF/build-info.properties | findstr build.version
```

**4. 체크섬 파일 만들기** — 파일 이름에 경로가 붙지 않도록 jar가 있는 폴더 안에서 만듭니다:

```bash
# Linux / Git Bash   (macOS: shasum -a 256 rag-agent-0.5.7.jar > rag-agent-0.5.7.jar.sha256)
cd target
sha256sum rag-agent-0.5.7.jar > rag-agent-0.5.7.jar.sha256
```
```bat
:: Git Bash 없는 Windows cmd   (.cmd 파일 안에서는 %h 대신 %%h)
cd target
for /f %h in ('certutil -hashfile rag-agent-0.5.7.jar SHA256 ^| findstr /r "^[0-9a-f]*$"') do @echo %h  rag-agent-0.5.7.jar> rag-agent-0.5.7.jar.sha256
```

`cmd` 방식은 줄 끝이 CRLF로 끝납니다 — 앱은 이를 받아들이지만 `sha256sum -c`는 받아들이지 못합니다. 두 방식의 해시는 같습니다. 5단계 전에 저장소 루트로 돌아오세요(`cd ..`) — 7단계에서 올릴 두 파일은 `target/`에 있습니다.

**5. 커밋·태그, 그리고 개발 이어가기**

```bash
git commit -am "release: v0.5.7"              # 이 커밋의 pom.xml 은 0.5.7
git tag -a v0.5.7 -m "Release 0.5.7"

# 이제 pom.xml 을 0.5.8-SNAPSHOT 으로 바꿉니다 — 안 바꾸면 이후 main 에서 만든 빌드가 계속 0.5.7 이라고 자처합니다
git commit -am "chore: begin 0.5.8-SNAPSHOT"
```

> `main`이 풀 리퀘스트로만 받는다면, 릴리즈 커밋을 브랜치에 만들어 머지하고, **`0.5.7`이 들어 있는 머지된 커밋**에 태그를 붙인 뒤, 버전 올리기는 두 번째 풀 리퀘스트로 하세요.

**6. 푸시**

```bash
git push origin main
git push origin v0.5.7
```

**7. GitHub에서 게시** — *Releases → Draft a new release*: 이미 푸시한 태그 `v0.5.7`을 고르고, 제목은 `0.5.7`, *Generate release notes*로 릴리즈 노트를 만든 뒤(필요하면 고칩니다), `target/`에서 `rag-agent-0.5.7.jar`와 `rag-agent-0.5.7.jar.sha256`을 끌어다 놓고, **모든 업로드가 끝날 때까지 기다린** 다음, *pre-release*는 체크하지 않은 채 *Publish release*를 누릅니다.

**8. 확인** — 릴리즈 페이지에 올린 파일이 모두 보여야 합니다. app-launcher 가 다음 확인(앱 설정의 `update.check`) 때나 관리자가 `/admin`에서 *지금 확인*을 눌렀을 때 알아챕니다. 앱이 보는 응답은 다음으로 볼 수 있습니다:

```bash
curl -s https://api.github.com/repos/skax-sh-min/RAG-Agent/releases/latest
# "tag_name": "v0.5.7" 이고, 첨부 파일이 모두 "state": "uploaded"
```

**잘못됐을 때**

| 상황 | 할 일 |
|---|---|
| 로컬에서 태그만 붙임, 푸시 전 | `git tag -d v0.5.7` 후 고쳐서 다시 태그 |
| 태그는 푸시했고 릴리즈는 게시 전 | GitHub에서 초안 삭제 → `git push origin :refs/tags/v0.5.7`, `git tag -d v0.5.7` → 5단계부터 다시 |
| 이미 게시함 | **태그를 옮기거나 파일을 바꿔치기하지 마세요** — 런처가 이미 받아 옛 체크섬으로 확인했을 수 있습니다. 수정한 `0.5.8`을 새로 게시하고, 잘못된 릴리즈는 게시 취소하거나 삭제해 더는 알리지 않게 합니다 |

## 환경 변수

### 연결 / 인증

| 변수 | 필수 | 기본값 | 설명 |
|------|------|--------|------|
| `SERVER_PORT` | — | `8080` | 애플리케이션이 리스닝할 포트. 다른 로컬 서비스와 충돌할 때만 변경 |
| `AUTH_ENABLED` | — | `true` | Spring Security 폼 로그인 on/off(`app.auth.enabled`). `false`면 no-login 배포 — CSRF 끄고 stateless 세션, `NoAuthAutoLoginFilter`가 게스트/관리자 신원을 주입하며 관리자가 생기기 전까지 `/setup`으로 보냅니다 — [OPERATOR_MANUAL.md §9.4](docs/OPERATOR_MANUAL.md) 참고 |
| `AUTH_MANAGEMENT_ONLY` | — | `false` | `AUTH_ENABLED=false`일 때만 의미 있음(`app.auth.management-only`). 채팅·조회는 게스트에 열어두고 `/admin/**`과 문서 쓰기 라우트만 실제 로그인을 요구합니다(게이트는 `hasRole("ADMIN")`이지 단순 인증이 아닙니다) |
| `AUTH_GUEST_IDENTITY` | — | `shared` | no-auth 방문자에게 `userId`를 주는 방식(`app.auth.guest-identity`): `shared`(전원 한 게스트, 기존 동작) / `ip` / `cookie` / `hybrid`(권장 — 장수 `rag_visitor` 쿠키, 없으면 IP). 알 수 없는 값·공백은 `shared`로 정규화됩니다 |
| `LOCAL_LLM_URL` | 이 provider 사용 시 ✅ | 없음 | `providers[1]`(`local`) 엔드포인트 (임베딩 폴백으로도 사용, 아래 G3 검증 대상 아님). **미설정·공백이면 이 provider가 통째로 비활성화됨** — 더 이상 `http://localhost:1234/v1`로 조용히 폴백하지 않음. 값을 설정하면 기동 시 `GET {URL}/models`로 접속 가능·모델명 일치 여부를 검증하며, 실패하면 **애플리케이션이 시작되지 않는다**(G3, [OPERATOR_MANUAL.md §5.2](docs/OPERATOR_MANUAL.md#52-프로바이더-속성) 참고) |
| `LOCAL_LLM_KEY` | — | `no-key` | `providers[1]` API 키. **로컬 엔드포인트(llama-server)는 키 불필요** — `LOCAL_LLM_URL`만 설정돼 있다면 키가 비어도 LOCAL provider는 등록됨(`no-key` 치환) |
| `LOCAL_LLM_MODEL` | — | `google/gemma-4-e4b` | `providers[1]` 모델명 — 서버 `/v1/models` 의 id, **또는 다른 모델과 겹치지 않는 그 일부**(예: LM Studio 가 `google/gemma-4-e4b` 를 보고할 때 `gemma-4-e4b`; 대소문자 무시). G3 가 기동 시 서버의 전체 id 로 해석하고, 모든 요청에는 그 id 가 실린다 |
| `LOCAL_LLM_TYPE` | — | `BOTH` | `providers[1]` 작업 유형(`app.llm.providers[1].type`): `MICRO_TEXT`/`LIGHT_TEXT`/`TEXT`/`VISION`/`LIGHT_BOTH`/`BOTH`. 기본 `BOTH`(전 작업 처리); 예: 로컬 모델을 채팅 텍스트 전용으로 한정하려면 `TEXT` |
| `LOCAL_LLM_URL_2` | 사용 시 ✅ | 없음 | `providers[2]`(`local-2`) 엔드포인트 — `providers[1]`(`local`)과 동일 role·priority로 등록되는 두 번째 로컬 LLM 인스턴스로, 요청이 둘 사이에 least-in-flight로 로드밸런싱됨 — [OPERATOR_MANUAL.md §5.4 예제 5/7](docs/OPERATOR_MANUAL.md) 참고. **미설정·공백이면 이 provider가 통째로 비활성화됨**(회귀 0 — 2대째가 없으면 그냥 비워두면 `local` 단독으로 동작). **값을 설정하면 기동 시 검증하며(G3) 실패 시 애플리케이션이 시작되지 않는다** — "설정은 했지만 서버가 아직 안 떠 있다"가 예전처럼 런타임 폴백으로 넘어가려면 `LLM_VERIFY_LOCAL_MODELS_ON_STARTUP=false`가 필요함 |
| `LOCAL_LLM_KEY_2` | — | `no-key` | `providers[2]` API 키 (로컬 엔드포인트는 무시 — 비우면 `no-key` 치환, `LOCAL_LLM_KEY`를 상속하지 않음) |
| `LOCAL_LLM_MODEL_2` | — | `LOCAL_LLM_MODEL` 폴백 | `providers[2]` 모델명 — 보통 `providers[1]`과 동일 모델을 다른 서버에 복제 |
| `LOCAL_LLM_TYPE_2` | — | `BOTH` | `providers[2]` 작업 유형(`app.llm.providers[2].type`). 값 집합은 `LOCAL_LLM_TYPE`과 동일. 보통 `BOTH` |
| `LOCAL_FAST_LLM_URL` | 사용 시 ✅ | 없음 | §6.21 태스크별 모델 오프로딩 — `providers[0]`(`local-fast`) 엔드포인트. **미설정·공백이면 이 provider가 통째로 비활성화됨** — `MICRO_TEXT`는 `local`이 흡수하되, **대화 요약만은 흡수하지 않고 생략**(채팅은 원본 history 폴백). **값을 설정하면 기동 시 검증하며(G3) 실패 시 애플리케이션이 시작되지 않는다** — [OPERATOR_MANUAL.md §5.4 예제 6](docs/OPERATOR_MANUAL.md) 참고 |
| `LOCAL_FAST_LLM_KEY` | — | `no-key` | `providers[0]` API 키. `LOCAL_LLM_KEY`와 마찬가지로 로컬 엔드포인트는 보통 불필요 |
| `LOCAL_FAST_LLM_MODEL` | — | `Qwen3.5-0.8B-Q4_K_M.gguf` | `providers[0]` 모델명 |
| `LLM_VERIFY_LOCAL_MODELS_ON_STARTUP` | — | `true` | (`app.llm.verify-local-models-on-startup`) — G3 토글. `true`면 URL이 설정된 각 LOCAL provider에 대해 기동 시 `GET {URL}/models`를 호출해 접속 가능·모델명 일치(정확 일치, 또는 유일한 부분 일치 → 서버 id 사용)를 확인하고, 어느 모델에도 없거나 여러 모델에 걸리거나 서버가 안 뜨면 애플리케이션이 시작되지 않는다(단, `LOCAL_LLM_URL`·`LOCAL_LLM_URL_2` 중 **한 대만** 안 뜨면 그 서버를 차단한 채 기동한다). 로컬 서버가 앱보다 늦게 뜨는 배포 순서 레이스가 있을 때만 `false`로 끌 것 — 그 경우 예전처럼 첫 요청 실패 후 런타임 폴백된다 |
| `LLM_ROUTING_MODE` | — | `COST_FIRST` | 기본 라우팅 모드 (`app.llm.default-routing-mode`). 폐쇄망/로컬 전용은 `LOCAL_ONLY`로 외부 프로바이더 호출 차단 — `LOCAL_ONLY`로 설정하면 채팅 사이드바의 라우팅 전략 드롭다운 자체가 사라짐(어떤 모드를 골라도 결과가 같으므로) |
| `LLM_DEFAULT_PROVIDER_CONCURRENCY` | — | `3` | 질의 경로 프로바이더별 동시성 게이트(`app.llm.default-provider-concurrency`) — 앱이 한 프로바이더에 보내는 동시 요청이 이 값을 절대 넘지 않음(LLM 서버의 실제 `--parallel` 값에 맞춤). 프로바이더별 오버라이드: `app.llm.providers[N].concurrency` |
| `LLM_PERMIT_WAIT_TIMEOUT_SECONDS` | — | `60` | 동시성 슬롯 대기 상한(`app.llm.permit-wait-timeout-seconds`) — 초과 시 read timeout까지 기다리지 않고 즉시 HTTP 429 + `Retry-After` 응답. 인덱싱/백그라운드 LLM 호출에는 적용되지 않음 |
| `LLM_TEMPERATURE` | — | `0.2` | 일반/RAG 대화형 호출(분류·답변·평가·재순위) temperature(`app.llm.temperature`) — 허용 범위 0.0~0.3(클램프). **`/settings`에서 핫 수정** — `ClassifierService`/`AnswerService`/`RerankerService`가 매 호출 재조회, 재기동 없이 다음 호출부터 적용. 빈 생성 시점에 각 프로바이더의 `OpenAiChatOptions`에도 고정되는데, 이는 모델 주위에 자체 `ChatClient`를 구성해 호출별 오버라이드를 받을 수 없는 프레임워크 내부 호출(예: 멀티쿼리 확장)을 위한 기동 시점 폴백 값 — 이런 호출은 재기동해야만 변경이 반영됨 |
| `LLM_MAX_TOKENS` | — | `12000` | **블로킹** LLM 호출(분류·키워드 추출·MD 교정·TXT 구조화 등) 전용 completion 길이 상한 — 스트리밍 채팅/Direct 답변은 이 값과 무관(대신 SSE 타임아웃이 제한). 대화 히스토리 예산·MD 교정 섹션 분할 크기도 같은 값을 공유. **검증 호출만은 예외** — 자체 상한 2,048토큰을 쓴다(JSON 몇 필드짜리 응답이 좁은 컨텍스트에서 completion 예산 전체를 예약하면 안 되므로). **모델 컨텍스트 윈도우 자체가 아님** — 실제 LLM 서버 컨텍스트(`--ctx-size`)에 여유를 두고 설정할 것. 기본값 `12000`은 **32k 이상** 컨텍스트를 전제하고, 하한이 `8000`이라 8k~10k 모델은 지원하지 않습니다 — [PIPELINE.md §4.1](docs/PIPELINE.md#41-appllmmax-tokensllm_max_tokens-크기-산정--로컬-llm-컨텍스트-윈도우와의-관계) · [OPERATOR_MANUAL §8](docs/OPERATOR_MANUAL.md#8-문제-해결) 참고 `/settings`에서 핫 수정 가능(8,000~64,000). |
| `DIRECT_LLM_TEMPERATURE` | — | `0.5` | meta/Direct 답변 전용 temperature(`app.llm.direct-temperature`), `LLM_TEMPERATURE`와 별개, `[0.0, 1.0]`으로 clamp. **`/settings`에서 핫 수정** — 재기동 없이 다음 Direct 호출부터 적용 |
| `LLM_INDEXING_TEMPERATURE` | — | `0.0` | 모든 ungated 백그라운드/인덱싱 호출 전용 temperature(`app.llm.indexing-temperature`) — 키워드 추출, MD 교정, TXT 구조화, 이미지 설명/분류, 스레드 제목 생성, 대화 요약. `LLM_TEMPERATURE`/`DIRECT_LLM_TEMPERATURE`와 별개라 그 값이 무엇이든 이 추출/분류형 호출은 결정적으로 유지됨. `[0.0, 0.1]`으로 clamp — 출력이 파싱되는 추출 작업이라 표본추출의 다양성이 이득이 아니라 결함이고, 0에서 반복에 빠지는 로컬 모델을 깨울 만큼만 열어 둠. **`/settings`에서 핫 수정** — 재기동 없이 다음 호출부터 적용 |
| `CREATIVE_LLM_TEMPERATURE` | — | `0.7` | **C(응용) 응답 모드 전용** temperature(`app.llm.creative-temperature`), `[0.0, 1.0]` clamp. `LLM_TEMPERATURE`가 `[0.0, 0.3]`으로 묶여 있어(문서 충실 답변이 표본추출로 흔들리면 안 된다) 창의 생성이 원천 봉쇄되기 때문에 따로 둔 값. **`/settings`에서 핫 수정 가능**하며 블로킹·스트리밍 **양쪽**에 적용됨 |
| `LLM_SHRINK_STEP` | — | `1` | 컨텍스트 초과로 프롬프트가 거절되면 재시도마다 덜어낼 문서 수(`app.llm.shrink-step`). 사전 예산이 이미 창에 맞춰 놓은 뒤라 여기까지 오는 초과는 대개 아슬아슬하므로 반씩이 아니라 한두 개씩 줄인다. 재시도 상한이 5회라 **이 값 × 5** 가 도달 가능한 최대 축소폭이고, 거기서도 안 되면 `RAG-LLM-003`. 핫 수정 가능 |
| `CREATIVE_MODE_ENABLED` | — | `true` | **C(응용) 응답 모드를 열지 말지**(`app.llm.creative-mode-enabled`). 위 온도가 "C가 **어떻게** 답할까"라면 이 값은 "C를 **열어 둘까**" — 검색된 문서 밖의 내용을 생성하는 유일한 모드라 배포처에 따라 처음부터 제공하지 않는 편이 맞을 수 있다. `false`면 채팅 입력창에서 C 버튼이 (비활성이 아니라) **아예 사라지고**, 그럼에도 도착한 요청(REST·손으로 만든 폼)은 서버가 `N`으로 강등한다. 이미 C로 답한 과거 턴의 `[C]` 표기·배지는 그대로 남는다. **`/settings`에서 핫 수정 가능** |
| `OPENAI_API_KEY` | — | — | OpenAI providers 사용 시 필요. 미설정 시 해당 providers 자동 비활성화 |
| `GEMINI_API_KEY1` / `GEMINI_API_KEY2` | — | — | Gemini providers 사용 시 필요(NORMAL/PREMIUM 쌍마다 키 1개 — [OPERATOR_MANUAL.md §5](docs/OPERATOR_MANUAL.md#5-llm-프로바이더-설정) 참고). 미설정 시 해당 providers 자동 비활성화 |
| `GEMINI_MODEL` | — | `gemini-3.5-flash-lite` | Gemini NORMAL 티어 두 provider(`providers[3]` gemini-flash-lite, `providers[4]` gemini-flash) 모델명 오버라이드. 두 provider는 **기본값부터 같은 모델**을 서로 다른 API 키로 부르는 로드밸런싱 쌍(같은 priority)이라 이 변수 하나가 둘을 함께 바꾼다 — 서로 다른 모델을 쓰려면 `application.properties` 의 각 `providers[N].model` 줄을 직접 지정할 것 |
| `EMBED_BASE_URLS` | — | `LOCAL_LLM_URL` | 임베딩 전용 엔드포인트, `,` 로 여럿(**`,` 권장** — `;` 도 받지만 셸로 `.env` 를 읽는 실행 스크립트에서 깨진다. `A,B,C` = 같은 모델·차원의 복제본: least-in-flight 분산, 닿지 못한 주소는 30초 건너뜀). 미설정 시 `LOCAL_LLM_URL` 사용(예전 단일 이름 `EMBED_BASE_URL` 도 읽는다) |
| `EMBED_API_KEY` | — | `LOCAL_LLM_KEY` | 임베딩 API 키. 미설정 시 `LOCAL_LLM_KEY` 사용 |
| `EMBED_MODEL` | — | `text-embedding-nomic-embed-text-v1.5` | 임베딩 모델명 |
| `EMBED_DIMENSIONS` | sqlite-vec 시 | — | 임베딩 모델의 실제 출력 차원 (`app.embedding.dimensions`). `sqlite-vec` 필수 (vec0 DDL에 고정 — 모델 실제 차원과 일치: nomic=768, bge-m3=1024). chroma는 무시 |
| `EMBED_USAGE_FALLBACK_ENABLED` | — | `true` | 임베딩 서버가 토큰 사용량을 반환하지 않을 때 `/llm-usage` 대시보드에 0 대신 입력 텍스트 길이 근사(chars/4)로 기록 |
| `EMBED_MAX_CHUNK_CHARS` | — | `0` (비활성) | 임베딩 서버 배치/토큰 한계에 맞추는 청크 문자 수 하드 상한. `input (N tokens) is too large ... (batch size: 512)` 에러 시 설정(예: `450`). 초과 청크는 줄 경계에서 강제 재분할. 먼저 서버 배치를 키우는 것(`llama-server -b/-ub`)을 권장 — [OPERATOR_MANUAL §8](docs/OPERATOR_MANUAL.md#8-문제-해결) 참조 |
| `EMBED_MAX_CONCURRENT_BATCHES` | — | `1` | §6.21 E2 — 단일 문서 인덱싱 시 서브배치 병렬 임베딩 수(`1`=직렬, 기본 → 회귀 0). 대략 (엔드포인트 수 × 엔드포인트별 병렬)로 설정해 단일 대용량 파일이 E1 엔드포인트를 채우게 |
| `VECTORSTORE_TYPE` | — | `chroma` | 벡터 스토어 백엔드 — `chroma` 또는 `sqlite-vec` |
| `SQLITE_VEC_EXTENSION_PATH` | — | — | sqlite-vec 전용, 선택 — 직접 준 `vec0` 로더블 확장 경로(주면 언제나 그 파일이 이깁니다). 비우면 jar 에 든 확장을 씁니다(버전은 `pom.xml` 의 `sqlite-vec.version`, 빌드가 받아 체크섬을 확인해 넣습니다). Docker/Alpine · 번들하지 않는 플랫폼 · `-Dsqlite-vec.skip=true` 로 빌드한 jar 는 직접 지정이 필요합니다 |
| `CHROMA_HOST` | — | `http://localhost` | Chroma 서버 호스트 (chroma 백엔드) |
| `CHROMA_PORT` | — | `8001` | Chroma 서버 포트 (chroma 백엔드) |
| `DATA_DIR` | — | `./data` | 문서·레지스트리·SQLite DB 저장 경로 |
| `APP_TIME_ZONE` | — | `Asia/Seoul` | 사람이 읽는 서버의 시계 — 로그 시각(날짜·오프셋 포함)·감사 로그 파일 회전·DB 백업 시각과 파일 이름. DB·API 의 시각은 이 값과 무관하게 UTC 이고, JVM·컨테이너의 시간대(`TZ`)는 읽지 않는다 |
| `UPLOAD_MAX_TOTAL_SIZE` | — | `0`(무제한) | 배포 전체 저장 상한. `20GB`/`500MB`처럼 단위를 붙일 수 있고 접미사가 없으면 바이트. `DATA_DIR` 아래 `documents`+`converted`+`images`를 센다 — 업로드 원본만이 아니라 인덱싱이 만드는 변환 MD·추출 이미지까지. 초과 시 업로드는 413 `RAG-UP-002`로 거부된다. `documents/backup/`은 제외라(아래) 문서를 지우면 실제로 자리가 난다 — [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md#업로드-크기-제한) 참고 |
| `BACKUP_RETENTION_DAYS` | — | `30` | 문서 삭제 시 원본이 보관되는 `documents/backup/`의 보관 일수. `0` = 기간 제한 없음 |
| `BACKUP_MAX_SIZE` | — | `2GB` | 같은 폴더의 용량 상한 — 초과 시 오래된 것부터 삭제. `0` = 용량 제한 없음. 이 앱이 만든 백업만 지운다 |

### 이미지 처리 / 속도 제한 / 감사 로그

| 변수 | 기본값 | 설명 |
|------|--------|------|
| `IMAGE_DESCRIPTION_ENABLED` | `true` | `LazyVisionService` on/off (`app.image-description.enabled`). `@ConditionalOnProperty` 빈 게이트라 **재기동 필요**. `false`면 이미지 마커만 저장하고 검색 시 Vision 호출 없음. 지식 제안 본문 이미지의 승인 시점 설명 생성도 같은 스위치가 막는다 — 꺼두면 이미지는 표시만 되고 검색에는 기여하지 않음 |
| `IMAGE_OCR_ENABLED` | `true` | 스캔 PDF 페이지의 Tesseract OCR (`OcrService`, 동일한 구조적 빈 게이트) |
| `IMAGE_OCR_TESSDATA_PATH` | (빈 값) | Tesseract `tessdata` 디렉터리 절대경로. 비우면 `TESSDATA_PREFIX` 환경변수 → 시스템 기본 경로 순으로 탐색 |
| `DOCX_EMF_CONVERT` | `true` | DOCX EMF 벡터 이미지를 Batik으로 PNG 변환 (추가 설치 불필요) |
| `DOCX_WMF_CONVERT` | `false` | DOCX WMF 이미지를 LibreOffice headless로 변환 (`soffice`가 PATH에 있어야 해서 기본 off). 끄면 해당 이미지는 `[이미지(변환불가): …]` 마커로 남음 |
| `RATE_LIMIT_ENABLED` | `true` | 사용자별 토큰 버킷 전체 스위치 (`app.rate-limit.*`) |
| `RATE_LIMIT_CHAT_PER_MINUTE` | `60` | 사용자당 `/chat` 분당 요청 수 |
| `RATE_LIMIT_UPLOAD_PER_MINUTE` | `10` | **새 파일을 받는** 요청의 분당 수(`POST /ui/documents/upload`, `POST /api/v1/documents`, 그리고 게스트도 부를 수 있는 제안 본문 이미지 업로드 `POST /curated/submissions/images`). 문서 화면 조회·목록 갱신·내보내기·태그 편집은 default 버킷을 쓴다 |
| `RATE_LIMIT_SYNC_PER_MINUTE` | `3` | 폴더 동기화 분당 요청 수 |
| `RATE_LIMIT_IMAGE_PER_MINUTE` | `300` | `/images/` 분당 요청 수 |
| `RATE_LIMIT_DEFAULT_PER_MINUTE` | `120` | 그 외 경로 기본값 |
| `AUDIT_ENABLED` | `true` | 감사 이벤트를 `data/audit/audit.log`에 기록 (`app.audit.*`) |
| `AUDIT_MAX_FILE_SIZE` | `10MB` | 롤링 크기 기준 — Logback `AUDIT_FILE` appender의 롤오버 기준이기도 함 |
| `AUDIT_MAX_HISTORY_DAYS` | `7` | 압축된 감사 파일 보관 일수 |
| `AUDIT_TOTAL_SIZE_CAP` | `100MB` | `data/audit/` 전체 크기 상한 |

### RAG 튜닝

| 변수 | 기본값 | 권장 범위 | 설명 |
|------|--------|-----------|------|
| `CHUNK_SIZE` | `1500` | 300 ~ 2000 | 문서 청크 크기 (문자 수) |
| `CHUNK_OVERLAP` | `0` | 0 ~ CHUNK_SIZE × 0.25 | 청크 경계 문맥 보완용 중복 문자 수. 기본값 `0` — 섹션 인식 분할이 이미 소제목·부모 헤딩 컨텍스트를 청크에 붙여 주고, `0`이면 문서 내보내기(아래 참고)의 재조립 결과가 원본과 정확히 일치함 |
| `MIN_CHUNK_SIZE` | `500` | 50 ~ CHUNK_SIZE × 0.25 | 너무 작은 청크를 인접 청크와 병합할 최소 길이 기준 (`CHUNK_SPLIT_GRANULAR=true`면 아예 무시됨) |
| `CHUNK_SPLIT_GRANULAR` | `false` | true/false | 청크 분할 전략. `false`=크기 기준 병합(짧은 챕터를 묶어 `CHUNK_SIZE`를 채움). `true`=**소제목마다 분할**, `MIN_CHUNK_SIZE` 무시 — 단 "제목+2문장 이내" 도입부 챕터만 아래 하위 챕터와 통합. 표·코드 블록은 경계를 `CHUNK_SIZE`의 ±50%까지 옮겨 통째로 유지하고(기본 경로는 `CHUNK_OVERLAP`만큼만 옮길 수 있는데 그 기본값이 0), PPTX/PDF는 슬라이드를 넘는 병합을 하지 않음(1슬라이드=1청크 — 슬라이드 내부 섹션은 합치므로 제목만의 청크는 생기지 않음). 핫 수정 가능하지만 **이미 인덱싱된 문서는 재인덱싱해야 전환** — 켠 뒤 문서 하나에 ↺를 눌러 두 전략을 나란히 비교할 수 있음. [OPERATOR_MANUAL.md §6.5](docs/OPERATOR_MANUAL.md#65-청크-분할-전략-크기-기준-병합--소제목-최대-분할) 참고 |
| `SEARCH_TOP_K` | `10` | 2 ~ 15 | 벡터 검색 반환 문서 수. 검증 호출에 실리는 발췌량(`topK × CHUNK_SIZE`, 이 앱 최대의 단일 요청)도 이 값이 정하므로, 모델 컨텍스트가 좁으면 여기부터 낮춘다 |
| `SEARCH_SIMILARITY_THRESHOLD` | `0.3` | 0.0 ~ 0.75 | 청크 유지 최소 코사인 유사도 (`0.0`=전체 수용). **벡터 축에만** 걸린다(`VectorStoreProvider` 내부라 큐레이션 축도 함께 걸러지지만 BM25는 아님) — 올리면 키워드 축의 상대 비중이 함께 올라가므로 `SEARCH_RRF_KEYWORD_WEIGHT`와 같이 올리지 말 것. 통과한 청크가 `SEARCH_TOP_K` 의 70% 보다 적으면 그 질의에서 0.05 낮춰 한 번 더 거른다(문서 검색만, 큐레이션 축 제외) |
| `SEARCH_MULTIQUERY_ENABLED` | `true` | true/false | 검색 전 질의 전처리 on/off — 멀티쿼리 확장과 아래 §10.12 후속 질문 독립화를 **함께** 켜고 끕니다(같은 성질의 호출이라 스위치도 하나) |
| `SEARCH_MULTIQUERY_MIN_LENGTH` | `15` | 0 ~ 20 | 단순한 생략 임계값이 아니라 **질의 전처리 두 종류의 경계**입니다. **이상**이면 멀티쿼리 확장(이때 원본 질의 검색은 확장을 기다리지 않고 병렬 실행), **미만**이면 §10.12 독립화 — `"그 설정은 어디야?"` 같은 짧은 후속 질문을 최근 **질문들**(답변은 쓰지 않습니다)로 자립적인 검색어로 다시 쓰고, 그 한 값을 벡터·BM25·큐레이션 축과 리랭커·분류기가 함께 씁니다(답변 프롬프트의 질문은 원문 그대로). 둘은 여집합이라 한 턴에 이런 호출을 둘 쓰지 않습니다. `0`=확장만, 독립화는 영영 안 함 |
| `CHAT_MAX_QUESTION_CHARS` | `10000` | 500 ~ 100000 | 채팅 질문의 최대 글자 수(재기동). 실제 상한은 이것과 **서빙 모델의 컨텍스트 창에 들어가는 길이** 중 작은 쪽입니다(넘으면 "이 모델에서는 약 N자까지"로 사전 거절). 500자를 넘는 질문은 전문 대신 앞뒤 발췌와 추린 핵심 낱말로 검색하고, 2,000자를 넘으면 LLM 이 검색문·키워드도 만듭니다(`SEARCH_MULTIQUERY_ENABLED` 스위치 공유). 답변은 늘 질문 전문을 봅니다 |
| `SEARCH_HYBRID_ENABLED` | `true` | true/false | RRF에 BM25(FTS5) 키워드 축 추가 (§10.7.2 — FTS 인덱스는 이 플래그와 무관하게 인덱싱 시점에 채워지므로 재인덱싱 불필요) |
| `SEARCH_RETRY_ESCALATE` | `true` | true/false | **재검색** 에스컬레이션 — 플래그 하나로 두 축: 후보 풀 `round(topK × (1 + 0.5 × 재검색횟수))`(상한 `×3`) **및** 최종 컷 `topK + 재검색횟수`(검증 호출에 여유가 있을 때만 적용). 후보 풀만 키우면 같은 topK 자리를 놓고 경쟁하는 문서만 바뀌어, 컷 바로 뒤의 근거는 매 시도 계속 밖에 머문다. 재시도는 직전 컷에서 **근거로 쓰이지 않은 하위 청크를 최대 1/3 밀어내기도** 하므로, 후보 풀을 예전처럼 2배로 키울 필요가 없어졌다 |
| `SEARCH_RERANK_ENABLED` | `false` | true/false | RRF 후 LLM 리랭킹 단계 (턴당 LLM 1콜 추가) |
| `SEARCH_CANDIDATE_MULTIPLIER` | `3` | 2 ~ 5 | LLM 리랭킹 후보 풀 크기 — `topK × N` |
| `RERANK_BASE_URLS` | _(비면 꺼짐)_ | URL(들) | 교차 인코더 리랭커 서버, 복제본은 `,` 로 여럿(**`,` 권장**, least-in-flight, 닿지 못한 주소는 30초 건너뜀, 예전 `RERANK_BASE_URL` 도 읽음) (`llama-server --reranking`, 예: `http://localhost:28095`). 값이 있으면 `SEARCH_TOP_K × 2` 개 후보를 점수로 재순위하고 최종 컷은 `max(5, ⌈SEARCH_TOP_K × 2/3⌉)` (파생값, `/settings` 조회 전용 — 기본 10 이면 후보 20 · 컷 7). LLM 리랭킹을 대신한다 |
| `RERANK_API_KEY` | _(비어 있음)_ | 비밀 | 선택. 리랭커로 `Authorization: Bearer <키>` 를 보낸다(임베딩의 `EMBED_API_KEY` 와 같은 역할). 비면 헤더를 싣지 않는다 |
| `RERANK_MODEL` | `bge-reranker-v2-m3` | 이름 | 재순위 요청의 `model` |
| `RERANK_TIMEOUT_SECONDS` | `15` | 초 | 재순위 한 번의 읽기 타임아웃 (`RERANK_CONNECT_TIMEOUT_SECONDS` 5, `RERANK_MAX_CONCURRENT` 2) |
| `SEARCH_RERANK_MIN_SCORE` | `0.0` | -20 ~ 20 | 재검색 문턱(핫, 교차 인코더가 켜져 있을 때만). 한 턴의 첫 검색에서 리랭크 1위 점수가 이 값 미만이면 LLM 이 새 검색어를 만들어 다시 찾는다. 모델의 원점수이고 `bge-reranker-v2-m3` 으로 잰 값 |
| `AGENT_ENABLED` | `false` | true/false | 채팅 **Tool 선택**(재기동). 켜면 표준(N) 모드 RAG 턴마다 소형 LLM 호출이 한 번 늘고(분류와 병렬) 모델이 `searchKnowledge`·`findRelatedDocuments`·`queryCatalog`·`analyzeImpact`(로그인한 관리자는 `requestDocumentChange` 도)를 고른다. 못 고르거나 실패하면 평소의 문서 검색으로 가며, 꺼져 있으면(기본) 아무것도 바뀌지 않는다. 운영 매뉴얼 §6.14 |
| `MCP_SERVER_ENABLED` | `false` | true/false | 앱의 Tool(검색·조회, 영향도 분석 시작, 수정안 제안 — 코퍼스를 직접 바꾸는 Tool 은 없다)을 MCP 서버(`/api/v1/mcp`, STATELESS streamable HTTP, API 키 필수)로 공개한다. 꺼져 있으면 엔드포인트 자체가 없다. 재기동 필요 |
| `MCP_READ_API_KEY` / `MCP_ADMIN_API_KEY` | _(비어 있음)_ | 비밀, 16자 이상 | MCP 키(`Authorization: Bearer <키>` 또는 `X-API-Key`). 읽기 키는 관리자 Tool(`getDocument`, `requestDocumentChange`, `findChunks`, `proposeChunkEdit`, `getChangeJob`, `queryCatalog` 의 `reports.open`·`usage.summary`)을 뺀 전부를 부를 수 있다. 비운 키는 그 역할을 끄고, 둘 다 비면 모든 요청이 401 |
| `RATE_LIMIT_MCP_PER_MINUTE` | `60` | 회 | MCP 엔드포인트의 IP 별 버킷(키 추측도 이 한도에 걸린다) |
| `SEARCH_MAX_ATTEMPTS` | `3` | 1 ~ 5 | 질문 하나가 돌릴 수 있는 최대 검색 횟수(첫 검색 포함, 핫). `1` = 다시 찾지 않음 |
| `SEARCH_TAG_CANDIDATE_MULTIPLIER` | `2` | 1 ~ 5 | 태그 선택 시 후보 풀 확대 — `candidateK = max(candidateK, topK × N)` |
| `SEARCH_RRF_KEYWORD_WEIGHT` | `0.5` | 0.5 ~ 3.0 | 가중 RRF(Phase 7-A) — BM25 키워드 축 가중치. 벡터 축(MultiQuery 1~3개)은 항상 `1/축개수`로 그룹 정규화되므로 `1.0`이면 정규화된 벡터 그룹과 동일 비중이고, 기본값은 의도적으로 그 절반이다. BM25(`chunk_fts`, `tokenize='trigram'`)는 **같은 문자 체계 안에서만 동작하는 리터럴 매처**라 한글 질문은 영문으로 쓰인 청크와 trigram이 하나도 겹치지 않아 그 청크가 키워드 축 지원을 전혀 못 받는 반면, 흔한 토큰 하나가 겹친 무관 청크는 그 축에서 1~2위를 차지한다. 단일 언어 코퍼스이고 파일명·오류코드·API명 같은 정확 매칭이 의미 검색보다 중요하면 `1.0` 쪽으로 올릴 것. `SEARCH_HYBRID_ENABLED=false`면 무영향 |
| `SEARCH_RRF_K` | `60` | 20 ~ 100 | 가중 RRF(Phase 7-A) — RRF 순위융합 상수 k(원논문 기본값 60) |
| `SEARCH_CURATED_QA_ENABLED` | `true` | true/false | §10.10 — 큐레이션 Q&A 축(승인된 지식 제안이 예약 version `"curated"` 네임스페이스에 임베딩됨)을 RRF 융합에 포함할지 여부. `false`면 해당 검색 자체를 생략 |
| `SEARCH_CURATED_QA_WEIGHT` | `1.0` | 0.5 ~ 5.0 | §10.10 — 큐레이션 축 가중치, 키워드축과 동일하게 그룹 정규화 없이 그대로 적용(벡터축은 항상 `1/축개수`). 기본값 **`1.0`** — 정규화된 벡터 축 그룹과 동등하다는 뜻이다. §10.11 에서 좋아요/제안 두 축이 이 값 하나로 합쳐졌다. 그보다 높이면 질문과 크게 관련 없는 항목이 올라온다: 이 축들은 후보가 적어 웬만하면 자기 축에서 상위 랭크를 받는데 거기에 가산점까지 주면 "이 축에 무엇이든 있으면 끌어올린다"에 가까워진다. 신뢰할 만하다는 것과 지금 이 질문에 관련이 있다는 것은 다른 문제이고, 관련성은 이미 RRF 랭크가 재고 있다. 올릴 근거가 생기면 그때 올린다(핫 수정). |
| `SEARCH_CURATED_QA_MIN_SIMILARITY` | `0.5` | 0.0 ~ 1.0 | 큐레이션 축 벡터 절반의 최소 코사인 유사도 — `SEARCH_SIMILARITY_THRESHOLD` 위에 한 번 더 건다. 큐레이션 풀은 작아서 문턱만 넘으면 그 축의 1위가 되고, RRF 는 순위만 보므로 그 1위는 상위 문서와 비슷한 점수를 받는다. bge-m3 에서는 무관한 한국어 질문도 0.35~0.44 를 내서, 문서 임계값만으로는 큐레이션 1건이 골든셋 26문항 중 25문항의 상위 10개에 끼었다. 키워드로만 찾힌 큐레이션 항목도 질문의 내용어 둘(내용어가 더 적으면 전부)이 들어 있어야 받는다. `0` = 문서 임계값만. 핫 수정 가능 |
| `SEARCH_QUERY_EMBED_CACHE_ENABLED` | `true` | true/false | 쿼리 임베딩 캐시(Phase 7-A) — 정규화된 질의 → 벡터를 Caffeine 인메모리 캐시에 저장해 반복·유사 질문의 임베딩 왕복을 생략. 캐시 히트 시 `embed` usage도 기록 안 됨 |
| `SEARCH_QUERY_EMBED_CACHE_MAX_SIZE` | `500` | 100 ~ 5000 | 쿼리 임베딩 캐시 최대 엔트리 수 |
| `SEARCH_QUERY_EMBED_CACHE_TTL_SECONDS` | `600` | 60 ~ 3600 | 쿼리 임베딩 캐시 TTL(초, write 기준 만료) |
| `MAX_RETRY_COUNT` | `2` | 0 ~ 4 | 증거 부족 시 재검색 최대 횟수 |

### 대화 메모리 / 요약 캐시

**RAG 턴**의 대화 이력 주입 길이는 `LLM_MAX_TOKENS × 0.5`(최소 1,000자)로 자동 계산됩니다. 원문 그대로 보내는 폴백 경로와 아래 요약 캐시 경로 모두 같은 예산을 받으므로, 두 경로 사이를 오가도 LLM에 전달되는 컨텍스트 *양*은 달라지지 않습니다.

**Direct 턴은 예산이 다릅니다**(§10.13). 프로바이더의 컨텍스트 창에서 `입력 예산 − 문서가 차지할 자리`로 파생되며, 검색이 돌지 않으므로 그 자리가 0입니다 — 즉 RAG 값보다 클 수도, **작을 수도** 있습니다(창이 좁으면 정직한 값이 기존 고정 상한보다 작고, 원래 Direct 경로에는 예산 가드가 아예 없었습니다). 예산 때문에 이력이 잘리면 답변이 그 사실을 말합니다(`budgetNote`). 두 경로가 읽는 규칙은 `HistoryPolicy` 하나이고, 각 이전 턴을 요약으로 실을지 본문으로 실을지도 거기서 정합니다 — [PIPELINE.md §3.1](docs/PIPELINE.md) 참고.

| 변수 | 기본값 | 설명 |
|------|--------|------|
| `MEMORY_FETCH_LIMIT_TURNS` | `10` | 폴백 경로(및 요약 경로 입력)에서 문자 예산 적용 전 조회할 최근 turn 상한 |
| `SUMMARY_MAX_CACHED_THREADS` | `3` | 요약 캐시(LRU)가 동시에 유지하는 최대 thread 수 |
| `SUMMARY_MAX_SUMMARY_CHARS` | `2000` | 생성된 요약 문자열의 상한 (초과 시 잘림) |
| `SUMMARY_RECENT_RAW_TURNS` | `2` | 요약 뒤에 원문 그대로 덧붙일 최근 turn 수 (이 turn들도 예산 안에서 최신 우선으로 채워짐) |
| `SUMMARY_PRECOMPUTE_TTL_SECONDS` | `15` | 동일 thread에 대한 중복 요약 사전계산(precompute) 억제 창(초) |

> 형식별 분할 전략 상세 → [USER_MANUAL.md §4.1](docs/USER_MANUAL.md#41-형식별-청크-분할-전략)

로컬 LLM (LM Studio, Ollama 등) 사용 시 — `.env`만 설정하면 됩니다:
```env
LOCAL_LLM_URL=http://localhost:1234/v1
# LOCAL_LLM_KEY는 로컬 엔드포인트에선 선택 (비우면 no-key 치환)
LOCAL_LLM_KEY=
LOCAL_LLM_MODEL=google/gemma-4-e4b
EMBED_MODEL=text-embedding-nomic-embed-text-v1.5
```

## 구성

```
rag_java/
├── pom.xml                            # Spring Boot 4.1.2 + Spring AI 2.0.2
├── Dockerfile / docker-compose.yml
├── .env.example
├── scripts/
│   ├── install-hooks.sh               # 클론 후 1회 실행으로 git 훅 활성화
│   └── hooks/
│       └── pre-commit                 # .env 우발 커밋 방지
└── src/main/
    ├── java/com/example/ragagent/
    │   ├── agent/
    │   │   ├── AgentState.java        # 불변 record — 노드 간 파이프라인 상태
    │   │   └── AgentGraph.java        # 그래프 실행 엔진 (switch expression)
    │   ├── config/
    │   │   ├── AppProperties.java     # @ConfigurationProperties (LlmConfig 포함)
    │   │   └── WebConfig.java         # ChatClient 빈 + i18n (CookieLocaleResolver); CORS 매핑은 일부러 두지 않는다
    │   ├── audit/
    │   │   └── AuditLogger.java                # 감사 이벤트 → Logback AUDIT_FILE appender
    │   ├── context/
    │   │   ├── ThreadContext.java              # 요청별 record (threadId, userId, locale)
    │   │   └── ThreadContextResolver.java      # HandlerMethodArgumentResolver
    │   ├── controller/
    │   │   ├── ChatController.java             # REST POST /api/v1/chat; HTMX /ui/chat, /ui/chat/stream, 스레드 관리
    │   │   ├── DocumentController.java         # REST /api/v1/documents, /api/v1/images; 비동기 업로드 (202+taskId)
    │   │   ├── OperationsController.java       # REST GET /api/v1/health, /api/v1/llm/usage; HTMX 스레드 목록 + LLM 카드
    │   │   ├── AdminController.java            # /admin, /admin/chunks; 문서 재인덱스; 큐레이션 Q&A + 지식 제안 검토
    │   │   ├── CuratedSubmissionController.java # /curated/submissions — 지식 제안 게시판(등록·철회·본문 이미지 업로드·미확인 배지)
    │   │   ├── SettingsController.java         # /settings 조회 + /admin/settings/update|reset
    │   │   ├── AuthController.java             # /login, /signup, /setup 페이지 컨트롤러; 회원가입 후 자동 로그인
    │   │   ├── GlobalExceptionHandler.java     # RFC 9457 ProblemDetail; 400/413 처리
    │   │   └── GlobalModelAdvice.java          # @ControllerAdvice; authEnabled 모델 속성 전체 뷰 주입
    │   ├── exception/                          # 도메인 예외 클래스
    │   ├── ingestion/
    │   │   ├── DocumentIndexer.java            # 핵심 인덱싱 로직; 3단계 동기화; DocRegistry SQLite
    │   │   ├── DocRegistry.java                # doc_registry SQLite 테이블 관리
    │   │   ├── VectorStoreFacade.java          # VectorStoreProvider 위임 (백엔드 불가지론)
    │   │   └── VectorStoreProvider.java        # chroma | sqlite-vec (app.vectorstore.type)
    │   ├── ratelimit/
    │   │   └── RateLimitFilter.java            # Bucket4j + Caffeine 유저별 토큰버킷; 429 + RAG-RATE-001
    │   ├── llm/
    │   │   ├── LlmRouter.java             # 멀티 프로바이더 라우팅: TaskType × RoutingMode; executeGated()/acquirePermit() — 채팅/질의 경로 프로바이더별 동시성 게이트 + 429 백프레셔
    │   │   ├── StreamFailover.java        # 채팅 답변 스트리밍: 프로바이더 선택 → 퍼밋 → 스트림. 첫 토큰 전 서버 장애(연결 거부·연결 타임아웃·5xx·429/503)면 차단하고 다음 프로바이더로 다시 연다
    │   │   ├── RoutedChatModel.java       # 호출마다 라우팅하는 ChatModel (LlmRouter.executeGatedWithUsage) — 모델을 오래 쥐는 프레임워크 호출자(MultiQueryExpander)용
    │   │   ├── RoutingMode.java           # COST_FIRST|QUALITY_FIRST|PROGRESSIVE|LOCAL_ONLY
    │   │   ├── CircuitBreaker.java        # LLM 프로바이더 인메모리 차단 관리 (Retry-After 지원)
    │   │   ├── TrackingEmbeddingModel.java  # EmbeddingModel 데코레이터 — 임베딩 토큰 사용량을 채팅과 분리 기록 (embed)
    │   │   ├── CachingEmbeddingModel.java   # EmbeddingModel 데코레이터 — Caffeine 쿼리 임베딩 캐시(Phase 7-A) + 인플라이트 single-flight 중복 제거(ConcurrentHashMap<key,CompletableFuture>), tracking 바깥쪽에 합성
    │   │   └── LoadBalancingEmbeddingModel.java  # EmbeddingModel 데코레이터 — 다중 임베딩 엔드포인트 least-in-flight 분산 (§6.21 E1)
    │   ├── model/                         # Java 21 record
    │   │   ├── MetaKey.java               # 벡터 스토어 메타데이터 키 상수
    │   │   └── ChatRequest/Response/SourceRef/DocumentInfo/SyncResult/ThreadMeta/ChatForm/LlmProviderReport/IndexingProgressEvent.java
    │   ├── security/
    │   │   ├── FileTypeDetector.java      # 매직바이트 검증 (PDF, DOCX/PPTX, TXT/MD, PNG/JPG/GIF/WebP)
    │   │   └── PromptInjectionGuard.java  # 입력 검증 + API 키 마스킹
    │   ├── repository/
    │   │   ├── MemoryRepository.java              # 대화 메모리 추상 인터페이스 (getTurns 포함)
    │   │   ├── SqliteMemoryRepository.java        # SQLite WAL 기반 구현
    │   │   ├── LlmUsageRepository.java            # LLM 토큰 사용량 SQLite 저장소
    │   │   ├── CuratedQaRepository.java           # curated_qa — 좋아요 승격 + 승인된 사용자 제안(origin=like|manual)
    │   │   ├── CuratedSubmissionRepository.java   # curated_submission — 지식 제안 게시판(검토 대기/등록/반려)
    │   │   └── ImageDescriptionRepository.java    # image_descriptions 테이블 CRUD (Vision 캐시)
    │   └── service/
    │       ├── AgentService.java              # 에이전트 파이프라인 진입점
    │       ├── StreamingAgentService.java     # SSE 스트리밍 파이프라인 오케스트레이터
    │       ├── GraphListener.java             # 노드/토큰/출처 이벤트 hook 인터페이스
    │       ├── ClassifierService.java         # 질문 유형 분류 노드
    │       ├── DirectAnswerService.java       # meta 질문 직접 응답 노드
    │       ├── RetrievalService.java          # 벡터 검색 노드 + LazyVision 보강
    │       ├── AnswerService.java             # 답변 생성 + 스트리밍 + 충분도·근거 통합 평가(1콜)
    │       ├── CriticService.java             # 근거 검증 노드 (LLM 호출 없음 — 통합 평가의 grounded 소비)
    │       ├── FinalizeService.java           # 대화 메모리 저장 노드
    │       ├── MemoryService.java             # 멀티턴 메모리 — SQLite 영속
    │       ├── RagService.java                # 문서 인덱싱 + 동기화 + 이미지 정리
    │       ├── AdminService.java              # Admin UI 데이터 (청크 조회/편집 + 벡터 스토어 상태) — chroma·sqlite-vec
    │       ├── CuratedQaService.java          # 큐레이션 Q&A 축: 좋아요 승격 + 관리자 승인 제안, 임베딩/de-index
    │       ├── ThreadAdminService.java        # §6.25 — 전 사용자 대화 목록/드릴다운 + 삭제(그 대화의 큐레이션 회수) + 감사되는 원문 열람
    │       ├── CuratedSubmissionService.java  # 지식 제안 게시판: 입력 검증+태그, 승인 시 분할(1:N), 거부, 알림 카운트
    │       ├── CuratedImageStore.java         # 제안 본문 이미지: 업로드(허용목록/크기/매직바이트/내용해시 파일명), [이미지: …] 마커 관리, 승인 시 Vision 설명 주입, 참조 세기 정리 + 기동 시 고아 스윕
    │       ├── SettingsService.java           # 런타임 설정 오버라이드 레이어(AppProperties.OverrideSource) + /settings 조회/검증/감사
    │       ├── IndexingProgressService.java   # 비동기 업로드/동기화 SSE 진행 이벤트 관리; 결과를 수 시간 보관해 오래 끊겼다 재접속해도 실제 결과를 이어받음
    │       ├── MarkdownCorrectionService.java # LLM 마크다운 출력 후처리
    │       ├── DocumentLoaderService.java     # PDF/DOCX/TXT/MD 로더 + 마크다운 섹션 파서; 스캔 PDF OCR
    │       ├── DocxToMarkdownConverter.java   # DOCX → Markdown + 인라인 이미지 추출
    │       ├── PptxToMarkdownConverter.java   # PPTX → Markdown (슬라이드별 [페이지: N] 마커=섹션 경계; 제목 있으면 ## 헤딩; SmartArt/차트/하이퍼링크 텍스트; 중복/목차/구분 슬라이드 제거)
    │       ├── PdfToMarkdownConverter.java    # 비스캔 PDF → Markdown (페이지별 [페이지: N] 마커=섹션 경계; 합성 헤딩 없음)
    │       ├── ImageExtractorService.java     # 스캔 PDF 전용 이미지 추출 오케스트레이터(다른 포맷은 각자 변환기에서 인라인 처리)
    │       ├── PdfImageExtractor.java         # PDFBox PDImageXObject 기반 PDF 이미지 추출
    │       ├── PptxImageExtractor.java        # POI XSLFPictureShape 기반 PPTX 이미지 추출 + 그리기 도구 래스터라이즈 + SmartArt/차트/OLE 그래픽 프레임
    │       ├── VisionDescriptionService.java  # 이미지 → 한국어 설명 (Vision LLM)
    │       ├── LazyVisionService.java         # 검색 시점 Vision 설명 생성 + SQLite 캐시
    │       ├── OcrService.java                # Tesseract OCR — 스캔 PDF (kor+eng)
    │       ├── EmfToPngConverter.java         # Batik WMFTranscoder→SVG→PNGTranscoder 파이프라인
    │       ├── LibreOfficeConverter.java      # LibreOffice headless WMF→PNG (20s 타임아웃)
    │       ├── ThreadMetaService.java         # 대화 스레드 메타 관리
    │       └── VectorStoreRegistry.java       # 버전별 ChromaVectorStore 관리 (chroma 백엔드)
    └── resources/
        ├── application.properties
        ├── messages.properties            # UI 문자열 — English (기본)
        ├── messages_ko.properties         # UI 문자열 — 한국어
        ├── static/
        │   ├── css/
        │   │   ├── app.css                # 커스텀 스타일 (채팅 글자 크기 단계·버블·애니메이션·반응형 오프캔버스/dvh/16px/44px)
        │   │   └── theme.css              # 라이트/다크 CSS 변수 + Bootstrap 다크 모드 오버라이드
        │   ├── manifest.webmanifest       # PWA 매니페스트 (이름·아이콘·standalone)
        │   ├── sw.js                      # 서비스 워커 (NETWORK-FIRST, 오프라인 fallback 전용)
        │   ├── offline.html               # 오프라인 fallback 페이지 (자체 완결 정적 HTML)
        │   ├── icons/icon.svg             # 앱 아이콘 (SVG, any maskable)
        │   └── js/
        │       └── chat-stream.js         # SSE 스트리밍 클라이언트 (fetch + ReadableStream)
        └── templates/
            ├── layout/base.html           # 공통 레이아웃 (Thymeleaf Layout Dialect; PWA meta + SW 등록)
            ├── chat.html                  # 채팅 페이지 (이전 turn 서버 렌더 포함)
            ├── documents.html             # 문서 관리 페이지
            ├── curated-submissions.html   # 지식 제안 게시판 (등록 폼 + "내 제안" 상태 목록)
            ├── llm-usage.html             # LLM 사용량 통계 페이지
            └── fragments/
                ├── admin-curated.html     # 관리자 큐레이션 Q&A 패널 (펼칠 때 지연 로딩)
                ├── admin-submissions.html # 관리자 지식 제안 검토 패널 (지연 로딩, 상태 필터)
                ├── admin-retrieval-metrics.html # 검색 진단 수치 패널 (지연 로딩, 사용자/대화 필터)
                ├── admin-threads.html     # 전 사용자 대화 목록 + 턴 드릴다운 (§6.25)
                ├── admin-source-table.html # 출처별 진단 표 — 위 두 패널이 공유
                ├── llm-usage-cards.html   # 프로바이더 카드 (HTMX 30초 자동 갱신)
                ├── thread-list.html       # HTMX 스레드 목록 fragment
                ├── thread-item.html       # HTMX 스레드 아이템 fragment
                ├── doc-table-body.html    # HTMX 문서 테이블 tbody fragment
                ├── message-user.html      # 사용자 메시지 버블 fragment
                ├── message-assistant.html # HTMX 답변 버블 (출처 hover preview 포함)
                └── message-error.html     # HTMX 에러 버블 fragment
```

## 에이전트 파이프라인

```
질문 입력
  └─▶ [Classifier]  → 질문 유형 분류 (concept / usage / error / version / meta)
        ├─ meta  ──▶ [DirectAnswer] → [Finalize] → 응답
        ├─ Tool 계획(AGENT_ENABLED, N 모드) ──▶ [Tool]   (등록 현황·관련 문서·영향도 분석 시작, 실패하면 [Retrieval])
        └─ other ──▶ [Retrieval]   (LLM 최적 쿼리 생성 → 벡터 검색)
                       └─▶ [Answer]   (구조화 답변 + sufficient 자기평가)
                              ├─ 증거 부족 ──▶ [Retrieval] (재검색, 최대 2회)
                              └─ 충분    ──▶ [Finalize] (response mode = S)
                                           └─▶ [Critic]   (response mode != S, 근거 검증)
                                             ├─ 미근거  ──▶ [Answer]  (재검색 없이 같은 근거로 답변만 재작성)
                                             └─ 근거 OK ──▶ [Finalize] → 응답
```

## 주요 기능

- **인증** — Spring Security 폼 로그인, BCrypt(12) 비밀번호 해싱, 5회 실패 시 15분 계정 잠금, `/login`·`/signup`·`/setup`. `app.auth.enabled=false`로 로컬 no-login 배포 가능; `app.auth.management-only=true`는 채팅·조회는 게스트에 열어두고 문서 관리·`/admin`만 로그인 요구 — [OPERATOR_MANUAL.md §9.4.2](docs/OPERATOR_MANUAL.md#942-관리-전용-인증-management-only) 참고. `/setup`(최초 관리자 생성)은 **모든 모드에서 열린다** — `ROLE_ADMIN` 계정을 만드는 유일한 경로이고(`/signup`은 `ROLE_USER`만 만든다) 관리자가 없으면 아래 게이트를 아무도 통과할 수 없기 때문. 관리자가 생기면 스스로 닫힌다
- **문서 관리는 두 인증 모드 모두 관리자 전용** — 업로드·삭제·동기화·태그 수정·내보내기가 공유 목록 하나(`SecurityConfig.gateDocumentManagement`)의 `hasRole("ADMIN")` 뒤에 있고, UI 경로뿐 아니라 REST 짝도 함께 묶인다. `/signup`이 열려 있는 모드에서 "로그인한 사용자 누구나"는 곧 가입만 하면 코퍼스를 갈아치울 수 있다는 뜻이었고, 무인증 `curl -X DELETE /api/v1/documents/{id}` 한 줄은 UI 게이트를 통째로 우회했다. 읽기(`GET /api/v1/documents`·채팅·태그·이미지)는 그 모드가 원래 허용하던 대상에게 그대로 열려 있다. 스크립트 자동화는 `/login`으로 세션 쿠키를 한 번 받아 재사용하면 되고, `/api/v1/**`은 CSRF 예외가 유지되므로 토큰은 필요 없다
- **API 크로스 오리진 차단** — `/api/**`에 CORS 매핑을 두지 않는다. 인증 없는 두 모드에서 그 접두사는 `permitAll` + CSRF 예외라, 와일드카드 오리진은 곧 "방문자가 연 아무 페이지나 그 브라우저를 통해 코퍼스를 읽는다"가 된다. 이 앱의 API 소비자는 전부 같은 오리진이고 스크립트는 브라우저가 아니므로 아무도 이 매핑을 필요로 하지 않는다
- **Web UI** — Thymeleaf + HTMX 기반 채팅·문서 관리·LLM 사용량 화면, KO/EN 언어 전환(`/settings` 맨 위 "화면 표시")
- **SSE 실시간 스트리밍** — 노드별 단계 배지(classifier→retrieval→answer→critic) + 토큰 실시간 표시 — 쓰이는 동안에도 마크다운으로 렌더 (`chat-stream.js`, fetch + ReadableStream). response mode가 S이면 critic 단계는 건너뜀. 마지막 이벤트와 함께 붙는 검증 배지는 N이 초록 `검증됨`, C가 파랑 `생성`이며(통과한 검증의 질문 자체가 다르다), 평가가 지목한 발명된 이름이 있으면 노랑 `문서 밖 이름` 경고가 함께 붙는다. 같은 배지가 턴별로 저장돼 새로고침 후에도 그대로 복원된다
- **다크 모드** — CSS 변수 기반 라이트/다크 전환, `prefers-color-scheme` 자동 감지 + `localStorage` 사용자 override
- **채팅 글자 크기** — `/settings` 맨 위 "화면 표시"에서 최소·작게·보통·크게(12·14·16·18px) 선택. 서버 설정이 아니라 이 브라우저의 `localStorage` 에만 저장돼 누구나 바꿀 수 있고, 첫 렌더 전에 적용되며 열린 다른 탭에도 새로고침 없이 반영됨. 말풍선 안 제목·코드·표·메타데이터가 같은 비율(em)로 따라가고 작은 글자는 8.5px 아래로 내려가지 않음. 입력창은 iOS 자동 확대 방지를 위해 16px 고정
- **모바일 & PWA** — 반응형 오프캔버스 대화 드로어, `100dvh` 하단 고정 입력창, `table-responsive` 가로 넘침 처리, iOS 16px 자동 확대 방지; 설치형 PWA(`manifest.webmanifest`, 인증/RAG/SSE 응답을 캐시하지 않는 오프라인 fallback 서비스 워커, iOS "홈 화면에 추가" 힌트); 아이콘 버튼 i18n `aria-label`·44px 터치 영역·`:focus-visible` 표시
- **질문 분류 + 라우팅** — meta(인사·잡담)는 RAG 없이 직접 응답, 나머지는 풀 파이프라인
- **멀티 LLM 라우팅** — `LlmRouter`가 `TaskType × RoutingMode` 기준으로 프로바이더 선택: COST_FIRST / QUALITY_FIRST / PROGRESSIVE / LOCAL_ONLY
- **Circuit Breaker** — HTTP 429/오류 시 프로바이더 자동 차단 (Retry-After 지원), 우선순위 기반 failover; LLM 사용량 대시보드에서 차단 상태 확인
- **프로바이더별 동시성 게이트 + 백프레셔** — 채팅/질의 경로가 한 프로바이더에 보내는 동시 요청은 그 서버가 처리 가능한 만큼(`--parallel`)을 절대 넘지 않음; `LLM_PERMIT_WAIT_TIMEOUT_SECONDS`(기본 60초)를 넘겨 대기하면 600초 read timeout까지 기다리지 않고 즉시 HTTP 429 + `Retry-After` 응답. 인덱싱/백그라운드 LLM 호출은 영향받지 않음(자체 세마포어 유지)
- **인플라이트 single-flight (임베딩)** — 완전히 동일한(정규화 후) 텍스트를 동시에 요청하면(예: 여러 사용자가 거의 동시에 같은 질문) 첫 호출만 실제로 계산하고 나머지는 그 결과를 공유(`CachingEmbeddingModel`) — 각자 다시 계산하지 않음
- **과부하 인지 서킷브레이커** — 폴백 프로바이더가 없는 상태에서(예: 단일 LOCAL 배포) 429/402/503을 받으면 기본 다중 분 단위 차단 대신 30초로 짧게 차단해 일시적 용량 초과가 채팅 전체를 다운시키지 않음 — 다른 프로바이더로 넘길 수 있는 상황이면 기존처럼 정상 차단 후 자동 폴백
- **동일 우선순위 로드밸런싱** — 같은 role·priority로 프로바이더를 여러 대 등록하면(예: 로컬 서버 2대) 동시성 게이트 여유가 더 많은 쪽으로 요청이 자동 분산(least-in-flight) — 코드 변경 없이 배포 설정만으로 처리량 수평 확장
- **태스크별 모델 라우팅 (소형 LLM 오프로딩)** — 추론이 필요 없는 잡무(키워드+맥락 추출·대화 요약·제목 생성·MultiQuery 쿼리 확장·§10.12 후속 질문 독립화)는 `TaskType.MICRO_TEXT`로 라우팅됨. `type=MICRO_TEXT` 소형(~500MB) 로컬 모델을 등록하면 이 잡무만 소형으로 내려가고, 답변·품질 민감한 분류/meta 직답은 큰 모델이 전담. 소형 미등록 시 큰 모델이 흡수(회귀 0) — [LLM_ROUTING.md §9](docs/LLM_ROUTING.md) 참고
- **호출 지점별 생각(추론) 수준 (§6.29)** — LLM 호출 21곳마다 생각 수준(`off`/`low`/`medium`/`high`, `app.llm.thinking.<호출 지점>`)을 따로 정하고, 관리자가 `/settings` 카드에서 재기동 없이 고친다. 카드는 저장하기 전에 수준마다 출력 예약·입력 예산·들어가는 문서 수·최악 소요를 미리 보여 준다. 수준이 서버에서 무엇이 되는지는 서버마다 다르다(llama.cpp 는 `chat_template_kwargs.enable_thinking` — `low`/`medium`/`high` 는 "켬"으로 접힌다). 실측(같은 입력을 끔/켬으로 번갈아 부른 결과, [THINKING_EVALUATION.md](docs/THINKING_EVALUATION.md))에서 생각이 이득을 준 곳은 응답 검증(근거 없는 답을 잡는 비율 6% → 44%)과 응용(C) 모드의 코드뿐이었고, 측정한 나머지는 품질이 같은데 10~40배 느렸다. 그래도 출하값은 속도를 택해 **22곳 전부 `off`** 이다 — 이득을 되찾으려면 `app.llm.thinking.eval`·`eval-creative`·`answer-rag-c` 를 `low` 로 올린다(검증이 답변마다 약 45초 늘어난다). 요청의 `enable_thinking` 이 서버 기본값을 덮으므로 `off` 는 생각이 기본 켬인 서버도 그 호출만 끄고, `low` 로 올린 곳은 생각을 끈 서버에서도 생각한다. 관리자 전용, [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md) 의 "권장 프로파일" 참고
- **임베딩 로드밸런싱 + 병렬 서브배치 임베딩** — 다중 임베딩 엔드포인트(`EMBED_BASE_URLS` `A,B,C`, 동일 모델·차원)를 least-in-flight로 분산; 인덱싱 시 한 문서의 서브배치를 병렬 임베딩(`EMBED_MAX_CONCURRENT_BATCHES`)해 엔드포인트를 채움. 둘 다 opt-in(기본 단일 엔드포인트·직렬) — [OPERATOR_MANUAL §3.2](docs/OPERATOR_MANUAL.md) 참고
- **설정 페이지(`/settings`)** — 유효 LLM/RAG 설정(프로바이더·라우팅·임베딩·검색 튜닝)을 한 화면에서 조회. 여러 그룹의 값이 **재기동 없이 핫 수정** 가능(`settings_override` 테이블에 영속, 삭제 시 프로퍼티 기본값 복귀): 검색 튜닝(유사도 임계값·RRF 가중치/k·후보 배수·질의 확장 최소 길이/활성화·재시도 확대·topK·하이브리드 검색 — 다음 검색부터 적용), 인덱싱/청킹(청크 크기/오버랩/최소 크기·**청크 분할 전략**·동시 파일/LLM 호출 수 제한 — 다음 인덱싱/↺ 재인덱싱부터 적용), LLM temperature 4종(일반/RAG·Direct 답변·인덱싱/백그라운드·C(응용) 창의 — 각각 해당 종류의 다음 호출부터 적용)과 **C(응용) 모드 자체의 사용 여부**, UI 토글 2종(출처 미리보기·출처 검색 수치). 항목은 짧은 이름만 보이고, 이름(점선 밑줄 · ⓘ)에 마우스를 올리면 그 값이 무엇을 하는지 설명이 풍선으로 뜬다 — 숫자 항목은 설명 아래 줄에 허용 범위도 함께(입력칸에 마우스를 올려도 같은 범위가 뜬다). LLM 라우팅 카드 제목 줄 오른쪽 끝의 **컨텍스트 다시 탐지** 버튼(관리자)은 로컬 프로바이더의 컨텍스트 창을 다시 물어본다. 수정은 관리자 전용이며 감사 로그에 기록되고, 재기동 필요 값(rerank-enabled·max-tokens·임베딩 설정 등)은 조회 전용으로 표시
- **벡터 검색** — `MultiQueryExpander`(3쿼리 병렬, 짧은 키워드형 질문은 확장 생략)로 최적 검색 후 선택된 백엔드(ChromaDB 또는 sqlite-vec)로 유사도 검색. 원본 질문 검색은 쿼리 확장과 병렬로 실행되어 확장 대기 뒤로 밀리지 않음. Chroma 배치 검색은 실제로 읽는 메타데이터/문서/거리 필드만 요청하고 쓰지 않는 임베딩 벡터는 요청하지 않아, 후보 풀이 큰 경우에도 응답이 가볍게 유지됨
- **Contextual Retrieval** — 청크 임베딩과 키워드 검색(`chunk_fts`) 입력 앞에 맥락 헤더(`{파일명} > {섹션 제목}` + 키워드 추출과 같은 호출에서 생성되는 LLM 1~2문장 요약)를 결합해, 표·코드 조각·대명사 위주 텍스트처럼 단독으로는 모호한 청크의 검색 재현율을 높임. 이 헤더는 저장·표시 텍스트, 출처 미리보기, 답변 프롬프트에는 절대 나타나지 않고 임베딩/키워드 검색 입력에만 반영됨
- **임베딩 입력 정규화** — 마크다운 장식(구분선, 볼드/이탤릭/밑줄 마커)을 임베딩·`chunk_fts`·답변 프롬프트 입력에서만 제거(저장·표시 텍스트는 원문 유지)해 검색 인덱스 노이즈와 프롬프트 토큰 사용량을 줄임
- **컨텍스트 창 인지** — 프로바이더마다 창 크기를 선언(`app.llm.providers[N].context-size`)하거나 기동 시 탐지한다(llama.cpp `/props`, LM Studio `/api/v0/models`). 두 서버가 함께 노출하는 "모델 상한" 필드는 **일부러 읽지 않는다** — `-c 8192`로 띄운 서버도 131072를 돌려주므로, 그 값으로 예산을 짜면 컨텍스트 초과를 막으려던 코드가 오히려 초과를 부른다. 창을 알면 호출 **전에** 프롬프트를 맞춘다(최저 관련도 문서부터, 그다음 가장 오래된 대화 턴. 최상위 문서는 항상 남긴다). 무엇이 빠졌는지는 답변 아래 한 줄과 출처별 `미사용` 배지로 알린다 — 출처 목록은 검색된 전부를 보여주므로 이 표시가 없으면 모델이 읽지 않은 문서를 읽은 것처럼 보게 된다. 창을 모르면 **아무것도 자르지 않는다**(추측한 숫자로 근거를 버리는 것이 초과보다 나쁘다). 컨텍스트 초과는 더 이상 서킷 브레이커를 건드리지 않는다 — 결정적 오류라 유일한 로컬 프로바이더를 막으면 통과했을 작은 요청까지 함께 죽는다
- **응답 모드 (S / N / C)** — 메시지마다 고르는 **답변의 성격** 축(라우팅 모드와 직교). **S**(간단히)는 `## 요약` 한 섹션 1,000자 이내(문서 발췌가 없어 답변이 스스로 풀어 써야 하는 Direct 경로에서는 1,500자)로 검증 자체를 건너뛰고, **N**(자세히, 기본값)은 문서에 충실한 5섹션 답변, **C**(응용)는 검색된 문서를 **재료로** 코드·설정을 만들어내되 문서에서 온 것과 모델이 채운 것을 섹션으로 분리한 4섹션 형식이다. **모드마다 시스템 프롬프트를 통째로 갖는다** — 공용 프롬프트에 사용자 메시지로 지시를 덮어쓰는 방식은 S에서 실패했다(5섹션 헤더 목록이 한 줄 지시보다 강해 모델이 전부 생성했고, 서버가 사후에 잘라 화면과 저장본이 갈렸다). **숫자를 말하는 건 S뿐이다**: 짧은 출력에 건 상한은 모델이 스스로 멈추는 지점보다 앞에 있어 구속력이 있지만, 긴 출력에 건 목표는 그 뒤에 있어 아무 일도 하지 않는다(제거된 M/L이 약 5,000자·10,000자를 요청하고 실제 3,047자·3,187자를 냈다 — 그 실측이 L을 없앤 근거다). N·C는 숫자 대신 무엇을 다룰지를 지시한다. `ResponseMode.maxTokens()`가 내는 모드별 예산(S 15%/2,000자 하한, N·C 70%/5,000자, `LLM_MAX_TOKENS`를 절대 초과하지 않음)은 **블로킹 호출에만** 걸리는 폭주 방지 안전판이고 스트리밍에는 토큰 상한이 없다 — `/settings`가 모드별 실효 예산과 어느 항이 이겼는지를 보여준다. **C는 Direct와 배타**(검색 결과가 전제)이며 클라이언트와 서버가 각각 독립적으로 막는다. C는 큐레이션과 답변 재사용에서도 제외된다(아래 참고). 또한 **C는 운영자가 통째로 끌 수 있는 유일한 모드**다(`CREATIVE_MODE_ENABLED`, `/settings`에서 핫 수정) — 문서에 없는 것을 쓰는 유일한 모드라 제공 여부 자체가 운영 정책이기 때문이다. 끄면 버튼이 사라지고 서버가 요청을 `N`으로 강등하되, 이미 C로 답한 기록은 그대로 남는다
- **긴 질문(최대 10,000자)** — `CHAT_MAX_QUESTION_CHARS`(기본 10,000), 서빙 모델의 컨텍스트 창에 들어가는 길이를 넘으면 거절. 500자 초과 질문은 검색에 앞뒤 발췌 + 핵심 낱말(LLM 없음), 2,000자 초과는 LLM 이 벡터 검색문과 BM25 키워드를 한 번에 만든다. 답변에는 항상 질문 전문이 쓰인다
- **질문 추천/재사용** — 채팅 입력 중 2글자 이상 입력하면 추천 목록이 나타나며, 추천 후보는 저장된 기존 질문 중 **100자 이하**만 포함됨(101자 이상 제외). 항목 선택 시 재사용 직전에 출처 청크 해시를 다시 검증하고, 검증 실패 시 동일 질문으로 일반 RAG 질의로 자동 전환됨. 재사용될 수 있는 답변이 끝나면 백그라운드 LLM 호출 1회로 질문을 혼자서도 뜻이 통하고 그 답변이 다룬 범위를 말하는 문장으로 다듬어 둔다("그거 어떻게 설정해?" → "MCI 연동 타임아웃은 어떻게 설정하나요?") — 추천은 그 문장으로 맞추고 보여 주며, 재사용된 턴은 그 문장을 질문으로 갖고, 채팅에는 원문 아래 `(…)` 줄로 보인다. 사용자가 쓴 원문은 덮어쓰지 않고, 이 문장은 검색 경로에 들어가지 않는다. `/settings` 의 `llm.clarified-question-enabled`로 끈다(기본 켬). 이 기능 이전의 턴은 `/admin` 의 **과거 질문 다듬기** 카드로 한꺼번에 다듬는다 — 최신순 · 턴마다 LLM 1회 · 채팅 답변 생성 중에는 기다림 · 멈추고 이어 가기 가능
- **채팅의 도구 사용(기본 꺼짐, `AGENT_ENABLED`)** — 모델이 등록 현황 질문("문서가 몇 개야?", "태그가 뭐가 있어?")에 직접 답하고, 관련 문서를 찾고, **영향도 분석**("ABC API 를 지우면 어떤 문서가 영향받아?")을 시작합니다. 그 이름이 나오는 곳을 **전수 조회**해 하나씩 LLM 이 판정하고, 판정의 근거 인용이 본문에서 확인될 때만 "영향 있음"으로 인정합니다. 리포트는 `/ui/impact-jobs/{id}`(요청자와 관리자만). 어느 단계가 실패하든 평소의 검색으로 돌아갑니다.
- **문서 유지보수(관리자)** — "A 를 B 로 바꿔"는 **수정을 하지 않고 수정안을 만듭니다**: 본문·맥락·키워드의 글자 치환 + 안전 검사(이미지·페이지 마커, 코드 펜스), 선택 옵션으로 대소문자 변형 치환과 연관 변경(드라이버·포트·SQL 문법)의 AI 제안(내용을 지우거나 크게 바꾼 출력은 가드가 버림). 관리자는 채팅에서 요청하거나(채팅이 **먼저 되묻고**, 바로 다음 메시지가 정확히 "네"일 때만 시작) `/admin/change-jobs` 에서 요청합니다. **문서 단위로 승인해야** 적용되며, 적용은 DB 백업 → 임베딩 먼저(실패하면 청크 불변) → 그사이 바뀐 청크는 `낡음`으로 건너뜀 → 발생 수가 맞을 때만 변환 MD 되쓰기 순입니다. 문서별 잠금이 적용과 `↺ 재인덱싱`의 겹침을 막습니다.
- **이어서 물어보기** — 답변이 끝나고 몇 초 뒤, 가장 최근 답변 아래에 이어서 물어볼 만한 질문(2~5개, 기본 3 — `llm.follow-up-questions-count`)이 칩으로 나타난다(질문 다듬기와 같은 백그라운드 호출 한 번, 모델의 생각은 끄고 부른다). 누르면 입력창에 들어갈 뿐 보내지 않는다 — 쓰던 글이 있으면 다음 줄에 덧붙는다. 대화마다 마지막 답변의 제안만 DB(`thread_follow_up`)에 두어 대화를 다시 열면 다시 보이고, 다음 질문을 보내면 칩이 사라진다. 검색 0건 답변·인사 뒤에는 만들지 않는다. `/settings` 의 `llm.follow-up-questions-enabled`로 끈다(기본 켬)
- **큐레이션 Q&A (§10.10 · §10.11)** — 공유 지식 축. 별도로 임베딩되어(예약 벡터스토어 버전 네임스페이스, 문서 재인덱싱에도 보존) 이후 검색에 가중 RRF 축으로 융합됨(`SEARCH_CURATED_QA_ENABLED`/`SEARCH_CURATED_QA_WEIGHT`, `/settings`에서 핫 수정 가능). 정답을 그대로 반환하지 않고 근거로만 주입해 LLM이 현재 문서와 대조함. **여기로 들어오는 문은 하나다 — 관리자의 지식 제안 승인.** 답변에 좋아요를 누르면 그 답변으로 채워진 제안 폼이 열릴 뿐, 좋아요 자체는 아무것도 등록하지 않는다(예전에는 곧바로 등록되어 3초 뒤 검색에 반영됐다 — 문서를 하나도 안 본 답변이 클릭 한 번에 전체 검색 지식이 될 수 있었다). 저자는 `/curated/submissions` 에서 자기 제안을 수정·철회하고, 관리자는 `/admin` 에서 전체 항목을 검토·편집·강제 삭제한다. **S 모드 답변은 좋아요를 눌러도 제안을 만들 수 없다** — 배경·이유를 일부러 덜어낸 형식이라 오래 남길 지식의 원본이 아니기 때문. 싫어요는 그대로 동작한다. 승격된 답변은 **질문 당시의 검색 스코프(태그)를 승계**해(turn 단위로 저장) 태그를 좁힌 검색에서도 살아남고, 스코프를 알 수 없는 항목은 어느 스코프에도 속하지 않는 대신 **모든 스코프에 속한 것으로** 취급된다 — 이 처리가 없던 때는 태그 칩을 하나라도 켜면 큐레이션 항목이 전부 결과에서 사라졌다
- **지식 제안 게시판 (사용자 제안 → 관리자 임베딩)** — 사용자가 `/curated/submissions`에서 제목+본문으로 지식을 등록하면, 관리자가 `/admin` 전용 카드에서 검토해 **임베딩 실행**하거나 **사유를 적어 거부**한다. 승인된 제안은 좋아요 큐레이션 Q&A와 같은 검색 축으로 들어가므로 `SEARCH_CURATED_QA_*` 설정이 그대로 적용되고, 게시판 자체는 별도 테이블이라 `curated_qa.status='active'`가 "지금 검색에 기여 중"이라는 의미를 그대로 유지한다. **관리자 승인이 사용자 작성 텍스트와 답변 프롬프트의 `[검색된 문서]` 블록 사이의 유일한 관문**이라, 검토 화면은 항상 본문 전문을 보여주고 일괄·자동 승인 경로는 의도적으로 만들지 않았다. 알림은 양방향 60초 헤더 배지 폴링 — 관리자에게는 검토 대기 건수(로그인 직후 첫 폴링에 바로 표시), 작성자에게는 처리 결과("내 제안"을 열면 읽음 처리). **본문 길이 제한은 없다**: 승인 시 본문이 `ChunkSplitter`를 그대로 통과해 N개 큐레이션 행으로 등록되므로(문서 인덱싱과 같은 기계라 `CHUNK_SPLIT_GRANULAR`·표/코드 블록 보호까지 적용) "너무 길어 임베딩 불가"라는 실패 모드가 입력을 거부하는 대신 구조적으로 사라진다. 상태는 **전부/전무** — 청크가 하나라도 살아 있으면 등록 완료, 전부 내려가면 회수됨이며 청크 하나를 지우면 제안 전체가 함께 내려간다(반쪽 등록 상태가 생기지 않음). 본문은 마크다운으로 작성·미리보기하고(등록 폼·관리자 검토 화면 모두 DOMPurify 경유), 태그를 달면 그 태그를 고른 검색에만 반영되며 태그가 없으면 모든 스코프에서 검색된다. [ADMIN_MANUAL.md §6.1](docs/ADMIN_MANUAL.md#61-지식-제안-게시판-사용자-제안--관리자-임베딩) 참고
- **지식 제안 본문 이미지 (마커 자리 = 이미지 자리)** — 폼의 **이미지 추가** 버튼이 파일을 즉시 업로드하고 `[이미지: images/submissions/{해시}.png]` 마커를 **커서 위치에** 끼워 넣는다. **마커의 위치가 곧 이미지의 위치**이므로 그 뒤의 이동·복사·삭제는 전부 평범한 텍스트 편집이고, 승인 시 본문이 청크로 나뉠 때 이미지가 자기가 설명하는 문단을 따라간다. 표준 마크다운 대신 **문서 파이프라인이 이미 쓰는 마커를 재사용**한 덕분에 하위 경로가 그대로 동작한다 — `/api/v1/images/**`가 이미 서빙하고, `RetrievalService`가 이미 `image_paths` 메타데이터를 답변 썸네일로 바꾸므로 큐레이션 청크도 문서 청크와 똑같이 썸네일이 붙는다. 승인 시 **분할하기 전에**(마커와 설명이 다른 청크로 갈라지지 않도록) `LazyVisionService`로 이미지마다 설명을 만들어 `[이미지 설명: ...]`을 본문에 주입하는데, 이것이 그림의 *내용*까지 검색되게 하는 핵심이다(설명은 공용 캐시에도 남아 질의 시점에 재분석되지 않는다). 승인 요청은 그 Vision 호출을 동기로 기다리며 그동안 관리자 버튼은 잠기고 스피너로 바뀐다. 게시판이 모든 인증 모드에서 게스트에게 열려 있어 여기가 **미인증 사용자가 디스크에 바이너리를 쓰는 유일한 지점**이라 확장자 허용목록 → 5MB → 매직바이트 → 내용 해시 파일명(클라이언트가 경로의 어느 조각도 정하지 못함)의 4겹 검증을 거치고, 본문당 10장으로 제한된다. 파일명이 내용 해시라 두 제안이 같은 파일을 공유할 수 있으므로 삭제는 소유권이 아니라 **참조 세기** 방식이다 — 반려·철회 시 정리 + 등록되지 않은 초안 이미지는 기동 시 스윕
- **ReAct 재검색** — 검증 실패 시 최대 2회 자동 재시도하되, 두 실패를 다르게 다룬다: *근거 부족*(질문에 답하지 못함)은 다시 검색하고, *근거 이탈*(문서 밖으로 나감)은 이미 손에 있는 근거로 답변만 다시 쓴다. 재시도 프롬프트에는 평가가 낸 반려 사유 한 문장이 실린다 — 없으면 온도 0에서 같은 입력을 결정적으로 반복하는 것과 같다. 재검색은 후보 풀과 최종 컷을 넓히는 동시에 **근거로 쓰이지 않은 하위 청크를 밀어내어**, 새 근거가 죽은 무게와 경쟁하는 대신 자리를 받게 한다
- **Critic 검증** — 충분도와 근거를 한 번의 평가 호출로 함께 판정하고 CRITIC 노드는 그 결과를 읽기만 한다(별도 LLM 왕복 없음). 판정 대상은 **답변이 실제로 쓴 것과 같은 문서 전체** — 예전에는 답변이 `SEARCH_TOP_K` 전부를 쓰는데 검증은 앞 5개만 봐서, 6~8번째 문서에만 있는 값을 정확히 인용한 답변이 근거 없음으로 판정됐다. 두 프롬프트가 같은 정규화 형태의 값을 보는 것도 함께 맞췄다. response mode가 S인 turn은 CRITIC 단계를 생략하므로 재시도는 ANSWER의 sufficient 판단 기준으로만 결정됨. C는 검증을 **끄지 않고 바꿔 낀다** — "답변이 문서에 근거하는가"는 창의 답변에서 정의상 항상 거짓이라 그대로 두면 재시도 예산을 전부 태우므로, 대신 "문서 유래라고 제시한 이름이 실재하는가"를 묻고 발명된 이름은 재시도가 아니라 경고로 보고한다. **검증 결과를 읽지 못하면 '통과'가 아니라 '판정 없음'이다** — 평가 호출이 빈 응답을 주거나 JSON 파싱이 실패하면 배지를 아예 붙이지 않고(`검증됨`/`생성`도, `미검증`도 아님) 재시도도 걸지 않는다. 예전 폴백은 그 자리에 `grounded=true`를 써넣어 **검증한 적 없는 답변에 초록 검증됨 배지**를 달았다
- **환경 의존 값은 근거 실패 사유가 아님** — 경로·호스트·IP·포트·URL·환경변수 값·계정명은 문서를 쓴 기계와 읽는 기계가 다르면 달라지는 게 정상이다. 평가 LLM은 이런 값만으로 `grounded=false`를 낼 수 없고 대신 한 줄짜리 `envNote`를 돌려주며, 답변 아래 "ℹ️ 환경에 따라 달라질 수 있는 값: …"으로 표시된다. 실패 사유와 달리 **검증을 통과한 답변에도 유지**된다 — 판정이 아니라 "이 경로는 본인 환경 기준으로 바꾸라"는 독자용 안내이기 때문. 절차·동작 자체가 문서와 다르면 환경 차이가 아니므로 여전히 검증 실패
- **PROGRESSIVE 모드** — COST_FIRST로 시작 → 검증이 `sufficient=false`를 내고 **재시도까지 소진했을 때** PREMIUM 프로바이더로 재실행 + 업그레이드 배지 표시. 품질 점수도 임계값 프로퍼티도 없습니다 — `app.llm.progressive-threshold`는 읽는 코드가 없어 2026-09-01에 제거됐습니다
- **no-auth 모드 방문자별 채팅 분리** — `app.auth.guest-identity`(`shared`/`ip`/`cookie`/`hybrid`)로 접속자마다 사이드바 스레드·대화 이력을 분리. 저장 계층 변경 0 — 모든 테이블이 이미 `user_id` 축으로 격리돼 있어 인증 필터가 주입하는 id 한 곳만 방문자별로 바꾸면 됨. `hybrid`(권장)는 장수 `rag_visitor` 쿠키가 있으면 그것을, 없으면 접속 IP에서 유도해 쿠키로 저장 — DHCP 갱신(쿠키가 이김)과 쿠키 삭제(같은 IP면 복구)를 모두 견딤. id는 영속 서버 키로 HMAC한 `guest-<hex>`라 원문 IP가 DB에 남지 않고, 접두사 덕분에 나중에 실계정으로 이관·정리할 대상을 식별할 수 있음. 업로드 문서는 공유 유지. 기본값 `shared`(회귀 0)
- **클라이언트 IP 신뢰 판정 일원화** — `app.trust-forwarded-for`(기본 `false`)가 속도 제한·방문자 식별·**감사 로그** 세 곳에서 `X-Forwarded-For` 신뢰 여부를 결정. 끄면 헤더를 위조해도 속도 제한을 리필하거나 다른 방문자 신원을 가로채거나 "누가 했는가"의 기록에 거짓 IP를 남길 수 없고, 켜면(Caddy 등 프록시 뒤에서는 필수) 모든 방문자가 프록시 IP 하나로 뭉치지 않고 실제 IP로 식별됨
- **로그 입력값 상한** — 클라이언트가 보낸 `X-Trace-Id`는 id 모양일 때만(영숫자와 `_-`, 최대 64자) 받아들이고 아니면 새로 발급. 이 값은 모든 로그 줄에 찍히므로 검증이 없으면 줄바꿈 하나로 가짜 로그 줄을 만들거나 긴 값이 매 줄에 반복돼 로그 파일이 부푼다
- **비-root 컨테이너** — 이미지가 UID 10001로 실행된다. 기존 Linux 배포를 올릴 때는 `chown -R 10001:10001 ./data`가 한 번 필요하며, 엔트리포인트가 쓰기 권한을 먼저 확인해 SQLite 오류 대신 그 명령을 그대로 안내한다
- **속도 제한** — Bucket4j + Caffeine 유저별 토큰버킷; 429 `RAG-RATE-001` + `Retry-After` 헤더; `app.rate-limit.*`로 설정
- **감사 로그** — Logback 롤링 파일에 구조화된 이벤트 기록; `app.audit.*`로 설정
- **청크 그림 편집** — `/admin` 청크 편집의 **이미지** 패널에서 본문 속 `[이미지: …]` 마커를 고쳐 그림을 추가·교체·삭제하고 설명을 다시 만든다 — 평소의 **저장**을 누르기 전에는 아무것도 저장되지 않는다
- **이미지 처리 파이프라인** — PDF/PPTX/DOCX 이미지 추출 → `data/images/{imageId}/` 저장(문서 SHA-256 기반 해시 키 — 문서 자체의 `docId`와는 별개이며, 긴 파일명이 이미지마다 반복 저장되는 것을 방지); PPTX에서 사진 위에 강조 원·화살표 같은 주석 도형이 겹쳐 있으면 하나의 합성 이미지로 병합(`app.pptx-image.merge-annotated-pictures`), 표 위에 겹친 주석 도형도 표+도형 합성(표는 MD 표로도 유지)하며 실제 Ctrl+G 그룹·SmartArt는 각 한 장으로 유지; 앵커에 안 겹친 느슨한 도형끼리의 병합은 `app.pptx-image.rasterize-shapes=true`일 때만(기본 off). DOCX도 사진과 같은 문단의 레거시 VML 주석 도형(사각형/원/선)을 하나로 병합(`app.docx-image.merge-annotated-shapes` — POI가 DOCX 도형 좌표를 노출하지 않아 같은 문단 근사 방식); 검색 시점 Lazy Vision 설명 생성 (SQLite 캐시); 답변 버블에 이미지 썸네일 표시
- **대화 이미지 유지 + 개별 제외** — 답변에 표시된 관련 이미지를 turn 단위로 영속 저장해(`/chat/{threadId}` 재진입 시 복원) 페이지를 새로고침해도 사라지지 않음. 썸네일 클릭 시 확대 모달이 열리고, 모달의 **"대화에서 제외하기"**를 누르면 해당 turn의 해당 이미지 1개만 비활성화되어 이후 동일 대화에서 다시 보이지 않음(원본 파일/문서 인덱스는 삭제되지 않음)
- **채팅 중 이미지 분석 진행 표시 + 건너뛰기** — 검색 결과에 아직 청크 텍스트에 설명이 임베딩되지 않은 이미지가 포함돼 있으면 답변 생성 전에 Lazy Vision이 해당 이미지를 분석하며, 헤더 배지에 "이미지 분석 중 (2/5)"처럼 분석 완료 개수가 실시간으로 표시됨. 옆의 **건너뛰기** 링크는 *대기*만 중단할 뿐 — 분석 자체는 백그라운드에서 계속 진행되어 SQLite 캐시에 저장되므로 다음에 같은 이미지가 다시 검색되면 즉시 재사용됨. 업로드 시 "이미지 설명 추가"로 이미 `[이미지 설명: ...]`이 청크에 임베딩된 이미지는 쿼리 시점에 재분석하지 않음
- **그림 설명** — 모든 이미지에 같은 간결한 프롬프트: `형식: 한두 문장`(표·다이어그램·순서도·IDE 화면·소스코드·로그·사진 등) + 이미지에서 실제로 읽히는 것만 — "이 이미지는 ~을 보여줍니다" 같은 일반 서술은 금지. 답변·검증 프롬프트에는 이미지 경로 대신 `[이미지]` 만 실린다(임베딩은 그대로)
- **스캔 PDF OCR** — Tesseract OCR (kor+eng)로 텍스트 없는 페이지 처리 (`app.image-description.ocr-enabled=true`)
- **EMF/WMF 변환** — DOCX Windows Metafile 이미지를 Batik(EMF) 또는 LibreOffice headless(WMF)로 PNG 변환
- **멀티턴 대화** — `thread_id` 기반 대화 이력 유지 (SQLite WAL, 재시작 후에도 영속)
- **메시지 버블 복원** — `/chat/{threadId}` 재진입 시 이전 turn 메시지 버블 서버 렌더링
- **출처 hover 미리보기** — `SourceRef` 구조체 기반 Bootstrap Popover, 출처 hover 시 청크 텍스트 600자 미리보기. 새 스트리밍 답변뿐 아니라 재사용 답변(`db-reuse`)과 `/chat/{threadId}` 재진입 시 복원되는 과거 turn에도 동일하게 렌더링됨. 모바일이 아닌 화면에서는 팝오버 폭을 기존 대비 10% 더 넓히고(기본 Bootstrap 대비 약 2.2배) 글자 크기를 살짝 줄여 줄바꿈을 줄임. 글자 크기는 채팅 글자 크기 설정을 함께 따름
- **청크 편집기 실시간 미리보기** — 넓은 PC 화면에서는 `/admin` 청크 편집 오프캔버스가 마크다운(이미지·표 포함) 실시간 미리보기와 텍스트 편집창으로 나뉘어 표시되며, 입력하는 대로 미리보기가 갱신됨. 좁은 화면은 기존처럼 편집창만 표시
- **소제목 번호 생성 기본값 자동 조정** — 업로드 시 "소제목 숫자 생성" 체크박스가 PPTX를 선택하면 자동으로 해제됨(PPTX에는 서버에서 애초에 적용되지 않음; PDF는 영향 없이 체크 유지), PPTX와 다른 형식을 함께 선택하면 옵션이 파일별이 아니라 배치 전체에 하나만 적용되는 구조상 나눠서 업로드하라는 경고가 표시됨
- **문서 내보내기 (MD/TXT/DOCX)** — 문서 목록 각 행의 **내보내기** 버튼(관리자 전용)이 저장된 변환 MD가 아니라 현재 색인된 청크를 기준으로 문서를 재구성함 — `/admin` 청크 편집이 그대로 반영됨. `ChunkReassembler`가 `ChunkSplitter`가 검색을 위해 일부러 벌여 놓은 중복(재주입된 소제목, 부모 챕터 breadcrumb, 잘린 코드펜스 마커, 반복된 표 헤더, 슬라이딩 윈도우 overlap)을 렌더링 전에 걷어내 원문에 가까운 결과를 만듦 — 실제 335청크 문서로 검증한 결과 원본 대비 글자 수 오차 0.001%. MD는 이미지가 있으면 ZIP으로 함께 받고(원본 파일이 사라진 이미지는 깨진 링크 대신 `(이미지 없음: …)` 안내), DOCX는 POI로 이미지를 위치에 맞게 임베드함 — 글머리표 뒤·문장 중간 마커는 가운데 정렬된 그림 문단으로 내려가고, 표 셀 안 마커는 그 칸 안에 칸 너비로 삽입됨. 코드 블록은 테두리가 있는 1×1 표 안에 좌측 정렬·고정폭으로 렌더링되며 `//`·`#`·`/* … */` 주석만 초록색으로 표시(문자열 리터럴을 추적하므로 `"http://…"`는 칠하지 않음). 문서별 실제 인덱싱 당시 `CHUNK_OVERLAP` 값이 `doc_registry`에 기록되어(기존 문서는 기동 시 자동 백필) 이후 설정을 바꿔도 예전 문서의 내보내기 결과가 틀어지지 않음. PPTX 내보내기는 아직 미지원
- **코드 syntax highlight** — DOMPurify sanitize 후 highlight.js 적용, 다크 모드 연동
- **LLM 사용량 대시보드** — 프로바이더별 일간·주간·월간 토큰 사용량, Chart.js 일별 히스토리 차트, Circuit Breaker 카운트다운; 임베딩 사용량은 채팅과 분리 집계(`embed`, usage 미반환 서버는 근사치 폴백); 사용 이력 없는 비활성 프로바이더는 자동 숨김, 설정에서 제거된 orphan 기록은 관리자가 카드에서 삭제 가능
- **문서 버전 관리** — 버전별 격리 (chroma: 컬렉션 분리 / sqlite-vec: `version` partition key)
- **증분 인덱싱** — SHA-256 기반 변경 감지, `doc_registry` SQLite 테이블 영속 (유저별). sqlite-vec에서는 토큰 서브배치가 임베딩되는 즉시 그 서브배치만 삽입하며 문서 전체 분량을 버퍼링하지 않아, 대용량 문서 인덱싱 시 피크 메모리가 문서 크기가 아니라 서브배치 크기에 비례
- **키워드 추출 배치화** — 인덱싱 시 청크 N개(기본 2, `INDEXING_KEYWORD_BATCH_SIZE`)를 하나의 LLM 호출로 묶어 처리, 청크당 1콜이던 왕복 횟수를 대략 1/N로 절감. 배치 호출/파싱 실패 시 해당 청크는 개별 TF 키워드 추출로 폴백
- **다양한 문서 형식** — PDF, PPTX, DOCX, TXT, MD
- **PPTX/PDF → Markdown 변환 정리** — 비스캔 PDF·PPTX는 Markdown으로 변환되며 `[페이지: N]` 마커(합성 헤딩이 아님)가 페이지/슬라이드 단위 섹션 경계 역할을 함. PPTX는 추가로 이미지 없는 중복 슬라이드, 목차/agenda 슬라이드(불릿이 다른 슬라이드 제목들과 대부분 일치), 제목만 있는 섹션 구분 슬라이드("PART 2"·"목차"·"결제 시스템" 같은 번호/키워드/짧은 명사구 제목 — 문장형 키 메시지 제목은 유지), 다음 슬라이드가 그 제목을 그대로 반복하는 "예고 제목" 슬라이드, 마지막의 "끝"/"Thank you" 종료 슬라이드를 제거해 내용 없는 슬라이드가 검색 인덱스에 남지 않게 함(`app.pptx-remove-duplicate-slides`·`app.pptx-drop-divider-slides`·`app.pptx-drop-redundant-title-slides`·`app.pptx-drop-ending-slide`, 모두 기본 on)
- **Java 21 Virtual Threads** — LLM I/O 및 병렬 인덱싱 전체에 경량 스레드 적용

## 엔드포인트

### Web UI

| Method | Path | 설명 |
|--------|------|------|
| `GET` | `/` | 채팅 홈 (새 스레드 생성) |
| `GET` | `/chat/{threadId}` | 기존 스레드 채팅 화면 (이전 메시지 버블 복원) |
| `GET` | `/documents` | 문서 관리 화면 |
| `GET/POST` | `/curated/submissions` | 지식 제안 게시판 — 청크 직접 등록 + 처리 결과 확인 |
| `GET` | `/ui/impact-jobs/{id}` | 영향도 분석 리포트(요청자·관리자, 진행 중이면 자동 갱신) |
| `GET/POST` | `/admin/change-jobs` | 유지보수 요청과 수정안 검토 — 문서 단위 승인·거절(관리자 전용) |
| `POST` | `/curated/submissions/images` | 제안 본문 이미지 업로드 → 커서 위치에 끼워 넣을 `[이미지: …]` 마커 반환 |
| `GET` | `/llm-usage` | LLM 사용량 통계 페이지 |
| `GET` | `/admin` | 벡터 스토어 관리 — 청크 브라우저, 큐레이션 Q&A, 제안 검토 (관리자 전용) |
| `GET` | `/settings` | 화면 표시(채팅 글자 크기 — 누구나, 브라우저별 저장) + 적용 중인 LLM/RAG 설정 조회. 핫 편집 값의 변경은 관리자만 |
| `GET` | `/ui/documents/{docId}/export` | 인덱싱된 청크로 문서를 재조립해 내려받기 (MD/TXT/DOCX, 관리자 전용) |
| `PATCH` | `/ui/threads/{threadId}/turns/{turnId}/images/exclude` | 채팅 답변 썸네일에서 특정 이미지를 현재 대화 기록에서만 제외 |
| `PATCH` | `/ui/threads/{threadId}/turns/{turnId}/sources/exclude` | 그 턴의 출처 목록에서 청크 하나를 숨김 (표시 전용 — 재사용 검증은 계속 그 청크를 본다) |
| `POST` | `/ui/chunk-reports` | 출처 원문 보기에서 청크를 "틀렸다/오래됐다"고 신고 (§10.14, 게스트 개방. 관리자에게는 대신 `/admin`으로 가는 "청크 수정" 바로가기가 보인다) |
| `GET/POST` | `/login` | 로그인 페이지 (인증 모드, 또는 no-auth 의 관리 전용 서브모드) |
| `GET/POST` | `/signup` | 회원가입 페이지 (인증 모드 전용) |
| `GET/POST` | `/setup` | 최초 관리자 생성 — **모든** 인증 모드에서 열려 있다. `ROLE_ADMIN` 계정을 만드는 유일한 경로이고(`/signup` 은 `ROLE_USER` 만 만든다) 관리자 게이트가 걸린 화면은 그 계정 없이는 아무도 통과할 수 없기 때문이다. 관리자가 하나라도 생기면 스스로 리다이렉트로 닫힌다 |

### REST API

| Method | Path | 설명 |
|--------|------|------|
| `GET` | `/api/v1/health` | 헬스 체크 |
| `POST` | `/api/v1/chat` | 질문 → 답변 |
| `POST` | `/api/v1/documents` | 문서 업로드 + 인덱싱 |
| `POST` | `/api/v1/documents/sync` | 증분 동기화 |
| `GET` | `/api/v1/documents` | 인덱싱된 문서 목록 |
| `DELETE` | `/api/v1/documents/{docId}` | 문서 삭제 |
| `GET` | `/api/v1/images/{docId}/{filename}` | 추출된 이미지 파일 서빙 |
| `GET` | `/api/v1/tags` | 사용 중인 태그 목록 (`?version`, `?excludeCommon`, `?includeCurated`) |
| `GET` | `/api/v1/versions` | 인덱싱된 문서 버전 목록 (채팅의 버전 선택기가 읽는다) |
| `GET` | `/api/v1/chunks/{chunkId}` | 출처 "원문 보기" 팝업이 쓰는 청크 전문(잘리지 않은 원문). 청크가 사라졌으면 404 |
| `GET` | `/api/v1/questions/suggest` | 입력 중인 질문과 맞는 과거 질문 추천 (`?q`, `?limit`, `?threadId` — 항목마다 `origin`: `thread`/`mine`/`others`/`elsewhere` 과 `askedAt` — 그 턴의 UTC 순간(ISO-8601), 채팅 화면은 항목 오른쪽 끝에 로컬 `YY-MM-DD` 로). 100자를 넘는 질문은 후보에서 제외된다. 다듬은 질문이 있는 턴은 원문과 함께 그 문장으로 맞추고 그 문장을 보여 준다 |
| `POST` | `/api/v1/questions/reuse` | 선택한 과거 turn 재사용(출처 재검증 실패 시 일반 질의 폴백 신호 반환) |
| `GET` | `/ui/threads/{threadId}/turns/{turnId}/extras` | 그 턴의 답변 뒤 보강(원문과 다를 때의 다듬은 질문 · 추가 질문)을 `?waitMs`(최대 25초)만큼 기다렸다 반환. 없거나 남의 턴이면 204 |
| `GET` | `/api/v1/llm/usage` | 프로바이더별 토큰 사용량 + Circuit Breaker 상태 |
| `GET` | `/api/v1/llm/usage/history` | 일별 토큰 히스토리 (`?days=7\|30\|90`) |
| `GET` | `/api/v1/llm/concurrency` | 헤더 표시기가 읽는 LOCAL 계층 실시간 동시성 (`{"available","inUse","capacity","blockedSeconds"}`) |
| `GET` | `/api/v1/llm/ping` | 로컬 LLM 이 살아 있는가 — LOCAL 1계층 프로바이더마다 세 답: 닿는가(`/models`), 모델이 로드됐는가(LM Studio `state` / llama.cpp `/health`), 그리고 `?deep=true` 면 실제 1토큰 완성까지. 모두 통과하면 200, 아니면 503 (`curl -f` 로 쓸 수 있다) |
