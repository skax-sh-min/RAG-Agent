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
    @DisplayName("제목뿐인 청크는 제목으로 견주고, 코드 블록 안의 # 은 본문이다")
    void headingOnlyAndCode() {
        assertThat(ChunkMatch.pair(List.of("## 1. 부록"), List.of("## 4. 부록\n### 4.1 표")).from()).containsExactly(0);
        assertThat(ChunkMatch.key("```sh\n# 1. 주석\n```")).isNotEqualTo(ChunkMatch.key("```sh\n# 2. 주석\n```"));
    }

    @Test
    @DisplayName("빈 목록")
    void nothing() {
        assertThat(ChunkMatch.pair(List.of(), List.of(A)).from()).containsExactly(-1);
        assertThat(ChunkMatch.pair(List.of(A), List.of()).from()).isEmpty();
    }
}
