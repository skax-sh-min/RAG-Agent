package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.editor.BlockEdits.Content;
import com.example.ragagent.editor.BlockEdits.Touch;
import com.example.ragagent.editor.DocumentEditService.Planned;
import com.example.ragagent.editor.EditPlanner.Item;
import com.example.ragagent.editor.EditPlanner.Kind;
import com.example.ragagent.service.MarkdownCorrectionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 제목 번호 다시 매기기 — 규칙은 재인덱싱의 것 그대로고, 번호만 바뀌는 청크는 내용이 그대로인 "따라 바뀜"이다. */
class HeadingNumbersTest {

    private static final String MD = "# 안내서\n\n머리말입니다.\n\n## 1. 점검\n\n### 1.1 매일\n\n매일 확인합니다.\n\n### 1.2 주간\n\n주간 정리를 합니다.\n\n## 2. 백업\n\n### 2.1 복구\n\n복구 절차입니다.\n";
    private static final List<String> CHUNKS = List.of("# 안내서\n\n머리말입니다.", "## 1. 점검\n\n### 1.1 매일\n\n매일 확인합니다.", "## 1. 점검\n### 1.2 주간\n\n주간 정리를 합니다.",
            "## 2. 백업\n\n### 2.1 복구\n\n복구 절차입니다.");

    @TempDir Path data;

    static MarkdownCorrectionService rule() {
        return new MarkdownCorrectionService(null, mock(AppProperties.class), null, null);
    }

    private DocumentEditService service(String md, List<String> chunks) throws Exception {
        DocumentEditService s = EditorFixture.service(data, md, chunks);
        s.setNumbering(rule());
        return s;
    }

    private static Content raw(String t) {
        return new Content(null, 0, null, null, null, t, null, null, null, null, null);
    }

    private static Planned plan(DocumentEditService s, Map<String, String> choices, Touch... touches) {
        EditorDocument d = s.open(EditorFixture.DOC);
        Planned p = s.plan(d, new DocumentEditService.Draft(d.token(), List.of(touches), choices));
        assertThat(p.plan().problem()).isNull();
        return p;
    }

    private static final Map<String, String> FIX = Map.of(DocumentEditService.NUMBERS, "fix");

    private static int at(String line) {
        return Arrays.asList(MD.split("\n", -1)).indexOf(line);
    }

    private static List<Kind> kinds(Planned p) {
        return p.plan().items().stream().map(Item::kind).toList();
    }

    @Test
    @DisplayName("절을 지우면 뒤 번호가 어긋난다 — 시키지 않으면 세기만 하고, 시키면 번호만 바뀐 청크가 따라 바뀜으로 든다")
    void renumbersAfterDeletion() throws Exception {
        DocumentEditService s = service(MD, CHUNKS);
        Touch[] cut = {new Touch(at("## 1. 점검"), "delete", null, null), new Touch(at("### 1.1 매일"), "delete", null, null), new Touch(at("매일 확인합니다."), "delete", null, null),
                new Touch(at("### 1.2 주간"), "delete", null, null), new Touch(at("주간 정리를 합니다."), "delete", null, null)};
        Planned as = plan(s, Map.of(), cut);
        assertThat(s.misnumbered(as.doc(), as.plan().lines())).isEqualTo(2);
        assertThat(as.renumbered()).isZero();
        assertThat(kinds(as)).containsExactly(Kind.SAME, Kind.GONE, Kind.GONE, Kind.SAME);

        Planned fixed = plan(s, FIX, cut);
        assertThat(fixed.renumbered()).isEqualTo(2);
        assertThat(s.misnumbered(fixed.doc(), fixed.plan().lines())).isZero();
        assertThat(kinds(fixed)).containsExactly(Kind.SAME, Kind.GONE, Kind.GONE, Kind.FOLLOW);
        Item last = fixed.plan().items().get(3);
        assertThat(last.text()).isEqualTo("## 1. 백업\n\n### 1.1 복구\n\n복구 절차입니다.");
        assertThat(last.why().code()).isEqualTo("follow.number");
        assertThat(String.join("\n", fixed.plan().lines())).isEqualTo("# 안내서\n\n머리말입니다.\n\n## 1. 백업\n\n### 1.1 복구\n\n복구 절차입니다.\n");
        assertThat(fixed.digest()).isNotEqualTo(as.digest());
    }

    @Test
    @DisplayName("청크를 지우며 — 다음 청크로 옮긴 제목도 새 번호를 받고, 전부터 어긋나 있던 문서에는 이 삭제로 어긋나는 것이 있을 때만 권한다")
    void renumbersARemovedChunk() throws Exception {
        String md = "# 안내서\n\n머리말입니다.\n\n## 1. 점검\n\n### 1.1 매일\n\n매일 확인합니다.\n\n### 1.2 `주간`\n\n주간 정리를 합니다.\n\n주간 보고서를 씁니다.\n\n### 1.3 월간\n\n월간 점검입니다.\n";
        List<String> chunks = List.of("# 안내서\n\n머리말입니다.", "## 1. 점검\n\n### 1.1 매일\n\n매일 확인합니다.\n\n### 1.2 `주간`\n\n주간 정리를 합니다.", "### 1.2 `주간` (1)\n\n주간 보고서를 씁니다.",
                "## 1. 점검\n### 1.3 월간\n\n월간 점검입니다.");
        DocumentEditService s = service(md, chunks);
        EditorDocument d = s.open(EditorFixture.DOC);
        assertThat(d.map().regions()).isEmpty();
        DocumentEditService.Renumbered r = s.planRenumbering(s.planRemoval(d, 1), 1);
        assertThat(String.join("\n", r.planned().plan().lines())).contains("### 1.1 `주간`\n\n주간 보고서를 씁니다.\n\n### 1.2 월간").doesNotContain("매일");
        assertThat(List.of(r.from(), r.to())).as("꾸밈 글자 없이").containsExactly("1.2 주간", "1.1 주간");
        assertThat(r.planned().renumbered()).isEqualTo(2);
        assertThat(s.planRenumbering(s.planRemoval(d, 3), 3)).as("맨 뒤 절").isNull();
        assertThat(s.planRenumbering(s.planRemoval(d, 2), 2)).as("절의 일부").isNull();

        DocumentEditService plain = service(md.replaceAll("(?m)^(#+) [\\d.]+ ", "$1 "), chunks.stream().map(c -> c.replaceAll("(?m)^(#+) [\\d.]+ ", "$1 ")).toList());
        EditorDocument p = plain.open(EditorFixture.DOC);
        assertThat(plain.planRenumbering(plain.planRemoval(p, 1), 1)).as("번호를 쓰지 않는 문서").isNull();
    }

    @Test
    @DisplayName("새로 넣은 제목에도 번호가 붙고, 이어 쓰는 상위 제목도 새 번호를 따라간다")
    void numbersNewHeading() throws Exception {
        DocumentEditService s = service(MD, CHUNKS);
        Planned p = plan(s, FIX, new Touch(at("머리말입니다."), "keep", null, List.of(raw("## 준비"), raw("시작하기 전에 할 일을 적습니다."))));
        assertThat(p.plan().lines()).contains("## 1. 준비", "## 2. 점검", "### 2.1 매일", "### 2.2 주간", "## 3. 백업", "### 3.1 복구");
        assertThat(p.renumbered()).isEqualTo(6);
        assertThat(p.plan().items().stream().filter(i -> i.from() == 2).findFirst().orElseThrow().text()).as("숨은 상위 제목도").isEqualTo("## 2. 점검\n### 2.2 주간\n\n주간 정리를 합니다.");
        // 화면의 자리도 그대로 되짚는다 — 번호만 고친 제목은 원래 블록이다
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        EditorView.PlanView v = EditorView.plan(p, 0, messages, Locale.KOREAN);
        assertThat(v.renumbered()).isEqualTo(6);
        assertThat(v.md()).isEmpty();
        assertThat(v.borders()).extracting(EditorView.Border::anchor).contains("b" + at("## 1. 점검"), "b" + at("### 1.2 주간"), "b" + at("## 2. 백업"));
        assertThat(v.items()).filteredOn(i -> i.kind().equals("FOLLOW")).extracting(EditorView.PlanItem::why).containsOnly("제목 번호만 바뀝니다. 내용은 그대로입니다.");
    }

    @Test
    @DisplayName("고친 청크 안의 번호는 그 수정에 얹는다 — 직접 고친 청크는 여전히 고침이다")
    void insideOwnEdit() throws Exception {
        DocumentEditService s = service(MD, CHUNKS);
        Planned p = plan(s, FIX, new Touch(at("### 1.1 매일"), "set", raw("### 날마다"), null), new Touch(at("매일 확인합니다."), "set", raw("날마다 두 번 확인합니다."), null));
        assertThat(p.plan().items().get(1).kind()).isEqualTo(Kind.EDIT);
        assertThat(p.plan().items().get(1).text()).isEqualTo("## 1. 점검\n\n### 1.1 날마다\n\n날마다 두 번 확인합니다.");
        assertThat(p.renumbered()).isEqualTo(1);
    }

    @Test
    @DisplayName("글을 고치지 않고 번호만 다시 매길 수도 있다. 맞는 문서에서는 할 일이 없다")
    void numbersOnly() throws Exception {
        String wrong = MD.replace("## 2. 백업", "## 5. 백업");
        DocumentEditService s = service(wrong, List.of(CHUNKS.get(0), CHUNKS.get(1), CHUNKS.get(2), CHUNKS.get(3).replace("## 2. 백업", "## 5. 백업")));
        EditorDocument d = s.open(EditorFixture.DOC);
        assertThat(s.misnumbered(d, d.lines())).isEqualTo(1);
        Planned p = plan(s, FIX);
        assertThat(p.changed()).isTrue();
        assertThat(kinds(p)).containsExactly(Kind.SAME, Kind.SAME, Kind.SAME, Kind.FOLLOW);

        Planned none = plan(service(MD, CHUNKS), FIX);
        assertThat(none.changed()).isFalse();
        assertThat(none.renumbered()).isZero();
    }

    @Test
    @DisplayName("길어서 나뉠 만한 청크도 번호 때문에 나누지 않는다")
    void keepsLongChunkWhole() throws Exception {
        String body = "긴 설명입니다. ".repeat(60).strip();
        String md = "# 글\n\n## 9. 하나\n\n짧은 글입니다.\n\n## 10. 둘\n\n" + body + "\n\n" + body + "\n";
        List<String> chunks = List.of("# 글\n\n## 9. 하나\n\n짧은 글입니다.", "## 10. 둘\n\n" + body + "\n\n" + body);
        Planned p = plan(service(md, chunks), FIX);
        assertThat(kinds(p)).containsExactly(Kind.FOLLOW, Kind.FOLLOW);
        assertThat(p.plan().items().get(1).text()).isEqualTo("## 2. 둘\n\n" + body + "\n\n" + body);
    }

    @Test
    @DisplayName("청크와 MD 가 다른 곳의 제목은 그대로 둔다 — 청크를 MD 대로 다시 만들기로 했을 때만 함께 고친다")
    void divergedRegions() throws Exception {
        String md = MD.replace("### 1.2 주간", "### 7.7 주간").replace("### 2.1 복구", "### 9.9 복구");
        List<String> chunks = List.of(CHUNKS.get(0), CHUNKS.get(1), "## 1. 점검\n### 7.7 주간\n\n청크에서만 고친 글입니다.", CHUNKS.get(3).replace("2.1", "9.9"));
        DocumentEditService s = service(md, chunks);
        Planned left = plan(s, FIX);
        assertThat(left.renumbered()).isEqualTo(1);
        assertThat(s.misnumbered(left.doc(), left.plan().lines())).isEqualTo(1);
        assertThat(left.plan().lines()).contains("### 7.7 주간", "### 2.1 복구");

        Planned toMd = plan(s, Map.of(DocumentEditService.NUMBERS, "fix", "r0", EditPlanner.TO_MD));
        assertThat(s.misnumbered(toMd.doc(), toMd.plan().lines())).isZero();
        assertThat(toMd.plan().items().get(2).text()).isEqualTo("## 1. 점검\n### 1.2 주간\n\n주간 정리를 합니다.");

        Planned toChunks = plan(s, Map.of(DocumentEditService.NUMBERS, "fix", "r0", EditPlanner.TO_CHUNKS));
        assertThat(toChunks.plan().items().get(2).kind()).as("청크는 그대로 두기로 했다").isEqualTo(Kind.SAME);
        assertThat(toChunks.plan().lines()).contains("### 7.7 주간", "청크에서만 고친 글입니다.", "### 2.1 복구");
    }

    @Test
    @DisplayName("숫자로 시작하는 제목은 그 숫자를 번호로 본다 — 재인덱싱과 같은 규칙이고, 매뉴얼이 이렇게 알린다")
    void leadingNumberIsTakenAsNumber() {
        assertThat(HeadingNumbers.wrong(List.of("## 1. 계획", "### 2024 계획", "### 계획 (2024)"), rule()::reapplyHeadingNumbers))
                .containsExactly(Map.entry(1, "### 1.1 계획"), Map.entry(2, "### 1.2 계획 (2024)"));
    }

    @Test
    @DisplayName("번호를 쓰지 않는 문서에는 새로 붙이지 않고, 코드 안의 # 은 제목이 아니다")
    void leavesOthersAlone() throws Exception {
        DocumentEditService plain = EditorFixture.service(data, EditorFixture.MD, EditorFixture.CHUNKS);
        plain.setNumbering(rule());
        assertThat(plan(plain, FIX).changed()).isFalse();
        assertThat(HeadingNumbers.wrong(List.of("## 1. 가", "~~~", "## 7. 나", "~~~", "## 2. 다"), rule()::reapplyHeadingNumbers)).as("규칙은 ~~~ 를 코드로 보지 않지만 여기서는 건드리지 않는다")
                .containsOnlyKeys(4);
    }
}
