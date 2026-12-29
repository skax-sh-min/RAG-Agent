package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EditionImagesTest {

    private static final String OLD = "[이미지: images/old1/a.png]\n[이미지: images/old1/gone.png]";
    private static final String NOW = "[이미지: images/old1/a.png]\n[이미지 설명: 구성도]\n\n[이미지: images/chunks/up.png]\n\n[이미지: images/old1/gone.png]";
    private static final String NEW = "[이미지: images/new1/x.png]\n[이미지: images/new1/y.png]";

    @TempDir Path data;
    private ImageStorage storage;
    private Path staged;

    @BeforeEach
    void files() throws Exception {
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(data.toString());
        storage = ImageStorage.localOnly(props);
        write("images/old1/a.png", "가");
        write("images/old1/gone.png", "나");
        write("images/chunks/up.png", "다");
        staged = data.resolve("stage/images/new1");
        write("stage/images/new1/x.png", "가");
        write("stage/images/new1/y.png", "라");
    }

    private void write(String path, String content) throws Exception {
        Path p = data.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    private EditionImages images(ImageLocation target) {
        return new EditionImages(storage, staged, "new1", target, null, OLD, NOW, NEW);
    }

    @Test
    @DisplayName("내용이 같으면 같은 그림이다 — 견줄 때는 이전 경로로, 저장할 때는 새 문서의 경로로")
    void samePictureByContent() {
        EditionImages x = images(ImageLocation.DB);

        assertThat(x.key("images/new1/x.png")).isEqualTo(x.key("images/old1/a.png")).isNotEqualTo(x.key("images/new1/y.png"));
        assertThat(x.toBase(NEW)).isEqualTo("[이미지: images/old1/a.png]\n[이미지: images/new1/y.png]");
        assertThat(x.toNew("[이미지: images/old1/a.png] [이미지: images/new1/y.png] [이미지: images/chunks/up.png]"))
                .isEqualTo("[이미지: images/db/new1/x.png] [이미지: images/db/new1/y.png] [이미지: images/chunks/up.png]");
        assertThat(x.listToNew("images/old1/a.png,images/chunks/up.png")).isEqualTo("images/db/new1/x.png,images/chunks/up.png");
    }

    @Test
    @DisplayName("이전 판이 갖고 있던 설명은 같은 그림에만 붙인다")
    void descriptionsFollowThePicture() {
        assertThat(images(ImageLocation.LOCAL).described(NEW)).isEqualTo("[이미지: images/new1/x.png]\n[이미지 설명: 구성도]\n[이미지: images/new1/y.png]");
    }

    @Test
    @DisplayName("새 원본에 없는 이전 판의 그림은 새 문서의 것으로 옮겨 담는다 — 이전 판을 지워도 남는다")
    void bringsPicturesTheNewSourceLacks() throws Exception {
        EditionImages x = images(ImageLocation.LOCAL);

        x.bring("old1", NOW);

        assertThat(staged.resolve("gone.png")).hasContent("나");
        assertThat(x.toNew(NOW)).contains("[이미지: images/new1/x.png]", "[이미지: images/new1/gone.png]", "[이미지: images/chunks/up.png]").doesNotContain("old1");
    }

    @Test
    @DisplayName("앱에서 내용을 바꾼 그림 — 원본끼리 견줘 같은 그림으로 알아보고, 바꾼 내용을 새 문서에도 담는다")
    void overwrittenPicture() throws Exception {
        storage.overwrite(ImageRef.local("old1", "a.png"), "고친 그림".getBytes());
        EditionImages x = images(ImageLocation.LOCAL);

        assertThat(x.toBase(NEW)).startsWith("[이미지: images/old1/a.png]");
        x.bring("old1", NOW);

        assertThat(staged.resolve("x.png")).hasContent("고친 그림");
        assertThat(x.originals()).containsOnlyKeys("x.png");
        storage.saveOriginals("new1", x.originals());
        assertThat(storage.original(ImageRef.local("new1", "x.png"))).hasValue("가".getBytes());
    }
}
