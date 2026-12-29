package com.example.ragagent.service;

import com.example.ragagent.model.MetaKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PromptDocTextTest {

    private static Document chunk(String chapter, String heading, String text) {
        return new Document("c1", text, Map.of(MetaKey.FILENAME, "guide.docx", MetaKey.CHAPTER_NO, chapter, MetaKey.HEADING, heading));
    }

    @Test
    @DisplayName("앱이 매긴 제목 번호를 떼고 이름은 남긴다 — 덧붙은 상위 제목과 한 청크에 든 다른 절도")
    void stripsEveryHeadingOfTheChunk() {
        Document d = chunk("2.1.3", "2.1.3 필드 선언", "## 2. 코딩\n### 2.1 클래스\n#### 2.1.3 필드 선언\n본문 2.1.3\n#### 2.1.4 메소드 선언\n본문");
        assertThat(PromptDocText.of(d, false)).isEqualTo("## 코딩\n### 클래스\n#### 필드 선언\n본문 2.1.3\n#### 메소드 선언\n본문");
        assertThat(PromptDocText.of(d, true)).contains("#### 2.1.3 필드 선언");
    }

    @Test
    @DisplayName("앱에서 절을 더해 장 번호만 밀린 문서 — 제목의 글자가 한 자리 달라도 앱의 번호다")
    void stripsNumbersLeftBehindByAnEdit() {
        assertThat(PromptDocText.of(chunk("2.1.4", "2.1.3 필드 선언", "#### 2.1.3 필드 선언\n본문"), false)).startsWith("#### 필드 선언");
        assertThat(PromptDocText.of(chunk("3.1.3", "2.1.3 필드 선언", "#### 2.1.3 필드 선언\n본문"), false)).startsWith("#### 필드 선언");
    }

    @Test
    @DisplayName("맨 위 제목에서 시작하는 청크 — 메타데이터의 제목에 번호가 없어도 글 안의 제목으로 안다")
    void chunkThatStartsAtTheTitle() {
        assertThat(PromptDocText.of(chunk("1", "개발 가이드", "# 개발 가이드\n머리말\n## 1. 개요\n본문"), false)).isEqualTo("# 개발 가이드\n머리말\n## 개요\n본문");
    }

    @ParameterizedTest
    @ValueSource(strings = {"### 404 Not Found", "### 9.0 변경 사항", "### 8.5 변경 사항", "## 2026 계획", "### 1) 준비", "#### 1.2 두 자리"})
    @DisplayName("제목의 내용인 숫자는 떼지 않는다")
    void keepsNumbersThatAreContent(String heading) {
        assertThat(PromptDocText.of(chunk("3.2", heading.replaceFirst("^#+ ", ""), heading + "\n본문"), false)).startsWith(heading);
    }

    @Test
    @DisplayName("번호가 붙은 문서에서도 앱의 모양이 아닌 숫자는 남는다")
    void keepsContentNumbersInANumberedDocument() {
        assertThat(PromptDocText.of(chunk("3.2", "3.2 404 Not Found", "### 3.2 404 Not Found\n본문"), false)).startsWith("### 404 Not Found");
    }

    @Test
    @DisplayName("슬라이드의 제목 번호는 작성자가 쓴 것이고(장 번호 0), 코드 블록 안의 # 은 제목이 아니다")
    void leavesSlidesAndCodeAlone() {
        assertThat(PromptDocText.of(chunk("0", "1. 온라인 거래 로그", "## 1. 온라인 거래 로그\n본문"), false)).startsWith("## 1. 온라인");
        assertThat(PromptDocText.of(chunk("1", "1. 설정", "## 1. 설정\n```sh\n## 1. 주석\n```"), false)).isEqualTo("## 설정\n```sh\n## 1. 주석\n```");
        assertThat(PromptDocText.of(new Document("x", "## 1. 설정", Map.of()), false)).isEqualTo("## 1. 설정");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.1.3 알려줘", "2.1절 요약해줘", "3장 내용이 뭐야", "3 장은?", "챕터 3 설명", "섹션 2.1", "§4 는?", "몇 장에 나와?", "어느 절에 있어?", "목차 보여줘", "Summarize section 2.1",
            "Which chapter covers logging?"})
    @DisplayName("번호로 묻거나 번호를 묻는 질문")
    void questionsByNumber(String question) {
        assertThat(PromptDocText.asksByNumber(question)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"포트는 8080 인가요?", "9.0 에서 바뀐 점은?", "타임아웃 30초로 바꾸려면?", "절차를 알려줘", "Java 21 지원해?", "배치 3개를 동시에 돌리려면"})
    @DisplayName("숫자가 있어도 절의 번호가 아닌 질문")
    void otherQuestions(String question) {
        assertThat(PromptDocText.asksByNumber(question)).isFalse();
    }
}
