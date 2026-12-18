package com.example.ragagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code scripts/release.sh} 를 실제 bash 로 돌려 릴리즈 흐름 전체(사전 점검 · 빌드 · 검증 · 커밋/태그/다음 SNAPSHOT · 푸시 · 게시)를 확인한다.
 * Windows 에서는 Git Bash 가 있어야 하고 없으면 스킵한다. 공통 바탕은 {@link ReleaseHarness}.
 */
// 오래 걸리는 테스트 — 평소 mvn test 에서 빠지고 릴리즈(-Pall-tests)에서 돈다. 따로 돌리려면 mvn test -Plong-running-tests (pom.xml 의 surefire 설명)
@Tag("long-running")
@DisplayName("릴리즈 스크립트(bash)")
class ReleaseBashScriptTest extends ReleaseHarness {

    @Override
    void assumeRunnable() {
        assumeBash();
    }

    // ── --build-only ────────────────────────────────────────────────────────

    @Test
    @DisplayName("--build-only: 빌드·검증하고 산출물(jar + sha256sum 형식 체크섬)을 만들되 pom 은 되돌리고 git 은 건드리지 않는다")
    void buildOnlyBuildsAndVerifiesButTouchesNothing() throws Exception {
        Result r = run(args(opt(Opt.BUILD_ONLY)));

        assertThat(r.exit()).as(r.out()).isZero();
        Path jar = repo.resolve("target/release/rag-agent-0.5.6.jar");
        assertThat(jar).exists();
        assertThat(Files.readString(repo.resolve("target/release/rag-agent-0.5.6.jar.sha256")))
                .isEqualTo(sha256(jar) + "  rag-agent-0.5.6.jar\n");
        assertThat(jarEntry(jar, "META-INF/build-info.properties")).contains("build.version=0.5.6");   // SNAPSHOT 이 아니라 릴리즈 버전으로 빌드했다
        try (var files = Files.list(repo.resolve("target/release"))) {      // 런처 jar 는 이제 app-launcher 프로젝트의 것
            assertThat(files.map(f -> f.getFileName().toString()).sorted().toList())
                    .containsExactly("rag-agent-0.5.6.jar", "rag-agent-0.5.6.jar.sha256");
        }
        // 테스트를 돌리는 릴리즈 빌드는 오래 걸리는 테스트(@Tag("long-running"))까지 전부 돌린다
        assertThat(Files.readString(mvnLog)).contains("clean package").contains("-Pall-tests").doesNotContain("-DskipTests");
        assertNothingChanged();
        assertThat(ghCalls()).as("--build-only 는 gh 를 부르지 않는다").isEmpty();
        assertThat(r.out()).contains("built and verified");
    }

    // ── 전체 릴리즈 ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("전체: 릴리즈 커밋 → 주석 태그 → 다음 SNAPSHOT 커밋 → 브랜치·태그 푸시 → 초안 릴리즈에 jar+체크섬을 올리고 게시")
    void fullReleaseCommitsTagsBumpsPushesAndPublishes() throws Exception {
        Result r = run(args(opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(git("log", "--format=%s", "-n", "3")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\nrelease: v0.5.6\ninitial");
        assertThat(git("show", "v0.5.6:pom.xml")).contains("<version>0.5.6</version>").doesNotContain("SNAPSHOT");
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>0.5.7-SNAPSHOT</version>");
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>4.1.2</version>");               // 부모의 버전은 그대로
        assertThat(git("cat-file", "-t", "v0.5.6")).isEqualTo("tag");                               // 주석 태그
        assertThat(git("status", "--porcelain")).isEmpty();
        assertThat(remoteGit("tag")).isEqualTo("v0.5.6");
        assertThat(remoteGit("log", "--format=%s", "-n", "3", "main")).isEqualTo(git("log", "--format=%s", "-n", "3"));

        List<String> calls = ghCalls();
        assertThat(calls).hasSize(3);
        assertThat(calls.get(0)).isEqualTo("auth status");
        assertThat(calls.get(1)).startsWith("release create v0.5.6 ").contains("rag-agent-0.5.6.jar ").contains("rag-agent-0.5.6.jar.sha256 ")
                .doesNotContain("-launcher.jar")
                .endsWith("--title 0.5.6 --generate-notes --verify-tag --draft");
        assertThat(calls.get(2)).isEqualTo("release edit v0.5.6 --draft=false");                    // 올린 뒤에 게시
        assertThat(r.out()).contains("published v0.5.6");
    }

    @Test
    @DisplayName("--no-publish: 커밋·태그·다음 SNAPSHOT 까지 로컬에서 하고, 푸시와 gh 는 하지 않고 명령만 알려 준다")
    void noPublishStaysLocal() throws Exception {
        Result r = run(args(opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(git("tag")).isEqualTo("v0.5.6");
        assertThat(git("log", "--format=%s", "-n", "2")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\nrelease: v0.5.6");
        assertThat(remoteGit("tag")).isEmpty();
        assertThat(remoteGit("rev-list", "--count", "main")).isEqualTo("1");
        assertThat(ghCalls()).isEmpty();
        assertThat(r.out()).contains("git push origin main").contains("release create v0.5.6");
        // 안내하는 명령도 본 게시 경로와 같다 — 초안으로 만들어 올린 뒤 게시(--draft 없이 만들면 파일이 올라오기 전에 공개된다)
        assertThat(r.out()).contains("--verify-tag --draft").contains("release edit v0.5.6 --draft=false");
        assertThat(r.out()).contains("--pr").contains("git branch release/0.5.6");               // main 이 PR 로만 받는 저장소를 위한 길도 알려 준다
        assertThat(repo.resolve("target/release/rag-agent-0.5.6.jar")).exists();
    }

    // ── --pr: main 이 풀 리퀘스트로만 받는 저장소 ───────────────────────────

    @Test
    @DisplayName("--pr: main 은 건드리지 않고 release/<v> 브랜치와 태그를 푸시하고, 초안 릴리즈를 만들고 PR 을 연다 — 게시는 하지 않는다 (main 푸시를 거절하는 원격에서)")
    void prModePushesABranchAndTagOpensAPrAndKeepsTheReleaseADraft() throws Exception {
        protectMain();     // main 으로 푸시하면 거절된다 — 이 흐름이 main 을 한 번도 밀지 않는다는 증거
        Result r = run(args(opt(Opt.PR), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        // 시작한 브랜치는 그대로 — 커밋도 pom 변경도 없다
        assertThat(git("rev-parse", "--abbrev-ref", "HEAD")).isEqualTo("main");
        assertThat(git("rev-list", "--count", "main")).isEqualTo("1");
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>0.5.6-SNAPSHOT</version>");
        assertThat(git("status", "--porcelain")).isEmpty();
        // 릴리즈 커밋 · 다음 SNAPSHOT 커밋은 브랜치에 있고, 태그는 릴리즈 커밋을 가리킨다
        assertThat(git("log", "--format=%s", "-n", "3", "release/0.5.6")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\nrelease: v0.5.6\ninitial");
        assertThat(git("rev-parse", "v0.5.6^{commit}")).isEqualTo(git("rev-parse", "release/0.5.6~1"));
        assertThat(git("show", "v0.5.6:pom.xml")).contains("<version>0.5.6</version>");
        // 원격: main 은 그대로, 브랜치와 태그가 올라갔다
        assertThat(remoteGit("rev-list", "--count", "main")).isEqualTo("1");
        assertThat(remoteGit("tag")).isEqualTo("v0.5.6");
        assertThat(remoteGit("log", "--format=%s", "-n", "3", "release/0.5.6")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\nrelease: v0.5.6\ninitial");

        List<String> calls = ghCalls();
        assertThat(calls.get(0)).isEqualTo("auth status");
        assertThat(calls.get(1)).startsWith("release create v0.5.6 ").contains("rag-agent-0.5.6.jar.sha256 ")
                .endsWith("--title 0.5.6 --generate-notes --verify-tag --draft");
        assertThat(calls.get(2)).startsWith("pr create --base main --head release/0.5.6 --title release: v0.5.6 --body ")
                .contains("Create a merge commit");
        assertThat(calls).as("PR 이 병합되기 전에는 게시하지 않는다 — 초안으로 남는다").noneMatch(l -> l.startsWith("release edit"));
        assertThat(r.out()).contains("still a DRAFT").contains("Create a merge commit").contains("release edit v0.5.6 --draft=false");
    }

    @Test
    @DisplayName("--pr --no-publish: 릴리즈 브랜치에 커밋·태그까지 로컬에서 하고, 푸시·gh 는 하지 않고 PR 흐름의 명령을 알려 준다")
    void prModeNoPublishStaysLocalOnTheReleaseBranch() throws Exception {
        Result r = run(args(opt(Opt.PR), opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(git("rev-parse", "--abbrev-ref", "HEAD")).isEqualTo("main");
        assertThat(git("rev-list", "--count", "main")).isEqualTo("1");
        assertThat(git("log", "--format=%s", "-n", "2", "release/0.5.6")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\nrelease: v0.5.6");
        assertThat(git("tag")).isEqualTo("v0.5.6");
        assertThat(remoteGit("tag")).isEmpty();
        assertThat(remoteGit("branch", "--list")).doesNotContain("release/0.5.6");
        assertThat(ghCalls()).isEmpty();
        assertThat(r.out()).contains("git push origin release/0.5.6 && git push origin v0.5.6")
                .contains("release create v0.5.6").contains("--draft")
                .contains("pr create --base main --head release/0.5.6")
                .contains("release edit v0.5.6 --draft=false");
    }

    @Test
    @DisplayName("--pr: 릴리즈 브랜치가 이미 있으면(로컬이든 원격이든) 빌드 전에 거절한다 — 이전 시도를 덮어쓰지 않는다")
    void prModeRefusesAnExistingReleaseBranch() throws Exception {
        git("branch", "release/0.5.6");
        Result local = run(args(opt(Opt.PR), opt(Opt.YES)));

        assertThat(local.exit()).isNotZero();
        assertThat(local.out()).contains("release/0.5.6 already exists locally");
        assertThat(mvnLog).doesNotExist();
        assertThat(git("tag")).isEmpty();

        git("branch", "-D", "release/0.5.6");
        git("push", "-q", "origin", "main:refs/heads/release/0.5.6");
        Result onOrigin = run(args(opt(Opt.PR), opt(Opt.YES)));

        assertThat(onOrigin.exit()).isNotZero();
        assertThat(onOrigin.out()).contains("release/0.5.6 already exists on origin");
        assertThat(mvnLog).doesNotExist();
        assertThat(git("tag")).isEmpty();
        assertThat(git("rev-list", "--count", "main")).isEqualTo("1");
    }

    @Test
    @DisplayName("main 이 PR 로만 받는데 --pr 없이 돌리면 브랜치 푸시에서 멈추고, 상태와 이어 가는 방법(--pr · 브랜치 만들기)을 알려 준다")
    void aProtectedMainStopsThePlainFlowAndTheMessageSaysWhatToDo() throws Exception {
        protectMain();
        Result r = run(args(opt(Opt.YES)));

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("pushing the branch failed").contains("only accepts pull requests")
                .contains("git branch release/0.5.6 && git push origin release/0.5.6 v0.5.6").contains("--pr");
        // 로컬에는 커밋과 태그가 있고, 원격에는 아무것도 올라가지 않았다
        assertThat(git("rev-list", "--count", "main")).isEqualTo("3");
        assertThat(git("tag")).isEqualTo("v0.5.6");
        assertThat(remoteGit("rev-list", "--count", "main")).isEqualTo("1");
        assertThat(remoteGit("tag")).isEmpty();
        assertThat(ghCalls()).as("푸시가 막히면 릴리즈를 만들지 않는다").containsExactly("auth status");
    }

    @Test
    @DisplayName("버전을 지정하면 그 버전으로, --next 를 주면 그 SNAPSHOT 으로 이어 간다")
    void explicitVersionAndNext() throws Exception {
        List<String> a = args("0.6.0", opt(Opt.YES));
        a.addAll(valueOpt("next", "0.7.0-SNAPSHOT"));

        Result r = run(a);

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(git("tag")).isEqualTo("v0.6.0");
        assertThat(git("show", "v0.6.0:pom.xml")).contains("<version>0.6.0</version>");
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>0.7.0-SNAPSHOT</version>");
        assertThat(repo.resolve("target/release/rag-agent-0.6.0.jar")).exists();
        assertThat(ghCalls().get(1)).contains("release create v0.6.0 ").contains("--title 0.6.0");
    }

    @Test
    @DisplayName("--next 는 값이 있어야 하고 릴리즈 버전보다 높아야 한다 — 아니면 빌드 전에 거절한다(숫자 비교: 0.5.10 은 통과)")
    void nextMustBeGivenAndAboveTheRelease() throws Exception {
        // 맨 끝의 --next — 예전에는 조용히 기본값(patch + 1)으로 갔다
        Result missing = run(args(opt(Opt.BUILD_ONLY), "--next"));
        assertThat(missing.exit()).as(missing.out()).isNotZero();
        assertThat(missing.out()).contains("--next needs a version");

        // pom 은 0.5.6-SNAPSHOT → 릴리즈 0.5.6
        for (String low : List.of("0.5.6-SNAPSHOT", "0.5.5-SNAPSHOT", "0.4.99-SNAPSHOT")) {
            List<String> a = args(opt(Opt.BUILD_ONLY));
            a.addAll(valueOpt("next", low));
            Result r = run(a);
            assertThat(r.exit()).as(low + "\n" + r.out()).isNotZero();
            assertThat(r.out()).as(low).contains("must be above the release version 0.5.6");
        }
        assertThat(mvnLog).as("빌드 전에 거절한다").doesNotExist();
        assertNothingChanged();

        List<String> ok = args("0.5.9", opt(Opt.BUILD_ONLY));
        ok.addAll(valueOpt("next", "0.5.10-SNAPSHOT"));
        Result r = run(ok);
        assertThat(r.exit()).as(r.out()).isZero();
    }

    @Test
    @DisplayName("기본 다음 버전은 patch + 1 이다 (0.5.9 → 0.5.10-SNAPSHOT — 문자열 정렬이 아니라 숫자)")
    void defaultNextVersionIsPatchPlusOne() throws Exception {
        Result r = run(args("0.5.9", opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>0.5.10-SNAPSHOT</version>");
    }

    @Test
    @DisplayName("--skip-tests 는 Maven 에 -DskipTests 를 넘긴다")
    void skipTestsPassesDskipTests() throws Exception {
        Result r = run(args(opt(Opt.BUILD_ONLY), opt(Opt.SKIP_TESTS)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(Files.readString(mvnLog)).contains("clean package").contains("-DskipTests");
    }

    @Test
    @DisplayName("-st 도 Maven 에 -DskipTests 를 넘긴다(--skip-test 는 같은 분기라 따로 돌리지 않는다 — 스크립트 한 번이 수십 초다)")
    void shortSkipTestOptionPassesDskipTests() throws Exception {
        Result r = run(args(opt(Opt.BUILD_ONLY), "-st"));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(Files.readString(mvnLog)).contains("clean package").contains("-DskipTests");
    }

    @Test
    @DisplayName("--notes-file 을 주면 gh 에 --notes-file 로 넘기고 --generate-notes 는 쓰지 않는다")
    void notesFileIsPassedToGh() throws Exception {
        Path notes = tmp.resolve("notes.md");
        Files.writeString(notes, "- changed things\n");
        List<String> a = args(opt(Opt.YES));
        a.addAll(valueOpt("notes-file", notes.toString()));

        Result r = run(a);

        assertThat(r.exit()).as(r.out()).isZero();
        String create = ghCalls().get(1);
        assertThat(create).contains("--notes-file ").contains("notes.md").doesNotContain("--generate-notes");
    }

    @Test
    @DisplayName("--no-publish 가 알려 주는 gh 명령도 --notes-file 을 따른다 — 예전에는 --generate-notes 를 박아 두어 노트 파일이 빠졌다(--pr 도 같다)")
    void noPublishPrintsTheNotesFile() throws Exception {
        Path notes = tmp.resolve("notes.md");
        Files.writeString(notes, "- changed things\n");
        List<String> a = args(opt(Opt.NO_PUBLISH), opt(Opt.YES));
        a.addAll(valueOpt("notes-file", notes.toString()));

        Result r = run(a);

        assertThat(r.exit()).as(r.out()).isZero();
        String createLine = r.out().lines().filter(l -> l.contains("release create v0.5.6")).findFirst().orElseThrow();
        assertThat(createLine).contains("--notes-file ").contains("notes.md").doesNotContain("--generate-notes");
        assertThat(ghCalls()).isEmpty();
    }

    @Test
    @DisplayName("pom 이 이미 릴리즈 버전이면 릴리즈 커밋 없이 현재 커밋에 태그하고 다음 SNAPSHOT 으로 올린다 — 예전에는 빌드 뒤 \"nothing to commit\" 으로 멈췄다 (--pr 도)")
    void pomAlreadyAtReleaseVersionTagsTheCurrentCommit() throws Exception {
        writePom("0.5.6", "\n");
        exec(repo, "git", "add", "pom.xml");
        exec(repo, "git", "commit", "-q", "-m", "pom release version");
        exec(repo, "git", "push", "-q", "origin", "main");
        String pomCommit = git("rev-parse", "HEAD");

        Result r = run(args("0.5.6", opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(r.out()).contains("no release commit");                                         // 버전 확인 질문과 진행 줄이 알린다
        assertThat(git("rev-parse", "v0.5.6^{commit}")).isEqualTo(pomCommit);                      // 태그는 그 커밋에
        assertThat(git("log", "--format=%s", "-n", "3")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\npom release version\ninitial");
        assertThat(git("show", "HEAD:pom.xml")).contains("<version>0.5.7-SNAPSHOT</version>");
        assertThat(git("status", "--porcelain")).isEmpty();

        // --pr: release 브랜치에는 다음 SNAPSHOT 커밋 하나, 태그는 main 의 그 커밋, main 은 그대로
        exec(repo, "git", "tag", "-d", "v0.5.6");
        exec(repo, "git", "reset", "-q", "--hard", pomCommit);
        Result pr = run(args("0.5.6", opt(Opt.PR), opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(pr.exit()).as(pr.out()).isZero();
        assertThat(git("rev-parse", "main")).isEqualTo(pomCommit);
        assertThat(git("rev-parse", "v0.5.6^{commit}")).isEqualTo(pomCommit);
        assertThat(git("log", "--format=%s", "-n", "2", "release/0.5.6")).isEqualTo("chore: begin 0.5.7-SNAPSHOT\npom release version");
    }

    @Test
    @DisplayName("pom 의 줄바꿈(CRLF)을 그대로 보존한다 — 버전 줄만 바뀌고 diff 가 한 줄이다")
    void pomLineEndingsArePreserved() throws Exception {
        writePom("0.5.6-SNAPSHOT", "\r\n");
        exec(repo, "git", "add", "pom.xml");
        exec(repo, "git", "commit", "-q", "-m", "pom crlf");
        exec(repo, "git", "push", "-q", "origin", "main");

        Result r = run(args(opt(Opt.NO_PUBLISH), opt(Opt.YES)));

        assertThat(r.exit()).as(r.out()).isZero();
        String released = Files.readString(repo.resolve("pom.xml"));      // 다음 SNAPSHOT 이 든 현재 pom
        assertThat(released).contains("<version>0.5.7-SNAPSHOT</version>");
        assertThat(released.chars().filter(c -> c == '\n').count()).isEqualTo(released.chars().filter(c -> c == '\r').count());
        assertThat(git("diff", "--numstat", "HEAD~2", "HEAD", "--", "pom.xml")).startsWith("1\t1\t");
    }

    // ── 사전 점검: 실패해도 아무것도 바뀌지 않는다 ──────────────────────────

    @Test
    @DisplayName("작업 트리가 깨끗하지 않으면(추적 파일 수정·새 파일) 거절한다 — 새 파일은 jar 에 섞여 들어간다")
    void dirtyTreeIsRefused() throws Exception {
        Files.writeString(repo.resolve("stray.txt"), "oops");

        Result r = run(args(opt(Opt.BUILD_ONLY)));

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("not clean").contains("stray.txt");
        assertThat(repo.resolve("target/release")).doesNotExist();
        assertThat(git("rev-list", "--count", "HEAD")).isEqualTo("1");
    }

    @Test
    @DisplayName("이미 있는 태그면 거절한다")
    void existingTagIsRefused() throws Exception {
        exec(repo, "git", "tag", "v0.5.6");

        Result r = run(args(opt(Opt.BUILD_ONLY)));

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("v0.5.6 already exists");
        assertThat(repo.resolve("target/release")).doesNotExist();
        assertThat(mvnLog).doesNotExist();
    }

    @Test
    @DisplayName("main 이 아닌 브랜치·detached HEAD 는 --build-only 도 거절하고, --any-branch·RELEASE_BRANCH 로 피할 수 없다")
    void onlyMainIsAccepted() throws Exception {
        exec(repo, "git", "checkout", "-q", "-b", "feature");

        Result refused = run(args(opt(Opt.BUILD_ONLY)));
        assertThat(refused.exit()).isNotZero();
        assertThat(refused.out()).contains("'feature'").contains("from 'main' only");

        Result anyBranch = run(args(opt(Opt.BUILD_ONLY), "--any-branch"));
        assertThat(anyBranch.exit()).isNotZero();
        assertThat(anyBranch.out()).contains("--any-branch is no longer accepted");

        Result envBranch = run(args(opt(Opt.BUILD_ONLY)), Map.of("RELEASE_BRANCH", "feature"), "");
        assertThat(envBranch.exit()).as("RELEASE_BRANCH 는 더 이상 기준 브랜치를 바꾸지 않는다").isNotZero();
        assertThat(envBranch.out()).contains("'feature'").contains("from 'main' only");

        exec(repo, "git", "checkout", "-q", "--detach", "main");
        Result detached = run(args(opt(Opt.BUILD_ONLY)));
        assertThat(detached.exit()).isNotZero();
        assertThat(detached.out()).contains("detached HEAD");

        assertThat(mvnLog).doesNotExist();
    }

    @Test
    @DisplayName("브랜치·작업 트리는 Maven·Java·gh 보다 먼저 본다 — 둘 다 틀렸으면 브랜치·작업 트리를 알린다")
    void branchAndTreeAreCheckedBeforeTheTools() throws Exception {
        // Java 17 · gh 없음 — 예전 순서라면 이 둘이 먼저 걸렸다
        Map<String, String> brokenTools = Map.of("FAKE_MVN_JAVA", "17.0.9",
                "RELEASE_GH", tmp.resolve("no-such-gh").toString().replace('\\', '/'));

        Files.writeString(repo.resolve("stray.txt"), "x");
        Result dirty = run(args(opt(Opt.YES)), brokenTools, "");
        assertThat(dirty.exit()).isNotZero();
        assertThat(dirty.out()).contains("working tree is not clean").doesNotContain("Java 21+").doesNotContain("GitHub CLI");
        Files.delete(repo.resolve("stray.txt"));

        exec(repo, "git", "checkout", "-q", "-b", "feature");
        Result branch = run(args(opt(Opt.YES)), brokenTools, "");
        assertThat(branch.exit()).isNotZero();
        assertThat(branch.out()).contains("'feature'").doesNotContain("Java 21+").doesNotContain("GitHub CLI");

        assertThat(mvnLog).doesNotExist();
    }

    @Test
    @DisplayName("원격보다 뒤처졌으면 거절한다 — 남의 변경 위에 릴리즈를 만들지 않는다")
    void behindOriginIsRefused() throws Exception {
        Path other = tmp.resolve("other");
        exec(tmp, "git", "clone", "-q", remote.toString(), other.toString());
        exec(other, "git", "config", "user.name", "Other");
        exec(other, "git", "config", "user.email", "other@test.invalid");
        Files.writeString(other.resolve("new.txt"), "x");
        exec(other, "git", "add", "-A");
        exec(other, "git", "commit", "-q", "-m", "someone else");
        exec(other, "git", "push", "-q", "origin", "main");

        Result r = run(args(opt(Opt.BUILD_ONLY)));

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("behind origin/main");
        assertThat(mvnLog).doesNotExist();
    }

    @Test
    @DisplayName("pom 이 SNAPSHOT 이 아니면 버전을 직접 줘야 한다 — 직접 주면 진행한다")
    void nonSnapshotPomNeedsExplicitVersion() throws Exception {
        writePom("0.5.6", "\n");
        exec(repo, "git", "add", "pom.xml");
        exec(repo, "git", "commit", "-q", "-m", "pom release version");
        exec(repo, "git", "push", "-q", "origin", "main");

        Result refused = run(args(opt(Opt.BUILD_ONLY)));
        assertThat(refused.exit()).isNotZero();
        assertThat(refused.out()).contains("not X.Y.Z-SNAPSHOT");

        Result ok = run(args("0.5.7", opt(Opt.BUILD_ONLY)));
        assertThat(ok.exit()).as(ok.out()).isZero();
        assertThat(repo.resolve("target/release/rag-agent-0.5.7.jar")).exists();
    }

    @Test
    @DisplayName("릴리즈 버전은 X.Y.Z 만 — 1.2 · v1.2.3 은 거절")
    void invalidVersionIsRefused() throws Exception {
        for (String bad : List.of("1.2", "v1.2.3")) {
            Result r = run(args(bad, opt(Opt.BUILD_ONLY)));
            assertThat(r.exit()).as(bad + "\n" + r.out()).isNotZero();
            assertThat(r.out()).as(bad).contains("release version must look like");
        }
        assertThat(mvnLog).doesNotExist();
    }

    @Test
    @DisplayName("Java 21 미만이면 빌드 전에 거절한다")
    void oldJavaIsRefused() throws Exception {
        Result r = run(args(opt(Opt.BUILD_ONLY)), Map.of("FAKE_MVN_JAVA", "17.0.9"), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("Java 21+");
        assertThat(repo.resolve("target")).doesNotExist();
    }

    @Test
    @DisplayName("게시하려는데 gh 가 없으면 아무것도 바꾸기 전에 거절한다 — --no-publish 안내를 준다")
    void missingGhIsRefusedBeforeAnyChange() throws Exception {
        Result r = run(args(opt(Opt.YES)), Map.of("RELEASE_GH", tmp.resolve("no-such-gh").toString().replace('\\', '/')), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("GitHub CLI").containsIgnoringCase("publish");
        assertThat(mvnLog).doesNotExist();
        assertNothingChanged();
    }

    @Test
    @DisplayName("gh 에 로그인하지 않았으면 거절한다")
    void unauthenticatedGhIsRefused() throws Exception {
        Result r = run(args(opt(Opt.YES)), Map.of("FAKE_GH_UNAUTH", "1"), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("not logged in");
        assertThat(mvnLog).doesNotExist();
        assertNothingChanged();
    }

    // ── 빌드·검증 실패: pom 을 되돌린다 ─────────────────────────────────────

    @Test
    @DisplayName("빌드가 실패하면 pom 을 되돌리고 커밋·태그를 만들지 않는다")
    void buildFailureRestoresThePom() throws Exception {
        Result r = run(args(opt(Opt.YES)), Map.of("FAKE_MVN_FAIL", "1"), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("build failed");
        assertNothingChanged();
        assertThat(Files.readString(repo.resolve("pom.xml"))).contains("0.5.6-SNAPSHOT");
        assertThat(ghCalls()).doesNotContain("release edit v0.5.6 --draft=false");
    }

    @Test
    @DisplayName("jar 안의 build.version 이 릴리즈 버전과 다르면 릴리즈하지 않는다 (app-launcher 도 이런 jar 의 업데이트를 거절한다)")
    void wrongJarVersionIsNotReleased() throws Exception {
        Result r = run(args(opt(Opt.YES)), Map.of("FAKE_MVN_WRONG_VERSION", "1"), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("build.version='9.9.9'");
        assertNothingChanged();
    }

    // ── 확인·게시 단계 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("릴리즈 여부에 n — 빌드도 하지 않고 멈춘다")
    void decliningTheReleaseStopsBeforeBuilding() throws Exception {
        Result r = run(args(), Map.of(), "n\n");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("Make a release now?").contains("aborted before building");
        assertNothingChanged();
        assertThat(mvnCalls()).noneMatch(l -> l.contains("package"));
        assertThat(repo.resolve("target/release")).doesNotExist();
    }

    @Test
    @DisplayName("버전 확인에 n — 질문에 버전·태그·다음 버전이 보이고, 빌드하지 않고 멈춘다")
    void decliningTheVersionStopsBeforeBuilding() throws Exception {
        Result r = run(args(), Map.of(), "y\nn\n");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("Release version 0.5.6 (tag v0.5.6").contains("next will be 0.5.7-SNAPSHOT")
                .contains("aborted before building");
        assertNothingChanged();
        assertThat(mvnCalls()).noneMatch(l -> l.contains("package"));
    }

    @Test
    @DisplayName("입력이 없으면(EOF) 아니오로 본다 — 확인 없이 릴리즈되지 않는다")
    void noAnswerMeansNo() throws Exception {
        Result r = run(args(opt(Opt.NO_PUBLISH)), Map.of(), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("aborted before building");
        assertNothingChanged();
    }

    @Test
    @DisplayName("-y/--yes 는 더 이상 받지 않는다 — 확인을 건너뛸 방법이 없다")
    void yesOptionIsRejected() throws Exception {
        for (String flag : List.of("--yes", "-y")) {
            Result r = run(args(flag), Map.of(), "");

            assertThat(r.exit()).as(flag).isNotZero();
            assertThat(r.out()).contains("no longer accepted");
            assertNothingChanged();
        }
    }

    @Test
    @DisplayName("--build-only 는 묻지 않는다")
    void buildOnlyDoesNotAsk() throws Exception {
        Result r = run(args(opt(Opt.BUILD_ONLY)), Map.of(), "");

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(r.out()).doesNotContain("[y/N]");
    }

    @Test
    @DisplayName("마지막 확인(커밋 전)에 n 이라고 답하면 커밋하지 않는다 — 산출물은 남고 pom 은 원래대로")
    void decliningTheConfirmationChangesNothing() throws Exception {
        Result r = run(args(), Map.of(), "y\ny\nn\n");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("aborted");
        assertNothingChanged();
        assertThat(repo.resolve("target/release/rag-agent-0.5.6.jar")).exists();
        assertThat(ghCalls()).doesNotContain("release edit v0.5.6 --draft=false");
    }

    @Test
    @DisplayName("세 질문에 모두 y 라고 답하면 진행한다")
    void answeringYesProceeds() throws Exception {
        Result r = run(args(), Map.of(), "y\ny\ny\n");

        assertThat(r.exit()).as(r.out()).isZero();
        assertThat(remoteGit("tag")).isEqualTo("v0.5.6");
    }

    @Test
    @DisplayName("초안 릴리즈 생성이 실패하면 — 태그는 이미 푸시됐고, 게시(edit)는 하지 않고, 다시 시도할 명령을 알려 준다")
    void ghFailureAfterPushLeavesAHelpfulMessage() throws Exception {
        Result r = run(args(opt(Opt.YES)), Map.of("FAKE_GH_CREATE_FAIL", "1"), "");

        assertThat(r.exit()).isNotZero();
        assertThat(r.out()).contains("retry").contains("release create v0.5.6");
        assertThat(remoteGit("tag")).isEqualTo("v0.5.6");
        assertThat(ghCalls()).noneMatch(l -> l.startsWith("release edit"));
        assertThat(repo.resolve("target/release/rag-agent-0.5.6.jar.sha256")).exists();
    }
}
