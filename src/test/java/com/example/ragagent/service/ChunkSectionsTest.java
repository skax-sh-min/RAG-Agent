package com.example.ragagent.service;

import com.example.ragagent.model.UsedSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkSectionsTest {

    /** 분할기가 상위 제목과 앞 제목을 되풀이해 적은 실제 청크의 모양. */
    private static final String FILE_UTILS = """
            ## 26. 클래스: util.FileUtils

            ### 26.20 메서드: `toURLs(java.io.File[])`

            파일 배열을 URL 배열로 변환한다.

            #### 26.20.1 매개변수

            - `files` - 변환할 파일의 배열

            ### 26.21 메서드: `copyFileToDirectory(java.io.File,java.io.File)`

            ### 26.21 메서드: `copyFileToDirectory(java.io.File,java.io.File)`

            원본 파일을 지정한 디렉토리에 복사하고 파일의 날짜를 보존한다.

            #### 26.21.1 예외

            - `IOException` - 복사하는 동안 입출력 오류가 나면 던진다
            """;

    private static final String TO_URLS = "toURLs 는 파일 배열을 URL 배열로 변환합니다.";
    private static final String COPY = "copyFileToDirectory 는 원본 파일을 지정한 디렉토리에 복사합니다.";

    private static List<String> numbers(String text, Object chapter, String... answer) {
        return ChunkSections.used(text, chapter, List.of(answer)).stream().map(UsedSection::no).toList();
    }

    @Test
    @DisplayName("답변이 쓴 절만, 문서 순서로 — 되풀이된 제목은 새 절이 아니고, '매개변수' · '예외' 는 그 메서드의 것이다")
    void sectionsTheAnswerUsed() {
        assertThat(numbers(FILE_UTILS, "26.20", COPY)).containsExactly("26.21");
        assertThat(numbers(FILE_UTILS, "26.20", COPY, TO_URLS)).containsExactly("26.20", "26.21");
        assertThat(numbers(FILE_UTILS, "26.20", "복사하는 동안 입출력 오류가 나면 IOException 을 던집니다.")).containsExactly("26.21");
        assertThat(ChunkSections.used(FILE_UTILS, "26.20", List.of(COPY))).containsExactly(new UsedSection("26.21", "메서드: copyFileToDirectory(java.io.File,java.io.File)"));
    }

    @Test
    @DisplayName("한 장이 통째로 든 청크는 한 단계 더 들어간다")
    void oneChapterGoesOneLevelDeeper() {
        String text = "## 25. 엑셀 읽기\n### 25.1 개요\n엑셀 파일을 읽는 배치이다.\n### 25.2 핵심 코드\n핸들러의 readSheet 로 첫 시트를 레코드셋으로 읽는다.\n"
                + "## 25. 엑셀 읽기\n### 25.3 주의사항\n파일이 크면 메모리가 모자랄 수 있으니 나누어 읽는다.";
        assertThat(numbers(text, "25", "핸들러의 readSheet 로 첫 시트를 레코드셋으로 읽습니다.")).containsExactly("25.2");
        assertThat(numbers(text, "25", "파일이 크면 메모리가 모자랄 수 있으니 나누어 읽습니다.")).containsExactly("25.3");
    }

    @Test
    @DisplayName("번호는 제목의 글자가 아니라 장 번호에서 센다 — 앱에서 절을 더해 글자가 옛 번호인 문서, 번호를 쓰지 않는 문서")
    void numbersFollowTheChapterNumber() {
        assertThat(numbers(FILE_UTILS, "26.21", COPY)).as("앞에 절이 하나 생겼다").containsExactly("26.22");
        assertThat(numbers(FILE_UTILS, "27.20", COPY, TO_URLS)).as("앞에 장이 하나 생겼다").containsExactly("27.20", "27.21");
        String plain = FILE_UTILS.replaceAll("(?m)^(#+) [\\d.]+ ", "$1 ");
        assertThat(numbers(plain, "26.20", COPY)).containsExactly("26.21");
    }

    @Test
    @DisplayName("다음 장으로 넘어간 청크")
    void crossesIntoTheNextChapter() {
        String text = "### 2.9 백업\n매일 밤 데이터베이스를 떠 둔다.\n## 3. 복구\n### 3.1 순서\n서버를 멈추고 사본을 제자리에 놓는다.";
        assertThat(numbers(text, "2.9", "서버를 멈추고 사본을 제자리에 놓습니다.")).containsExactly("3.1");
        assertThat(numbers(text, "2.8", "서버를 멈추고 사본을 제자리에 놓습니다.")).as("글자가 옛 번호이고 처음 보는 상위 제목이면 세지 않는다").isEmpty();
    }

    @Test
    @DisplayName("가리지 못하면 비운다 — 장 번호가 없는 문서(PPTX), 제목이 없는 조각, 닮은 문장이 없는 답변, 코드 블록 안의 #")
    void saysNothingWhenItCannotTell() {
        assertThat(numbers(FILE_UTILS, "0", COPY)).isEmpty();
        assertThat(numbers(FILE_UTILS, null, COPY)).isEmpty();
        assertThat(numbers("이어지는 글이다. 원본 파일을 지정한 디렉토리에 복사한다.", "26.20", COPY)).isEmpty();
        assertThat(numbers(FILE_UTILS, "26.20", "오늘은 날씨가 맑고 바람이 붑니다.")).isEmpty();
        assertThat(numbers(FILE_UTILS, "26.20")).isEmpty();
        String code = "### 1.1 실행\n스크립트를 돌린다.\n```sh\n### 1.2 가짜 제목\n원본 파일을 지정한 디렉토리에 복사한다\n```";
        assertThat(numbers(code, "1.1", COPY)).containsExactly("1.1");
    }

    @Test
    @DisplayName("스친 문장 하나로 절을 늘리지 않고, 셋까지만 보인다")
    void limits() {
        StringBuilder text = new StringBuilder();
        String[] body = {"가나다라 마바사 서버의 포트를 연다", "로그 파일을 날짜별로 나누어 남긴다", "스레드 풀의 크기를 오십으로 잡는다", "캐시 메모리를 주기마다 초기화한다", "권한이 없는 사용자는 거절한다"};
        for (int i = 0; i < body.length; i++) text.append("### 1.").append(i + 1).append(" 절").append(i).append('\n').append(body[i]).append(".\n");
        assertThat(numbers(text.toString(), "1.1", body[0], body[1], body[2], body[3])).hasSize(3);
        assertThat(numbers(text.toString(), "1.1", body[0], body[0] + " 그리고 " + body[0], body[0] + " 또 " + body[0] + " 한 번 더 " + body[0], body[4])).containsExactly("1.1");
    }

    @Test
    @DisplayName("큰 절과 그 안의 절을 함께 썼으면 큰 절만 적는다")
    void parentCoversItsChildren() {
        String text = "### 11.7 메서드: `sendTalk(String)`\n알림 메시지를 카카오톡으로 보낸다. 실패하면 문자로 바꾸어 보낸다.\n#### 11.7.1 매개변수\n- `phone` 받는 사람의 휴대전화 번호를 하이픈 없이 적는다";
        assertThat(numbers(text, "11.7", "알림 메시지를 카카오톡으로 보내고 실패하면 문자로 바꾸어 보냅니다.", "phone 에는 받는 사람의 휴대전화 번호를 하이픈 없이 적습니다.")).containsExactly("11.7");
        assertThat(numbers(text, "11.7", "phone 에는 받는 사람의 휴대전화 번호를 하이픈 없이 적습니다.")).containsExactly("11.7.1");
    }

    @Test
    @DisplayName("밀린 만큼 되돌린 번호 — 같은 장의 절만 밀리고, 두 자리가 넘게 달라졌으면 알 수 없다")
    void before() {
        assertThat(ChunkSections.before("2.1.6", "2.1.4", "2.1.3")).isEqualTo("2.1.5");
        assertThat(ChunkSections.before("2.1.6.1", "2.1.4", "2.1.3")).isEqualTo("2.1.5.1");
        assertThat(ChunkSections.before("2.2", "2.1.4", "2.1.3")).as("다음 절은 밀리지 않았다").isEqualTo("2.2");
        assertThat(ChunkSections.before("4.1", "3.9", "2.9")).as("앞에 장이 생기면 뒤의 장이 모두 밀린다").isEqualTo("3.1");
        assertThat(ChunkSections.before("3.2", "3.1", "2.2")).isNull();
        assertThat(ChunkSections.before("3.2", "3.1", "3.1.1")).isNull();
    }
}
