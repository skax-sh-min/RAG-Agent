package com.example.ragagent.editor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkMatchTest {

    private static final String A = "## 1. 설치\n자바를 깐다.\n경로를 잡는다.";
    private static final String B = "## 2. 설정\n포트는 8080 이다.\n스레드는 50 개다.";
    private static final String C = "## 3. 점검\n로그를 본다.\n오류가 없어야 한다.";

    @Test
    @DisplayName("제목의 번호만 바뀌었는가 — 본문과 코드의 숫자, 제목의 수준은 번호가 아니다")
    void onlyNumbersChanged() {
        String was = "## 1. 점검\n### 1.2 주간\n\n3.1 버전을 쓴다.\n```\n# 1.1 주석\n```";
        assertThat(ChunkMatch.renumbered(was, was.replace("### 1.2", "### 1.1"))).isTrue();
        assertThat(ChunkMatch.renumbered(was, was.replace("## 1. 점검", "## 2. 점검").replace("### 1.2", "### 2.2"))).isTrue();
        assertThat(ChunkMatch.renumbered(was + "  \n", was.replace("### 1.2", "### 1.1"))).as("끝의 공백").isTrue();
        assertThat(ChunkMatch.renumbered(was, was)).as("바뀐 것이 없다").isFalse();
        assertThat(ChunkMatch.renumbered(was, was.replace("주간", "월간"))).isFalse();
        assertThat(ChunkMatch.renumbered(was, was.replace("### 1.2", "#### 1.2"))).as("수준이 바뀌었다").isFalse();
        assertThat(ChunkMatch.renumbered(was, was.replace("3.1 버전", "3.2 버전"))).as("본문의 숫자").isFalse();
        assertThat(ChunkMatch.renumbered(was, was.replace("# 1.1 주석", "# 1.2 주석"))).as("코드의 숫자").isFalse();
        assertThat(ChunkMatch.renumbered(was, was.replace("3.1 버전을", "3.1  버전을"))).as("본문의 공백").isFalse();
    }

    @Test
    @DisplayName("앞에 장이 하나 생겨 번호와 순서가 밀려도 글이 같은 청크를 알아본다")
    void numbersAndPositionsDoNotMatter() {
        ChunkMatch.Result r = ChunkMatch.pair(List.of(A, B), List.of("## 1. 개요\n처음 읽는 글.", A.replace("1.", "2."), B.replace("2.", "3.") + "  \n"));

        assertThat(r.from()).containsExactly(-1, 0, 1);
        assertThat(r.whole()).containsExactly(false, true, true);
        assertThat(r.kept()).isEqualTo(2);
    }

    @Test
    @DisplayName("같은 글이 되풀이되면 앞의 것끼리 — 하나의 옛 청크를 둘이 나눠 갖지 않는다")
    void repeatedTextKeepsItsOrder() {
        String note = "### 1.1 참고\n없음";
        assertThat(ChunkMatch.pair(List.of(note, note), List.of(note, note, note)).from()).containsExactly(0, 1, -1);
    }

    @Test
    @DisplayName("이웃과 합쳐진 청크 — 옛 글이 모두 들어 있으면 내용이 바뀐 것이 아니다. 가장 많이 보탠 청크가 잇는다")
    void mergedChunkContinuesTheLargerOne() {
        ChunkMatch.Result r = ChunkMatch.pair(List.of(A, B), List.of(A + "\n\n" + B));

        assertThat(r.from()).containsExactly(1);
        assertThat(r.whole()).containsExactly(true);
    }

    @Test
    @DisplayName("둘로 나뉜 청크 — 글이 더 많이 남은 쪽이 잇고, 옛 글이 다 있지는 않다고 말한다")
    void splitChunkContinuesInTheLargerPiece() {
        ChunkMatch.Result r = ChunkMatch.pair(List.of("## 1. 설치\n짧은 줄.\n아주 길게 이어지는 두 번째 줄이다. 여기가 본론이다."),
                List.of("## 1. 설치\n짧은 줄.", "## 1. 설치\n아주 길게 이어지는 두 번째 줄이다. 여기가 본론이다."));

        assertThat(r.from()).containsExactly(-1, 0);
        assertThat(r.whole()).containsExactly(false, false);
    }

    @Test
    @DisplayName("상위 제목만 같은 청크는 잇지 않는다 — 분할기가 이웃마다 덧붙인 줄이다")
    void sharedParentHeadingsAreNotEnough() {
        assertThat(ChunkMatch.pair(List.of("## 1. 운영\n### 1.1 백업\n매일 밤에 뜬다."), List.of("## 1. 운영\n### 1.2 복구\n사본을 되돌린다.")).from()).containsExactly(-1);
    }

    @Test
    @DisplayName("옛 글의 절반이 안 되면 다른 청크다")
    void lessThanHalfIsAnotherChunk() {
        assertThat(ChunkMatch.pair(List.of("같은 줄.\n없어진 긴 줄이다.\n없어진 다른 긴 줄이다."), List.of("같은 줄.\n새로 쓴 줄.")).from()).containsExactly(-1);
        assertThat(ChunkMatch.pair(List.of(A, C), List.of(B)).from()).containsExactly(-1);
    }

    @Test
    @DisplayName("한 문장을 고쳐 쓴 청크 — 같은 줄이 없어도 제목이 같고 낱말이 절반 이상 남았으면 잇되, 내용은 바뀐 것이다")
    void rewrittenSentence() {
        String was = "## 메뉴\n왼쪽에서 업무를 고른다. 자주 쓰는 메뉴는 별표로 모아 둔다.";
        ChunkMatch.Result r = ChunkMatch.pair(List.of(was), List.of("## 메뉴\n왼쪽에서 업무를 고른다. 자주 쓰는 메뉴는 별표로 모은다. 검색으로도 찾는다."));
        assertThat(r.from()).containsExactly(0);
        assertThat(r.whole()).containsExactly(false);

        assertThat(ChunkMatch.pair(List.of(was), List.of("## 화면\n왼쪽에서 업무를 고른다. 자주 쓰는 메뉴는 별표로 모은다.")).from()).as("제목이 다르다").containsExactly(-1);
        assertThat(ChunkMatch.pair(List.of(was), List.of("## 메뉴\n위쪽 막대에 모두 모여 있다.")).from()).as("남은 낱말이 적다").containsExactly(-1);
        assertThat(ChunkMatch.pair(List.of("왼쪽에서 업무를 고른다. 끝."), List.of("왼쪽에서 업무를 고른다. 시작.")).from()).as("제목이 없으면 낱말만으로 잇지 않는다").containsExactly(-1);
    }

    @Test
    @DisplayName("제목뿐인 청크는 제목으로 견주고, 코드 블록 안의 # 은 본문이다")
    void headingOnlyAndCode() {
        assertThat(ChunkMatch.pair(List.of("## 1. 부록"), List.of("## 4. 부록\n### 4.1 표")).from()).containsExactly(0);
        assertThat(ChunkMatch.key("```sh\n# 1. 주석\n```")).isNotEqualTo(ChunkMatch.key("```sh\n# 2. 주석\n```"));
    }

    @Test
    @DisplayName("새 파일로 바꾼 문서의 그림 — 경로가 달라도 내용이 같으면 같은 글이고, 새로 쓴 설명은 보지 않는다. 그림이 바뀌었으면 내용이 바뀐 것이다")
    void imagesAreComparedByContent() {
        String was = "## 화면\n로그인 화면이다. 아이디를 넣는다.\n[이미지: images/aaaa/s1_img1.png]\n[이미지 설명: 로그인 창]\n| 단추 | [이미지: images/aaaa/s1_img2.png]<br>[이미지 설명: 확인] |";
        String now = "## 화면\n로그인 화면이다. 아이디를 넣는다.\n[이미지: images/bbbb/s2_img1.png]\n[이미지 설명: 아이디 입력란이 있는 화면]\n| 단추 | [이미지: images/bbbb/s2_img2.png] |";
        java.util.Map<String, String> same = java.util.Map.of("images/aaaa/s1_img1.png", "로그인", "images/bbbb/s2_img1.png", "로그인", "images/aaaa/s1_img2.png", "확인", "images/bbbb/s2_img2.png", "확인");
        java.util.Map<String, String> other = new java.util.HashMap<>(same);
        other.put("images/bbbb/s2_img1.png", "다른 화면");

        ChunkMatch.Result r = ChunkMatch.pair(List.of(was), List.of(now), same::get);
        assertThat(r.from()).containsExactly(0);
        assertThat(r.whole()).containsExactly(true);

        r = ChunkMatch.pair(List.of(was), List.of(now), other::get);
        assertThat(r.from()).containsExactly(0);
        assertThat(r.whole()).as("그림이 달라졌다").containsExactly(false);
    }

    @Test
    @DisplayName("빈 목록")
    void nothing() {
        assertThat(ChunkMatch.pair(List.of(), List.of(A)).from()).containsExactly(-1);
        assertThat(ChunkMatch.pair(List.of(A), List.of()).from()).isEmpty();
    }
}
