package com.example.ragagent.ingestion;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.repository.DocVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 원본 파일 옮기기 — 어디서 멈춰도 다음 기동에 온전해진다 (DOCUMENT_VERSION_DESIGN §4.3). */
class VersionFolderMoverTest {

    @TempDir
    Path data;

    private DocRegistry registry;
    private DocVersionRepository versions;
    private VersionFolderMover mover;
    private Path root;

    @BeforeEach
    void open() throws IOException {
        JdbcTemplate jdbc = SqliteTestDatabase.open(data.resolve("memory.db"));
        registry = new DocRegistry(jdbc);
        versions = new DocVersionRepository(jdbc);
        mover = started();
        root = Files.createDirectories(data.resolve("documents"));
    }

    /** 앱을 다시 띄운 것 — 기동 때의 마무리까지. */
    private VersionFolderMover started() {
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        VersionFolderMover m = new VersionFolderMover(props, registry, versions);
        m.recoverAll();
        return m;
    }

    /** 문서 하나 — 원본을 버전의 폴더에 두고 등록한다. */
    private String document(String filename, String version, String content, Path folder) throws IOException {
        Path file = Files.createDirectories(folder).resolve(filename);
        Files.writeString(file, content);
        String sha = DocumentIndexer.computeSha256(file);
        String docId = filename + "_" + sha.substring(0, 8);
        registry.put(docId, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry(sha, version, "t", 1, List.of("c-" + docId), List.of()));
        return docId;
    }

    private VersionFolderMover.Manifest stageAll(String from, String to, boolean whole, List<String> docIds) throws IOException {
        return mover.stage(from, to, whole, docIds, mover.filesIn(from));
    }

    private List<String> tree() throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).map(p -> root.relativize(p).toString().replace('\\', '/')
                    .replace(DocumentIndexer.versionKey("9.0"), "9.0").replace(DocumentIndexer.versionKey("10.0"), "10.0")).sorted().toList();
        }
    }

    @Test
    @DisplayName("이름을 바꾸면 파일이 새 폴더로 — 하위 폴더와 숨김 파일은 두고, 옛 파일은 지운다")
    void movesTheWholeFolder() throws IOException {
        document("a.md", "latest", "A", root);
        Files.writeString(root.resolve("아직 색인 안 함.md"), "B");
        Files.createDirectories(root.resolve("backup"));
        Files.writeString(root.resolve("backup/old.md"), "old");
        Files.writeString(root.resolve(".keep"), "");

        VersionFolderMover.Manifest m = stageAll("latest", "9.0", true, List.of());
        assertThat(tree()).as("DB 를 바꾸기 전에는 원본이 그대로다").contains("a.md", "아직 색인 안 함.md");
        versions.renameEverywhere("latest", "9.0");
        assertThat(mover.finish(m).leftover()).isEmpty();

        assertThat(tree()).containsExactly(".keep", "backup/old.md", "versions/9.0/a.md", "versions/9.0/아직 색인 안 함.md");
    }

    @Test
    @DisplayName("DB 를 바꾸기 전에 멈췄다 — 사본만 지우고 원본은 그대로")
    void stoppedBeforeTheDatabaseChanged() throws IOException {
        document("a.md", "latest", "A", root);
        stageAll("latest", "9.0", true, List.of());
        assertThat(tree()).contains("versions/9.0/.moving/a.md");

        started();

        assertThat(tree()).containsExactly("a.md");
    }

    @Test
    @DisplayName("기록을 쓰기도 전에 멈췄다 — 사본만 지운다")
    void stoppedBeforeTheManifest() throws IOException {
        document("a.md", "latest", "A", root);
        Path staging = Files.createDirectories(mover.folder("9.0").resolve(VersionFolderMover.STAGING));
        Files.writeString(staging.resolve("a.md"), "A");

        started();

        assertThat(tree()).containsExactly("a.md");
    }

    @Test
    @DisplayName("DB 를 바꾼 뒤에 멈췄다 — 마저 옮긴다. 파일 하나만 옮긴 뒤였어도")
    void stoppedAfterTheDatabaseChanged() throws IOException {
        document("a.md", "latest", "A", root);
        document("b.md", "latest", "B", root);
        stageAll("latest", "9.0", true, List.of());
        versions.renameEverywhere("latest", "9.0");
        Path to = mover.folder("9.0");
        Files.move(to.resolve(VersionFolderMover.STAGING).resolve("a.md"), to.resolve("a.md"));

        started();
        started();

        assertThat(tree()).containsExactly("versions/9.0/a.md", "versions/9.0/b.md");
        assertThat(Files.readString(to.resolve("b.md"))).isEqualTo("B");
    }

    @Test
    @DisplayName("문서 하나만 옮기다 멈춘 것도 문서가 지금 있는 버전으로 가린다")
    void stoppedWhileMovingOneDocument() throws IOException {
        String a = document("a.md", "latest", "A", root);
        document("b.md", "latest", "B", root);
        Map<String, Path> only = Map.of("a.md", root.resolve("a.md"));

        mover.stage("latest", "10.0", false, List.of(a), only);
        started();
        assertThat(tree()).containsExactly("a.md", "b.md");

        mover.stage("latest", "10.0", false, List.of(a), only);
        versions.moveDocuments(List.of(a), "10.0");
        started();
        assertThat(tree()).containsExactly("b.md", "versions/10.0/a.md");
    }

    @Test
    @DisplayName("폴더를 나누기 전에 올린 다른 버전의 문서가 쓰는 파일 — 이름을 바꿀 때 두고 가고, 같은 파일을 latest 도 쓰면 사본을 준다")
    void legacySourcesOfOtherVersions() throws IOException {
        document("old.md", "10.0", "10.0 의 옛 원본", root);          // 10.0 의 문서인데 원본은 아직 문서 폴더 바로 아래
        assertThat(mover.belongsToAnotherVersion("latest", "old.md")).isTrue();
        assertThat(mover.sourceOf(registry.docIds(DocRegistry.SHARED).iterator().next(), registry.values(DocRegistry.SHARED).iterator().next()))
                .hasValue(root.resolve("old.md"));

        // latest 에도 같은 이름 · 같은 내용의 문서가 있다
        String sha = DocumentIndexer.computeSha256(root.resolve("old.md"));
        registry.put("old.md_latest-" + sha.substring(0, 8), DocRegistry.SHARED,
                new DocRegistry.DocRegistryEntry(sha, "latest", "t", 1, List.of("x"), List.of()));
        assertThat(mover.belongsToAnotherVersion("latest", "old.md")).isFalse();

        VersionFolderMover.Manifest m = stageAll("latest", "9.0", true, List.of());
        versions.renameEverywhere("latest", "9.0");
        mover.finish(m);

        assertThat(tree()).containsExactlyInAnyOrder("versions/10.0/old.md", "versions/9.0/old.md");
    }

    @Test
    @DisplayName("옛 원본을 지우지 못했으면 기록을 남겨 다음 기동에 다시 지운다")
    void retriesLeftovers() throws IOException {
        document("a.md", "latest", "A", root);
        VersionFolderMover.Manifest m = stageAll("latest", "9.0", true, List.of());
        versions.renameEverywhere("latest", "9.0");
        Path staging = mover.folder("9.0").resolve(VersionFolderMover.STAGING);
        // 지우지 못한 것처럼 — 제자리로 옮겨 두고 옛 파일과 기록을 남긴다
        Files.move(staging.resolve("a.md"), mover.folder("9.0").resolve("a.md"));
        assertThat(m.files()).containsExactly("a.md");
        assertThat(tree()).contains("a.md", "versions/9.0/.moving/manifest.json");

        started();

        assertThat(tree()).containsExactly("versions/9.0/a.md");
    }
}
