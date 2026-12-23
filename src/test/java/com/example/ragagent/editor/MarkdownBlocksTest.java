package com.example.ragagent.editor;

import com.example.ragagent.editor.BlockEdits.Content;
import com.example.ragagent.editor.BlockEdits.Touch;
import com.example.ragagent.editor.InlineText.Span;
import com.example.ragagent.editor.MarkdownBlocks.Block;
import com.example.ragagent.editor.MarkdownBlocks.Type;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 블록 읽기·쓰기와 표·그림 편집 — 손댄 줄만 바뀐다(DOCUMENT_EDITOR_DESIGN §4.3~4.7). */
class MarkdownBlocksTest {

    private static final String MD = """
            # 안내서

            [페이지: 2]

            ## 점검
            첫 문단 **굵게**
            이어지는 줄

            - 하나
              이어진 줄
              - 안쪽
            1. 둘

            | 항목 | 값 |
            | :--- | ---: |
            | 가 | 1\\|2<br>둘째 줄 |
            | 나 | [이미지: images/a/b.png]<br>[이미지 설명: 옛 설명] |

            ```java
            # 주석

            int a;
            ```

            [이미지: images/a/c.png]
            [이미지 설명: 순서도]

            ---
            끝""";

    private static final List<String> LINES = MdLines.split(MD);
    private static final List<Block> BLOCKS = MarkdownBlocks.parse(LINES);

    private static Block block(Type t) {
        return BLOCKS.stream().filter(b -> b.type() == t).findFirst().orElseThrow();
    }

    private static String apply(Touch... touches) {
        List<String> out = new ArrayList<>(LINES);
        List<EditPlanner.Hunk> h = BlockEdits.toHunks(LINES, BLOCKS, List.of(touches));
        for (int i = h.size() - 1; i >= 0; i--) {
            out.subList(h.get(i).start(), h.get(i).end()).clear();
            out.addAll(h.get(i).start(), h.get(i).lines());
        }
        return String.join("\n", out);
    }

    private static Content text(String type, int level, String t) {
        return new Content(type, level, List.of(Span.plain(t)), null, null, null, null, null, null, null, null);
    }

    private static Content raw(String t) {
        return new Content(null, 0, null, null, null, t, null, null, null, null, null);
    }

    private static Content code(String t) {
        return new Content("CODE", 0, null, null, t, null, null, null, null, null, null);
    }

    private static Content image(String path, String description) {
        return new Content("IMAGE", 0, null, null, null, null, null, null, path, description, null);
    }

    @Test
    @DisplayName("블록의 종류·줄 범위를 읽고, 단순한 모양은 전부 바로 고칠 수 있다")
    void parses() {
        assertThat(BLOCKS).extracting(Block::type).containsExactly(Type.HEADING, Type.PAGE, Type.HEADING, Type.PARAGRAPH, Type.LIST, Type.TABLE,
                Type.CODE, Type.IMAGE, Type.RULE, Type.PARAGRAPH);
        assertThat(BLOCKS).filteredOn(b -> b.type() != Type.PAGE && b.type() != Type.RULE).allMatch(Block::rich);
        assertThat(block(Type.PAGE).page()).isEqualTo(2);
        assertThat(block(Type.LIST).items()).extracting(MarkdownBlocks.Item::prefix).containsExactly("- ", "  - ", "1. ");
        assertThat(block(Type.CODE).code()).isEqualTo("# 주석\n\nint a;");
        assertThat(block(Type.IMAGE).image().description()).isEqualTo("순서도");
        assertThat(block(Type.TABLE).rows().get(1).get(1).spans()).containsExactly(Span.plain("1|2\n둘째 줄"));
        assertThat(block(Type.TABLE).rows().get(2).get(1).images()).hasSize(1);
    }

    @Test
    @DisplayName("아무것도 바꾸지 않은 블록은 수정이 아니다")
    void unchangedIsNoEdit() {
        Block p = block(Type.PARAGRAPH);
        Block l = block(Type.LIST);
        assertThat(BlockEdits.toHunks(LINES, BLOCKS, List.of(
                new Touch(p.start(), "set", new Content("PARAGRAPH", 0, p.spans(), null, null, null, null, null, null, null, null), null),
                new Touch(l.start(), "set", new Content("LIST", 0, null, l.items(), null, null, null, null, null, null, null), null)))).isEmpty();
    }

    @Test
    @DisplayName("고친 블록만 바뀌고 나머지 줄은 글자까지 그대로다")
    void onlyTouchedLinesChange() {
        assertThat(apply(new Touch(BLOCKS.get(2).start(), "set", text("HEADING", 6, "정기 점검"), null))).isEqualTo(MD.replace("## 점검", "###### 정기 점검"));
    }

    @Test
    @DisplayName("뒤에 넣기는 빈 줄을 사이에 두고, 붙어 있던 다음 줄과도 떨어뜨린다")
    void insertsWithBlankLines() {
        assertThat(apply(new Touch(BLOCKS.get(2).start(), "keep", null, List.of(text("PARAGRAPH", 0, "새 글")))))
                .contains("## 점검\n\n새 글\n\n첫 문단");
        assertThat(apply(new Touch(BlockEdits.TOP, "keep", null, List.of(text("PARAGRAPH", 0, "맨 앞"))))).startsWith("맨 앞\n\n# 안내서");
    }

    @Test
    @DisplayName("고치고 그 뒤에 넣으면 두 구간이다 — 넣은 글이 어느 청크로 갈지 따로 정할 수 있다")
    void editAndInsertAreSeparate() {
        Block p = block(Type.PARAGRAPH);
        Touch t = new Touch(p.start(), "set", text("PARAGRAPH", 0, "고친 글"), List.of(text("PARAGRAPH", 0, "넣은 글")));
        BlockEdits.Resolved r = BlockEdits.resolve(LINES, BLOCKS, List.of(t));
        assertThat(r.hunks()).containsExactly(new EditPlanner.Hunk(p.start(), p.end(), List.of("고친 글")), new EditPlanner.Hunk(p.end(), p.end(), List.of("", "넣은 글")));
        assertThat(r.placed()).extracting(BlockEdits.Placed::hunk).containsExactly(0, 1);
        assertThat(apply(t)).contains("## 점검\n고친 글\n\n넣은 글\n\n- 하나");
    }

    @Test
    @DisplayName("지우면 뒤따르는 빈 줄도 함께 지워 빈 줄이 겹치지 않는다")
    void deletesTrailingBlank() {
        assertThat(apply(new Touch(block(Type.IMAGE).start(), "delete", null, null))).contains("```\n\n---").doesNotContain("순서도");
    }

    @Test
    @DisplayName("다른 블록으로 읽힐 첫머리는 막는다 — 문단은 문단으로 남는다")
    void guardsBlockStarts() {
        for (String t : List.of("# 제목 아님", "- 목록 아님", "1. 목록 아님", "> 인용 아님", "| 표 | 아님 |", "[페이지: 3]", "---", "```")) {
            List<String> l = MarkdownBlocks.write(Type.PARAGRAPH, 0, List.of(Span.plain(t)), null, null);
            assertThat(MarkdownBlocks.parse(l)).as(t).singleElement().extracting(Block::type).isEqualTo(Type.PARAGRAPH);
            assertThat(MdLines.marker(l.get(0))).as(t).isFalse();
        }
    }

    @Test
    @DisplayName("제목에는 코드만 남긴다")
    void headingsKeepOnlyCode() {
        assertThat(MarkdownBlocks.write(Type.HEADING, 4, List.of(new Span("굵은", true, true, true, false, null, null), Span.plain(" 제목 "),
                new Span("code", false, false, false, true, null, null)), null, null)).containsExactly("#### 굵은 제목 `code`");
    }

    @Test
    @DisplayName("코드는 여는 줄의 언어 표시를 지키고, 안에 ``` 줄을 넣을 수 없다")
    void codeKeepsFence() {
        int at = block(Type.CODE).start();
        assertThat(apply(new Touch(at, "set", code("int b;"), null))).contains("```java\nint b;\n```");
        assertThatThrownBy(() -> apply(new Touch(at, "set", code("```"), null))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("쪽 구분선은 고치거나 지우거나 넣을 수 없고, 짝 안 맞는 코드 펜스도 받지 않는다")
    void refusals() {
        int page = block(Type.PAGE).start();
        for (Touch t : List.of(new Touch(page, "delete", null, null), new Touch(page, "set", raw("x"), null), new Touch(0, "set", raw("[페이지: 9]"), null),
                new Touch(0, "set", raw("```\n코드"), null), new Touch(1, "delete", null, null))) {
            assertThatThrownBy(() -> apply(t)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("그림 설명 — 바꾸고, 구조를 깨는 글자는 바꿔 넣는다. 그림을 바꾸면 옛 설명은 지운다")
    void imageDescription() {
        int at = block(Type.IMAGE).start();
        assertThat(apply(new Touch(at, "set", image(null, "새 [설명] | 둘\n째"), null)))
                .contains("[이미지: images/a/c.png]\n[이미지 설명: 새 (설명) / 둘 째]");
        assertThat(apply(new Touch(at, "set", image("images/chunks/n.png", null), null)))
                .contains("[이미지: images/chunks/n.png]\n\n---").doesNotContain("순서도");
    }

    // ── 표 ──────────────────────────────────────────────────────────────────

    private static TableEdit.NewCell o(int r, int c) {
        return new TableEdit.NewCell(r, c, null, null);
    }

    private static TableEdit.NewCell n(String t) {
        return new TableEdit.NewCell(-1, 0, List.of(Span.plain(t)), null);
    }

    private static String table(List<Integer> cols, List<List<TableEdit.NewCell>> rows) {
        return apply(new Touch(block(Type.TABLE).start(), "set", new Content("TABLE", 0, null, null, null, null, rows, cols, null, null, null), null));
    }

    @Test
    @DisplayName("행을 넣거나 지우면 그 줄만 바뀐다")
    void rowEdits() {
        String row = "| 가 | 1\\|2<br>둘째 줄 |";
        assertThat(table(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(1, 0), o(1, 1)), List.of(n("새 | 값"), n("")), List.of(o(2, 0), o(2, 1)))))
                .isEqualTo(MD.replace(row, row + "\n| 새 \\| 값 |  |"));
        assertThat(table(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(2, 0), o(2, 1))))).isEqualTo(MD.replace(row + "\n", ""));
    }

    @Test
    @DisplayName("열을 넣어도 다른 칸의 글과 정렬 표시는 그대로다")
    void columnEdits() {
        assertThat(table(List.of(0, -1, 1), List.of(List.of(o(0, 0), n("새 열"), o(0, 1)), List.of(o(1, 0), o(-1, 0), o(1, 1)), List.of(o(2, 0), o(-1, 0), o(2, 1)))))
                .contains("| 항목 | 새 열 | 값 |\n| :--- | --- | ---: |\n| 가 |  | 1\\|2<br>둘째 줄 |");
        assertThatThrownBy(() -> table(List.of(0, 1), List.of(List.of(o(0, 0))))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("고쳤다가 되돌린 칸은 고치지 않은 것이다 — 줄의 띄어쓰기까지 그대로다")
    void revertedCellIsNoEdit() {
        List<String> md = List.of("|이름|값|", "|---|:-:|", "|가|  나  |");
        List<Block> blocks = MarkdownBlocks.parse(md);
        TableEdit.NewCell same = new TableEdit.NewCell(1, 1, List.of(Span.plain("나")), null);
        TableEdit.NewCell other = new TableEdit.NewCell(1, 1, List.of(Span.plain("다")), null);
        assertThat(BlockEdits.toHunks(md, blocks, List.of(new Touch(0, "set", tableOf(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(1, 0), same)), null), null)))).isEmpty();
        List<String> pics = List.of("|가|", "|---|", "|[이미지: images/a/1.png]<br>[이미지 설명: 하나]|");
        TableEdit.NewCell sameCaption = new TableEdit.NewCell(1, 0, null, List.of(new TableEdit.CellImage(false, null, "하나")));
        assertThat(BlockEdits.toHunks(pics, MarkdownBlocks.parse(pics), List.of(new Touch(0, "set", tableOf(List.of(0), List.of(List.of(o(0, 0)), List.of(sameCaption)), null), null)))).isEmpty();
        assertThat(BlockEdits.markdown(md, blocks, 0, tableOf(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(1, 0), other)), null)))
                .isEqualTo("|이름|값|\n|---|:-:|\n| 가 | 다 |");
    }

    @Test
    @DisplayName("새 표 — 채운 칸이 있으면 표가 되고, 빈 채로 두면 넣지 않은 것이다")
    void newTable() {
        List<List<TableEdit.NewCell>> blank = List.of(List.of(n(""), n("")), List.of(n(""), n("")));
        int at = block(Type.PARAGRAPH).start();
        assertThat(apply(new Touch(at, "keep", null, List.of(tableOf(List.of(-1, -1), blank, null))))).isEqualTo(MD);
        assertThat(apply(new Touch(at, "keep", null, List.of(tableOf(List.of(-1, -1), List.of(List.of(n("이름"), n("")), List.of(n(""), n("값"))), null)))))
                .contains("이어지는 줄\n\n| 이름 |  |\n| --- | --- |\n|  | 값 |\n\n- 하나");
    }

    @Test
    @DisplayName("고친 뒤 옮긴 표 — 손대지 않은 칸과 정렬 표시를 원래 자리에서 가져온다")
    void movedTable() {
        int from = block(Type.TABLE).start();
        Content moved = tableOf(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(1, 0), o(1, 1)), List.of(n("새"), n("행")), List.of(o(2, 0), o(2, 1))), from);
        String out = apply(new Touch(from, "delete", null, null), new Touch(block(Type.CODE).start(), "keep", null, List.of(moved)));
        assertThat(out).contains("```\n\n| 항목 | 값 |\n| :--- | ---: |\n| 가 | 1\\|2<br>둘째 줄 |\n| 새 | 행 |\n| 나 | [이미지: images/a/b.png]<br>[이미지 설명: 옛 설명] |\n\n[이미지: images/a/c.png]");
        assertThat(out.split("\\| 항목 \\|", -1)).hasSize(2);
        assertThatThrownBy(() -> apply(new Touch(0, "keep", null, List.of(tableOf(List.of(0), List.of(List.of(o(0, 0))), 0))))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("칸에 쓴 글은 다시 읽어도 같은 글과 모양이다")
    void cellRoundTrip() {
        for (List<Span> spans : List.of(List.of(Span.plain("a|b")), List.of(Span.plain("C:\\")), List.of(Span.plain("a\\|b")), List.of(Span.plain("첫 줄\n둘째 줄")),
                List.of(Span.plain("*별* _밑_ `틱` <u>")), List.of(new Span("굵게", true, false, false, false, null, null), Span.plain("은 "),
                        new Span("밑줄", false, false, true, false, null, null)), List.of(new Span("a|b", false, false, false, true, null, null)))) {
            String row = "| " + TableEdit.encode(spans) + " | 끝 |";
            List<List<MarkdownBlocks.Cell>> back = TableEdit.read(List.of("| 가 | 나 |", "| --- | --- |", row));
            assertThat(back).as(row).isNotNull();
            assertThat(back.get(1).get(0).spans()).as(row).isEqualTo(spans);
            assertThat(back.get(1).get(0).rich()).as(row).isTrue();
        }
    }

    @Test
    @DisplayName("그림이 든 칸은 그림과 나머지 글을 따로 보인다")
    void textBesideImage() {
        String cell = "누른 **결과** [이미지: images/a/b.png]<br>[이미지 설명: 화면]<br>끝";
        MarkdownBlocks.Cell c = TableEdit.read(List.of("| 가 |", "| --- |", "| " + cell + " |")).get(1).get(0);
        assertThat(c.rich()).isFalse();
        assertThat(c.images()).singleElement().satisfies(i -> assertThat(i.description()).isEqualTo("화면"));
        assertThat(InlineText.plain(c.spans())).contains("누른 결과").contains("끝").doesNotContain("이미지");
        assertThat(TableEdit.read(List.of("| 가 |", "| --- |", "| [이미지: images/a/b.png]<br>[이미지 설명: 화면] |")).get(1).get(0).spans()).isEmpty();
    }

    /** 한 칸짜리 표에서 그 칸의 그림을 고친 결과. */
    private static String cellAfter(String cell, TableEdit.CellImage... edits) {
        List<String> md = List.of("| 가 |", "| --- |", "| " + cell + " |");
        String out = BlockEdits.markdown(md, MarkdownBlocks.parse(md), 0,
                tableOf(List.of(0), List.of(List.of(o(0, 0)), List.of(new TableEdit.NewCell(1, 0, null, java.util.Arrays.asList(edits)))), null));
        return out.substring(out.lastIndexOf("\n| ") + 3, out.length() - 1).strip();
    }

    @Test
    @DisplayName("표 칸의 그림 — 빼거나 바꿔도 함께 있는 글과 다른 그림은 그대로다")
    void imagesInCell() {
        String a = "[이미지: images/a/1.png]<br>[이미지 설명: 하나]";
        String b = "[이미지: images/a/2.png]<br>[이미지 설명: 둘]";
        TableEdit.CellImage gone = new TableEdit.CellImage(true, null, null);
        assertThat(cellAfter("앞글<br>" + a + "<br>" + b, gone, null)).isEqualTo("앞글<br>" + b);
        assertThat(cellAfter("앞글<br>" + a + "<br>" + b, null, gone)).isEqualTo("앞글<br>" + a);
        assertThat(cellAfter(a + "<br>뒷글", gone)).isEqualTo("뒷글");
        assertThat(cellAfter(a, gone)).isEmpty();
        assertThat(cellAfter(a + "<br>" + b, gone, gone)).isEmpty();
        assertThat(cellAfter(a + "<br>" + b, new TableEdit.CellImage(false, "images/chunks/n.png", null), null)).isEqualTo("[이미지: images/chunks/n.png]<br>" + b);
        assertThat(cellAfter(a, new TableEdit.CellImage(false, "images/chunks/n.png", "새 | 설명"))).isEqualTo("[이미지: images/chunks/n.png]<br>[이미지 설명: 새 / 설명]");
        assertThat(cellAfter(a, new TableEdit.CellImage(false, null, ""))).isEqualTo("[이미지: images/a/1.png]");
    }

    @Test
    @DisplayName("그림 설명은 300자까지 — 자르지 않고 거절한다. 빈 글이면 설명을 지운다")
    void captionLimit() {
        int at = block(Type.IMAGE).start();
        assertThat(apply(new Touch(at, "set", image(null, "가".repeat(300)), null))).contains("[이미지 설명: " + "가".repeat(300) + "]");
        assertThatThrownBy(() -> apply(new Touch(at, "set", image(null, "가".repeat(301)), null))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("301");
        assertThatThrownBy(() -> cellAfter("[이미지: images/a/1.png]", new TableEdit.CellImage(false, null, "가".repeat(301)))).isInstanceOf(IllegalArgumentException.class);
        assertThat(apply(new Touch(at, "set", image(null, " "), null))).contains("[이미지: images/a/c.png]\n\n---").doesNotContain("순서도");
        assertThat(BlockEdits.toHunks(LINES, BLOCKS, List.of(new Touch(at, "set", image(null, "순서도"), null)))).as("같은 설명은 수정이 아니다").isEmpty();
    }

    @Test
    @DisplayName("설명을 고친 뒤 옮긴 그림 — 원래 자리의 그림을 그대로 쓴다. 새 그림은 경로가 있어야 한다")
    void movedImage() {
        int from = block(Type.IMAGE).start();
        Content moved = new Content("IMAGE", 0, null, null, null, null, null, null, null, "고친 설명", from);
        assertThat(apply(new Touch(0, "keep", null, List.of(moved)), new Touch(from, "delete", null, null)))
                .startsWith("# 안내서\n\n[이미지: images/a/c.png]\n[이미지 설명: 고친 설명]\n\n[페이지: 2]").doesNotContain("순서도");
        assertThat(apply(new Touch(0, "keep", null, List.of(image("images/chunks/n.png", null))))).startsWith("# 안내서\n\n[이미지: images/chunks/n.png]\n\n[페이지: 2]");
        assertThatThrownBy(() -> apply(new Touch(0, "keep", null, List.of(image(null, "설명만"))))).isInstanceOf(IllegalArgumentException.class);
    }

    private static Content tableOf(List<Integer> cols, List<List<TableEdit.NewCell>> rows, Integer from) {
        return new Content("TABLE", 0, null, null, null, null, rows, cols, null, null, from);
    }

    @Test
    @DisplayName("표 칸 안의 그림 설명은 <br> 로 이어 쓴다")
    void descriptionInCell() {
        assertThat(table(List.of(0, 1), List.of(List.of(o(0, 0), o(0, 1)), List.of(o(1, 0), o(1, 1)),
                List.of(o(2, 0), new TableEdit.NewCell(2, 1, null, List.of(new TableEdit.CellImage(false, null, "새 설명")))))))
                .contains("| 나 | [이미지: images/a/b.png]<br>[이미지 설명: 새 설명] |");
    }
}
