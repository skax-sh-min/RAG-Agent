# RAG Agent — Spring AI / Java 21

A self-hosted Q&A assistant that answers from your own documents. Upload manuals, specs and slide decks (PDF, PPTX, DOCX, TXT, Markdown) and ask questions in chat: each answer is written from the retrieved passages, shows its sources, and is checked against them for grounding. It can run entirely on local LLMs inside a closed network.

- **Grounded answers** — a classify → retrieve → answer → verify agent pipeline that re-searches when the evidence falls short and rewrites an answer that strays from it; answers it still can't verify are flagged as such.
- **Hybrid search** — vector similarity, BM25 keyword search and a shared curated-knowledge axis, fused with RRF.
- **Images included** — pictures inside documents are extracted and described by a Vision model so their content is searchable; scanned PDFs can be OCR'd.
- **Local first** — any OpenAI-compatible server (LM Studio, llama.cpp) or cloud providers, with routing, failover and concurrency limits; a fully offline setup needs no Docker (SQLite + sqlite-vec).
- **Knowledge that grows** — users report wrong passages and propose new knowledge; admins review them into the search corpus.

Built on Spring Boot 4.1 + Spring AI 2.0 and Java 21, with a Thymeleaf + HTMX web UI (Korean/English) and a REST API.

## Supported platforms

The app runs on any 64-bit OS with a Java 21 JDK/JRE; the native pieces (sqlite-vec, Tesseract OCR) and the scripts in `scripts/` decide the details:

| OS / architecture | App (jar) | sqlite-vec bundled in the jar | Scripts in `scripts/` |
|---|---|---|---|
| Windows 10+ x64 | supported | yes | `run_by_jar.cmd`, `run_by_mvn.cmd`, `release.cmd` |
| macOS arm64 (Apple Silicon) · x64 (Intel) | supported | yes | `run_by_jar.sh`, `run_by_mvn.sh`; `macos_*` for Apple Container on Apple Silicon |
| Linux x64 · arm64 on glibc (Ubuntu, Debian, RHEL family …) | supported | yes | `run_by_jar.sh`, `run_by_mvn.sh`, `ubuntu_*` (Docker) |
| Docker image (Alpine / musl) | supported | **no** — mount your own `vec0` | `docker-compose.yml` |
| Anything else (Windows ARM, 32-bit OS/JVM, BSD …) | needs a JVM; untested | no — use the Chroma backend or your own `vec0` | — |

There is no CI matrix (GitHub Actions is not used): the tests (`mvn test -Pall-tests`) and the release scripts were actually run on Windows; macOS and Linux rely on the scripts and procedures here, and the bundled sqlite-vec files for platforms other than Windows were only checksum-verified, not loaded. Local (non-Docker) runs need native Tesseract (kor + eng) for scanned-PDF OCR, or `IMAGE_OCR_ENABLED=false`. Details: [OPERATOR_MANUAL.md §3.1](docs/OPERATOR_MANUAL.md#31-필수-소프트웨어).

## Getting Started

### Docker Compose (recommended)

```bash
cp .env.example .env   # configure environment variables
docker-compose up --build
```

### Local Build

```bash
# Install git hooks (run once after cloning)
sh scripts/install-hooks.sh

# Build with tests (the everyday set - the long-running tests are left out, see below)
mvn clean package

# Build with ALL tests, the long-running ones too (what a release build runs)
mvn clean package -Pall-tests

# Build without tests (faster)
mvn clean package -DskipTests

# Exploded build — extract layers without bundling into a fat JAR
mvn clean package -DskipTests
java -Djarmode=tools -jar target/rag-agent-*.jar extract --destination target/extracted
```

**Test sets** — a few test classes start real processes dozens of times (the release script tests, `@Tag("long-running")`, together around 10 minutes) and would set the length of every build on their own, so a plain `mvn test` / `mvn package` leaves them out. The release build runs everything.

| Command | Runs |
|---|---|
| `mvn test` | everyday set — `long-running` left out |
| `mvn test -Pall-tests` | everything (`scripts/release.sh` builds with this) |
| `mvn test -Plong-running-tests` | only the long-running ones — run this after changing the release scripts |

The built JAR is generated at `target/rag-agent-*.jar`.

> **Exploded (layered) run** — after the `extract` step above, run the application directly from the unpacked layout. Avoids fat-JAR overhead; JVM loads classes and dependencies without unpacking at runtime:
> ```bash
> java -jar target/extracted/rag-agent-*.jar
> ```
> Use `--destination target/extracted` only once; subsequent runs can go straight to the `java -jar` line.

### Local Run

> **Vector store backend** — defaults to ChromaDB. Set `VECTORSTORE_TYPE=sqlite-vec` to store vectors in the SQLite file instead and **skip the "Start Chroma" step** below (the `vec0` native extension is bundled in the jar — Windows x64, macOS arm64/x64, Linux x64/arm64 on glibc; other platforms, Docker/Alpine: provide your own, see [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md)). For a fully offline, no-Docker setup (sqlite-vec + local llama-server), see [OPERATOR_MANUAL.md §4.5](docs/OPERATOR_MANUAL.md#45-폐쇄망air-gapped--노-도커-실행).

> **Chroma version — v2 API required.** Spring AI 2.0.2's `ChromaApi` calls only `/api/v2/tenants/{tenant}/databases/{database}/…`, and tenants/databases don't exist in Chroma's v1 API, so a v1-era server (0.5.x and earlier) is **not** compatible. The commands below and `docker-compose.yml` pin `chromadb/chroma:1.0.21` rather than `:latest`, since Chroma has changed its HTTP API across major versions before. Bump the pin deliberately, not implicitly.

#### Development mode (run from source)

```bash
# 1. Start Chroma (separate terminal)
docker run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 2. Configure environment variables
cp .env.example .env

# 3. Run the application
mvn spring-boot:run
```

#### JAR execution (after build)

```bash
# 1. Start Chroma (separate terminal)
docker run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 2. Load env vars and run JAR
export $(grep -v '^#' .env | xargs)
java -jar target/rag-agent-*.jar
```

> **Updates** — new versions are checked, downloaded, verified, installed and rolled back by **app-launcher**, a separate small JDK-only service that starts this app (and others on the same machine). Started by app-launcher, the `/admin` "새 버전" card shows its status and can ask it to update; started any other way, the app makes no update requests at all. Setup: [OPERATOR_MANUAL.md §6.2.3](docs/OPERATOR_MANUAL.md#623-새-버전과-업데이트-app-launcher).

#### macOS — Apple Container (Apple Silicon alternative)

```bash
# 0. Install (one-time): download .pkg from https://github.com/apple/container/releases

# 1. Start the container system (once after install or reboot)
container system start

# 2. Start Chroma (separate terminal)
container run --rm -p 8001:8000 \
  -v "$(pwd)/data/chroma:/data" \
  chromadb/chroma:1.0.21

# 3. Load env vars and run
export $(grep -v '^#' .env | xargs)
mvn spring-boot:run

# Shutdown
container stop <CONTAINER_ID>
container system stop
```

Open: http://localhost:8080

See [USER_MANUAL.md](docs/USER_MANUAL.md) for chat and document usage, [ADMIN_MANUAL.md](docs/ADMIN_MANUAL.md) for the `/admin` and `/settings` screens (Korean only), and [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md) for deployment and LLM configuration.

> Contributors: [CLAUDE.md](CLAUDE.md) is the stable map (stack, file roles, conventions, hard constraints); [docs/PITFALLS.md](docs/PITFALLS.md) holds the reasoning behind each rule and the record of what broke — read the matching entry before changing a file it names. Tables, columns and the vector-store layout are described in [docs/DATABASE.md](docs/DATABASE.md); how the per-call-site thinking defaults were measured is in [docs/THINKING_EVALUATION.md](docs/THINKING_EVALUATION.md).

## Releasing a new version (script)

Step-by-step use of the release script, by situation. The examples release `0.5.7` while `pom.xml` says `0.5.7-SNAPSHOT`. Run every command from the repository root.

| Environment | Command |
|---|---|
| Windows (cmd · PowerShell) | `scripts\release.cmd [options]` — runs `release.sh` through Git for Windows' bash |
| Linux · macOS · Git Bash | `sh scripts/release.sh [options]` — read `scripts\release.cmd` in the examples below as this |

### Which case are you in?

| | **gh available** (`gh auth status` shows you logged in) | **no gh** |
|---|---|---|
| **You can push to `main` directly** | [Case 1](#case-1--direct-push-to-main-with-gh) — one command, published at the end | [Case 2](#case-2--direct-push-to-main-without-gh) — push and publish by hand |
| **`main` only accepts pull requests** | [Case 3](#case-3--main-only-accepts-prs-with-gh) — merge the PR, then one publish command | [Case 4](#case-4--main-only-accepts-prs-without-gh) — push, PR and publish by hand |

- **Is gh available?** If `gh auth status` prints `Logged in to github.com`, yes. Install with `winget install GitHub.cli`, then log in once with `gh auth login`.
- **Does `main` only accept PRs?** In the repository's *Settings → Branches* (or *Rules*), "Require a pull request before merging" is on for `main`. If you are not sure, try Case 1 or 2: a rejected push leaves the remote untouched, and the "push to `main` rejected" row of [When something goes wrong](#when-something-goes-wrong) takes you on through a PR.

### Before you start (every case)

1. Start from an up-to-date `main` with a clean working tree (no new files either — the script refuses):
   ```bash
   git switch main
   git pull
   git status          # "nothing to commit, working tree clean"
   ```
2. Check that `pom.xml` says `0.5.7-SNAPSHOT`. The script releases `0.5.7` (the version without `-SNAPSHOT`) and leaves the pom on `0.5.8-SNAPSHOT`. For another version, pass it: `scripts\release.cmd 0.6.0`.
3. (Optional) Do a trial build first. It touches nothing in git and only writes the jar and its checksum to `target\release\`:
   ```bash
   scripts\release.cmd --build-only
   ```

**The script asks three questions; answer `y` to each.** Any other answer means no: it undoes what it did so far and stops.

| When | Question | Check |
|---|---|---|
| Before the build | `Make a release now? (…)` | The text in parentheses is what this run will do — whether it pushes and publishes |
| Before the build | `Release version 0.5.7 (tag v0.5.7; …) - is this the right version?` | Version, tag and next SNAPSHOT |
| After build and checks, before committing | `Commit, tag …?` / `Create branch release/0.5.7 …?` | Only a `y` here creates commits in git |

The build runs every test, the long-running ones too, and takes around 15 minutes. If you have just run the full suite on the same commit, `-st` skips the tests (e.g. `scripts\release.cmd -st`).

### Case 1 — direct push to main, with gh

1. Run:
   ```bash
   scripts\release.cmd
   ```
2. Answer `y` three times.
3. The script does the rest: `release: v0.5.7` commit on `main` → tag `v0.5.7` → `chore: begin 0.5.8-SNAPSHOT` commit → push `main` and the tag → upload both files to a draft release → publish it. When the last line is `release: published v0.5.7: …`, you are done.
4. Go to [Check the release](#check-the-release).

### Case 2 — direct push to main, without gh

1. Run it so that it only commits and tags locally:
   ```bash
   scripts\release.cmd --no-publish
   ```
2. Answer `y` three times. Your local `main` gets two commits and the tag `v0.5.7`; the script prints the remaining commands and stops. Skip the printed `gh …` commands — you have no gh.
3. Push:
   ```bash
   git push origin main
   git push origin v0.5.7
   ```
4. Publish on GitHub — *Releases → Draft a new release* in the repository:
   1. In *Choose a tag*, pick the `v0.5.7` you just pushed (do not create a new tag).
   2. Title `0.5.7`, then *Generate release notes*.
   3. Drag `rag-agent-0.5.7.jar` and `rag-agent-0.5.7.jar.sha256` from `target\release\` onto the page and **wait until both uploads have finished**.
   4. Leave *Set as a pre-release* unchecked and press *Publish release*.
5. Go to [Check the release](#check-the-release).

### Case 3 — main only accepts PRs, with gh

1. Run in PR mode:
   ```bash
   scripts\release.cmd --pr
   ```
2. Answer `y` three times. The script: two commits and the tag `v0.5.7` on a new branch `release/0.5.7` → pushes the branch and the tag → uploads both files to a **draft** release → opens a pull request `release/0.5.7` → `main` → switches you back to `main`. **The release is still a draft, so no install is told about it yet.**
3. Open the printed PR on GitHub and merge it with **"Create a merge commit"** (pick it from the ▾ next to the merge button). Do not use *Squash and merge* or *Rebase and merge* — the commit the tag points at would drop out of `main`'s history. If that option is missing, turn on "Allow merge commits" in *Settings → General → Pull Requests*.
4. Once merged, publish the release:
   ```bash
   gh release edit v0.5.7 --draft=false
   ```
5. Clean up locally:
   ```bash
   git switch main
   git pull
   git branch -d release/0.5.7
   git push origin --delete release/0.5.7     # skip if you pressed "Delete branch" on the PR
   ```
   **Delete the `release/0.5.7` branch** — while it exists, running `--pr` again for the same version is refused (later versions are not affected).
6. Go to [Check the release](#check-the-release).

### Case 4 — main only accepts PRs, without gh

1. Run in PR mode, locally only:
   ```bash
   scripts\release.cmd --pr --no-publish
   ```
2. Answer `y` three times. You get a local branch `release/0.5.7` (two commits) and the tag `v0.5.7`, and are switched back to `main` (unchanged). Skip the printed `gh …` commands.
3. Push the branch and the tag:
   ```bash
   git push origin release/0.5.7
   git push origin v0.5.7
   ```
4. Open the PR on GitHub: *Compare & pull request* on the repository page (or *Pull requests → New pull request*, base `main` ← compare `release/0.5.7`). Title `release: v0.5.7`.
5. Merge the PR with **"Create a merge commit"** (same caution as step 3 of Case 3).
6. Once merged, publish the release — same as step 4 of Case 2 (*Releases → Draft a new release* → tag `v0.5.7` → upload both files → *Publish release*). Here the release is created only after the merge, so there is no draft step.
7. Clean up locally — same as step 5 of Case 3.
8. Go to [Check the release](#check-the-release).

### Check the release

The release page shows `v0.5.7` marked **Latest** with both files attached. What app-launcher sees:

```bash
curl -s https://api.github.com/repos/skax-sh-min/RAG-Agent/releases/latest
# "tag_name": "v0.5.7" and both assets with "state": "uploaded"
```

### When something goes wrong

| Situation | State | What to do |
|---|---|---|
| You answered no before the build, or a preflight check failed (`working tree is not clean` · `behind origin` · `tag … already exists` · `branch release/… already exists` …) | **Nothing changed** | Fix what the message says and run again from the start (behind: `git pull`; leftover `release/…` branch: delete it as in step 5 of Case 3) |
| Build or tests failed, or you answered no before committing | `pom.xml` restored, git untouched | Fix the cause and run again |
| Case 1 or 2: `git push origin main` rejected (protected `main`) | Two commits + tag on local `main`, remote untouched | `git branch release/0.5.7`, then `git push origin release/0.5.7 v0.5.7`, and continue from step 4 of Case 4. After the merge, `git pull` brings your local `main` in line with the remote |
| Case 1 or 3: `creating the draft release failed` | Branch and tag are pushed | Rerun the `gh release create …` the script printed, or create it on the web as in step 4 of Case 2 |
| Case 1: `… was created with its files but not published` | A draft exists | `gh release edit v0.5.7 --draft=false`, or *Publish release* on the draft under *Releases* |
| A bad release is already published | — | Do not move the tag or replace the files; publish a fixed next version — see the "If something went wrong" table of the manual steps below |

All options and the script's exact behaviour: [OPERATOR_MANUAL.md §6.2.4](docs/OPERATOR_MANUAL.md#624-릴리즈-만들기-로컬-스크립트).

## Releasing a new version (manual)

Installs run by **app-launcher** learn about a new version from the **latest GitHub release** and update from it (see [OPERATOR_MANUAL.md §6.2.3](docs/OPERATOR_MANUAL.md#623-새-버전과-업데이트-app-launcher)). A release is only picked up if it looks like this:

| What | Rule |
|---|---|
| Tag | `vX.Y.Z` — e.g. `v0.5.7`, on the release commit |
| Version inside the jar | `X.Y.Z` — the tag without the `v`. The jar carries the `pom.xml` version it was built with (`build.version`), and app-launcher **refuses to update** when that differs from the tag |
| Asset 1 | `rag-agent-X.Y.Z.jar` — Maven's output file, unchanged |
| Asset 2 | `rag-agent-X.Y.Z.jar.sha256` — `sha256sum` format, `<64 hex digits>  rag-agent-X.Y.Z.jar`. Without it app-launcher does not install the release |
| State | **published** — not a draft, not a pre-release. A release without the jar attached is not announced at all |

> Normally the script does steps 1–7 below for you — follow [Releasing a new version (script)](#releasing-a-new-version-script) above. Use these steps when the script cannot be used, or to see what it does.

The steps below release `0.5.7` while `pom.xml` says `0.5.7-SNAPSHOT`. Run them from the repository root.

**1. Prepare** — be on an up-to-date `main` with a clean working tree:

```bash
git switch main && git pull
git status          # must say: nothing to commit, working tree clean
```

**2. Set the release version** — in `pom.xml` change the project's own `<version>` (the one right after `<artifactId>rag-agent</artifactId>`, *not* the Spring Boot parent's) from `0.5.7-SNAPSHOT` to `0.5.7`.

**3. Build with tests**

```bash
mvn clean package -Pall-tests   # → target/rag-agent-0.5.7.jar (all tests, the long-running ones too)
```

Check that the jar carries the right version:

```bash
# Linux / macOS / Git Bash
unzip -p target/rag-agent-0.5.7.jar META-INF/build-info.properties | grep build.version     # build.version=0.5.7
```
```bat
:: Windows 10+ cmd
tar -xOf target\rag-agent-0.5.7.jar META-INF/build-info.properties | findstr build.version
```

**4. Create the checksum file** — inside the folder that holds the jar, so the file name carries no path:

```bash
# Linux / Git Bash   (macOS: shasum -a 256 rag-agent-0.5.7.jar > rag-agent-0.5.7.jar.sha256)
cd target
sha256sum rag-agent-0.5.7.jar > rag-agent-0.5.7.jar.sha256
```
```bat
:: Windows cmd without Git Bash   (inside a .cmd file write %%h instead of %h)
cd target
for /f %h in ('certutil -hashfile rag-agent-0.5.7.jar SHA256 ^| findstr /r "^[0-9a-f]*$"') do @echo %h  rag-agent-0.5.7.jar> rag-agent-0.5.7.jar.sha256
```

The `cmd` variant ends its line with CRLF — the app accepts that, but `sha256sum -c` does not. Both variants produce the same hash. Go back to the repository root (`cd ..`) before step 5 — the two files you upload in step 7 are in `target/`.

**5. Commit, tag, and keep developing**

```bash
git commit -am "release: v0.5.7"              # pom.xml says 0.5.7 in this commit
git tag -a v0.5.7 -m "Release 0.5.7"

# now set pom.xml to 0.5.8-SNAPSHOT, so later builds from main do not call themselves 0.5.7
git commit -am "chore: begin 0.5.8-SNAPSHOT"
```

> If `main` only accepts pull requests, put the release commit on a branch, merge it, tag **the merged commit that contains `0.5.7`**, and do the version bump in a second pull request.

**6. Push**

```bash
git push origin main
git push origin v0.5.7
```

**7. Publish on GitHub** — *Releases → Draft a new release*: choose the existing tag `v0.5.7`, title `0.5.7`, click *Generate release notes* (edit as needed), drag and drop `rag-agent-0.5.7.jar` and `rag-agent-0.5.7.jar.sha256` from `target/` onto the release page, **wait until every upload has finished**, leave *pre-release* unchecked, then *Publish release*.

**8. Verify** — the release page lists every file you attached. app-launcher picks it up at its next check (`update.check` in its app config), or when an admin presses *Check now* on `/admin`. A quick look at what they see:

```bash
curl -s https://api.github.com/repos/skax-sh-min/RAG-Agent/releases/latest
# "tag_name": "v0.5.7" and every asset with "state": "uploaded"
```

**If something went wrong**

| Situation | What to do |
|---|---|
| Tagged locally, nothing pushed | `git tag -d v0.5.7`, fix, tag again |
| Tag pushed, release not published | delete the draft on GitHub, then `git push origin :refs/tags/v0.5.7` and `git tag -d v0.5.7`, and redo from step 5 |
| Already published | **Do not move the tag or replace the files** — launchers may already have downloaded them and checked them against the old checksum. Publish `0.5.8` with the fix, and unpublish or delete the bad release so it is no longer announced |

## Environment Variables

### Connection / Authentication

| Variable | Required | Default | Description |
|----------|----------|---------|-------------|
| `SERVER_PORT` | — | `8080` | Port the application listens on. Change only on conflict with another local service |
| `AUTH_ENABLED` | — | `true` | Spring Security form login on/off (`app.auth.enabled`). `false` = no-login deployment: CSRF off, stateless sessions, `NoAuthAutoLoginFilter` injects a guest/admin identity and redirects to `/setup` until an admin exists — see [OPERATOR_MANUAL.md §9.4](docs/OPERATOR_MANUAL.md) |
| `AUTH_MANAGEMENT_ONLY` | — | `false` | Only meaningful with `AUTH_ENABLED=false` (`app.auth.management-only`). Chat and browsing stay guest-open while `/admin/**` and the document-write routes require a real login (gated `hasRole("ADMIN")`, not merely authenticated) |
| `AUTH_GUEST_IDENTITY` | — | `shared` | How a no-auth visitor gets a `userId` (`app.auth.guest-identity`): `shared` (one guest for everyone, the pre-existing behavior) / `ip` / `cookie` / `hybrid` (recommended — long-lived `rag_visitor` cookie, IP otherwise). An unknown or blank value normalizes back to `shared` |
| `LOCAL_LLM_URL` | to use this provider ✅ | none | `providers[1]` (`local`) endpoint (also used as embedding fallback, which is not gated by G3 below). **If unset or blank, this provider is disabled entirely** — no longer silently falls back to `http://localhost:1234/v1`. If set, startup calls `GET {URL}/models` to confirm it's reachable and the configured model is in the response — **the app refuses to start** if that check fails (G3, see [OPERATOR_MANUAL.md §5.2](docs/OPERATOR_MANUAL.md#52-프로바이더-속성)) |
| `LOCAL_LLM_KEY` | — | `no-key` | `providers[1]` API key. **Optional for local endpoints** (llama-server needs none) — as long as `LOCAL_LLM_URL` is set, the provider is kept even when the key is blank (`no-key` is substituted) |
| `LOCAL_LLM_MODEL` | — | `google/gemma-4-e4b` | `providers[1]` model name — the id from the server's `/v1/models`, **or any part of it that no other model there shares** (e.g. `gemma-4-e4b` when LM Studio reports `google/gemma-4-e4b`; case-insensitive). G3 resolves it to the server's full id at startup and that is what every request carries |
| `LOCAL_LLM_TYPE` | — | `BOTH` | `providers[1]` task type (`app.llm.providers[1].type`): `MICRO_TEXT`/`LIGHT_TEXT`/`TEXT`/`VISION`/`LIGHT_BOTH`/`BOTH`. `BOTH` handles everything. The three text types form a ladder (`MICRO_TEXT` ⊂ `LIGHT_TEXT` ⊂ `TEXT`), so `TEXT` still takes every text chore (keywords, summaries, MD correction…) — it only drops Vision, which is a separate axis. Prefer leaving a text-only model at `BOTH`: one failed Vision call is remembered and only image work is skipped afterwards |
| `LOCAL_LLM_URL_2` | to use this provider ✅ | none | `providers[2]` (`local-2`) endpoint — a second local LLM instance registered with the same role/priority as `providers[1]` (`local`), so requests are load-balanced least-in-flight across the two (see [OPERATOR_MANUAL.md §5.4 Example 5/7](docs/OPERATOR_MANUAL.md)). **If unset or blank, this provider is disabled entirely** (zero regression — `local` alone handles everything, same as before this tier existed). **If set, startup verifies it via `GET {URL}/models` (G3) and the app refuses to start if that fails** — "set but nothing's listening yet" no longer degrades gracefully to a runtime fallback unless `LLM_VERIFY_LOCAL_MODELS_ON_STARTUP=false` |
| `LOCAL_LLM_KEY_2` | — | `no-key` | `providers[2]` API key (local endpoints ignore it; `no-key` substituted when blank — no longer inherits `LOCAL_LLM_KEY`) |
| `LOCAL_LLM_MODEL_2` | — | falls back to `LOCAL_LLM_MODEL` | `providers[2]` model name — usually the same model as `providers[1]`, replicated on a second server |
| `LOCAL_LLM_TYPE_2` | — | `BOTH` | `providers[2]` task type (`app.llm.providers[2].type`). Same value set as `LOCAL_LLM_TYPE`; usually `BOTH` |
| `LOCAL_FAST_LLM_URL` | to use this provider ✅ | none | §6.21 task-tier offload — `providers[0]` (`local-fast`) endpoint. **If unset or blank, this provider is disabled entirely** — `MICRO_TEXT` chores are then absorbed by `local`, except the conversation summary, which is skipped instead (chat falls back to raw history). **If set, startup verifies it via `GET {URL}/models` (G3) and the app refuses to start if that fails** — see [OPERATOR_MANUAL.md §5.4 Example 6](docs/OPERATOR_MANUAL.md) |
| `LOCAL_FAST_LLM_KEY` | — | `no-key` | `providers[0]` API key. Optional for local endpoints, same as `LOCAL_LLM_KEY` |
| `LOCAL_FAST_LLM_MODEL` | — | `Qwen3.5-0.8B-Q4_K_M.gguf` | `providers[0]` model name |
| `LLM_VERIFY_LOCAL_MODELS_ON_STARTUP` | — | `true` | (`app.llm.verify-local-models-on-startup`) — the G3 toggle. When `true`, every registered LOCAL-role provider (any of the three above with a URL set) is checked at startup via `GET {url}/models`; a name matching none (or several) of the server's models, or a connection failure, aborts startup entirely — except when only ONE of `LOCAL_LLM_URL`/`LOCAL_LLM_URL_2` is unreachable: that one starts circuit-broken and the other serves. Set `false` only if your local server reliably starts *after* this app in your deployment order — with it off, an unreachable/mismatched local provider degrades to the old runtime fallback (one failed call, then routed elsewhere) instead of blocking startup |
| `LLM_ROUTING_MODE` | — | `COST_FIRST` | Default routing mode (`app.llm.default-routing-mode`). Air-gapped / local-only: set `LOCAL_ONLY` to block all external provider calls — this also hides the routing-strategy dropdown in the chat sidebar entirely, since every mode would resolve to the same provider |
| `LLM_DEFAULT_PROVIDER_CONCURRENCY` | — | `3` | Query-path per-provider concurrency gate (`app.llm.default-provider-concurrency`) — the app never sends more concurrent requests to one provider than this (match the LLM server's real `--parallel` value). Per-provider override: `app.llm.providers[N].concurrency` |
| `LLM_PERMIT_WAIT_TIMEOUT_SECONDS` | — | `60` | Max wait for a concurrency slot before failing fast with HTTP 429 + `Retry-After` (`app.llm.permit-wait-timeout-seconds`) instead of hanging until the read timeout. Indexing/background LLM calls are not subject to this cap |
| `LLM_TEMPERATURE` | — | `0.2` | General/RAG interactive-call temperature (`app.llm.temperature`) — classify/answer/eval/rerank. Clamped to `[0.0, 0.3]`. **Hot-editable via `/settings`** — `ClassifierService`/`AnswerService`/`RerankerService` read it per call, applies to the next call without a restart. Still baked into each provider's `OpenAiChatOptions` at bean creation too, as the startup-time fallback for framework-internal callers that build their own `ChatClient` around the model (e.g. multi-query expansion) and so can't take a per-call override — those pick up a change only on restart |
| `LLM_MAX_TOKENS` | — | `12000` | Completion-length cap for **blocking** LLM calls only (classification, keyword extraction, MD correction, TXT structuring, etc.) — streaming chat/Direct answers are uncapped by design (bounded by SSE timeouts instead). Also sizes the conversation-history budget and MD-correction section-splitting budget (same value, shared across all three). **The evaluation call is exempt**: it caps its own reply at 2,048 tokens, since a few JSON fields must not reserve the whole completion budget inside a narrow context window. **Not the model's context window** — size it with headroom under your LLM server's actual context size (`--ctx-size`); the `12000` default assumes a **32k-or-larger** window, and the `8000` floor puts 8k-10k models out of support. See [PIPELINE.md §4.1](docs/PIPELINE.md#41-appllmmax-tokensllm_max_tokens-크기-산정--로컬-llm-컨텍스트-윈도우와의-관계) and [OPERATOR_MANUAL §8](docs/OPERATOR_MANUAL.md#8-문제-해결) Hot-editable from `/settings` (8000-64000). |
| `DIRECT_LLM_TEMPERATURE` | — | `0.5` | Temperature for meta/Direct answers only (`app.llm.direct-temperature`), separate from `LLM_TEMPERATURE`, clamped to `[0.0, 1.0]`. **Hot-editable via `/settings`** — applies to the next Direct call without a restart |
| `LLM_INDEXING_TEMPERATURE` | — | `0.0` | Temperature for every ungated background/indexing call (`app.llm.indexing-temperature`) — keyword extraction, MD correction, TXT structuring, vision image description/classification, thread-title generation, conversation summarization. Separate from `LLM_TEMPERATURE`/`DIRECT_LLM_TEMPERATURE` so these extraction-style calls stay deterministic regardless of what those are set to. Clamped to `[0.0, 0.1]` — enough to break a local model that repeats itself at exactly 0, and no more: these outputs get parsed (keywords, JSON verdicts, structured MD), so sampling variety is a defect here rather than a feature. **Hot-editable via `/settings`** — applies to the next call without a restart |
| `CREATIVE_LLM_TEMPERATURE` | — | `0.7` | Temperature for the **C (응용)** response mode only (`app.llm.creative-temperature`), clamped to `[0.0, 1.0]`. A separate knob because `LLM_TEMPERATURE` is clamped to `[0.0, 0.3]` — a document-faithful answer must not wobble under sampling, which also makes creative generation impossible on that setting. **Hot-editable via `/settings`**, and applied on **both** the blocking and the streaming path |
| `LLM_SHRINK_STEP` | — | `1` | Documents dropped per retry when the LLM server rejects the prompt for exceeding its context window (`app.llm.shrink-step`). The pre-call budget already fits the prompt to the window, so an overflow that gets this far is usually marginal — hence a linear step rather than halving. Retries are capped at 5, so this value x 5 is the largest reduction reachable before `RAG-LLM-003`. Hot-editable. |
| `CREATIVE_MODE_ENABLED` | — | `true` | Whether the **C (응용)** response mode can be picked at all (`app.llm.creative-mode-enabled`). The temperature above says *how* C answers; this says *whether* C is open — it is the only mode that generates content from outside the retrieved documents, so some deployments should simply not offer it. `false` removes the C button from the chat input entirely (not merely disabled) and downgrades to `N` any request that still asks for C — REST calls and hand-made form posts included; turns already answered in C keep their `[C]` label and badge. **Hot-editable via `/settings`** |
| `OPENAI_API_KEY` | — | — | Required for OpenAI providers. Providers auto-disabled at startup if unset |
| `GEMINI_API_KEY1` / `GEMINI_API_KEY2` | — | — | Required for Gemini providers (one key per NORMAL/PREMIUM pair — see [OPERATOR_MANUAL.md §5](docs/OPERATOR_MANUAL.md#5-llm-프로바이더-설정)). Providers auto-disabled at startup if unset |
| `GEMINI_MODEL` | — | `gemini-3.5-flash-lite` | Overrides the model for both Gemini NORMAL-tier providers (`providers[3]` gemini-flash-lite, `providers[4]` gemini-flash). They are a load-balancing pair — same model by default, same priority, one API key each — so this one var moves both; to run two different models, set each `providers[N].model` in `application.properties` instead |
| `EMBED_BASE_URLS` | — | `LOCAL_LLM_URL` | Embedding endpoint(s), `,`-separated (**`,` recommended** - `;` is also accepted but breaks the run scripts that read `.env` with the shell; `A,B,C` = replicas of the same model/dimension: balanced least-in-flight, an unreachable one is skipped for 30s). Falls back to `LOCAL_LLM_URL` if unset (legacy single-address name `EMBED_BASE_URL` is still read) |
| `EMBED_API_KEY` | — | `LOCAL_LLM_KEY` | Embedding API key. Falls back to `LOCAL_LLM_KEY` if unset |
| `EMBED_MODEL` | — | `text-embedding-nomic-embed-text-v1.5` | Embedding model name |
| `EMBED_DIMENSIONS` | sqlite-vec only | — | Embedding model's real output dimension (`app.embedding.dimensions`). Required for `sqlite-vec` (baked into the `vec0` DDL — must match the model: nomic=768, bge-m3=1024). Ignored by chroma |
| `EMBED_USAGE_FALLBACK_ENABLED` | — | `true` | When the embedding server doesn't report token usage, approximate input tokens as chars/4 for the `/llm-usage` dashboard instead of recording 0 |
| `EMBED_MAX_CHUNK_CHARS` | — | `0` (off) | Hard per-chunk character ceiling to fit the embedding server's batch/token limit. Set (e.g. `450`) when you hit `input (N tokens) is too large ... (batch size: 512)`; oversized chunks are force-split at line boundaries. Prefer raising the server batch (`llama-server -b/-ub`) first — see [OPERATOR_MANUAL §8](docs/OPERATOR_MANUAL.md#8-문제-해결) |
| `EMBED_MAX_CONCURRENT_BATCHES` | — | `1` | §6.21 E2 — parallel sub-batch embeds within one document's indexing (`1` = serial, default → zero regression). Set to ~(endpoints × per-endpoint parallel) to fill the E1 endpoints from a single large file |
| `VECTORSTORE_TYPE` | — | `chroma` | Vector store backend — `chroma` or `sqlite-vec` |
| `SQLITE_VEC_EXTENSION_PATH` | — | — | sqlite-vec only, optional — path to your own `vec0` loadable extension (always wins). Blank = the extension bundled in the jar (version = `sqlite-vec.version` in `pom.xml`; the build downloads and checksum-verifies it). Required for Docker/Alpine, unsupported platforms, or a jar built with `-Dsqlite-vec.skip=true` |
| `CHROMA_HOST` | — | `http://localhost` | Chroma server host (chroma backend) |
| `CHROMA_PORT` | — | `8001` | Chroma server port (chroma backend) |
| `DATA_DIR` | — | `./data` | Storage path for documents, registry, and SQLite DB |
| `APP_TIME_ZONE` | — | `Asia/Seoul` | The server's clock for people: log timestamps (with date and offset), the audit log's daily split, the DB backup schedule and backup file names. Stored and API times are UTC regardless, and the JVM/container time zone (`TZ`) is never read |
| `UPLOAD_MAX_TOTAL_SIZE` | — | `0` (unlimited) | Deployment-wide storage cap; accepts `20GB`/`500MB`, a bare number is bytes. Measures `documents` + `converted` + `images` under `DATA_DIR` — indexing's converted Markdown and extracted images, not just the uploaded originals. Over it, an upload is refused with 413 `RAG-UP-002`. Excludes `documents/backup/` (see below), so deleting a document really does free space — see [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md#업로드-크기-제한) |
| `BACKUP_RETENTION_DAYS` | — | `30` | Retention for `documents/backup/`, where deleting a document archives its original. `0` = no age limit |
| `BACKUP_MAX_SIZE` | — | `2GB` | Size cap for the same directory — oldest archives go first. `0` = no size limit. Only this app's own archives are ever deleted |

### Image Processing / Rate Limiting / Audit

| Variable | Default | Description |
|----------|---------|-------------|
| `IMAGE_DESCRIPTION_ENABLED` | `true` | `LazyVisionService` on/off (`app.image-description.enabled`). A `@ConditionalOnProperty` bean gate — **restart required**; `false` stores image markers without ever calling Vision at query time. Also gates the approval-time description of 지식 제안 body images — with it off, those images still display but contribute nothing to search |
| `IMAGE_OCR_ENABLED` | `true` | Tesseract OCR for scanned PDF pages (`OcrService`, same structural bean gate) |
| `IMAGE_OCR_TESSDATA_PATH` | (blank) | Absolute path to the Tesseract `tessdata` directory. Blank → falls back to `TESSDATA_PREFIX` or the system default path |
| `DOCX_EMF_CONVERT` | `true` | Rasterize DOCX EMF vector images to PNG via Batik (no extra install) |
| `DOCX_WMF_CONVERT` | `false` | Rasterize DOCX WMF images via LibreOffice headless (needs `soffice` on PATH — hence off by default). When off, the image is kept as a `[이미지(변환불가): …]` marker |
| `RATE_LIMIT_ENABLED` | `true` | Master switch for the per-user token bucket (`app.rate-limit.*`) |
| `RATE_LIMIT_CHAT_PER_MINUTE` | `60` | `/chat` requests per minute per user |
| `RATE_LIMIT_UPLOAD_PER_MINUTE` | `10` | Requests that **accept a new file** per minute (`POST /ui/documents/upload`, `POST /api/v1/documents`, and the guest-open proposal image upload `POST /curated/submissions/images`). Viewing the documents page, refreshing its list, exports and tag edits use the default bucket |
| `RATE_LIMIT_SYNC_PER_MINUTE` | `3` | Folder-sync requests per minute |
| `RATE_LIMIT_IMAGE_PER_MINUTE` | `300` | `/images/` requests per minute |
| `RATE_LIMIT_DEFAULT_PER_MINUTE` | `120` | Default for every other path |
| `AUDIT_ENABLED` | `true` | Write audit events to `data/audit/audit.log` (`app.audit.*`) |
| `AUDIT_MAX_FILE_SIZE` | `10MB` | Rolling size threshold — also the Logback `AUDIT_FILE` appender's rollover trigger |
| `AUDIT_MAX_HISTORY_DAYS` | `7` | Retention for compressed audit files |
| `AUDIT_TOTAL_SIZE_CAP` | `100MB` | Total size cap for `data/audit/` |

### RAG Tuning

| Variable | Default | Recommended Range | Description |
|----------|---------|-------------------|-------------|
| `CHUNK_SIZE` | `1500` | 300 ~ 2000 | Document chunk size (characters) |
| `CHUNK_OVERLAP` | `0` | 0 ~ CHUNK_SIZE × 0.25 | Overlap between chunks (characters, boundary context only). Defaults to `0` — section-aware splitting already carries heading/breadcrumb context into each chunk, and `0` keeps document export exact (see the Document export feature below) |
| `MIN_CHUNK_SIZE` | `500` | 50 ~ CHUNK_SIZE × 0.25 | Minimum chunk size threshold for tiny-chunk merge (ignored entirely when `CHUNK_SPLIT_GRANULAR=true`) |
| `CHUNK_SPLIT_GRANULAR` | `false` | true/false | Chunking strategy. `false` = size-driven merge (bundles short chapters up toward `CHUNK_SIZE`). `true` = **split at every heading**, ignoring `MIN_CHUNK_SIZE`, with one exception: a heading plus ≤2 content units (a lead-in) folds into the deeper chapters below it. Also keeps tables/code fences whole by moving the boundary up to ±50% of `CHUNK_SIZE` (the default path can only move it by `CHUNK_OVERLAP`, which is now 0), and stops merging PPTX/PDF slides across slide boundaries (1 slide = 1 chunk — sections *within* one slide are still joined, so a title-only slide heading never becomes its own chunk). Hot-editable, but **existing documents keep their chunks until re-indexed** — flip it and hit ↺ on one document to compare the two side by side. See [OPERATOR_MANUAL.md §6.5](docs/OPERATOR_MANUAL.md#65-청크-분할-전략-크기-기준-병합--소제목-최대-분할) |
| `SEARCH_TOP_K` | `10` | 2 ~ 15 | Number of documents returned by vector search. Also sets how much evidence rides in the verification call (`topK × CHUNK_SIZE`, this app's largest single request) — lower it first when the model's context window is tight |
| `SEARCH_SIMILARITY_THRESHOLD` | `0.3` | 0.0 ~ 0.75 | Min cosine similarity to keep a chunk (`0.0` = accept all). Applies to the **vector axis only** (inside `VectorStoreProvider`, so the curated axes are pruned too, but BM25 is not) — raising it therefore also raises the keyword axis's relative share of the fused ranking, so don't raise this and `SEARCH_RRF_KEYWORD_WEIGHT` in the same step. If fewer than 70% of `SEARCH_TOP_K` chunks pass, the threshold is lowered by 0.05 once for that query (document search only, not the curated axis) |
| `SEARCH_MULTIQUERY_ENABLED` | `true` | true/false | Query pre-processing on/off — gates **both** multi-query expansion and the §10.12 follow-up condense below (same kind of call, one switch) |
| `SEARCH_MULTIQUERY_MIN_LENGTH` | `15` | 0 ~ 20 | The boundary between the two query pre-processing calls, not just a skip threshold. **At or above it**: multi-query expansion (the original-question search runs in parallel with it rather than behind it). **Below it**: §10.12 condense — a short follow-up (`"그 설정은 어디야?"`) is rewritten into a standalone search query using the recent *questions* (never the answers), and that one value feeds the vector, BM25 and curated axes plus the reranker and classifier; the answer prompt still gets the original wording. The two are complements, so a turn never spends more than one such call. `0` = expansion always, condense never |
| `CHAT_MAX_QUESTION_CHARS` | `10000` | 500 ~ 100000 | Max chat question length in characters (restart). The effective limit is the smaller of this and what the serving model's context window can take (rejected up front with "about N characters on this model"). Questions over 500 characters are searched with a head+tail excerpt and extracted key terms instead of the whole text; over 2,000 an LLM also writes the search phrase and keywords (shares the `SEARCH_MULTIQUERY_ENABLED` switch). The answer always sees the whole question |
| `SEARCH_HYBRID_ENABLED` | `true` | true/false | Add a BM25 (FTS5) keyword axis to RRF fusion (§10.7.2 — the FTS index is populated at indexing time regardless of this flag, so no re-index is needed to benefit) |
| `SEARCH_RETRY_ESCALATE` | `true` | true/false | Escalate on each **re-search** — one flag, two axes: candidate pool `round(topK × (1 + 0.5 × re-searches))` capped `×3`, **and** the final cut `topK + re-searches` (applied only when the verification call has room for it). Growing the pool alone only changes which documents compete for the same topK slots, so evidence sitting just past the cut stays out on every attempt. A retry also **evicts** up to a third of the previous cut — chunks the evaluator reported not using, from the bottom of the ranking — which is why the pool no longer has to double |
| `SEARCH_RERANK_ENABLED` | `false` | true/false | LLM reranking stage after RRF (adds 1 LLM call/turn) |
| `SEARCH_CANDIDATE_MULTIPLIER` | `3` | 2 ~ 5 | Candidate pool size for the LLM reranker — `topK × N` |
| `RERANK_BASE_URLS` | _(empty = off)_ | URL(s) | Cross-encoder reranker server(s), `,`-separated for replicas (**`,` recommended**; least-in-flight, an unreachable one is skipped for 30s; legacy `RERANK_BASE_URL` still read) (`llama-server --reranking`, e.g. `http://localhost:28095`). When set, `SEARCH_TOP_K × 2` candidates are reranked by score and the final cut is `max(5, ⌈SEARCH_TOP_K × 2/3⌉)` (derived, read-only in /settings - 20 candidates and a cut of 7 at the default 10). Replaces the LLM reranker |
| `RERANK_API_KEY` | _(empty)_ | secret | Optional. Sent as `Authorization: Bearer <key>` to the reranker (like `EMBED_API_KEY` for the embedding server); blank = no header |
| `RERANK_MODEL` | `bge-reranker-v2-m3` | name | `model` field of the rerank request |
| `RERANK_TIMEOUT_SECONDS` | `15` | seconds | Read timeout of one rerank call (`RERANK_CONNECT_TIMEOUT_SECONDS` 5, `RERANK_MAX_CONCURRENT` 2) |
| `SEARCH_RERANK_MIN_SCORE` | `0.0` | -20 ~ 20 | Re-search threshold (hot; only with the cross-encoder on). If the best rerank score of a turn's first search is below it, the LLM writes one new query and the search runs again. The model's raw score, measured for `bge-reranker-v2-m3` |
| `AGENT_ENABLED` | `false` | true/false | Chat **tool selection** (restart). When on, each standard (N-mode) RAG turn makes one extra small LLM call (in parallel with the classifier) that picks `searchKnowledge` / `findRelatedDocuments` / `queryCatalog` / `analyzeImpact` — and `requestDocumentChange` for a logged-in admin. Any miss or failure falls back to the normal document search; off (default) changes nothing. See Operator Manual §6.14 |
| `MCP_SERVER_ENABLED` | `false` | true/false | Expose the app's tools (search/lookup, starting an impact analysis, proposing edits — no tool changes the corpus directly) as an MCP server at `/api/v1/mcp` (STATELESS streamable HTTP, API keys required). Off = no endpoint at all. Restart required |
| `MCP_READ_API_KEY` / `MCP_ADMIN_API_KEY` | _(empty)_ | secret, ≥ 16 chars | MCP keys (`Authorization: Bearer <key>` or `X-API-Key`). The read key may call every tool except the ADMIN ones (`getDocument`, `requestDocumentChange`, `findChunks`, `proposeChunkEdit`, `getChangeJob`, and `queryCatalog`'s `reports.open`/`usage.summary`); an empty key disables that role; both empty = every request 401 |
| `RATE_LIMIT_MCP_PER_MINUTE` | `60` | requests | Per-IP bucket of the MCP endpoint (key guessing is throttled by it) |
| `SEARCH_MAX_ATTEMPTS` | `3` | 1 ~ 5 | Most searches one question may run, first one included (hot). `1` = never re-search |
| `SEARCH_TAG_CANDIDATE_MULTIPLIER` | `2` | 1 ~ 5 | Candidate pool expansion when tags are selected — `candidateK = max(candidateK, topK × N)` |
| `SEARCH_RRF_KEYWORD_WEIGHT` | `0.5` | 0.5 ~ 3.0 | Weighted RRF (Phase 7-A) — BM25 keyword axis weight. Vector axes (1-3 MultiQuery variants) are always group-normalized to `1/axisCount`, so `1.0` would be parity with the normalized vector group; the default deliberately sits at half that. BM25 (`chunk_fts`, `tokenize='trigram'`) is a literal same-script matcher — a Korean question shares no trigram with an English-written chunk, so that chunk gets no keyword support at all, while unrelated chunks repeating a common token still take rank 1-2 on the axis. Raise it toward `1.0` if your corpus is single-language and exact term matching (filenames, error codes, API names) matters more than semantic recall. No effect when `SEARCH_HYBRID_ENABLED=false` |
| `SEARCH_RRF_K` | `60` | 20 ~ 100 | Weighted RRF (Phase 7-A) — rank-fusion constant k (original paper default) |
| `SEARCH_CURATED_QA_ENABLED` | `true` | true/false | §10.10 — include the curated-Q&A axis (admin-approved knowledge proposals, embedded under the reserved `"curated"` version namespace) in RRF fusion. `false` skips that search entirely |
| `SEARCH_CURATED_QA_WEIGHT` | `1.0` | 0.5 ~ 5.0 | §10.10 — curated axis weight, applied flat like the keyword axis (not group-normalized with the vector axes). Defaults to **`1.0`** — parity with the group-normalized vector group. §10.11 merged the former 👍/제안 split into this one knob. Above that they surfaced loosely-related entries: these axes hold few candidates, so almost anything in them ranks high on its own axis, and a bonus on top of that amounts to "boost whatever exists here". Trustworthy and *relevant to this question* are different claims; relevance is what the RRF rank already measures. Raise one only with a reason (hot-editable). |
| `SEARCH_CURATED_QA_MIN_SIMILARITY` | `0.5` | 0.0 ~ 1.0 | Minimum cosine similarity for the curated axis's vector half, applied on top of `SEARCH_SIMILARITY_THRESHOLD`. The curated pool is tiny, so anything that passes a threshold becomes rank 1 on its axis — and RRF only sees ranks, so that rank-1 entry scores like a top document. With bge-m3 even unrelated Korean questions score 0.35–0.44, so at the document threshold one curated entry showed up in the top 10 for 25 of 26 golden questions. Keyword-only curated hits also need two of the question's content words (or all of them, if fewer). `0` = document threshold only. Hot-editable |
| `SEARCH_QUERY_EMBED_CACHE_ENABLED` | `true` | true/false | Query embedding cache (Phase 7-A) — caches normalized-query → vector (Caffeine, in-memory) so repeated/similar questions skip the embedding round-trip; a cache hit also records no `embed` usage |
| `SEARCH_QUERY_EMBED_CACHE_MAX_SIZE` | `500` | 100 ~ 5000 | Query embedding cache entry cap |
| `SEARCH_QUERY_EMBED_CACHE_TTL_SECONDS` | `600` | 60 ~ 3600 | Query embedding cache TTL (seconds, write-based expiry) |
| `MAX_RETRY_COUNT` | `2` | 0 ~ 4 | Maximum re-retrieval attempts when evidence is insufficient |

### Conversation Memory / Summary Cache

For a **RAG turn** the conversation-history budget is auto-derived as `LLM_MAX_TOKENS × 0.5` (floor 1,000 chars). Both the raw-history fallback path and the precomputed-summary path (below) are handed that same ceiling, so switching between them never changes *how much* context reaches the LLM.

For a **Direct turn** (§10.13) the ceiling comes from the provider's context window instead — `input budget − the space documents would have taken`, which is zero here because no retrieval runs. That can be larger *or smaller* than the RAG value: on a narrow window the honest number is below the old fixed ceiling, and the Direct path had no budget guard before. When the budget forces history out, the answer says so (`budgetNote`). Both paths read the one rule in `HistoryPolicy`, which also decides *what* each past turn is rendered as (summary section vs. full body) — see [PIPELINE.md §3.1](docs/PIPELINE.md).

| Variable | Default | Description |
|----------|---------|-------------|
| `MEMORY_FETCH_LIMIT_TURNS` | `10` | Max recent turns fetched (fallback path, and the summary path's input bound) before the char budget above trims them newest-first |
| `SUMMARY_MAX_CACHED_THREADS` | `3` | Number of threads kept warm in the precomputed-summary LRU cache |
| `SUMMARY_MAX_SUMMARY_CHARS` | `2000` | Hard cap on the generated summary string |
| `SUMMARY_RECENT_RAW_TURNS` | `2` | Verbatim recent turns appended after the summary (also budget-trimmed newest-first) |
| `SUMMARY_PRECOMPUTE_TTL_SECONDS` | `15` | Suppression window for duplicate summary-precompute triggers on the same thread |

> Per-format splitting strategy → [USER_MANUAL.md §4.1](docs/USER_MANUAL.md#41-형식별-청크-분할-전략)

Local LLM (LM Studio, Ollama, etc.):
```env
EMBED_BASE_URLS=http://localhost:1234/v1
EMBED_MODEL=text-embedding-nomic-embed-text-v1.5
LOCAL_LLM_URL=http://localhost:1234/v1
# LOCAL_LLM_KEY is optional for local endpoints (no-key substituted when blank)
LOCAL_LLM_KEY=
LOCAL_LLM_MODEL=google/gemma-4-e4b
```

See [OPERATOR_MANUAL.md §5](docs/OPERATOR_MANUAL.md#5-llm-프로바이더-설정) for multi-provider configuration (Gemini, OpenAI, local + external hybrid).

## Project Structure

```
rag_java/
├── pom.xml                            # Spring Boot 4.1.2 + Spring AI 2.0.2
├── Dockerfile / docker-compose.yml
├── .env.example
├── scripts/
│   ├── install-hooks.sh               # Run once after cloning to activate git hooks
│   └── hooks/
│       └── pre-commit                 # Blocks accidental .env commits
└── src/main/
    ├── java/com/example/ragagent/
    │   ├── agent/
    │   │   ├── AgentState.java        # Immutable record — inter-node pipeline state
    │   │   └── AgentGraph.java        # Graph execution engine (switch expression)
    │   ├── config/
    │   │   ├── AppProperties.java     # @ConfigurationProperties (includes LlmConfig)
    │   │   └── WebConfig.java         # ChatClient bean + i18n (CookieLocaleResolver); deliberately registers no CORS mapping
    │   ├── audit/
    │   │   └── AuditLogger.java                # Structured audit events → Logback AUDIT_FILE appender
    │   ├── context/
    │   │   ├── ThreadContext.java              # Per-request record (threadId, userId, locale)
    │   │   └── ThreadContextResolver.java      # HandlerMethodArgumentResolver for ThreadContext
    │   ├── controller/
    │   │   ├── ChatController.java             # REST POST /api/v1/chat; HTMX /ui/chat, /ui/chat/stream, thread management
    │   │   ├── DocumentController.java         # REST /api/v1/documents, /api/v1/images; async upload (202+taskId)
    │   │   ├── OperationsController.java       # REST GET /api/v1/health, /api/v1/llm/usage; HTMX thread list + LLM cards
    │   │   ├── AdminController.java            # /admin, /admin/chunks; document re-index; curated-Q&A + submission review; /admin/threads* conversation list/delete/read
    │   │   ├── CuratedSubmissionController.java # /curated/submissions — user-submitted chunk board (post, withdraw, body-image upload, unread badge)
    │   │   ├── SettingsController.java         # /settings view + /admin/settings/update|reset
    │   │   ├── AuthController.java             # /login, /signup, /setup page controllers; auto-login after signup
    │   │   ├── GlobalExceptionHandler.java     # RFC 9457 ProblemDetail; 400/413 handling
    │   │   └── GlobalModelAdvice.java          # @ControllerAdvice; injects authEnabled model attr into all views
    │   ├── exception/                          # Domain exception classes
    │   ├── ingestion/
    │   │   ├── DocumentIndexer.java            # Core indexing logic; 3-phase sync; DocRegistry SQLite
    │   │   ├── DocRegistry.java                # doc_registry SQLite table management
    │   │   ├── VectorStoreFacade.java          # Backend-agnostic facade over VectorStoreProvider
    │   │   └── VectorStoreProvider.java        # chroma | sqlite-vec (app.vectorstore.type)
    │   ├── ratelimit/
    │   │   └── RateLimitFilter.java            # Bucket4j + Caffeine per-user token-bucket; 429 + RAG-RATE-001
    │   ├── llm/
    │   │   ├── LlmRouter.java         # Multi-provider routing: TaskType × RoutingMode; executeGated()/acquirePermit() — per-provider concurrency gate + 429 backpressure for the chat/query path
    │   │   ├── StreamFailover.java    # Chat-answer stream: pick provider -> permit -> stream; before the first token a server failure (refused/connect timeout/5xx/429/503) blocks it and re-opens on the next provider
    │   │   ├── RoutedChatModel.java   # ChatModel that routes on every call (LlmRouter.executeGatedWithUsage) — for framework callers (MultiQueryExpander) that hold one model
    │   │   ├── RoutingMode.java       # COST_FIRST|QUALITY_FIRST|PROGRESSIVE|LOCAL_ONLY
    │   │   ├── CircuitBreaker.java    # In-memory per-provider circuit breaker (Retry-After aware)
    │   │   ├── TrackingEmbeddingModel.java  # EmbeddingModel decorator — records embedding token usage separately (embed)
    │   │   ├── CachingEmbeddingModel.java   # EmbeddingModel decorator — Caffeine query-embedding cache (Phase 7-A) + in-flight single-flight dedup (ConcurrentHashMap<key,CompletableFuture>), composed outside tracking
    │   │   └── LoadBalancingEmbeddingModel.java  # EmbeddingModel decorator — least-in-flight across multiple embedding endpoints (§6.21 E1)
    │   ├── model/                     # Java 21 records
    │   │   ├── MetaKey.java           # Vector store metadata key constants
    │   │   └── ChatRequest/Response/SourceRef/DocumentInfo/SyncResult/ThreadMeta/ChatForm/LlmProviderReport/IndexingProgressEvent.java
    │   ├── security/
    │   │   ├── FileTypeDetector.java  # Magic-byte validation (PDF, DOCX/PPTX, TXT/MD, PNG/JPG/GIF/WebP)
    │   │   └── PromptInjectionGuard.java  # Input validation + API key masking
    │   ├── repository/
    │   │   ├── MemoryRepository.java              # Conversation memory interface (includes getTurns)
    │   │   ├── SqliteMemoryRepository.java        # SQLite WAL-based implementation
    │   │   ├── LlmUsageRepository.java            # LLM token usage SQLite repository
    │   │   ├── CuratedQaRepository.java           # curated_qa — liked answers + approved user submissions (origin=like|manual)
    │   │   ├── CuratedSubmissionRepository.java   # curated_submission — the proposal board (pending/approved/rejected)
    │   │   └── ImageDescriptionRepository.java    # image_descriptions table CRUD (Vision cache)
    │   └── service/
    │       ├── AgentService.java              # Agent pipeline entry point
    │       ├── StreamingAgentService.java     # SSE streaming pipeline orchestrator
    │       ├── GraphListener.java             # Hook interface for node/token/source events
    │       ├── ClassifierService.java         # Question type classification node
    │       ├── DirectAnswerService.java       # Direct response node for meta questions
    │       ├── RetrievalService.java          # Vector search node + LazyVision augmentation
    │       ├── AnswerService.java             # Answer generation + streaming + one combined sufficiency/grounding evaluation call
    │       ├── CriticService.java             # Evidence verification node (no LLM call — consumes the evaluation's grounded flag)
    │       ├── FinalizeService.java           # Conversation memory save node
    │       ├── MemoryService.java             # Multi-turn memory — SQLite persistence
    │       ├── RagService.java                # Document indexing + sync + image cleanup
    │       ├── AdminService.java              # Admin UI data (chunk browse/edit + vector store status) — chroma & sqlite-vec
    │       ├── CuratedQaService.java          # Curated-Q&A axis: like promotion + admin-approved submissions, embed/de-index
    │       ├── CuratedSubmissionService.java  # Proposal board: validation + tags, split-on-approve (1:N), reject, notification counts
    │       ├── CuratedImageStore.java         # Proposal body images: upload (allowlist/size/magic-byte/content-hash name), [이미지: …] marker bookkeeping, approval-time Vision description, reference-counted cleanup + startup orphan sweep
    │       ├── ThreadAdminService.java        # §6.25 — cross-user conversation list/drill-down + delete (retracts the thread's curated rows) + audited answer read
    │       ├── SettingsService.java           # runtime settings-override layer (AppProperties.OverrideSource) + /settings view/validation/audit
    │       ├── IndexingProgressService.java   # SSE emitter registry for async upload/sync progress; retains outcomes for hours so a reconnect after a long disconnect still learns the real result instead of hanging
    │       ├── MarkdownCorrectionService.java # Post-process LLM markdown output
    │       ├── DocumentLoaderService.java     # PDF/DOCX/TXT/MD loader + Markdown section parser; scanned PDF OCR
    │       ├── DocxToMarkdownConverter.java   # DOCX → Markdown with inline image extraction
    │       ├── PptxToMarkdownConverter.java   # PPTX → Markdown ([페이지: N] per-slide marker = section boundary; real title → ## heading; SmartArt/chart/hyperlink text; duplicate/TOC/divider-slide removal)
    │       ├── PdfToMarkdownConverter.java    # Non-scanned PDF → Markdown ([페이지: N] per-page marker = section boundary; no synthetic heading)
    │       ├── ImageExtractorService.java     # Scanned-PDF-only image extraction orchestrator (other formats extract inline in their own converter)
    │       ├── PdfImageExtractor.java         # PDFBox PDImageXObject-based PDF image extractor
    │       ├── PptxImageExtractor.java        # POI XSLFPictureShape-based PPTX image extractor + drawing-tool rasterization + SmartArt/chart/OLE graphic frames
    │       ├── VisionDescriptionService.java  # Image → Korean description via LLM (Vision task)
    │       ├── LazyVisionService.java         # On-demand Vision description + SQLite cache
    │       ├── OcrService.java                # Tesseract OCR for scanned PDFs (kor+eng)
    │       ├── EmfToPngConverter.java         # Batik WMFTranscoder→SVG→PNGTranscoder pipeline
    │       ├── LibreOfficeConverter.java      # LibreOffice headless WMF→PNG (20s timeout)
    │       ├── ThreadMetaService.java         # Conversation thread metadata management
    │       └── VectorStoreRegistry.java       # Per-version ChromaVectorStore management (chroma backend)
    └── resources/
        ├── application.properties
        ├── messages.properties            # UI strings — English (default)
        ├── messages_ko.properties         # UI strings — Korean
        ├── static/
        │   ├── css/
        │   │   ├── app.css                # Custom styles (chat text-size tiers, bubbles, animations, responsive offcanvas/dvh/16px/44px)
        │   │   └── theme.css              # Light/dark CSS variables + Bootstrap dark mode overrides
        │   ├── manifest.webmanifest       # PWA manifest (name, icon, standalone)
        │   ├── sw.js                      # Service worker (NETWORK-FIRST, offline fallback only)
        │   ├── offline.html               # Offline fallback page (self-contained static HTML)
        │   ├── icons/icon.svg             # App icon (SVG, any maskable)
        │   └── js/
        │       └── chat-stream.js         # SSE streaming client (fetch + ReadableStream)
        └── templates/
            ├── layout/base.html           # Shared layout (Thymeleaf Layout Dialect; PWA meta + SW register)
            ├── chat.html                  # Chat page (server-renders previous turns)
            ├── documents.html             # Document management page
            ├── admin.html                 # Vector store admin (chunk browser + submissions + curated Q&A
            │                              #   + cross-user conversation list + retrieval diagnostics)
            ├── settings.html              # Display (chat text size, per browser) + effective LLM/RAG config — view + hot edit
            ├── curated-submissions.html   # Knowledge-proposal board (post form + "my proposals" status list)
            ├── llm-usage.html             # LLM usage statistics page
            ├── auth/                      # login.html, signup.html, setup.html
            └── fragments/
                ├── admin-chunks.html      # Chunk table (collection/document filter + pagination)
                ├── admin-curated.html     # Admin curated-Q&A panel (lazy-loaded on expand)
                ├── settings-item.html     # One settings row (view or edit input) — HTMX partial target
                ├── settings-providers.html # LLM providers table (enable/disable toggles)
                ├── admin-submissions.html # Admin proposal-review panel (lazy-loaded, status-filtered)
                ├── admin-retrieval-metrics.html # Retrieval diagnostics panel (lazy, user/conversation filters)
                ├── admin-threads.html     # Cross-user conversation list + turn drill-down (§6.25)
                ├── admin-source-table.html # Per-source diagnostics table — shared by the two panels above
                ├── llm-usage-cards.html   # Provider cards (HTMX 30s auto-refresh)
                ├── thread-list.html       # HTMX thread list fragment
                ├── thread-item.html       # HTMX thread item fragment
                ├── doc-table-body.html    # HTMX document table tbody fragment
                ├── message-user.html      # User message bubble fragment
                ├── message-assistant.html # HTMX assistant bubble (includes source hover preview)
                └── message-error.html     # HTMX error bubble fragment
```

## Agent Pipeline

```
User question
  └─▶ [Classifier]  → Classify question type (concept / usage / error / version / meta)
        ├─ meta  ──▶ [DirectAnswer] → [Finalize] → Response
        ├─ tool plan (AGENT_ENABLED, N mode) ──▶ [Tool]   (catalog / related docs / impact analysis start; any failure → [Retrieval])
        └─ other ──▶ [Retrieval]   (LLM generates optimal query → vector search)
                       └─▶ [Answer]   (Structured answer + sufficient self-evaluation)
                              ├─ Insufficient evidence ──▶ [Retrieval] (re-search, up to 2 retries)
                              └─ Sufficient           ──▶ [Finalize] (response mode S — verification skipped)
                                                     └─▶ [Critic]   (N: grounded · C: apiGrounded)
                                                             ├─ Ungrounded ──▶ [Answer]  (rewrite against the same evidence — no re-search)
                                                             └─ Grounded   ──▶ [Finalize] → Response
```

## Features

- **Authentication** — Spring Security form login with BCrypt(12) password hashing; account lockout after 5 failed attempts (15-min lock); `/login`, `/signup`, `/setup`; toggle off with `app.auth.enabled=false` for local no-login deployments; `app.auth.management-only=true` keeps chat/browsing guest-open while requiring login for document management and `/admin` — see [OPERATOR_MANUAL.md §9.4.2](docs/OPERATOR_MANUAL.md#942-관리-전용-인증-management-only)
- **Document management is admin-only in both authenticated modes** — upload, delete, sync, retag and export sit behind one shared `hasRole("ADMIN")` list (`SecurityConfig.gateDocumentManagement`), covering the REST endpoints as well as the UI ones: with `/signup` open, "any logged-in user" would have meant signing up was enough to replace the corpus, and an unauthenticated `curl -X DELETE /api/v1/documents/{id}` used to walk past the UI gate entirely. Reads (`GET /api/v1/documents`, chat, tags, images) stay open to whoever the mode already lets in. Scripted automation authenticates once at `/login` and reuses the session cookie — `/api/v1/**` stays CSRF-exempt, so no token is needed
- **No cross-origin access to the API** — `/api/**` registers no CORS mapping. In the two no-auth modes that prefix is `permitAll` and CSRF-exempt, so a wildcard origin would have let any page a visitor opened read the corpus through their browser. Every consumer in this app is same-origin, and scripts are not browsers, so nothing needs it
- **Web UI** — Thymeleaf + HTMX chat, document management, and LLM usage interface with a KO/EN language switch (under "Display" at the top of `/settings`)
- **SSE real-time streaming** — per-node stage badges (classifier → retrieval → answer → critic), token-level streaming via `chat-stream.js` (fetch + ReadableStream), rendered as markdown while it streams. In response mode S the critic stage is skipped; the verification badge that lands with the final event is green `검증됨` for N, blue `생성` for C (they passed different questions), plus an amber `문서 밖 이름` warning when the evaluator flagged invented identifiers. The same badges are stored per turn and restored on reload
- **Dark mode** — CSS variable–based light/dark toggle, auto-detects `prefers-color-scheme` with `localStorage` user override
- **Chat text size** — pick Smallest / Small / Normal / Large (12 / 14 / 16 / 18px) under "Display" at the top of `/settings`. Stored only in this browser's `localStorage` (not a server setting, so anyone can change it), applied before first paint and picked up by other open tabs without a reload. Headings, code, tables and metadata inside a bubble follow at the same ratios (em), and small text never drops below 8.5px. The input box stays at 16px to avoid iOS auto-zoom
- **Mobile & PWA** — responsive offcanvas thread drawer, `100dvh` bottom-pinned input, `table-responsive` overflow handling, iOS 16px no-zoom inputs; installable PWA (`manifest.webmanifest`, service worker with offline fallback that never caches authenticated/RAG/SSE responses, iOS "Add to Home Screen" hint); icon buttons carry i18n `aria-label`, 44px touch targets, `:focus-visible` outlines
- **Question classification + routing** — meta (greetings/small talk) answered directly without RAG; all others go through the full pipeline
- **Multi-LLM routing** — `LlmRouter` selects providers by `TaskType × RoutingMode`; COST_FIRST / QUALITY_FIRST / PROGRESSIVE / LOCAL_ONLY
- **Circuit Breaker** — automatic provider blocking on HTTP 429/errors (Retry-After aware), priority-based failover, status visible in LLM usage dashboard
- **Per-provider concurrency gate + backpressure** — the chat/query path never sends more concurrent requests to a provider than it can serve (sized to the LLM server's `--parallel`); a request that waits past `LLM_PERMIT_WAIT_TIMEOUT_SECONDS` (default 60s) fails fast with HTTP 429 + `Retry-After` instead of hanging until the 600s read timeout. Indexing/background LLM calls are unaffected (they keep their own semaphore)
- **In-flight single-flight (embeddings)** — concurrent requests for the exact same (post-normalization) text — e.g. several users asking the same question at nearly the same moment — collapse into one delegate call; the rest share that result instead of each recomputing it (`CachingEmbeddingModel`)
- **Overload-aware circuit breaking** — a 429/402/503 with no fallback provider available (e.g. a lone LOCAL deployment) triggers a short 30s block instead of the full multi-minute default, so a transient capacity blip doesn't take chat down for everyone; falls back to normal blocking + auto-failover whenever another provider can pick up the slack
- **Same-priority load balancing** — registering multiple providers at the same role + priority (e.g. two LOCAL servers) automatically distributes requests to whichever has more free concurrency-gate capacity (least-in-flight), for horizontal throughput scaling — no code changes, just deployment config
- **Task-tier model routing (small-LLM offload)** — reasoning-free chores (keyword+context extraction, conversation summary, thread title, MultiQuery query expansion, §10.12 follow-up condense) route to `TaskType.MICRO_TEXT`; register a dedicated small (~500MB) local model at `type=MICRO_TEXT` and those chores offload to it while the main model stays dedicated to answers and the quality-sensitive classify / meta-direct-answer. Falls back to the main model when no small model is registered (zero regression) — see [LLM_ROUTING.md §9](docs/LLM_ROUTING.md)
- **Per-call-site thinking (reasoning) levels (§6.29)** — each of the 21 LLM call sites has its own level (`off`/`low`/`medium`/`high`, `app.llm.thinking.<site>`), hot-editable by admins in a `/settings` card that previews, before you save, the output reservation, the input budget, how many documents still fit and the worst-case time at every level. What a level becomes depends on the server (llama.cpp gets `chat_template_kwargs.enable_thinking`; `low`/`medium`/`high` collapse to "on" there). A measurement — the same inputs with thinking off vs on, see [THINKING_EVALUATION.md](docs/THINKING_EVALUATION.md) — found that thinking pays off only for response verification (unsupported answers caught 6% → 44%) and the creative (C) mode's code, while every other measured site gave the same quality 10–40× slower. The shipped defaults nevertheless choose speed: **all 22 sites ship `off`**. Raise `app.llm.thinking.eval` / `eval-creative` / `answer-rag-c` to `low` to take the measured gain back (verification then adds ~45 s per answer). A request's `enable_thinking` overrides the server's own default, so `off` also silences a server that thinks by default, and a site raised to `low` still thinks on a server started with thinking off. Admin-only; see [OPERATOR_MANUAL.md](docs/OPERATOR_MANUAL.md) ("recommended profile")
- **Embedding load balancing + parallel sub-batch embedding** — multiple embedding endpoints (`EMBED_BASE_URLS` `A,B,C`, same model/dimension) are balanced least-in-flight; indexing can embed a document's sub-batches in parallel (`EMBED_MAX_CONCURRENT_BATCHES`) to fill them. Both opt-in (default single-endpoint, serial) — see [OPERATOR_MANUAL §3.2](docs/OPERATOR_MANUAL.md)
- **Settings page (`/settings`)** — view the effective LLM/RAG configuration (providers, routing, embedding, search tuning) in one place; several families of values are **hot-editable without a restart** (persisted in `settings_override`, revert to the property default on delete): search tuning (similarity threshold, RRF weight/k, candidate multipliers, multi-query min length/enabled, retry escalation, topK, hybrid search — apply on the next search), indexing/chunking (chunk size/overlap/min, **chunking strategy**, concurrent file/LLM-call limits — apply on the next indexing or ↺ re-index), all four LLM temperatures — general/RAG, Direct-answer, indexing/background, and the C-mode creative temperature (each applies on the next call of its own kind) — and a UI toggle for the chat source-preview popovers (`ui.source-preview-enabled`, applies on the next page render). The blocking-call output cap (`max-tokens`) and the context-overflow shrink step are hot-editable too, and a **컨텍스트 다시 탐지** button at the right end of the LLM-routing card header re-probes each local provider's context window (§6.26). Items show a short name only; hovering the name (dotted underline · ⓘ) shows what the value does in a tooltip, with the allowed range on a second line for numeric items. Editing is admin-only and audited; restart-required values (rerank-enabled, embedding config, vector-store backend, default routing mode, storage cap) are shown read-only
- **Vector search** — LLM generates an optimized search query (`MultiQueryExpander`, 3 parallel queries; skipped for short keyword-ish questions), then performs vector similarity search via the selected backend (ChromaDB or sqlite-vec); the original-question search runs in parallel with query expansion instead of waiting behind it. Batched Chroma search requests only the metadata/document/distance fields it actually reads, not the (unused) embedding vectors, keeping large-candidate-pool responses lean
- **Contextual Retrieval** — each chunk's embedding and lexical (`chunk_fts`) index include a prepended context header (`{filename} > {section heading}`, plus an optional LLM-generated 1-2 sentence summary from the same call that extracts keywords) so chunks that read ambiguously alone (tables, code fragments, pronoun-heavy text) are recalled more reliably; the header never appears in stored/displayed text, the source preview, or the answer prompt — only in the embedding/lexical-search input
- **Embedding input normalization** — decorative markdown (separator lines, bold/italic/underline markers) is stripped from the embedding, `chunk_fts`, and answer-prompt inputs (not from stored/displayed text), reducing noise in the search index and prompt token usage
- **Context-window awareness** — each provider's window is either declared (`app.llm.providers[N].context-size`) or probed at startup (llama.cpp `/props`, LM Studio `/api/v0/models`); the "model maximum" fields those servers also expose are deliberately ignored, since a server started with `-c 8192` still reports 131072 for them and a budget built on that number causes the very overflow it was meant to prevent. When the window is known, prompts are fitted to it before the call — lowest-ranked documents first, then the oldest conversation turns, never the top-ranked document — and the answer says what was dropped, both as a one-line note and as a `미사용` badge on the sources that never reached the model (the source list still shows everything retrieval found). When it is unknown, nothing is trimmed: guessing a number and discarding evidence on it is worse than the overflow. A context overflow no longer trips the circuit breaker either — the error is deterministic, so blocking the only local provider just takes down the smaller requests that would have fit
- **Response modes (S / N / C)** — a per-message chat toggle picks the *character* of the answer, orthogonal to routing mode. **S** (brief) is one `## 요약` section under 1,000 characters — 1,500 on the Direct (no-retrieval) path, which has no document excerpts to lean on and has to spell the answer out itself — and skips verification entirely; **N** (standard, default) is the document-faithful five-section answer; **C** (creative) uses the retrieved documents as *material* to build new code/config, in a four-section format that separates what came from the documents from what the model filled in — and, being the only mode that writes anything the documents don't contain, it is the only one an operator can close off entirely (`CREATIVE_MODE_ENABLED`, hot-editable in `/settings`; the button disappears and the server downgrades any request that still asks for it). **Each mode owns a whole system prompt** rather than sharing one and overriding it from the user message — that override approach failed for S, where the shared prompt's list of five section headers beat the one-line instruction and the server truncated afterwards, leaving the screen and the stored answer disagreeing. **Only S names a character number**: a cap on short output sits before where the model stops on its own and binds, while a target on long output sits after it and does nothing (the removed `M`/`L` pair asked for ~5,000 and ~10,000 characters and produced 3,047 and 3,187 — that measurement is why `L` is gone). N and C say what to cover instead. `ResponseMode.maxTokens()` still derives a per-call budget (S 15%/2,000 floor, N and C 70%/5,000, never above `LLM_MAX_TOKENS`), but it is a runaway guard on **blocking** calls only — streaming answers have no token cap by design. `/settings` shows each mode's effective budget and which term won. **C is exclusive with Direct mode** (retrieval is its premise) — enforced on the client *and* independently on the server, and it is excluded from both the curated-knowledge axis and answer reuse (see below)

- **Long questions (up to 10,000 characters)** — `CHAT_MAX_QUESTION_CHARS` (default 10,000), capped by what the serving model's context window can hold. Search over 500 characters uses a head+tail excerpt plus key terms (no LLM); over 2,000 an LLM writes the vector search phrase and BM25 keywords in one call. The answer always sees the full question
- **Question suggestion/reuse** — while typing in chat, suggestions appear after 2+ characters. Only previously asked questions with length **<= 100 chars** are eligible for the suggestion list, and selecting one performs a final chunk-hash validation before reuse; if validation fails, the same question is automatically sent as a normal RAG query. After each reusable answer, one background LLM call rewrites the question so it reads on its own and says what that answer covers ("그거 어떻게 설정해?" → "MCI 연동 타임아웃은 어떻게 설정하나요?"); suggestions match and show that sentence, a reused turn takes it as its question, and the chat shows it under the original as `(…)`. The user's own words are never overwritten, and the sentence never enters the search path. Toggle `llm.clarified-question-enabled` in `/settings` (on by default). Turns from before this feature are clarified in bulk from the `/admin` card "과거 질문 다듬기" - newest first, one LLM call per turn, pausing while chat answers are being generated, stoppable and resumable
- **Tool use from chat (off by default, `AGENT_ENABLED`)** — the model can answer catalog questions ("how many documents?", "which tags?"), find related documents, or start an **impact analysis** ("which documents are affected if ABC API is removed?"): every passage that mentions the subject is found exhaustively, each is judged by the LLM, and a judgement only counts as *impacted* when its quoted evidence is verified in the passage text. The report is at `/ui/impact-jobs/{id}` (requester and admins only). Anything that fails falls back to the normal search.
- **Document maintenance (admin)** — "replace A with B" creates **proposals, not edits**: literal replacement of body, context and keywords with safety checks (image/page markers, code fences), optional case-variant replacement and an optional AI pass for related changes (drivers, ports, SQL syntax) whose output is rejected by guards when it deletes or rewrites too much. Admins can ask from chat — the chat **asks first** and starts only when the very next message is an exact "yes" — or at `/admin/change-jobs`. Nothing is written until an admin **approves per document**; apply then backs up the DB first, embeds before it writes (a failed embedding leaves the chunk untouched), skips chunks edited in the meantime (`stale`) and writes the converted Markdown back only when counts agree. A per-document lock keeps apply and `↺ re-index` from overlapping.
- **Follow-up questions** — a few seconds after an answer, questions worth asking next (2–5, default 3 — `llm.follow-up-questions-count`) appear as chips under the latest answer (same background call as the clarified question; the model's thinking is turned off for it). Clicking one puts it into the input box - appended on a new line if something is already typed - and does not send it. Each conversation keeps only its latest answer's suggestions in the DB (`thread_follow_up`), so they come back when the conversation is reopened; the chips go away with the next question. Not produced after a zero-result answer or a greeting. Toggle `llm.follow-up-questions-enabled` in `/settings` (on by default)
- **Curated Q&A (§10.10 · §10.11)** — a shared knowledge axis, embedded separately (reserved vector-store version namespace, survives document re-indexing) and fused into future searches as a weighted RRF axis (`SEARCH_CURATED_QA_ENABLED`/`SEARCH_CURATED_QA_WEIGHT`, hot-editable via `/settings`); entries are injected as grounding evidence, not returned verbatim, so the LLM still reconciles against current documents. **Everything reaches it through one door: an admin approving a knowledge proposal.** Liking a chat answer offers to open that proposal prefilled from the answer — it publishes nothing by itself. (It used to: a like wrote the entry directly and embedded it three seconds later, so an answer grounded in no document at all could become everyone's search knowledge on one click.) Authors edit and withdraw their own proposals from `/curated/submissions`; admins review, edit and force-remove every entry from `/admin`. **Liking an S answer does nothing** — S is deliberately abridged (a 요약 section whose prompt drops background and reasoning), so it is the wrong source to keep. 👎 is unaffected. A promoted answer inherits the search-scope tags its question was asked under (persisted per turn), so it survives a tag-scoped search; one whose scope is unknown is treated as belonging to every scope rather than none — without that, ticking any tag chip used to drop every curated entry from the results
- **User-submitted knowledge (지식 제안 게시판)** — users post a proposal (title + body) at `/curated/submissions`; an admin reviews it from a dedicated `/admin` card and either runs the embedding or rejects it with a mandatory reason. Approved proposals land in the same curated-Q&A axis as liked answers (so `SEARCH_CURATED_QA_*` applies unchanged); the submission board itself is a separate table, keeping `curated_qa.status='active'` meaning exactly "contributing to search". **Admin approval is the only gate between user-authored text and the `[검색된 문서]` block of an answer prompt** — the review panel always shows the body in full, and there is deliberately no bulk/auto-approve path. Notifications are 60s header-badge polls in both directions: pending count for the admin (first poll fires right after login), review outcome for the author (cleared by opening "내 제안"). **There is no body length limit**: approval runs the body through `ChunkSplitter` and creates N curated rows, the same way a document is indexed (so `CHUNK_SPLIT_GRANULAR` and the table/code-block boundary protection apply) — which removes the "too long to embed" failure mode structurally instead of rejecting input. The submission is then 등록 완료 while any of its chunks lives and 회수됨 once none do; removing one chunk takes down the whole submission, so a partially-registered proposal never appears. Body is authored and previewed as Markdown (rendered through DOMPurify on both the form and the admin review panel), and optional tags scope the entry to matching tag selections — an untagged one stays visible in every scope. See [ADMIN_MANUAL.md §6.1](docs/ADMIN_MANUAL.md#61-지식-제안-게시판-사용자-제안--관리자-임베딩)
- **Images in proposals, positioned by an inline marker** — the form's **이미지 추가** button uploads the file immediately and splices a `[이미지: images/submissions/{sha16}.png]` marker in at the caret. **The marker's position is the image's position**, so everything after that is ordinary text editing and an image travels with the paragraph it illustrates when approval splits the body into chunks. Reusing the marker the document pipeline already emits is what makes the rest work unchanged: `/api/v1/images/**` already serves the path, and `RetrievalService` already turns `image_paths` metadata into answer thumbnails, so a curated chunk gets the same thumbnails a document chunk does. At approval — **before** splitting, so a marker can never be cut away from its description — each image is described via `LazyVisionService` and a `[이미지 설명: ...]` line is injected into the body, which is what makes the picture's *content* searchable (it also lands in the shared description cache, so query-time Lazy Vision never re-analyzes it). The approve request waits on those Vision calls synchronously and the admin button locks with a spinner meanwhile. Since the board is guest-open in every auth mode, this is the one place an unauthenticated caller writes a binary to disk: extension allowlist → 5MB → magic bytes → content-hash filename (the client picks no part of the path), max 10 per body. Cleanup is reference-counted rather than ownership-based — filenames are content hashes, so two proposals can share one file — on reject/withdraw plus a startup sweep for drafts that were never posted
- **ReAct re-retrieval** — automatic retry up to 2 times when verification fails, and the two failures are treated differently: *insufficient* (didn't answer the question) re-searches, while *ungrounded* (went outside the documents) rewrites the answer against the evidence already in hand. A retry carries the evaluator's one-sentence rejection reason into the next prompt — without it the retry is a deterministic re-run of the same input at temperature 0. A re-search widens the candidate pool and the final cut, **and evicts** chunks the evaluator reported not using from the bottom of the ranking, so new evidence gets a slot instead of competing with dead weight
- **Critic verification** — one evaluation call judges sufficiency and groundedness together (the CRITIC node consumes that flag rather than making a second round-trip), against **the same documents the answer was written from** — the evidence window used to be the top 5 while the answer used all `SEARCH_TOP_K`, so an answer correctly citing a value found only in document #6-8 was judged as unfounded. Both prompts also see the same normalized form of each value. In response mode S the CRITIC stage is skipped and retries are driven only by the ANSWER sufficiency check. Mode C **replaces** the evaluator rather than skipping it: "is this grounded in the documents" is false by definition for a creative answer and would burn the whole retry budget, so it instead asks whether the identifiers the answer presented as document-sourced actually exist, and reports any invented ones as a warning that does not trigger a retry. **An unreadable verdict is "no verdict", not a pass** — if the evaluation call comes back empty or its JSON fails to parse, the turn is recorded with no verdict at all: no badge (neither `검증됨`/`생성` nor `미검증`) and no retry. The old fallback wrote `grounded=true` instead, which put a green *verified* badge on answers nothing had ever verified
- **Environment-dependent values are not a grounding failure** — paths, hosts, IPs, ports, URLs, environment-variable values and account names legitimately differ between the machine a document was written on and the reader's. The evaluator is forbidden from failing `grounded` on those alone and instead returns a one-line `envNote`, surfaced under the answer as "ℹ️ 환경에 따라 달라질 수 있는 값: …" — kept even on a **passing** turn, since it is advice for the reader ("substitute your own path"), not a verdict. A mismatch in the procedure or behavior itself is not an environment difference and still fails verification
- **PROGRESSIVE mode** — starts with COST_FIRST; when the verification call returns `sufficient=false` **and** the retry budget is already spent, re-runs Answer on a PREMIUM provider and marks the response with an upgrade badge. There is no quality score and no threshold property — `app.llm.progressive-threshold` was removed (2026-09-01) because nothing ever read it
- **Per-visitor chat in no-auth mode** — `app.auth.guest-identity` (`shared`/`ip`/`cookie`/`hybrid`) gives each visitor their own sidebar threads and history instead of one shared guest, with no storage change: every table is already `user_id`-keyed, so only the id the auth filter injects had to become per-visitor. `hybrid` (recommended) uses a long-lived `rag_visitor` cookie when present and otherwise derives the id from the client IP and stores it as that cookie — surviving both a DHCP lease change and a cookie wipe. Ids are `guest-<hex>` HMACs over a persisted server key, so raw IPs never land in the DB and guest rows stay identifiable for a later hand-off to real accounts. Uploaded documents stay shared. Defaults to `shared` (zero regression)
- **Trusted client IP resolution** — `app.trust-forwarded-for` (default `false`) gates whether `X-Forwarded-For` is believed, for rate limiting, guest identity **and the audit log**. Off, a forged header can't refill an attacker's rate-limit bucket, impersonate another visitor, or write a false IP into the record of who did what; on (required behind Caddy/nginx), real client IPs are recovered instead of every visitor collapsing into the proxy address
- **Bounded log inputs** — a client-supplied `X-Trace-Id` is accepted only when it looks like an id (alphanumerics plus `_-`, 64 chars max) and replaced otherwise; it is printed on every log line, so an unchecked newline forged whole entries and a long value repeated on each one. The id follows the request into every thread it spawns (`MdcPropagation` — SSE worker, pre-run futures, retrieval axes, Vision calls, indexing workers and their nested executors) and into the async re-dispatch after an SSE error, so one `grep <traceId>` finds a whole turn or indexing job
- **Non-root container** — the image runs as UID 10001. Upgrading an existing Linux deployment needs a one-time `chown -R 10001:10001 ./data`; the entrypoint checks writability first and prints exactly that command rather than failing as a SQLite error
- **Rate limiting** — Bucket4j + Caffeine per-user token-bucket; 429 `RAG-RATE-001` + `Retry-After` header; configurable via `app.rate-limit.*`
- **Audit logging** — structured events written to rolling file via Logback; configurable via `app.audit.*`
- **Chunk image editing** — in the `/admin` chunk editor an **Images** panel adds, replaces and removes pictures (and regenerates their caption) by editing the `[이미지: …]` markers in the chunk text; nothing is saved until the normal **Save**
- **Image processing pipeline** — PDF/PPTX/DOCX image extraction → stored under `data/images/{imageId}/` (a content-hash key derived from the document's SHA-256, distinct from the document's own `docId`, so long filenames aren't repeated per image); PPTX pictures with annotation shapes (highlight circle, arrow, callout) drawn on them are composited into one image (`app.pptx-image.merge-annotated-pictures`), as are tables with an overlapping annotation shape (table also kept as a markdown table) and real Ctrl+G groups / SmartArt; loose overlapping shapes are only merged into one diagram image when `app.pptx-image.rasterize-shapes=true` (default off). DOCX pictures likewise merge with legacy-VML annotation shapes (rect/oval/line) found in the same paragraph (`app.docx-image.merge-annotated-shapes` — a proximity approximation, since POI exposes no shape coordinates for DOCX); Lazy Vision description on first retrieval (cached in SQLite); image thumbnails shown in answer bubble
- **Chat image persistence + per-image exclusion** — answer-related images are persisted per turn and restored when reopening `/chat/{threadId}`, so they no longer disappear after refresh. Clicking a thumbnail opens a zoom modal; choosing **Exclude from conversation** hides only that specific image from that specific turn, without deleting the source file or document index
- **Chat-time image analysis progress + skip** — when a search result includes an image whose description isn't already embedded in the chunk text, Lazy Vision analyzes it before the answer is generated; the header badge shows "이미지 분석 중 (2/5)" and counts up as each analysis completes, with a **건너뛰기** (skip) link that stops the *wait* only — the analysis keeps running in the background and lands in the SQLite cache for the next turn that needs it, so nothing is wasted. A chunk indexed with "이미지 설명 추가" (its `[이미지 설명: ...]` already embedded) is never re-analyzed at query time
- **Image captions** — one concise caption prompt for every image: `format: one or two sentences` (table, diagram, flowchart, IDE screen, source code, log, photo …) with only what is actually readable in the picture — no generic "this image shows …" filler. The answer/verification prompt shows `[이미지]` instead of the file path (embeddings are unchanged)
- **Scanned PDF OCR** — Tesseract OCR (kor+eng) for pages with insufficient text; activated via `app.image-description.ocr-enabled=true`
- **EMF/WMF conversion** — DOCX Windows Metafile images converted to PNG via Batik (EMF) or LibreOffice headless (WMF)
- **Multi-turn conversation** — thread-based history persistence (SQLite WAL, survives restarts)
- **Message bubble restore** — re-entering `/chat/{threadId}` server-renders all previous turn bubbles
- **Source hover preview** — `SourceRef` record with Bootstrap Popover shows a 600-char chunk text preview on hover. This is rendered consistently for new streaming answers, reused answers (`db-reuse`), and restored history when reopening `/chat/{threadId}`; on non-mobile screens the popover is roughly 2x wider with a slightly smaller font so the excerpt reads with less wrapping. Its font size follows the chat text size setting
- **Editor live preview** — on wide desktop screens, the `/admin` chunk-edit **and curated-Q&A-edit** offcanvases split into a live Markdown preview (rendering images and tables) alongside the text editor, updating as you type; narrow screens keep the existing single-column editor. Both use the same width threshold and the same renderer, so a curated answer's tables, code blocks and image markers are checked the same way a chunk's are — which matters because that markdown goes straight into an answer prompt as grounding evidence
- **Smart heading-number default** — the upload "generate heading numbers" checkbox auto-unchecks whenever a PPTX is selected (the option is never applied to PPTX server-side; PDF is unaffected and stays checked) and warns when PPTX is mixed with other formats in one upload, since the option applies per-batch, not per-file
- **Document export (MD/TXT/DOCX)** — the document list's per-row **Export** button (admin-only) rebuilds a document from its currently indexed chunks (not the saved converted MD), so `/admin` chunk edits are reflected; `ChunkReassembler` undoes the retrieval-oriented duplication `ChunkSplitter` introduces (reinjected subheadings, parent-chapter breadcrumbs, split code-fence markers, repeated table headers, sliding-window overlap) before rendering, so the result reads like the original document rather than concatenated search chunks — validated against a real 335-chunk document at 0.001% character-count deviation from the source. MD downloads bundle images as a ZIP when present (an image file that no longer exists degrades to a `(이미지 없음: …)` note rather than a broken link). DOCX embeds images via POI wherever they sit — a marker after a bullet or mid-sentence gets its own centered picture paragraph, one inside a table cell is embedded in place at column width — and renders fenced code blocks as a bordered 1×1 table, left-aligned and monospaced, with `//`, `#` and `/* … */` comments colored (string literals are tracked, so `"http://…"` stays uncolored). Each document's actual `CHUNK_OVERLAP` at index time is recorded in `doc_registry` (backfilled at startup for older rows) so later retuning the setting can't corrupt an older document's export. PPTX export isn't supported yet
- **Code syntax highlighting** — highlight.js applied after DOMPurify sanitize, synced with dark mode
- **LLM usage dashboard** — per-provider daily/weekly/monthly token stats, Chart.js daily history chart, circuit breaker countdown; embedding usage tracked separately (`embed`, with an approximation fallback when the server omits usage); inactive providers with no history auto-hide, and orphaned records (removed from config) surface as admin-deletable cards
- **Document versioning** — per-version isolation (chroma: separate collection; sqlite-vec: `version` partition key)
- **Incremental indexing** — SHA-256 change detection, `doc_registry` SQLite table persistence (shared storage — `DocRegistry.SHARED`, no per-user isolation). On sqlite-vec, embeddings are inserted per token sub-batch as soon as each one is embedded rather than buffered for the whole document, so peak memory during a large-document index scales with sub-batch size, not document size
- **Batched keyword extraction** — chunks are bundled N-at-a-time (default 2, `INDEXING_KEYWORD_BATCH_SIZE`) into one LLM call during indexing instead of one call per chunk, cutting round-trips roughly N-fold; falls back to per-chunk TF extraction if a batch call or its parsing fails
- **Multiple document formats** — PDF, PPTX, DOCX, TXT, MD
- **PPTX/PDF → Markdown conversion cleanup** — non-scanned PDF and PPTX convert to Markdown where a `[페이지: N]` marker (not a synthetic heading) is the per-page/slide section boundary; PPTX additionally drops image-less duplicate slides, agenda/table-of-contents slides (bullets that mostly match other slides' titles), title-only section-divider slides — numbered/keyword/short-noun-phrase titles like "PART 2"/"목차"/"결제 시스템", while sentence-like key-message titles are kept —, title-only "preview" slides whose title is repeated by the next slide, and a closing "끝"/"Thank you" slide (`app.pptx-remove-duplicate-slides`, `app.pptx-drop-divider-slides`, `app.pptx-drop-redundant-title-slides`, `app.pptx-drop-ending-slide`, all default on) — so content-free slides stay out of the search index
- **Java 21 Virtual Threads** — lightweight threads for all LLM I/O and parallel indexing

## Endpoints

### Web UI

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/` | Chat home (creates a new thread) |
| `GET` | `/chat/{threadId}` | Resume an existing thread (restores previous message bubbles) |
| `GET` | `/documents` | Document management page |
| `GET/POST` | `/curated/submissions` | Knowledge-proposal board — post a chunk, track its review outcome |
| `GET` | `/ui/impact-jobs/{id}` | Impact-analysis report (requester and admins; polls while running) |
| `GET/POST` | `/admin/change-jobs` | Maintenance requests and proposal review — per-document approve / reject (admin only) |
| `POST` | `/curated/submissions/images` | Upload a proposal body image → returns the `[이미지: …]` marker to splice in at the caret |
| `GET` | `/llm-usage` | LLM usage statistics page |
| `GET` | `/admin` | Vector store admin — chunk browser, curated Q&A, submission review (admin-only) |
| `GET` | `/settings` | Display (chat text size — anyone, stored per browser) + effective LLM/RAG configuration; hot-editable values are admin-only to change |
| `GET` | `/ui/documents/{docId}/export` | Rebuild + download a document from its indexed chunks (MD/TXT/DOCX; admin-only) |
| `PATCH` | `/ui/threads/{threadId}/turns/{turnId}/images/exclude` | Exclude one thumbnail image from the current conversation record only |
| `PATCH` | `/ui/threads/{threadId}/turns/{turnId}/sources/exclude` | Hide one source chunk from that turn's source list (display only — reuse validation still checks it) |
| `POST` | `/ui/chunk-reports` | Report a chunk as wrong/outdated from the source-text popup (§10.14, guest-open; admins get a "청크 수정" shortcut into `/admin` instead) |
| `GET/POST` | `/login` | Login page (auth mode, or no-auth management-only submode) |
| `GET/POST` | `/signup` | Sign-up page (auth mode only) |
| `GET/POST` | `/setup` | First-run admin setup — open in **every** auth mode, since this is the only path that creates a `ROLE_ADMIN` account (`/signup` only ever makes `ROLE_USER`) and the admin-gated surface is unreachable without one. Closes itself: redirects once an admin exists |

### REST API

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/api/v1/health` | Health check |
| `POST` | `/api/v1/chat` | Ask a question → get an answer |
| `POST` | `/api/v1/documents` | Upload and index a document |
| `POST` | `/api/v1/documents/sync` | Incremental folder sync |
| `GET` | `/api/v1/documents` | List indexed documents |
| `DELETE` | `/api/v1/documents/{docId}` | Delete a document |
| `GET` | `/api/v1/images/{docId}/{filename}` | Serve an extracted image file |
| `GET` | `/api/v1/tags` | Distinct tags in use (`?version`, `?excludeCommon`, `?includeCurated`) |
| `GET` | `/api/v1/versions` | Indexed document versions (feeds the chat version selector) |
| `GET` | `/api/v1/chunks/{chunkId}` | Full untruncated chunk text for the source "원문 보기" popup (404 once the chunk is gone) |
| `GET` | `/api/v1/questions/suggest` | Previously asked questions matching the in-progress input (`?q`, `?limit`, `?threadId` — items carry an `origin`: `thread`/`mine`/`others`/`elsewhere`, and `askedAt` — the turn's UTC instant, ISO-8601; the chat shows it as a local `YY-MM-DD` at the row's right end). Questions longer than 100 characters are excluded as candidates; a turn's clarified question, when it has one, is what is matched (alongside the original) and shown |
| `POST` | `/api/v1/questions/reuse` | Reuse a suggested question's stored answer; revalidates source chunks, else signals fallback |
| `GET` | `/ui/threads/{threadId}/turns/{turnId}/extras` | Waits (`?waitMs`, up to 25 s) for a turn's post-answer extras - the clarified question when it differs, and follow-up questions; 204 when there are none or the turn is not yours |
| `GET` | `/api/v1/llm/usage` | Per-provider token usage + Circuit Breaker status |
| `GET` | `/api/v1/llm/usage/history` | Daily token history (`?days=7\|30\|90`) |
| `GET` | `/api/v1/llm/concurrency` | Live LOCAL-tier concurrency for the header indicator (`{"available","inUse","capacity","blockedSeconds"}`) |
| `GET` | `/api/v1/llm/ping` | Is the local LLM alive? Three answers per LOCAL tier-1 provider — reachable (`/models`), model loaded (LM Studio `state` / llama.cpp `/health`), and with `?deep=true` an actual 1-token completion. 200 when every check passed, 503 otherwise (`curl -f` friendly) |
