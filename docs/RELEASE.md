# 릴리즈와 배포

새 버전을 만들어 GitHub 릴리즈로 게시하는 방법과, 그 릴리즈가 설치된 앱에 닿는 길을 정리합니다. 앱을 띄우는 방법은 [README](../README.kr.md#실행-방법), 배포 환경 구성과 app-launcher 설정은 [OPERATOR_MANUAL.md](OPERATOR_MANUAL.md)에 있습니다.

- [릴리즈가 설치에 닿는 길](#릴리즈가-설치에-닿는-길)
- [릴리즈가 갖춰야 할 모양](#릴리즈가-갖춰야-할-모양)
- [스크립트로 릴리즈하기](#스크립트로-릴리즈하기) — 상황별 네 가지 경우
- [게시 확인](#게시-확인)
- [문제가 생겼을 때](#문제가-생겼을-때)
- [수작업 릴리즈](#수작업-릴리즈) — 스크립트를 쓸 수 없을 때

## 릴리즈가 설치에 닿는 길

```
이 PC: 빌드·검증 → 커밋·태그 vX.Y.Z → 푸시 → GitHub 릴리즈 게시(jar + .sha256)
                                                        │
설치된 PC: app-launcher 가 최신 릴리즈 확인 → 받기 → 체크섬·버전 검증 → 앱 정지 → 데이터 백업 → 교체 → 기동 (실패하면 롤백)
```

- **릴리즈는 이 PC 에서 만듭니다.** GitHub Actions 는 쓰지 않습니다(빌드 비용이 들지 않고 비밀이 GitHub 에 올라가지 않습니다). 도구는 `scripts/release.sh`(Linux · macOS · Git Bash)와 `scripts\release.cmd`(Windows — Git for Windows 의 bash 로 같은 스크립트를 실행)입니다.
- **업데이트는 앱이 아니라 app-launcher 가 합니다.** app-launcher 는 같은 PC 에서 이 앱을 띄우고 감독하는 별도 서비스(별도 저장소)로, GitHub 의 **최신 게시 릴리즈**를 보고 새 버전을 알아챕니다. 앱은 `/admin` 「새 버전」 카드로 상태를 보여 주고 업데이트를 요청할 뿐이며, app-launcher 없이 띄운 앱은 업데이트 요청을 하지 않습니다. 설정은 [OPERATOR_MANUAL.md §6.2.3](OPERATOR_MANUAL.md#623-새-버전과-업데이트-app-launcher).
- 업데이트 전 데이터 백업(`memory.db`·`converted/`)과 롤백 때의 복원도 app-launcher 가 합니다.

## 릴리즈가 갖춰야 할 모양

app-launcher 는 릴리즈가 아래 모양일 때만 인식합니다. 스크립트는 이 모양을 지켜 만들고, 수작업이라면 하나하나 확인해야 합니다.

| 항목 | 규칙 |
|---|---|
| 태그 | `vX.Y.Z` — 예: `v0.5.7`, 릴리즈 커밋에 붙입니다 |
| jar 안의 버전 | `X.Y.Z` — 태그에서 `v`를 뗀 값. jar에는 빌드 때의 `pom.xml` 버전(`build.version`)이 들어 있고, 이것이 태그와 다르면 app-launcher 가 **업데이트를 거절**합니다 |
| 첨부 파일 1 | `rag-agent-X.Y.Z.jar` — Maven이 만든 파일 그대로 |
| 첨부 파일 2 | `rag-agent-X.Y.Z.jar.sha256` — `sha256sum` 형식, `<해시 64자>  rag-agent-X.Y.Z.jar`. 없으면 app-launcher 가 설치하지 않습니다 |
| 상태 | **게시됨** — 초안(draft)도, 시험판(pre-release)도 아니어야 합니다. jar가 첨부되지 않은 릴리즈는 아예 알리지 않습니다 |

## 스크립트로 릴리즈하기

아래 예시는 `pom.xml`이 `0.5.7-SNAPSHOT`일 때 `0.5.7`을 릴리즈합니다. 명령은 저장소 루트에서 실행합니다.

| 환경 | 명령 |
|---|---|
| Windows (cmd · PowerShell) | `scripts\release.cmd [옵션]` |
| Linux · macOS · Git Bash | `sh scripts/release.sh [옵션]` — 아래 예시의 `scripts\release.cmd` 를 이것으로 바꿔 읽으세요 |

옵션 전체와 스크립트의 정확한 동작(사전 점검 항목, 실패 시 되돌리는 범위)은 [OPERATOR_MANUAL.md §6.2.4](OPERATOR_MANUAL.md#624-릴리즈-만들기-로컬-스크립트)에 있습니다.

### 어느 경우인가

| | **gh 있음** (`gh auth status` 가 로그인됨) | **gh 없음** |
|---|---|---|
| **`main` 에 직접 push 가능** | [경우 1](#경우-1--main-직접-push--gh-있음) — 명령 하나로 게시까지 | [경우 2](#경우-2--main-직접-push--gh-없음) — 푸시와 게시를 손으로 |
| **`main` 은 PR 로만 받음** | [경우 3](#경우-3--main-은-pr-만--gh-있음) — PR 병합 뒤 게시 명령 하나 | [경우 4](#경우-4--main-은-pr-만--gh-없음) — 푸시·PR·게시를 손으로 |

- **gh 확인:** `gh auth status` 가 `Logged in to github.com` 을 출력하면 "gh 있음"입니다. 설치는 `winget install GitHub.cli`, 로그인은 `gh auth login`(처음 한 번)입니다.
- **`main` 이 PR 만 받는지 확인:** GitHub 저장소의 *Settings → Branches*(또는 *Rules*)에서 `main` 에 "Require a pull request before merging" 이 켜져 있으면 PR 만 받습니다. 모르겠으면 경우 1·2 로 해 보세요. 푸시가 거절되면 원격에는 아무것도 올라가지 않으니, [스크립트가 멈췄을 때](#스크립트가-멈췄을-때)의 "`main` 푸시가 거절됨" 줄을 따라 PR 로 이어 가면 됩니다.

### 모든 경우에 공통 — 시작 전 준비

1. 최신 `main` 에서 시작하고, 작업 트리가 깨끗해야 합니다(새 파일도 없어야 합니다). 스크립트는 **시작하자마자** 이 둘을 확인하고(Maven 을 띄우기 전), 어긋나면 아무것도 하지 않고 멈춥니다. `--build-only` 도 마찬가지이고, 다른 브랜치에서 릴리즈하는 옵션(`--any-branch`)과 환경변수(`RELEASE_BRANCH`)는 없앴습니다:
   ```bash
   git switch main
   git pull
   git status          # "nothing to commit, working tree clean"
   ```
2. `pom.xml` 의 버전이 `0.5.7-SNAPSHOT` 인지 확인합니다. 스크립트는 `-SNAPSHOT` 을 뗀 `0.5.7` 을 릴리즈하고, 끝나면 `0.5.8-SNAPSHOT` 으로 올려 둡니다. 다른 버전으로 하려면 `scripts\release.cmd 0.6.0` 처럼 버전을 줍니다.

   pom 이 `-SNAPSHOT` 이 아닌 릴리즈 버전 그대로(예: 손으로 `0.5.7` 로 바꿔 커밋해 둔 경우)라면 그 버전을 꼭 적어야 합니다(`scripts\release.cmd 0.5.7`). 이때 스크립트는 릴리즈 커밋 없이 **현재 커밋**에 태그를 붙이고 다음 SNAPSHOT 으로 올립니다 — 버전 확인 질문 끝에 `no release commit` 이 덧붙습니다.

   릴리즈 뒤 이어 갈 개발 버전을 patch + 1 이 아닌 것으로 하려면 `--next X.Y.Z-SNAPSHOT` 을 줍니다. 예를 들어 `0.5.7` 을 내고 다음 작업을 `0.6.0` 으로 시작하려면:
   ```bash
   scripts\release.cmd --next 0.6.0-SNAPSHOT
   ```
   값은 `X.Y.Z-SNAPSHOT` 모양이고 **릴리즈 버전보다 높아야** 합니다(`0.5.7` 이면 `0.5.8-SNAPSHOT`·`0.6.0-SNAPSHOT` 은 되고 `0.5.7-SNAPSHOT` 은 안 됩니다 — 그러면 이후 빌드가 방금 낸 릴리즈보다 새것이 아니게 됩니다). 어긋나면 빌드 전에 거절합니다. 경우 1~4 어느 명령에든 덧붙일 수 있습니다(예: `scripts\release.cmd --pr --next 0.6.0-SNAPSHOT`).
3. (선택) 먼저 시험 빌드를 해 봅니다. git 은 건드리지 않고 `target\release\` 에 jar 와 체크섬만 만듭니다:
   ```bash
   scripts\release.cmd --build-only
   ```

**스크립트가 묻는 질문은 세 번이고, 모두 `y` 로 답합니다.** 다른 답은 전부 "아니오"이며, 그때까지 한 일을 되돌리고 멈춥니다.

| 언제 | 질문 | 뜻 |
|---|---|---|
| 빌드 전 | `Make a release now? (…)` | 괄호 안이 이번 실행이 할 일입니다 — 푸시·게시 여부를 확인하세요 |
| 빌드 전 | `Release version 0.5.7 (tag v0.5.7; …) - is this the right version?` | 버전·태그·다음 SNAPSHOT(`next will be …`) 확인. 다음 SNAPSHOT 이 원하는 것이 아니면 `n` 하고 `--next` 를 붙여 다시 실행합니다 |
| 빌드·검증 뒤, 커밋 전 | `Commit, tag …?` / `Create branch release/0.5.7 …?` | 여기서 `y` 를 해야 git 에 커밋이 생깁니다 |

빌드는 오래 걸리는 테스트까지 전부 돌려 15분 안팎 걸립니다. 방금 같은 커밋으로 테스트를 다 돌렸다면 `-st` 를 붙여 테스트를 건너뛸 수 있습니다(예: `scripts\release.cmd -st`).

릴리즈 파일은 `target\release\` 에 `rag-agent-0.5.7.jar` 와 `rag-agent-0.5.7.jar.sha256` 으로 남습니다. **게시가 끝날 때까지 `mvn clean` 을 하지 마세요** — 손으로 올려야 할 때 이 두 파일이 필요합니다.

### 경우 1 — main 직접 push + gh 있음

1. 실행합니다:
   ```bash
   scripts\release.cmd
   ```
2. 질문 셋에 `y`.
3. 스크립트가 나머지를 다 합니다: `main` 에 `release: v0.5.7` 커밋 → 태그 `v0.5.7` → `chore: begin 0.5.8-SNAPSHOT` 커밋 → `main` 과 태그 푸시 → 초안 릴리즈에 두 파일 업로드 → 게시. 마지막 줄이 `release: published v0.5.7: …` 이면 끝입니다.
4. [게시 확인](#게시-확인)으로 갑니다.

### 경우 2 — main 직접 push + gh 없음

1. 로컬에서 커밋·태그까지만 하도록 실행합니다:
   ```bash
   scripts\release.cmd --no-publish
   ```
2. 질문 셋에 `y`. 로컬 `main` 에 커밋 둘(pom 이 이미 릴리즈 버전이었으면 하나)과 태그 `v0.5.7` 이 생기고, 스크립트가 남은 명령을 출력하고 멈춥니다. 출력되는 `gh …` 명령은 gh 가 없으니 건너뜁니다.
3. 푸시합니다:
   ```bash
   git push origin main
   git push origin v0.5.7
   ```
4. GitHub 에서 게시합니다 — 저장소의 *Releases → Draft a new release*:
   1. *Choose a tag* 에서 방금 푸시한 `v0.5.7` 을 고릅니다(새 태그를 만들지 마세요).
   2. 제목은 `0.5.7`, *Generate release notes* 를 누릅니다.
   3. `target\release\` 의 `rag-agent-0.5.7.jar` 와 `rag-agent-0.5.7.jar.sha256` 두 파일을 끌어다 놓고, **업로드가 둘 다 끝날 때까지** 기다립니다. 업로드가 실패하면 [웹에서 파일 업로드가 실패할 때](#웹에서-파일-업로드가-실패할-때).
   4. *Set as a pre-release* 는 체크하지 않은 채 *Publish release*.
5. [게시 확인](#게시-확인)으로 갑니다.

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
6. [게시 확인](#게시-확인)으로 갑니다.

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
8. [게시 확인](#게시-확인)으로 갑니다.

## 게시 확인

릴리즈 페이지의 `v0.5.7` 이 **Latest** 표시를 달고 있고 두 파일이 붙어 있어야 합니다. app-launcher 가 보는 응답은 다음과 같이 확인합니다:

```bash
curl -s https://api.github.com/repos/skax-sh-min/RAG-Agent/releases/latest
# "tag_name": "v0.5.7" 이고, 첨부 파일 둘이 모두 "state": "uploaded"
```

app-launcher 는 다음 확인(앱 설정의 `update.check`) 때나 관리자가 `/admin` 에서 *지금 확인*을 눌렀을 때 알아챕니다.

## 문제가 생겼을 때

### 스크립트가 멈췄을 때

| 상황 | 상태 | 할 일 |
|---|---|---|
| 빌드 전 질문에서 아니오 · 사전 점검 실패(`releases are made from 'main' only` · `detached HEAD` · `working tree is not clean` · `behind origin` · `tag … already exists` · `branch release/… already exists` · `--next …` 등) | **아무것도 바뀌지 않음** | 메시지의 원인을 고치고 처음부터 다시 실행합니다(다른 브랜치면 `git switch main`, 커밋 안 된 것은 커밋하거나 `git stash -u`, 뒤처짐은 `git pull`, 남은 `release/…` 브랜치는 경우 3 의 5번처럼 삭제, `--next` 는 릴리즈 버전보다 높은 `X.Y.Z-SNAPSHOT` 으로) |
| 빌드·테스트 실패, 또는 커밋 전 질문에서 아니오 | `pom.xml` 이 되돌려짐, git 불변 | 원인을 고치고 다시 실행합니다 |
| 경우 1·2 에서 `git push origin main` 이 거절됨(보호된 `main`) | 로컬 `main` 에 커밋 둘 + 태그, 원격은 그대로 | `git branch release/0.5.7` 뒤 `git push origin release/0.5.7 v0.5.7` → 경우 4 의 4번부터 이어서 합니다. 병합 뒤 `git pull` 하면 로컬 `main` 이 원격과 맞춰집니다 |
| 경우 1·3 에서 `creating the draft release failed` | 브랜치·태그는 푸시됨 | 스크립트가 출력한 `gh release create …` 를 다시 실행하거나, 경우 2 의 4번처럼 웹에서 만듭니다 |
| 경우 1 에서 `… was created with its files but not published` | 초안이 있음 | `gh release edit v0.5.7 --draft=false` 또는 GitHub *Releases* 의 초안에서 *Publish release* |

### 웹에서 파일 업로드가 실패할 때

크기 제한 때문은 아닙니다 — GitHub 릴리즈 첨부 파일의 한도는 파일당 2GiB 이고, jar 는 200MB 대입니다. 흔한 원인은 다음과 같습니다.

| 원인 | 할 일 |
|---|---|
| 회사 프록시·보안 장비가 큰 업로드를 끊음(진행률이 오르다 실패) | 다른 네트워크에서 올리거나, 아래처럼 `gh` 로 올립니다 |
| 앞선 시도의 초안에 실패한 같은 이름의 파일이 남아 있음 | *Releases* 에서 `v0.5.7` 초안을 열어 오류 표시가 있는 파일을 ✕ 로 지우고 다시 올리거나, 초안을 지우고 새로 만듭니다 |
| 업로드가 끝나기 전에 *Publish* 를 누름 · 브라우저 확장 프로그램 | 다른 브라우저나 시크릿 창으로 다시 시도합니다 |

웹 대신 GitHub CLI 로 올리면 실패할 때 서버의 오류 메시지가 그대로 보입니다. 태그는 이미 푸시돼 있어야 합니다:

```bash
# 릴리즈가 아직 없을 때 — 만들고 파일을 올리고 바로 게시
gh release create v0.5.7 target/release/rag-agent-0.5.7.jar target/release/rag-agent-0.5.7.jar.sha256 --title 0.5.7 --generate-notes --verify-tag

# 초안이 이미 있을 때 — 파일만 (덮어써서) 올리고 게시
gh release upload v0.5.7 target/release/rag-agent-0.5.7.jar target/release/rag-agent-0.5.7.jar.sha256 --clobber
gh release edit v0.5.7 --draft=false
```

### 잘못된 릴리즈를 게시했을 때

| 상황 | 할 일 |
|---|---|
| 로컬에서 태그만 붙임, 푸시 전 | `git tag -d v0.5.7` 후 고쳐서 다시 태그 |
| 태그는 푸시했고 릴리즈는 게시 전 | GitHub에서 초안 삭제 → `git push origin :refs/tags/v0.5.7`, `git tag -d v0.5.7` → 다시 릴리즈 |
| 이미 게시함 | **태그를 옮기거나 파일을 바꿔치기하지 마세요** — 런처가 이미 받아 옛 체크섬으로 확인했을 수 있습니다. 수정한 `0.5.8`을 새로 게시하고, 잘못된 릴리즈는 게시 취소하거나 삭제해 더는 알리지 않게 합니다 |

## 수작업 릴리즈

스크립트를 쓸 수 없을 때 같은 일을 손으로 하는 순서입니다. `pom.xml`이 `0.5.7-SNAPSHOT`일 때 `0.5.7`을 릴리즈하며, 저장소 루트에서 실행합니다.

**1. 준비** — 최신 `main`에서, 작업 트리가 깨끗해야 합니다:

```bash
git switch main && git pull
git status          # "nothing to commit, working tree clean" 이어야 함
```

**2. 릴리즈 버전 설정** — `pom.xml`에서 프로젝트 자신의 `<version>`(`<artifactId>rag-agent</artifactId>` 바로 다음 줄이며, Spring Boot 부모의 버전이 *아닙니다*)을 `0.5.7-SNAPSHOT`에서 `0.5.7`로 바꿉니다. pom 이 이미 `0.5.7` 이면 이 단계와 5단계의 릴리즈 커밋을 건너뛰고 현재 커밋에 태그를 붙입니다.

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

**7. GitHub에서 게시** — *Releases → Draft a new release*: 이미 푸시한 태그 `v0.5.7`을 고르고, 제목은 `0.5.7`, *Generate release notes*로 릴리즈 노트를 만든 뒤(필요하면 고칩니다), `target/` 에서 `rag-agent-0.5.7.jar`와 `rag-agent-0.5.7.jar.sha256`을 끌어다 놓고, **모든 업로드가 끝날 때까지 기다린** 다음, *pre-release*는 체크하지 않은 채 *Publish release*를 누릅니다.

**8. 확인** — [게시 확인](#게시-확인)과 같습니다.
