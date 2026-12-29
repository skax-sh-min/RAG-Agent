package com.example.ragagent.editor;

import com.example.ragagent.editor.InlineText.Span;
import com.example.ragagent.editor.MarkdownBlocks.Block;
import com.example.ragagent.editor.MarkdownBlocks.Type;
import com.example.ragagent.export.DocxRenderer;
import com.example.ragagent.export.PlainTextRenderer;
import com.example.ragagent.ingestion.MarkdownNoiseNormalizer;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 편집 화면에서 친 글자는 검색·프롬프트·내보내기에 친 그대로 나가고, 원본 문서에 있던 {@code \} 는 그대로 남는다. */
class EscapesTest {

    private static String write(Type type, String typed) {
        return String.join("\n", MarkdownBlocks.write(type, 2, List.of(Span.plain(typed)), List.of(new MarkdownBlocks.Item("- ", List.of(Span.plain(typed)))), null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"List<String> 을 돌려줍니다", "__init__.py 를 부릅니다", "*중요* 표시", "1) 설치합니다", "1. 설치합니다", "- 참고 사항", "# 주석입니다", "* 별표로 시작", "> 인용처럼",
            "+ 더하기", "~~~ 물결", "`ls -al` 을 칩니다", "<bean> 태그", "\\\\server\\share 에 있습니다", "C:\\logs\\*.log 를 지웁니다", "1) 첫째\n2) 둘째", "1\\) 역슬래시까지 친 글", "\\~~~ 도 같다"})
    @DisplayName("문단에 친 글 — 다시 열어도, 검색용 글에서도, TXT·DOCX 에서도 친 그대로다")
    void typedTextComesOutAsTyped(String typed) throws Exception {
        String md = write(Type.PARAGRAPH, typed);
        Block again = MarkdownBlocks.parse(List.of(md.split("\n"))).get(0);

        assertThat(again.rich()).isTrue();
        assertThat(InlineText.plain(again.spans())).isEqualTo(typed);
        assertThat(MarkdownNoiseNormalizer.normalize(md)).isEqualTo(typed);
        assertThat(PlainTextRenderer.render(md)).isEqualTo(typed);
        try (XWPFDocument docx = new XWPFDocument(new ByteArrayInputStream(DocxRenderer.render(md, null)))) {     // 본문만 — 바닥글에는 쪽 번호가 있다
            assertThat(docx.getParagraphs().stream().map(XWPFParagraph::getText).collect(Collectors.joining("\n")).strip()).isEqualTo(typed);
        }
    }

    @Test
    @DisplayName("제목·목록·인용·표의 칸도 같다 — 칸을 가르는 \\| 는 남긴다")
    void otherBlocks() {
        assertThat(MarkdownNoiseNormalizer.normalize(write(Type.HEADING, "__init__.py"))).isEqualTo("## __init__.py");
        assertThat(MarkdownNoiseNormalizer.normalize(write(Type.LIST, "*.log 와 *굵지 않은* 별표"))).isEqualTo("- *.log 와 *굵지 않은* 별표");
        assertThat(MarkdownNoiseNormalizer.normalize(write(Type.QUOTE, "1) 인용한 번호"))).isEqualTo("> 1) 인용한 번호");
        String table = "| 이름 | 값 |\n| --- | --- |\n| " + TableEdit.encode(List.of(Span.plain("__init__"))) + " | " + TableEdit.encode(List.of(Span.plain("a|b"))) + " |";
        assertThat(MarkdownNoiseNormalizer.normalize(table)).isEqualTo("| 이름 | 값 |\n| --- | --- |\n| __init__ | a\\|b |");
    }

    @Test
    @DisplayName("구분선으로 읽힐 목록 항목과, 칸에 글자로 친 <br> 도 친 그대로 다시 열린다 — 줄 끝의 \\ 뒤 줄바꿈과 섞이지 않는다")
    void ruleLikeItemsAndTypedBreaks() {
        Block item = MarkdownBlocks.parse(List.of(write(Type.LIST, "--"))).get(0);
        assertThat(item.type()).isEqualTo(Type.LIST);
        assertThat(InlineText.plain(item.items().get(0).spans())).isEqualTo("--");

        for (String typed : List.of("줄은 <br> 로 바꿉니다", "<BR/>", "C:\\temp\\\nD:\\data", "a<br>b\nc")) {
            List<String> lines = List.of("| 머리 | 글 |", "| --- | --- |", "| " + TableEdit.encode(List.of(Span.plain(typed))) + " | 끝 |");
            MarkdownBlocks.Cell c = MarkdownBlocks.parse(lines).get(0).rows().get(1).get(0);
            assertThat(c.rich()).as(typed).isTrue();
            assertThat(InlineText.plain(c.spans())).isEqualTo(typed);
        }
        // 원본의 칸은 그대로 줄바꿈으로 읽는다
        assertThat(InlineText.plain(MarkdownBlocks.parse(List.of("| 경로 | 값 |", "| --- | --- |", "| C:\\temp\\<br>D:\\ | 1 |")).get(0).rows().get(1).get(0).spans())).isEqualTo("C:\\temp\\\nD:\\");
    }

    @Test
    @DisplayName("굵게 표시는 전처럼 빠지고, 글자로 친 별표만 남는다")
    void marksAndLiteralsTogether() {
        String md = String.join("\n", MarkdownBlocks.write(Type.PARAGRAPH, 0,
                List.of(new Span("굵게", true, false, false, false, null, null), Span.plain(" 와 *별표* 와 "), new Span("a\\_b", false, false, false, true, null, null)), null, null));
        assertThat(md).contains("**굵게**").contains("\\*별표\\*").contains("`a\\_b`");
        assertThat(MarkdownNoiseNormalizer.normalize(md)).isEqualTo("굵게 와 *별표* 와 `a\\_b`");
    }

    @ParameterizedTest
    @ValueSource(strings = {"C:\\_temp 에 둡니다", "\\\\서버\\공유 폴더", "C:\\Users\\me\\.m2\\settings.xml", "C:\\logs\\*.log", "정규식 a\\.b\\*c", "(예: C:\\temp\\)", "C:\\<설치 경로>\\bin",
            "로컬: C:\\nexcore\\{Domain}\\\\logs", "| 경로 | C:\\_temp\\*.log |", "```\n\\_code\\_\n```", "`C:\\_temp`"})
    @DisplayName("원본 문서에 있던 \\ 는 벗기지 않는다 — 경로와 정규식이 검색·답변에서 달라지면 안 된다")
    void originalBackslashesStay(String original) {
        assertThat(Escapes.reveal(Escapes.shield(original))).isEqualTo(original);
    }

    @Test
    @DisplayName("벗길 것이 없으면 받은 글을 그대로 돌려준다 — 원문에 같은 영역의 글자가 있어도 바꾸지 않는다")
    void untouched() {
        String plain = "평범한 글 **굵게** C:\\temp\\new";
        assertThat(Escapes.shield(plain)).isSameAs(plain);
        String odd = "\uE041 \\_x\\_";
        assertThat(Escapes.shield(odd)).isSameAs(odd);
    }
}
