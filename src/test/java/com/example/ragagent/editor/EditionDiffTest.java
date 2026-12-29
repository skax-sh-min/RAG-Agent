package com.example.ragagent.editor;

import com.example.ragagent.editor.EditionDiff.Change;
import com.example.ragagent.editor.EditionDiff.Piece;
import com.example.ragagent.editor.EditionDiff.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

class EditionDiffTest {

    private static final String RAW = """
            # 가이드 v1

            머리말이다.

            ## 1. 설치

            자바를 깐다.
            경로를 잡는다.

            ## 2. 설정

            포트는 8080 이다.

            ### 2.1 참고

            없음

            ## 3. 실행

            [이미지: images/old/a.png]
            스크립트를 돌린다.
            """;

    /** 교정하고 번호를 붙이고 그림 설명을 넣은 지금 MD. */
    private static final String NOW = """
            # 가이드 v1

            머리말입니다.

            ## 1 설치

            1. 자바를 깐다.
            2. 경로를 잡는다.

            ## 2 설정

            포트는 `8080` 이다.

            ### 2.1 참고

            없음

            ## 3 실행

            [이미지: images/old/a.png]
            [이미지 설명: 실행 화면]

            스크립트를 돌린다.
            """;

    private static final UnaryOperator<String> SAME_PICTURE = p -> p.substring(p.lastIndexOf('/') + 1);

    private static Result compare(String oldRaw, String now, String imported, String newRaw) {
        return EditionDiff.compare(MdLines.split(oldRaw), MdLines.split(now), imported == null ? null : MdLines.split(imported), MdLines.split(newRaw), SAME_PICTURE);
    }

    /** 새 원본의 글을 교정 없이 얹은 MD. */
    private static String applied(String now, Result r) {
        List<String> lines = MdLines.split(now);
        return String.join("\n", EditPlannerTest.applied(lines, r.hunks(lines, r.pieces().stream().map(Piece::lines).toList(), p -> false)));
    }

    private static List<String> sections(Result r, Change c) {
        return r.pieces().stream().filter(p -> p.change() == c && p.count() > 0).map(Piece::heading).toList();
    }

    @Test
    @DisplayName("번호와 그림 경로만 다른 새 판 — 바뀐 것이 없고 지금 MD 의 교정과 그림 설명이 그대로 남는다")
    void numbersAndPicturePathsAreNotChanges() {
        String next = RAW.replace("## 1. 설치", "## 4. 설치").replace("images/old/", "images/new/");

        Result r = compare(RAW, NOW, null, next);

        assertThat(r.pieces()).isEmpty();
        assertThat(r.same()).isEqualTo(6);
        assertThat(applied(NOW, r)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("바뀐 절만 새 원본의 글로 — 나머지는 교정된 글을 둔다")
    void onlyTheChangedSection() {
        Result r = compare(RAW, NOW, null, RAW.replace("8080", "9090"));

        assertThat(sections(r, Change.CHANGED)).containsExactly("설정");
        assertThat(applied(NOW, r)).isEqualTo(NOW.replace("포트는 `8080` 이다.", "포트는 9090 이다.").replace("## 2 설정", "## 2. 설정"));
    }

    @Test
    @DisplayName("그림의 내용이 바뀌면 그 절이 바뀐 것이다")
    void anotherPicture() {
        Result r = compare(RAW, NOW, null, RAW.replace("a.png", "b.png"));

        assertThat(sections(r, Change.CHANGED)).containsExactly("실행");
    }

    @Test
    @DisplayName("생긴 장은 그 자리에 넣고 없어진 절은 뺀다")
    void addedAndRemoved() {
        String chapter = "## 준비\n\n계정을 만든다.\n\n### 권한\n\n관리자\n\n";
        String next = RAW.replace("## 1. 설치", chapter + "## 1. 설치").replace("### 2.1 참고\n\n없음\n\n", "");

        Result r = compare(RAW, NOW, null, next);

        assertThat(sections(r, Change.ADDED)).containsExactly("준비");
        assertThat(r.count(Change.ADDED)).isEqualTo(2);
        assertThat(sections(r, Change.REMOVED)).containsExactly("참고");
        assertThat(applied(NOW, r)).isEqualTo(NOW.replace("## 1 설치", chapter + "## 1 설치").replace("### 2.1 참고\n\n없음\n\n", ""));
    }

    @Test
    @DisplayName("자리만 옮긴 절은 새 원본이 아니라 지금 MD 의 글을 옮긴다")
    void movedSectionKeepsItsText() {
        String install = "## 1. 설치\n\n자바를 깐다.\n경로를 잡는다.\n\n";
        Result r = compare(RAW, NOW, null, RAW.replace(install, "") + "\n" + install);

        assertThat(sections(r, Change.MOVED)).containsExactly("설치");
        assertThat(sections(r, Change.REMOVED)).isEmpty();
        assertThat(applied(NOW, r).strip()).endsWith("## 1 설치\n\n1. 자바를 깐다.\n2. 경로를 잡는다.");
    }

    @Test
    @DisplayName("제목만 고친 절은 지우고 새로 만든 것이 아니라 바뀐 것이다")
    void renamedHeading() {
        Result r = compare(RAW, NOW, null, RAW.replace("# 가이드 v1", "# 가이드 v2").replace("설정", "환경 설정"));

        assertThat(sections(r, Change.CHANGED)).containsExactly("가이드 v2", "환경 설정");
        assertThat(sections(r, Change.REMOVED)).isEmpty();
    }

    @Test
    @DisplayName("앱에서 고친 절 — 원본이 그대로면 고친 글이 따라오고, 원본도 바뀌었으면 고친 절이라고 알린다")
    void editedInTheApp() {
        String edited = NOW.replace("2. 경로를 잡는다.", "2. 경로는 /opt 다.").replace("포트는 `8080` 이다.", "포트는 `8080` 이다(사내는 80).");

        Result r = compare(RAW, edited, NOW, RAW.replace("8080", "9090"));

        assertThat(applied(edited, r)).contains("2. 경로는 /opt 다.");
        assertThat(r.pieces()).singleElement().satisfies(p -> assertThat(p.edited()).isTrue());
        assertThat(compare(RAW, NOW, NOW, RAW.replace("8080", "9090")).pieces()).singleElement().satisfies(p -> assertThat(p.edited()).isFalse());
    }

    @Test
    @DisplayName("가져온 때의 글이 없으면 고쳤는지 모른다고 한다 — 교정이 고친 것일 수도 있다")
    void unknownWithoutTheImportedText() {
        assertThat(compare(RAW, NOW, null, RAW.replace("8080", "9090")).pieces()).singleElement().satisfies(p -> assertThat(p.edited()).isNull());
        assertThat(compare(RAW, RAW, null, RAW.replace("8080", "9090")).pieces()).singleElement().satisfies(p -> assertThat(p.edited()).isFalse());
    }

    @Test
    @DisplayName("교정이 제목 하나를 잃은 문서 — 같은 제목이 여럿이어도 짝이 밀리지 않는다")
    void lostHeadingDoesNotShiftTheOthers() {
        String raw = "# 문서\n\n## 가\n\n### 참고\n\n첫째\n\n## 나\n\n### 참고\n\n둘째\n\n## 다\n\n### 참고\n\n셋째\n";
        String now = raw.replace("## 가\n\n### 참고\n\n첫째", "## 가\n\n참고: 첫째");

        Result r = compare(raw, now, null, raw.replace("둘째", "둘째 고침"));

        assertThat(applied(now, r)).isEqualTo(now.replace("둘째", "둘째 고침"));
    }

    @Test
    @DisplayName("코드 블록 안의 # 은 절이 아니다")
    void hashInsideACodeBlock() {
        String raw = "# 문서\n\n## 스크립트\n\n```sh\n# 설정\nexport A=1\n```\n\n## 끝\n\n.\n";

        Result r = compare(raw, raw, null, raw.replace("A=1", "A=2"));

        assertThat(sections(r, Change.CHANGED)).containsExactly("스크립트");
        assertThat(applied(raw, r)).isEqualTo(raw.replace("A=1", "A=2"));
    }

    @Test
    @DisplayName("교정이 없던 문서를 아무렇게나 고쳐도 얹은 결과는 새 원본과 같은 글이다")
    void appliedEqualsTheNewSource() {
        for (int seed = 0; seed < 400; seed++) {
            Random r = new Random(seed);
            List<String> was = document(r, 3 + r.nextInt(12));
            List<String> next = revised(was, r);
            String a = String.join("\n\n", was) + "\n";
            String b = String.join("\n\n", next) + "\n";

            Result d = compare(a, a, a, b);

            assertThat(words(applied(a, d))).as("seed " + seed).isEqualTo(words(b));
        }
    }

    static List<String> document(Random r, int n) {
        List<String> out = new ArrayList<>(List.of("# 문서"));
        for (int i = 0; i < n; i++) {
            String title = r.nextInt(4) == 0 ? "참고" : "절 " + r.nextInt(100);
            out.add("#".repeat(2 + r.nextInt(3)) + " " + title + (r.nextInt(5) == 0 ? "" : "\n\n글 " + r.nextInt(1000) + "\n글 " + r.nextInt(1000)));
        }
        return out;
    }

    static List<String> revised(List<String> was, Random r) {
        List<String> out = new ArrayList<>(was);
        for (int k = r.nextInt(5); k >= 0; k--) {
            int i = r.nextInt(out.size());
            switch (r.nextInt(5)) {
                case 0 -> out.add(i, "## 새 절 " + r.nextInt(100) + "\n\n새 글 " + r.nextInt(1000));
                case 1 -> { if (out.size() > 1) out.remove(i); }
                case 2 -> out.set(i, out.get(i) + "\n덧붙인 글 " + r.nextInt(1000));
                case 3 -> out.add(r.nextInt(out.size()), out.remove(i));
                default -> out.set(i, out.get(i).replaceFirst("(?m)^(#+) ", "$1 고친 "));
            }
        }
        return out;
    }

    private static List<String> words(String md) {
        return MdLines.split(md).stream().filter(l -> !l.isBlank()).map(MdLines::norm).toList();
    }
}
