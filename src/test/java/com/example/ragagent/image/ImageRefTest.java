package com.example.ragagent.image;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ImageRefTest {

    @Test
    @DisplayName("parse — 조각 둘은 디스크, images/db/ 로 시작하는 조각 셋은 DB")
    void parse_locationFromShape() {
        assertThat(ImageRef.parse("images/abcd1234abcd1234/p1_1.png"))
                .contains(ImageRef.local("abcd1234abcd1234", "p1_1.png"));
        assertThat(ImageRef.parse("images/db/abcd1234abcd1234/p1_1.png"))
                .contains(ImageRef.db("abcd1234abcd1234", "p1_1.png"));
        // 디스크에 db 라는 폴더가 있어도 조각이 둘이면 디스크다
        assertThat(ImageRef.parse("images/db/x.png")).contains(ImageRef.local("db", "x.png"));
        // 옛 배치(images/{docId}/ — 파일 이름이 들어간다)는 디스크 쪽에서 받는다
        assertThat(ImageRef.parse("images/보고서 v2.docx_1a2b3c4d/img1.png")).isPresent();
    }

    @Test
    @DisplayName("parse — 경로 탈출·빈 조각·다른 모양은 읽지 않는다")
    void parse_rejectsUnsafeOrForeign() {
        assertThat(ImageRef.parse(null)).isEmpty();
        assertThat(ImageRef.parse("images/../etc/passwd")).isEmpty();
        assertThat(ImageRef.parse("images/a/../b.png")).isEmpty();
        assertThat(ImageRef.parse("images/a\\b/c.png")).isEmpty();
        assertThat(ImageRef.parse("images//c.png")).isEmpty();
        assertThat(ImageRef.parse("images/db/../x/y.png")).isEmpty();
        assertThat(ImageRef.parse("images/db/한글/y.png")).isEmpty();   // DB 키는 좁게
        assertThat(ImageRef.parse("docs/a/b.png")).isEmpty();
        assertThat(ImageRef.parse("images/a/b/c/d.png")).isEmpty();
    }

    @Test
    @DisplayName("path·withLocation·url — 같은 dir·file 에 db/ 한 조각만 다르다")
    void path_roundTrip() {
        ImageRef local = ImageRef.local("abcd", "p1.png");
        assertThat(local.path()).isEqualTo("images/abcd/p1.png");
        assertThat(local.withLocation(ImageLocation.DB).path()).isEqualTo("images/db/abcd/p1.png");
        assertThat(local.withLocation(ImageLocation.DB).withLocation(ImageLocation.LOCAL)).isEqualTo(local);
        assertThat(local.withLocation(ImageLocation.DB).url()).isEqualTo("/api/v1/images/db/abcd/p1.png");
        assertThat(ImageRef.parse(local.withLocation(ImageLocation.DB).path())).contains(ImageRef.db("abcd", "p1.png"));
    }

    @Test
    @DisplayName("relocateMarkers — 그 dir 의 마커만 바꾸고 설명·다른 문서의 그림·마커 밖 글자는 그대로")
    void relocateMarkers_onlyThatDocument() {
        String text = """
                본문 images/abcd/p1.png 은 마커가 아니다
                [이미지: images/abcd/p1.png]
                [이미지 설명: images/abcd/ 라는 글자]
                [이미지(변환불가): images/abcd/f.emf]
                [이미지: images/other/p1.png]
                [이미지: images/db/abcd/p2.png]
                """;
        String moved = ImageRef.relocateMarkers(text, "abcd", ImageLocation.DB);
        assertThat(moved).isEqualTo("""
                본문 images/abcd/p1.png 은 마커가 아니다
                [이미지: images/db/abcd/p1.png]
                [이미지 설명: images/abcd/ 라는 글자]
                [이미지(변환불가): images/db/abcd/f.emf]
                [이미지: images/other/p1.png]
                [이미지: images/db/abcd/p2.png]
                """);
        // 되돌리면 원래와 같다(p2 는 처음부터 DB 였으므로 디스크 쪽으로 간다)
        assertThat(ImageRef.relocateMarkers(moved, "abcd", ImageLocation.LOCAL))
                .isEqualTo(text.replace("images/db/abcd/p2.png", "images/abcd/p2.png"));
        // 바꿀 것이 없으면 같은 인스턴스
        assertThat(ImageRef.relocateMarkers(text, "none", ImageLocation.DB)).isSameAs(text);
    }

    @Test
    @DisplayName("relocatePathList — image_paths 의 쉼표 목록에서 그 dir 만")
    void relocatePathList() {
        assertThat(ImageRef.relocatePathList("images/abcd/p1.png,images/other/p2.png,images/abcd/p3.png",
                "abcd", ImageLocation.DB))
                .isEqualTo("images/db/abcd/p1.png,images/other/p2.png,images/db/abcd/p3.png");
        assertThat(ImageRef.relocatePathList("images/db/abcd/p1.png", "abcd", ImageLocation.LOCAL))
                .isEqualTo("images/abcd/p1.png");
        assertThat(ImageRef.relocatePathList("", "abcd", ImageLocation.DB)).isEmpty();
    }

    @Test
    @DisplayName("markerRefs — 본문 속 두 위치의 그림이 섞여 있어도 각각 읽는다")
    void markerRefs_mixed() {
        assertThat(ImageRef.markerRefs("[이미지: images/abcd/p1.png] 그리고 [이미지: images/db/abcd/p2.png] [이미지: http://x/y.png]"))
                .containsExactly(ImageRef.local("abcd", "p1.png"), ImageRef.db("abcd", "p2.png"));
    }

    @Test
    @DisplayName("ImageLocation.parse — db 만 DB, 나머지(빈 값·오타)는 local")
    void locationParse() {
        assertThat(ImageLocation.parse("db")).isEqualTo(ImageLocation.DB);
        assertThat(ImageLocation.parse(" DB ")).isEqualTo(ImageLocation.DB);
        assertThat(ImageLocation.parse("local")).isEqualTo(ImageLocation.LOCAL);
        assertThat(ImageLocation.parse("database")).isEqualTo(ImageLocation.LOCAL);
        assertThat(ImageLocation.parse(null)).isEqualTo(ImageLocation.LOCAL);
    }
}
