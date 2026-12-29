package com.example.ragagent.editor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 다른 버전의 같은 문서를 찾는 재료 — 번호와 맨 위 제목은 신원이 아니다 (DOCUMENT_VERSION_DESIGN §7.1). */
class HeadingPathsTest {

    @Test
    @DisplayName("번호 · 강조 · 대소문자를 걷고 상위 제목을 이어 붙인다. 코드 블록 안의 # 은 제목이 아니다")
    void paths() {
        assertThat(HeadingPaths.of("""
                # 안내서
                ## 1. 설치
                ### 1.1 **필수** 조건
                ```bash
                # 주석이지 제목이 아니다
                ```
                ### 1.2 `Setup`  실행
                ## 2) 점검
                """)).containsExactly("설치", "설치 > 필수 조건", "설치 > setup 실행", "점검");
    }

    @Test
    @DisplayName("맨 위 제목이 바뀌어도, 앞에 챕터가 늘어 번호가 모두 밀려도 같은 경로다")
    void titleAndNumbersDoNotMatter() {
        String v9 = "# NEXCORE 9.0 개발가이드\n## 1. 설치\n### 1.1 조건\n## 2. 점검\n";
        String v10 = "# NEXCORE 10.0 개발 안내\n## 1. 달라진 점\n## 2. 설치\n### 2.1 조건\n## 3. 점검\n";
        assertThat(HeadingPaths.of(v10)).containsAll(HeadingPaths.of(v9)).hasSize(4);
    }

    @Test
    @DisplayName("맨 위 수준의 제목이 여럿이면 문서 제목이 아니라 챕터다 — 빼지 않는다")
    void severalTopHeadings() {
        assertThat(HeadingPaths.of("# 설치\n## 조건\n# 점검\n")).containsExactly("설치", "설치 > 조건", "점검");
        assertThat(HeadingPaths.of("머리말\n## 개요\n# 설치\n")).as("첫 제목이 맨 위 수준이 아니다").containsExactly("개요", "설치");
    }

    @Test
    @DisplayName("소제목이 없으면 빈 집합 — 제목 하나로 두 문서를 같다고 하지 않는다")
    void nothingToCompare() {
        assertThat(HeadingPaths.of("# 안내서\n본문\n")).isEmpty();
        assertThat(HeadingPaths.of("본문뿐이다")).isEmpty();
        assertThat(HeadingPaths.of("")).isEmpty();
    }
}
