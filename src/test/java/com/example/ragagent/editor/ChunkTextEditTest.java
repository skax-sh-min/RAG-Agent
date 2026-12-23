package com.example.ragagent.editor;

import com.example.ragagent.editor.EditPlanner.Item;
import com.example.ragagent.editor.EditPlanner.Kind;
import com.example.ragagent.editor.EditPlanner.Plan;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.service.DocumentLoaderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 청크 화면에서 고친 본문 → 변환 MD 의 수정 — 바뀐 줄만 옮기고, 분할기가 붙인 숨은 줄은 MD 에 넣지 않는다. */
class ChunkTextEditTest {

    private static final EditPlanner.Settings S = new EditPlanner.Settings(600, 200, 0, false, true);

    /** 문서 하나 — 청크 본문은 분할기가 만드는 모양 그대로 적는다. */
    private record Doc(List<String> md, List<String> chunks, EditPlanner.Settings settings) {
        Doc(String md, String... chunks) {
            this(MdLines.split(md), List.of(chunks), S);
        }

        DocumentLineMap map() {
            DocumentLineMap m = DocumentLineMap.of(md, chunks);
            assertThat(m.regions()).as("고치기 전에는 어긋난 곳이 없다").isEmpty();
            return m;
        }

        Plan edit(int chunk, String text) {
            return plan(ChunkTextEdit.edit(md, map().entries().get(chunk), chunks.get(chunk), text), new EditPlanner.Focus(chunk, false));
        }

        Plan remove(int chunk) {
            return plan(List.of(ChunkTextEdit.remove(md, map(), chunk, settings.chapters())), new EditPlanner.Focus(chunk, true));
        }

        private Plan plan(List<EditPlanner.Hunk> hunks, EditPlanner.Focus focus) {
            EditPlanner.Splitter sp = new SectionSplitter(new DocumentLoaderService(null, Optional.empty()), new ChunkSplitter(), "x.md", settings);
            Plan p = EditPlanner.plan(md, map(), chunks, hunks, settings, sp, focus);
            assertThat(p.problem()).isNull();
            assertThat(p.lines()).as("계획의 MD = 수정을 그대로 적용한 MD").isEqualTo(EditPlannerTest.applied(md, hunks));
            assertThat(DocumentLineMap.of(p.lines(), p.items().stream().filter(i -> i.kind() != Kind.GONE).map(Item::text).toList()).regions()).as("저장한 뒤에도 모두 이어진다").isEmpty();
            return p;
        }
    }

    private static String md(Plan p) {
        return String.join("\n", p.lines());
    }

    private static Item item(Plan p, int chunk) {
        return p.items().stream().filter(i -> i.from() == chunk).findFirst().orElseThrow();
    }

    private static final Doc GUIDE = new Doc("# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 매일\n\n매일 확인합니다.\n\n둘째 줄입니다.\n\n### 주간\n\n주간 정리를 합니다.\n",
            "# 안내서\n\n첫 문단입니다.", "## 점검\n\n### 매일\n\n매일 확인합니다.\n\n둘째 줄입니다.", "## 점검\n### 주간\n\n주간 정리를 합니다.");

    @Test
    @DisplayName("고친 줄만 MD 로 간다 — 청크에 붙은 상위 제목은 MD 에 두 번 들어가지 않는다")
    void changedLinesOnly() {
        Plan p = GUIDE.edit(2, "## 점검\n### 주간\n\n주간 정리를 금요일에 합니다.\n\n끝나면 기록합니다.");
        assertThat(md(p)).isEqualTo("# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 매일\n\n매일 확인합니다.\n\n둘째 줄입니다.\n\n### 주간\n\n주간 정리를 금요일에 합니다.\n\n끝나면 기록합니다.\n");
        assertThat(item(p, 2).text()).isEqualTo("## 점검\n### 주간\n\n주간 정리를 금요일에 합니다.\n\n끝나면 기록합니다.");
        assertThat(p.items()).extracting(Item::kind).containsExactly(Kind.SAME, Kind.SAME, Kind.EDIT);
    }

    @Test
    @DisplayName("청크의 처음·끝에 쓴 글은 이웃이 아니라 그 청크의 것이고, 짧아져도 이웃과 합치지 않는다")
    void staysOneChunk() {
        Plan end = GUIDE.edit(0, "# 안내서\n\n첫 문단입니다.\n\n## 새 절\n\n새 절의 글입니다.");
        assertThat(item(end, 0).text()).isEqualTo("# 안내서\n\n첫 문단입니다.\n\n## 새 절\n\n새 절의 글입니다.");
        assertThat(end.items()).as("새 제목이 들어와도 나누지 않는다").hasSize(3);
        assertThat(md(end)).startsWith("# 안내서\n\n첫 문단입니다.\n\n## 새 절\n\n새 절의 글입니다.\n\n## 점검\n");

        Plan start = GUIDE.edit(0, "머리말입니다.\n\n# 안내서\n\n첫 문단입니다.");
        assertThat(md(start)).startsWith("머리말입니다.\n\n# 안내서\n\n첫 문단입니다.\n\n## 점검");

        Plan small = GUIDE.edit(1, "## 점검\n\n### 매일\n\n짧게");
        assertThat(small.items()).hasSize(3);
        assertThat(md(small)).contains("### 매일\n\n짧게\n\n### 주간");
    }

    @Test
    @DisplayName("이 청크의 제목을 고치면 그 제목을 숨은 줄로 가진 청크도 따라 바뀐다")
    void followersChange() {
        Plan p = GUIDE.edit(1, "## 정기 점검\n\n### 매일\n\n매일 확인합니다.\n\n둘째 줄입니다.");
        assertThat(item(p, 2).kind()).isEqualTo(Kind.FOLLOW);
        assertThat(item(p, 2).text()).startsWith("## 정기 점검\n### 주간");
    }

    @Test
    @DisplayName("빈 줄만 더해도 옮긴다 — 문단이 나뉘는 뜻이 있는 수정이다")
    void blankLines() {
        Doc d = new Doc("# 가\n\n한 줄\n두 줄\n", "# 가\n\n한 줄\n두 줄");
        assertThat(md(d.edit(0, "# 가\n\n한 줄\n\n두 줄"))).isEqualTo("# 가\n\n한 줄\n\n두 줄\n");
        assertThat(ChunkTextEdit.edit(d.md, d.map().entries().get(0), d.chunks.get(0), "# 가\n\n한 줄\n두 줄\n\n")).as("끝의 빈 줄은 수정이 아니다").isEmpty();
    }

    @Test
    @DisplayName("분할기가 붙인 줄을 고치거나 지우면 거절한다 — 꾸미던 본문을 함께 지웠을 때만 괜찮다")
    void hiddenLinesAreRefused() {
        assertThatThrownBy(() -> GUIDE.edit(2, "### 주간\n\n주간 정리를 합니다.")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("\"## 점검\"");
        assertThatThrownBy(() -> GUIDE.edit(2, "## 점검하기\n### 주간\n\n주간 정리를 합니다.")).hasMessageContaining("자동으로 붙는 사본");

        Doc table = new Doc("# 표\n\n| 이름 | 값 |\n|---|---|\n| 가 | 1 |\n| 나 | 2 |\n| 다 | 3 |\n",
                "# 표\n\n| 이름 | 값 |\n|---|---|\n| 가 | 1 |", "# 표 (2)\n\n| 이름 | 값 |\n|---|---|\n| 나 | 2 |\n| 다 | 3 |");
        assertThatThrownBy(() -> table.edit(1, "# 표 (2)\n\n| 이름 | 수 |\n|---|---|\n| 나 | 2 |\n| 다 | 3 |")).hasMessageContaining("| 이름 | 값 |");
        assertThat(md(table.edit(1, "# 표 (2)\n\n| 이름 | 값 |\n|---|---|\n| 나 | 20 |\n| 다 | 3 |"))).contains("| 가 | 1 |\n| 나 | 20 |\n| 다 | 3 |");
        assertThat(item(table.edit(0, "# 표\n\n| 이름 | 수 |\n|---|---|\n| 가 | 1 |"), 1).text()).as("진짜 머리글을 고치면 사본도 따라간다").contains("| 이름 | 수 |");
    }

    @Test
    @DisplayName("비우기 · 쪽 구분선 · 짝이 안 맞는 코드 블록은 거절한다")
    void refusals() {
        assertThatThrownBy(() -> GUIDE.edit(0, " \n\n")).hasMessageContaining("비었습니다");
        assertThatThrownBy(() -> GUIDE.edit(2, "## 점검\n")).as("숨은 줄만 남겼다").hasMessageContaining("비었습니다");
        assertThatThrownBy(() -> GUIDE.edit(0, "# 안내서\n\n[페이지: 9]\n\n첫 문단입니다.")).hasMessageContaining("쪽 구분선");
        assertThatThrownBy(() -> GUIDE.edit(0, "# 안내서\n\n```\n첫 문단입니다.")).hasMessageContaining("짝이 맞지 않습니다");
        assertThat(md(GUIDE.edit(0, "# 안내서\n\n```\n[페이지: 9]\n\n\n끝\n```"))).as("코드 안에서는 괜찮고 빈 줄도 그대로다").contains("```\n[페이지: 9]\n\n\n끝\n```\n\n## 점검");
    }

    private static final Doc CODE = new Doc("# 코드\n\n앞 글\n\n```bash\na=1\nb=2\nc=3\nd=4\n```\n\n뒤 글\n",
            "# 코드\n\n앞 글\n\n```bash\na=1\nb=2\n```\n" + ChunkSplitter.CODE_CONTINUATION_AFTER,
            "# 코드 (2)\n\n" + ChunkSplitter.CODE_CONTINUATION_BEFORE + "\n```bash\nc=3\nd=4\n```\n\n뒤 글");

    @Test
    @DisplayName("두 청크에 나뉜 코드 — 이어짐 표시와 다시 연 펜스는 MD 로 가지 않는다")
    void splitCode() {
        assertThat(md(CODE.edit(1, CODE.chunks.get(1).replace("d=4", "d=40\ne=5")))).isEqualTo("# 코드\n\n앞 글\n\n```bash\na=1\nb=2\nc=3\nd=40\ne=5\n```\n\n뒤 글\n");
        assertThat(md(CODE.edit(0, CODE.chunks.get(0).replace("b=2", "b=20")))).contains("a=1\nb=20\nc=3");
    }

    private static final Doc SLIDES = new Doc(MdLines.split("[페이지: 1]\n\n# 개요\n\n앞 쪽 글\n\n[페이지: 2]\n\n# 개요\n\n뒤 쪽 글\n\n[페이지: 3]\n\n# 끝\n\n마지막\n"),
            List.of("# 개요\n\n앞 쪽 글\n\n뒤 쪽 글", "# 끝\n\n마지막"), new EditPlanner.Settings(600, 200, 0, false, false));

    @Test
    @DisplayName("쪽을 넘는 청크 — 바뀐 줄은 제 쪽에 남고, 쪽 표지와 되풀이된 제목은 그대로다")
    void acrossPages() {
        assertThat(md(SLIDES.edit(0, "# 개요\n\n앞 쪽을 고침\n\n뒤 쪽을 고침\n\n더함"))).isEqualTo(
                "[페이지: 1]\n\n# 개요\n\n앞 쪽을 고침\n\n[페이지: 2]\n\n# 개요\n\n뒤 쪽을 고침\n\n더함\n\n[페이지: 3]\n\n# 끝\n\n마지막\n");
        assertThat(md(SLIDES.edit(0, "# 개요\n\n앞 쪽 글\n\n사이\n\n뒤 쪽 글"))).as("사이에 쓴 글은 앞 쪽의 것").contains("앞 쪽 글\n\n사이\n\n[페이지: 2]\n\n# 개요\n\n뒤 쪽 글");
        assertThat(md(SLIDES.edit(0, "# 개요\n\n앞 쪽 글"))).contains("앞 쪽 글\n\n[페이지: 2]\n\n[페이지: 3]");
    }

    @Test
    @DisplayName("문서 편집 화면에서 쪽의 글만 지우면 되풀이된 제목이 청크에 되살아난다 — 청크에 없는 제목이 MD 에만 남지 않게")
    void emptiedPageKeepsItsHeading() {
        int at = SLIDES.md.indexOf("뒤 쪽 글");
        Plan p = SLIDES.plan(List.of(new EditPlanner.Hunk(at, at + 1, List.of())), null);
        assertThat(item(p, 0).text()).isEqualTo("# 개요\n\n앞 쪽 글\n\n[페이지: 2]\n\n# 개요");
    }

    @Test
    @DisplayName("지우기 — MD 에서도 지우고, 뒤에 이어지는 절의 제목은 남겨 다음 청크로 옮긴다")
    void removes() {
        Plan last = GUIDE.remove(2);
        assertThat(md(last)).isEqualTo("# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 매일\n\n매일 확인합니다.\n\n둘째 줄입니다.\n");
        assertThat(last.items()).extracting(Item::kind).containsExactly(Kind.SAME, Kind.SAME, Kind.GONE);

        // "## 점검" 은 "### 주간" 이 아직 기댄다 — "### 매일" 은 여기서 끝난다
        Plan middle = GUIDE.remove(1);
        assertThat(md(middle)).isEqualTo("# 안내서\n\n첫 문단입니다.\n\n## 점검\n\n### 주간\n\n주간 정리를 합니다.\n");
        assertThat(item(middle, 1).kind()).isEqualTo(Kind.GONE);
        assertThat(item(middle, 2).text()).as("다음 청크의 id 가 남고 제목은 이제 자기 줄이다").isEqualTo("## 점검\n\n### 주간\n\n주간 정리를 합니다.");

        // 첫 절의 제목 아래 다른 절이 있으므로 "# 안내서" 가 남는다
        assertThat(md(GUIDE.remove(0))).startsWith("# 안내서\n\n## 점검\n\n### 매일");
    }

    @Test
    @DisplayName("지우기 — 나뉜 표의 머리글과 나뉜 코드의 여는 줄은 다음 청크로 옮기고, 닫는 줄만 가진 청크는 거절한다")
    void removesPartOfBlock() {
        Doc table = new Doc("앞 글\n\n| 이름 | 값 |\n|---|---|\n| 가 | 1 |\n| 나 | 2 |\n| 다 | 3 |\n",
                "앞 글\n\n| 이름 | 값 |\n|---|---|\n| 가 | 1 |", "| 이름 | 값 |\n|---|---|\n| 나 | 2 |\n| 다 | 3 |");
        Plan t = table.remove(0);
        assertThat(md(t)).isEqualTo("| 이름 | 값 |\n|---|---|\n| 나 | 2 |\n| 다 | 3 |\n");
        assertThat(item(t, 1).kind()).as("글자까지 같으면 다시 임베딩하지 않는다").isEqualTo(Kind.SAME);

        Plan c = CODE.remove(0);
        assertThat(md(c)).isEqualTo("# 코드\n\n```bash\nc=3\nd=4\n```\n\n뒤 글\n");
        assertThat(item(c, 1).text()).isEqualTo("# 코드\n\n```bash\nc=3\nd=4\n```\n\n뒤 글");
        assertThatThrownBy(() -> CODE.remove(1)).hasMessageContaining("이 청크에서 끝납니다");
    }

    @Test
    @DisplayName("지우기 — 쪽 표지는 남긴다(뒤 청크의 쪽 번호가 틀려지지 않게)")
    void removalKeepsPages() {
        assertThat(md(SLIDES.remove(0))).isEqualTo("[페이지: 1]\n\n[페이지: 2]\n\n[페이지: 3]\n\n# 끝\n\n마지막\n");
    }
}
