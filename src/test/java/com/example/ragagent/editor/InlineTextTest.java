package com.example.ragagent.editor;

import com.example.ragagent.editor.InlineText.Span;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** 글자 모양 ↔ MD — 기대값은 화면이 쓰는 marked(9.1.4 에서 확인, 18.4.1 에서 같은 결과)에 예문을 넣어 확인한 것이다(DOCUMENT_EDITOR_DESIGN 부록 A.4). */
class InlineTextTest {

    private static Span s(String t, String style) {
        return new Span(t, style.contains("b"), style.contains("i"), style.contains("u"), style.contains("c"), null, null);
    }

    private static List<Span> read(String md) {
        return InlineText.parse(md).spans();
    }

    @Test
    @DisplayName("한글 조사가 바로 붙어도 굵게·기울임·밑줄을 읽는다")
    void readsStyles() {
        assertThat(read("값은 **굵게**은")).containsExactly(s("값은 ", ""), s("굵게", "b"), s("은", ""));
        assertThat(read("값은 *기울임*은")).containsExactly(s("값은 ", ""), s("기울임", "i"), s("은", ""));
        assertThat(read("값은 <u>밑줄</u>은")).containsExactly(s("값은 ", ""), s("밑줄", "u"), s("은", ""));
        assertThat(read("<u>***셋***</u>은")).containsExactly(s("셋", "biu"), s("은", ""));
        assertThat(read("`a_b*c`를")).containsExactly(s("a_b*c", "c"), s("를", ""));
    }

    @Test
    @DisplayName("화면에서 글자로 나오는 표시는 글자로 읽는다 — 조사 앞의 _ 와 문장부호 뒤의 **")
    void unrenderedMarksAreText() {
        assertThat(read("값은 _기울임_은")).containsExactly(s("값은 _기울임_은", ""));
        assertThat(read("값은 **포트(기본)**은")).containsExactly(s("값은 **포트(기본)**은", ""));
        assertThat(read("snake_case_name 과 3 * 4")).containsExactly(s("snake_case_name 과 3 * 4", ""));
    }

    @Test
    @DisplayName("_ 로 쓴 기울임은 고치지 않는 한 _ 로 다시 쓴다")
    void keepsUnderscoreMark() {
        String md = "이 값은 _선택_ 입니다";
        assertThat(read(md)).extracting(Span::i).containsExactly(false, true, false);
        assertThat(InlineText.write(read(md))).isEqualTo(md);
    }

    @Test
    @DisplayName("쓰기 — 끝의 문장부호와 공백은 표시 밖으로 빼고, 밑줄은 가장 바깥에 둔다")
    void writesRenderableMarks() {
        assertThat(InlineText.write(List.of(s("포트(기본)", "b"), s("은", "")))).isEqualTo("**포트(기본**)은");
        assertThat(InlineText.write(List.of(s("은", ""), s("(값)", "b")))).isEqualTo("은(**값)**");
        assertThat(InlineText.write(List.of(s("굵게 ", "b"), s("은", "")))).isEqualTo("**굵게** 은");
        assertThat(InlineText.write(List.of(s("둘", "bu"), s("은", "")))).isEqualTo("<u>**둘**</u>은");
        assertThat(InlineText.write(List.of(s("포트(기본)", "u"), s("은", "")))).isEqualTo("<u>포트(기본)</u>은");
    }

    @Test
    @DisplayName("사용자가 친 * 나 < 가 모양으로 읽힐 때만 역슬래시로 막는다")
    void escapesOnlyWhenNeeded() {
        assertThat(InlineText.write(List.of(s("3 * 4 = 12", "")))).isEqualTo("3 * 4 = 12");
        String md = InlineText.write(List.of(s("*별표*는 글자다", "")));
        assertThat(md).isEqualTo("\\*별표\\*는 글자다");
        assertThat(read(md)).containsExactly(s("*별표*는 글자다", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "**가** 와 *나* 와 `다`", "[안내](https://example.com/a) 참고", "**가*나*다**", "한 줄\n다음 줄",
            "<u>가 **나** 다</u>", "a*b", "(**기본**)", "C:\\temp\\nexcore"})
    @DisplayName("읽어서 다시 쓰면 글자까지 같다")
    void roundTrips(String md) {
        assertThat(InlineText.parse(md).exact()).isTrue();
        assertThat(InlineText.write(read(md))).isEqualTo(md);
    }

    @ParameterizedTest
    @ValueSource(strings = {"짝 없는 `백틱", "<br>줄", "List<String> 값", "``두 겹``", "![그림](a.png)", "<u>안 닫힘"})
    @DisplayName("다 나타내지 못하는 모양은 exact 가 거짓이다")
    void inexact(String md) {
        assertThat(InlineText.parse(md).exact()).isFalse();
    }

    @Test
    @DisplayName("어떤 모양 조합을 써도 다시 읽으면 글자는 그대로다")
    void neverLosesText() {
        String[] texts = {"가", "나(다)", " 라 ", "*", "마`바", "_", "사."};
        String[] styles = {"", "b", "i", "u", "bi", "bu", "iu", "biu", "c"};
        Random r = new Random(7);
        for (int n = 0; n < 3_000; n++) {
            List<Span> in = new ArrayList<>();
            for (int k = 0; k < 1 + r.nextInt(5); k++) in.add(s(texts[r.nextInt(texts.length)], styles[r.nextInt(styles.length)]));
            String md = InlineText.write(in);
            // 코드 조각은 백틱과 바깥 공백을 뺀다 — 그 밖의 글자는 하나도 잃지 않는다
            assertThat(InlineText.plain(read(md))).as(md).isEqualTo(InlineText.plain(InlineText.settle(in)));
        }
    }
}
