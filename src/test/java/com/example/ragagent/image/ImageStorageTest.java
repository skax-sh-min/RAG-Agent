package com.example.ragagent.image;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SettingsKeys;
import com.example.ragagent.repository.DocumentImageRepository;
import com.example.ragagent.SqliteTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code AppProperties} 의 정적 오버라이드 원천을 바꾸는 테스트가 있어 전역 잠금을 쥔다. */
@ResourceLock("global-state")
class ImageStorageTest {

    @TempDir Path tmp;
    private Path dataDir;
    private DocumentImageRepository repo;
    private ImageStorage storage;

    @BeforeEach
    void setUp() throws Exception {
        dataDir = Files.createDirectories(tmp.resolve("data"));
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        repo = new DocumentImageRepository(SqliteTestDatabase.open(tmp.resolve("memory.db")));
        storage = new ImageStorage(props, repo, "local");
    }

    @AfterEach
    void tearDown() {
        AppProperties.unbindOverrides();
    }

    private Path staged(String... names) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("stage").resolve("abcd1234abcd1234"));
        for (String n : names) Files.write(dir.resolve(n), ("bytes-of-" + n).getBytes());
        return dir;
    }

    @Test
    @DisplayName("publish(LOCAL) — 예전처럼 images/{dir}/ 로 복사, 링크로 읽힌다")
    void publish_local() throws Exception {
        assertThat(storage.publish(staged("p1.png", "p2.png"), "abcd1234abcd1234", ImageLocation.LOCAL)).isEqualTo(2);

        assertThat(dataDir.resolve("images/abcd1234abcd1234/p1.png")).exists();
        assertThat(storage.exists("images/abcd1234abcd1234/p1.png")).isTrue();
        assertThat(storage.read("images/abcd1234abcd1234/p2.png")).hasValue("bytes-of-p2.png".getBytes());
        assertThat(storage.exists("images/db/abcd1234abcd1234/p1.png")).isFalse();
    }

    @Test
    @DisplayName("publish(DB) — 디스크에는 아무것도 쓰지 않고 document_image 에, DB 링크로만 읽힌다")
    void publish_db() throws Exception {
        assertThat(storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.DB)).isEqualTo(1);

        assertThat(dataDir.resolve("images")).doesNotExist();
        assertThat(storage.read("images/db/abcd1234abcd1234/p1.png")).hasValue("bytes-of-p1.png".getBytes());
        assertThat(storage.exists("images/abcd1234abcd1234/p1.png")).isFalse();
        assertThat(storage.dbBytes()).isEqualTo("bytes-of-p1.png".length());
    }

    @Test
    @DisplayName("publish — 이미 있으면 덮지 않는다(같은 내용의 다른 문서가 같은 dir 을 쓴다), 두 번 불러도 같다")
    void publish_neverOverwrites() throws Exception {
        repo.insertIfAbsent("abcd1234abcd1234", "p1.png", "original".getBytes());
        assertThat(storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.DB)).isZero();
        assertThat(storage.read("images/db/abcd1234abcd1234/p1.png")).hasValue("original".getBytes());

        storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.LOCAL);
        Files.writeString(dataDir.resolve("images/abcd1234abcd1234/p1.png"), "edited");
        assertThat(storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.LOCAL)).isZero();
        assertThat(dataDir.resolve("images/abcd1234abcd1234/p1.png")).hasContent("edited");
    }

    @Test
    @DisplayName("한 문서의 그림이 두 곳에 섞여 있어도 각 링크가 제 자리에서 읽힌다")
    void mixedLocations() throws Exception {
        storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.LOCAL);
        repo.insertIfAbsent("abcd1234abcd1234", "p2.png", "db-bytes".getBytes());

        assertThat(storage.read("images/abcd1234abcd1234/p1.png")).hasValue("bytes-of-p1.png".getBytes());
        assertThat(storage.read("images/db/abcd1234abcd1234/p2.png")).hasValue("db-bytes".getBytes());
        assertThat(storage.read("images/abcd1234abcd1234/p2.png")).isEmpty();
        assertThat(storage.read("images/db/abcd1234abcd1234/p1.png")).isEmpty();
    }

    @Test
    @DisplayName("copyDir — 디스크→DB, DB→디스크 복사(원본은 남는다) — 문서 그림 옮기기의 첫 단계")
    void copyDir_bothWays() throws Exception {
        storage.publish(staged("p1.png", "p2.png"), "abcd1234abcd1234", ImageLocation.LOCAL);

        assertThat(storage.copyDir("abcd1234abcd1234", ImageLocation.LOCAL, ImageLocation.DB)).isEqualTo(2);
        assertThat(storage.exists("images/db/abcd1234abcd1234/p2.png")).isTrue();
        assertThat(storage.exists("images/abcd1234abcd1234/p2.png")).isTrue();
        assertThat(storage.copyDir("abcd1234abcd1234", ImageLocation.LOCAL, ImageLocation.DB)).isZero();

        storage.deleteDir("abcd1234abcd1234", ImageLocation.LOCAL);
        assertThat(storage.exists("images/abcd1234abcd1234/p1.png")).isFalse();
        assertThat(storage.copyDir("abcd1234abcd1234", ImageLocation.DB, ImageLocation.LOCAL)).isEqualTo(2);
        assertThat(storage.read("images/abcd1234abcd1234/p1.png")).hasValue("bytes-of-p1.png".getBytes());
    }

    @Test
    @DisplayName("deleteDir — 양쪽 모두에서 그 dir 만 지운다")
    void deleteDir_bothStores() throws Exception {
        storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.LOCAL);
        repo.insertIfAbsent("abcd1234abcd1234", "p2.png", "x".getBytes());
        repo.insertIfAbsent("other00000000000", "p1.png", "y".getBytes());

        storage.deleteDir("abcd1234abcd1234");

        assertThat(dataDir.resolve("images/abcd1234abcd1234")).doesNotExist();
        assertThat(repo.fileNames("abcd1234abcd1234")).isEmpty();
        assertThat(repo.fileNames("other00000000000")).containsExactly("p1.png");
        storage.deleteDir("../escape");   // 조각 검사 — 아무 일도 없다
    }

    @Test
    @DisplayName("materializer — DB 그림은 같은 파일 이름의 임시 사본, close 가 지운다")
    void materializer_tempCopiesForDbImages() throws Exception {
        storage.publish(staged("p1.png"), "abcd1234abcd1234", ImageLocation.LOCAL);
        repo.insertIfAbsent("abcd1234abcd1234", "p2.png", "db-bytes".getBytes());
        Path temp;
        try (ImageStorage.Materializer m = storage.materializer()) {
            assertThat(m.resolve("images/abcd1234abcd1234/p1.png"))
                    .isEqualTo(dataDir.toAbsolutePath().normalize().resolve("images/abcd1234abcd1234/p1.png"));
            temp = m.resolve("images/db/abcd1234abcd1234/p2.png");
            assertThat(temp.getFileName()).hasToString("p2.png");
            assertThat(temp).hasBinaryContent("db-bytes".getBytes());
            assertThat(m.resolve("images/db/abcd1234abcd1234/missing.png")).isNull();
        }
        assertThat(temp).doesNotExist();
    }

    @Test
    @DisplayName("defaultLocation — 화면 값이 설정값을 이기고, 모르는 값은 local, DB 쪽이 없으면 늘 local")
    void defaultLocation() {
        assertThat(storage.defaultLocation()).isEqualTo(ImageLocation.LOCAL);
        Map<String, String> overrides = new java.util.HashMap<>();
        AppProperties.bindOverrides(overrides::get);

        overrides.put(SettingsKeys.IMAGE_STORAGE, "db");
        assertThat(storage.defaultLocation()).isEqualTo(ImageLocation.DB);
        assertThat(storage.effectiveSetting()).isEqualTo("db");
        overrides.put(SettingsKeys.IMAGE_STORAGE, "nonsense");
        assertThat(storage.defaultLocation()).isEqualTo(ImageLocation.LOCAL);

        overrides.put(SettingsKeys.IMAGE_STORAGE, "db");
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        assertThat(ImageStorage.localOnly(props).defaultLocation()).isEqualTo(ImageLocation.LOCAL);
        assertThat(ImageStorage.localOnly(props).exists("images/db/abcd1234abcd1234/p1.png")).isFalse();
    }

    @Test
    @DisplayName("defaultLocation — 오버라이드가 없으면 app.image-storage 값")
    void defaultLocation_configured() {
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        assertThat(new ImageStorage(props, repo, "db").defaultLocation()).isEqualTo(ImageLocation.DB);
    }
}
