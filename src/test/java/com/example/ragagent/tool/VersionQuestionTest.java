package com.example.ragagent.tool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VersionQuestionTest {

    private static final List<String> VERSIONS = List.of("10.0", "9.0", "8.5", "사내판");

    private static VersionQuestion of(String q) {
        return VersionQuestion.of(q, VERSIONS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"9.0 과 10.0 의 차이는?", "10.0이랑 9.0이랑 뭐가 달라?", "9.0에서 10.0으로 오면서 바뀐 점 알려줘", "10.0 vs 9.0", "What changed between 9.0 and 10.0?", "9.0과 10.0을 비교해줘."})
    @DisplayName("두 버전의 차이를 묻는다 — 순서와 상관없이 낮은 버전이 앞이고, 주제는 없다")
    void bothVersions(String q) {
        assertThat(of(q)).isEqualTo(new VersionQuestion("9.0", "10.0", List.of()));
    }

    @Test
    @DisplayName("주제가 있으면 그 낱말을 남긴다")
    void topic() {
        assertThat(of("배치 스레드 설정이 9.0과 10.0에서 어떻게 달라졌어?").topic()).contains("배치", "스레드", "설정").noneMatch(t -> t.contains("달라"));
    }

    @Test
    @DisplayName("버전을 하나만 말하면 대화의 버전과, 같은 버전이면 바로 앞 버전과 견준다")
    void oneVersion() {
        VersionQuestion q = of("10.0에서 새로 생긴 기능은?");
        assertThat(q.left()).isNull();
        assertThat(q.against("8.5", VERSIONS).left()).isEqualTo("8.5");
        assertThat(q.against("10.0", VERSIONS).left()).isEqualTo("9.0");
        assertThat(of("8.5에서 바뀐 것").against("8.5", VERSIONS)).as("앞 버전이 없다").isNull();
        assertThat(of("9.0에서 바뀐 것").against("10.0", VERSIONS)).extracting(VersionQuestion::left, VersionQuestion::right).containsExactly("9.0", "10.0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0에서 포트를 변경하는 방법", "배치와 온라인의 차이는?", "19.0과 9.0.1 의 차이", "10.0 설치 방법", "9.0 과 10.0 중 어디에 설치하나?", "바뀐 설정 파일은 어디에 있나?"})
    @DisplayName("하는 법을 묻거나 버전 이름이 없는 질문은 아니다")
    void notAboutVersions(String q) {
        assertThat(of(q)).isNull();
    }

    @Test
    @DisplayName("버전이 하나뿐인 배포에서는 언제나 아니다")
    void singleVersion() {
        assertThat(VersionQuestion.of("9.0 과 10.0 의 차이는?", List.of("9.0"))).isNull();
    }
}
