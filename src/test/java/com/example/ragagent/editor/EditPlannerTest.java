package com.example.ragagent.editor;

import com.example.ragagent.editor.EditPlanner.Item;
import com.example.ragagent.editor.EditPlanner.Kind;
import com.example.ragagent.editor.EditPlanner.Plan;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.DocumentLoaderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 저장 계획(DOCUMENT_EDITOR_DESIGN §5) — 손댄 청크만 바뀌고, 저장 뒤 다시 열어도 모든 청크가 MD 와 이어진다. */
class EditPlannerTest {

    private static final EditPlanner.Settings S = new EditPlanner.Settings(600, 200, 0, false, true);
    private static final DocumentLoaderService LOADER = new DocumentLoaderService(null, Optional.empty());
    private static final EditPlanner.Splitter SPLITTER = new SectionSplitter(LOADER, new ChunkSplitter(), "x.md", S);

    private static String p(String word, int chars) {
        String s = (word + " 절차를 설명하는 문장입니다. 순서대로 확인하고 결과를 적습니다. ").repeat(1 + chars / 30);
        return s.substring(0, chars).strip();
    }

    private static final List<String> MD = MdLines.split(String.join("\n\n", "# 안내서", p("안내", 300), "## 점검", "### 매일", p("매일", 400), "### 주간", p("주간", 400),
            "## 백업", p("백업 하나", 280), p("백업 둘", 280), p("백업 셋", 280), "### 복구", p("복구", 350), "## 장애", p("장애", 300)));
    private static final List<String> CHUNKS = SPLITTER.split(String.join("\n", MD));
    private static final DocumentLineMap MAP = DocumentLineMap.of(MD, CHUNKS);

    private static int at(String text) {
        for (int i = 0; i < MD.size(); i++) if (MD.get(i).startsWith(text)) return i;
        throw new AssertionError(text);
    }

    private static int chunk(String text) {
        for (int i = 0; i < CHUNKS.size(); i++) if (CHUNKS.get(i).contains(text)) return i;
        throw new AssertionError(text);
    }

    private static EditPlanner.Hunk h(int a, int b, String... lines) {
        return new EditPlanner.Hunk(a, b, List.of(lines));
    }

    private static Plan plan(EditPlanner.Hunk... hunks) {
        return plan(Map.of(), hunks);
    }

    private static Plan plan(Map<String, String> choices, EditPlanner.Hunk... hunks) {
        Plan plan = EditPlanner.plan(MD, MAP, CHUNKS, List.of(hunks), S, SPLITTER, choices);
        // 언제나 지켜야 하는 것: 원래 청크를 잃거나 두 번 쓰지 않고, 저장한 뒤 다시 열면 빠짐없이 이어진다
        assertThat(plan.items().stream().map(Item::from).filter(i -> i >= 0).sorted().toList()).isEqualTo(IntStream.range(0, CHUNKS.size()).boxed().toList());
        assertThat(reopen(plan).regions()).isEmpty();
        assertThat(plan.lines()).as("계획의 MD = 수정을 그대로 적용한 MD").isEqualTo(applied(MD, List.of(hunks)));
        return plan;
    }

    static List<String> applied(List<String> md, List<EditPlanner.Hunk> hunks) {
        List<String> out = new ArrayList<>(md);
        for (int i = hunks.size() - 1; i >= 0; i--) {
            out.subList(hunks.get(i).start(), hunks.get(i).end()).clear();
            out.addAll(hunks.get(i).start(), hunks.get(i).lines());
        }
        return out;
    }

    private static DocumentLineMap reopen(Plan plan) {
        return DocumentLineMap.of(plan.lines(), plan.items().stream().filter(i -> i.kind() != Kind.GONE).map(Item::text).toList());
    }

    private static List<Item> changed(Plan p) {
        return p.items().stream().filter(i -> i.kind() != Kind.SAME).toList();
    }

    @Test
    @DisplayName("분할기가 만든 청크는 숨은 줄까지 모두 MD 에 대응한다")
    void mapsSplitterOutput() {
        assertThat(CHUNKS).hasSizeGreaterThan(4);
        assertThat(MAP.regions()).isEmpty();
        assertThat(MAP.entries().stream().flatMap(e -> e.hidden().stream()).flatMap(g -> g.lines().stream()).map(DocumentLineMap.Hidden::kind))
                .contains(DocumentLineMap.HiddenKind.PARENT, DocumentLineMap.HiddenKind.CONTINUED);
    }

    @Test
    @DisplayName("고친 것이 없으면 계획도 비었다")
    void nothing() {
        assertThat(plan().changed()).isFalse();
    }

    @Test
    @DisplayName("한 줄 고치기 — 그 청크만 바뀌고 숨은 상위 제목은 남는다")
    void fixInPlace() {
        int l = at("주간 절차");
        Plan p = plan(h(l, l + 1, MD.get(l) + " 고침"));
        assertThat(changed(p)).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.EDIT);
            assertThat(i.from()).isEqualTo(chunk("### 주간"));
            assertThat(i.text()).startsWith("## 점검\n### 주간").endsWith("고침");
            assertThat(i.why().code()).isEqualTo("edit.fits");
        });
    }

    @Test
    @DisplayName("길게 추가하면 그 청크만 나누고, 원래 글이 많이 남은 조각이 원래 청크다 — 나누지 않기를 고를 수 있다")
    void splitsWhenTooLong() {
        int l = at("주간 절차") + 1;
        EditPlanner.Hunk hunk = h(l, l, "", p("추가 하나", 400), "", p("추가 둘", 400));
        Plan p = plan(hunk);
        assertThat(p.count(Kind.NEW)).isPositive();
        assertThat(p.items().stream().filter(i -> i.from() == chunk("### 주간")).findFirst().orElseThrow().text()).contains("주간 절차");
        assertThat(p.items().stream().filter(i -> i.kind() == Kind.NEW)).allMatch(i -> i.text().startsWith("### 주간 ("));
        assertThat(changed(p).get(0).options()).contains(EditPlanner.ONE);

        Plan one = plan(Map.of(changed(p).get(0).key(), EditPlanner.ONE), hunk);
        assertThat(changed(one)).singleElement().extracting(Item::kind).isEqualTo(Kind.EDIT);
    }

    @Test
    @DisplayName("경계에 충분히 긴 새 소제목 — 이웃을 건드리지 않고 새 청크 하나")
    void newSectionAtBoundary() {
        int l = at("## 백업");
        assertThat(changed(plan(h(l, l, "### 월말", "", p("월말", 350), "")))).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.NEW);
            assertThat(i.text()).startsWith("## 점검\n### 월말");
        });
    }

    @Test
    @DisplayName("경계에 짧은 새 소제목 — 앞 청크에 넣는다. '따로 두기'를 고르면 새 청크가 된다")
    void tinySectionJoinsPrevious() {
        int l = at("## 백업");
        EditPlanner.Hunk hunk = h(l, l, "### 월말", "", "짧은 안내입니다.", "");
        Plan p = plan(hunk);
        assertThat(changed(p)).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.EDIT);
            assertThat(i.from()).isEqualTo(chunk("### 주간"));
            assertThat(i.options()).contains(EditPlanner.OWN, EditPlanner.NEXT);
        });
        Plan own = plan(Map.of(changed(p).get(0).key(), EditPlanner.OWN), hunk);
        assertThat(changed(own)).singleElement().extracting(Item::kind).isEqualTo(Kind.NEW);
    }

    /** 고를 칸이 달린 항목 하나. */
    private static Item asked(Plan p) {
        return p.items().stream().filter(i -> i.key() != null).reduce((a, b) -> {
            throw new AssertionError("고르는 칸이 둘");
        }).orElseThrow();
    }

    @Test
    @DisplayName("경계에 넣은 글 — 앞 청크·뒤 청크·새 청크를 고른 대로 따른다")
    void boundaryChoices() {
        int l = at("## 백업");
        EditPlanner.Hunk hunk = h(l, l, "경계에 넣은 짧은 글입니다.", "");
        Item auto = asked(plan(hunk));
        assertThat(auto.from()).isEqualTo(chunk("### 주간"));
        assertThat(auto.options()).containsExactly(EditPlanner.AUTO, EditPlanner.PREV, EditPlanner.NEXT, EditPlanner.OWN);

        Item next = asked(plan(Map.of(auto.key(), EditPlanner.NEXT), hunk));
        assertThat(next.from()).isEqualTo(chunk("백업 하나"));
        assertThat(next.text()).contains("경계에 넣은 짧은 글입니다.").contains("백업 하나");
        assertThat(next.choice()).isEqualTo(EditPlanner.NEXT);
        assertThat(next.options()).isEqualTo(auto.options());
        assertThat(asked(plan(Map.of(auto.key(), EditPlanner.PREV), hunk)).from()).isEqualTo(auto.from());
        assertThat(asked(plan(Map.of(auto.key(), EditPlanner.OWN), hunk))).satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.NEW);
            assertThat(i.why().code()).isEqualTo("new.own");
        });
    }

    @Test
    @DisplayName("짧아진 청크 — 합치지 않고 그대로 두거나, 어느 이웃과 합칠지 고른다")
    void shrunkenChoices() {
        int l = at("주간 절차");
        EditPlanner.Hunk hunk = h(l, l + 1, "짧게 남김.");
        Item auto = asked(plan(hunk));
        assertThat(auto.why().code()).isEqualTo("edit.merged");
        assertThat(auto.options()).contains(EditPlanner.PREV, EditPlanner.NEXT, EditPlanner.KEEP).doesNotContain(EditPlanner.OWN);

        Plan keep = plan(Map.of(auto.key(), EditPlanner.KEEP), hunk);
        assertThat(changed(keep)).singleElement().satisfies(i -> {
            assertThat(i.from()).isEqualTo(chunk("### 주간"));
            assertThat(i.text()).isEqualTo("## 점검\n### 주간\n\n짧게 남김.");
            assertThat(i.choice()).isEqualTo(EditPlanner.KEEP);
            assertThat(i.options()).isEqualTo(auto.options());
        });
        Item next = asked(plan(Map.of(auto.key(), EditPlanner.NEXT), hunk));
        assertThat(next.text()).contains("짧게 남김.").contains("백업 하나").doesNotContain("매일 절차");
        assertThat(next.why().code()).isIn("edit.joined", "edit.split");
        assertThat(asked(plan(Map.of(auto.key(), EditPlanner.PREV), hunk)).text()).contains("매일 절차").contains("짧게 남김.");
    }

    @Test
    @DisplayName("지킬 수 없는 선택은 내놓지 않고, 골라 두었어도 자동으로 본다")
    void impossibleChoices() {
        // 문서 맨 앞에는 앞 청크가, 맨 뒤에는 뒤 청크가 없다
        EditPlanner.Hunk top = h(0, 0, "맨 앞에 넣은 글입니다.", "");
        Item first = asked(plan(top));
        assertThat(first.options()).doesNotContain(EditPlanner.PREV).contains(EditPlanner.NEXT, EditPlanner.OWN);
        assertThat(asked(plan(Map.of(first.key(), EditPlanner.PREV), top)).choice()).isEqualTo(EditPlanner.AUTO);
        assertThat(asked(plan(h(MD.size(), MD.size(), "", "맨 뒤에 넣은 글입니다."))).options()).doesNotContain(EditPlanner.NEXT).contains(EditPlanner.PREV);

        // 길이 상한이 있으면 그보다 긴 '한 청크로'는 없다
        int l = at("주간 절차") + 1;
        List<EditPlanner.Hunk> hunk = List.of(h(l, l, "", p("추가 하나", 400), "", p("추가 둘", 400)));
        EditPlanner.Settings capped = new EditPlanner.Settings(600, 200, 1000, false, true);
        Plan p = EditPlanner.plan(MD, MAP, CHUNKS, hunk, capped, SPLITTER, Map.of("c" + chunk("### 주간"), EditPlanner.ONE));
        assertThat(p.count(Kind.NEW)).isPositive();
        assertThat(p.items()).allSatisfy(i -> {
            assertThat(i.options()).doesNotContain(EditPlanner.ONE);
            assertThat(i.choice()).isEqualTo(EditPlanner.AUTO);
        });
    }

    @Test
    @DisplayName("앞 청크가 이미 나뉘었으면 그 끝 조각과 합치지 않는다 — 앞 조각의 글이 두 번 들어간다")
    void doesNotJoinSplitNeighbour() {
        int a = at("매일 절차");
        int b = at("주간 절차");
        EditPlanner.Hunk[] both = {h(a, a, p("앞에 넣은 하나", 400), "", p("앞에 넣은 둘", 400), ""), h(b, b + 1, "짧게 남김.")};
        for (String choice : List.of(EditPlanner.AUTO, EditPlanner.PREV)) {
            Plan p = plan(Map.of("c" + chunk("### 주간"), choice), both);
            assertThat(p.items().stream().filter(i -> i.text() != null && i.text().contains("앞에 넣은 하나")).count()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("경계의 넣기·지우기가 겹쳐도 새 MD 의 줄 순서와 빈 줄은 고친 그대로다")
    void keepsLineOrder() {
        int l = at("## 백업");
        plan(h(l - 1, l - 1, "", "넣은 글이 뒤로 가는 경우입니다."));
        plan(h(l - 1, l - 1, "", "### 월말", "", p("월말", 350)));
        plan(h(l - 1, l - 1, "", "### 월말", "", p("월말", 350)), h(l, l + 2));
        plan(h(MD.size(), MD.size(), "", "### 끝", "", p("끝", 350)));
        int k = at("백업 둘") - 1;
        plan(h(k, k, "", "같은 절의 경계에 넣은 글입니다."));
    }

    @Test
    @DisplayName("거의 다 지우면 이웃과 합치고, 다 지우면 청크를 지운다")
    void mergesAndDeletes() {
        int l = at("주간 절차");
        Plan small = plan(h(l, l + 1, "짧게 남김."));
        assertThat(small.count(Kind.GONE)).isEqualTo(1);
        assertThat(small.items().stream().filter(i -> i.kind() == Kind.EDIT)).singleElement()
                .satisfies(i -> assertThat(i.text()).contains("매일 절차", "### 주간", "짧게 남김."));

        assertThat(changed(plan(h(at("### 주간"), at("## 백업"))))).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.GONE);
            assertThat(i.why().code()).isEqualTo("gone.deleted");
        });
    }

    @Test
    @DisplayName("상위 제목을 고치면 그 제목을 숨은 줄로 가진 청크가 따라 바뀐다 — 지우면 그 위의 제목이 된다")
    void followsHeading() {
        int l = at("## 점검");
        assertThat(plan(h(l, l + 1, "## 정기 점검")).items().get(chunk("### 주간"))).satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.FOLLOW);
            assertThat(i.text()).startsWith("## 정기 점검\n### 주간");
        });
        assertThat(plan(h(l, l + 1)).items().stream().filter(i -> i.from() == chunk("### 주간")).findFirst().orElseThrow().text())
                .startsWith("# 안내서\n### 주간");
    }

    @Test
    @DisplayName("제목 수준만 바꾸면 청크를 나누지 않는다")
    void levelChangeDoesNotSplit() {
        int l = at("### 주간");
        Plan p = plan(h(l, l + 1, "#### 주간"));
        assertThat(p.count(Kind.NEW)).isZero();
        assertThat(p.count(Kind.GONE)).isZero();
        assertThat(p.items().get(chunk("### 주간")).text()).startsWith("### 매일\n#### 주간");
    }

    @Test
    @DisplayName("어긋난 구간은 고칠 수 없고, 그 밖은 고칠 수 있다")
    void lockedRegion() {
        List<String> chunks = new ArrayList<>(CHUNKS);
        int c = chunk("### 주간");
        chunks.set(c, chunks.get(c).replace("주간 절차", "따로 고친 절차"));
        DocumentLineMap map = DocumentLineMap.of(MD, chunks);
        assertThat(map.regions()).singleElement().satisfies(r -> assertThat(r.firstChunk()).isEqualTo(c));
        int l = at("주간 절차");
        assertThat(EditPlanner.plan(MD, map, chunks, List.of(h(l, l + 1, "x")), S, SPLITTER, Map.of()).problem().code()).isEqualTo("locked");
        int d = at("복구 절차");
        Plan p = EditPlanner.plan(MD, map, chunks, List.of(h(d, d + 1, MD.get(d) + " 고침")), S, SPLITTER, Map.of());
        assertThat(p.problem()).isNull();
        assertThat(p.items().get(c).kind()).isEqualTo(Kind.SAME);
        assertThat(p.items().get(c).text()).isEqualTo(chunks.get(c));
    }

    // ── 어긋난 구간 맞추기(§7) ────────────────────────────────────────────────

    /** 한 청크만 청크 화면에서 따로 고친 문서. */
    private static List<String> editedChunk(String text, String from, String to) {
        List<String> out = new ArrayList<>(CHUNKS);
        out.set(chunk(text), out.get(chunk(text)).replace(from, to));
        return out;
    }

    private static Plan resolve(List<String> md, List<String> chunks, Map<String, String> choices, EditPlanner.Hunk... hunks) {
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        Plan p = EditPlanner.plan(md, map, chunks, List.of(hunks), S, SPLITTER, choices);
        assertThat(p.problem()).isNull();
        assertThat(p.lines()).as("계획의 MD = 수정을 그대로 적용한 MD").isEqualTo(applied(md, p.hunks()));
        assertThat(p.items().stream().map(Item::from).filter(i -> i >= 0).sorted().toList()).isEqualTo(IntStream.range(0, chunks.size()).boxed().toList());
        assertThat(reopen(p).regions()).as("맞춘 구간은 더 어긋나지 않는다").isEmpty();
        return p;
    }

    @Test
    @DisplayName("청크 내용으로 맞추기 — MD 만 바뀌고, 숨은 상위 제목은 MD 에 들어가지 않는다")
    void resolvesToChunks() {
        List<String> chunks = editedChunk("### 주간", "주간 절차", "따로 고친 절차");
        Plan p = resolve(MD, chunks, Map.of("r0", EditPlanner.TO_CHUNKS));
        assertThat(p.changed()).as("청크는 그대로다").isFalse();
        assertThat(p.items()).extracting(Item::text).isEqualTo(chunks);
        assertThat(p.items().get(chunk("### 주간")).start()).isEqualTo(at("### 주간"));
        assertThat(p.lines()).filteredOn(l -> l.equals("## 점검")).hasSize(1);
        assertThat(String.join("\n", p.lines())).contains("### 주간\n\n따로 고친 절차").doesNotContain("주간 절차를 설명하는 문장입니다. 순서대로 확인하고 결과를 적습니다. 주간");
    }

    @Test
    @DisplayName("MD 내용으로 맞추기 — 그 청크만 다시 만들고 id 를 잇는다. 다른 곳의 수정과 함께 할 수 있다")
    void resolvesToMd() {
        List<String> chunks = editedChunk("### 주간", "주간 절차", "따로 고친 절차");
        int far = at("장애 절차");
        Plan p = resolve(MD, chunks, Map.of("r0", EditPlanner.TO_MD), h(far, far + 1, MD.get(far) + " 고침"));
        assertThat(changed(p)).hasSize(2);
        assertThat(changed(p).get(0)).satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.EDIT);
            assertThat(i.from()).isEqualTo(chunk("### 주간"));
            assertThat(i.text()).isEqualTo(CHUNKS.get(chunk("### 주간")));
            assertThat(i.why().code()).isEqualTo("edit.resolved");
        });
        // 고르지 않은 구간은 그대로 어긋난 채 남고, 그 자리는 여전히 고칠 수 없다
        int l = at("주간 절차");
        assertThat(EditPlanner.plan(MD, DocumentLineMap.of(MD, chunks), chunks, List.of(h(l, l + 1, "x")), S, SPLITTER, Map.of("r0", EditPlanner.TO_MD)).problem().code())
                .isEqualTo("locked");
    }

    @Test
    @DisplayName("한쪽에만 있는 글 — 청크에 넣거나 MD 에서 지우고, MD 에 넣거나 청크를 지운다")
    void resolvesOneSided() {
        int c = chunk("### 주간");
        List<String> less = new ArrayList<>(CHUNKS);
        less.remove(c);
        Plan add = resolve(MD, less, Map.of("r0", EditPlanner.TO_MD));
        assertThat(changed(add)).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.NEW);
            assertThat(i.text()).contains("### 주간").contains("주간 절차");
            assertThat(i.key()).as("처리 방법은 묻지 않는다").isNull();
        });
        assertThat(String.join("\n", resolve(MD, less, Map.of("r0", EditPlanner.TO_CHUNKS)).lines())).doesNotContain("### 주간").contains("### 매일").doesNotContain("\n\n\n");

        List<String> more = new ArrayList<>(CHUNKS);
        more.add(c + 1, "## 점검\n### 월간\n\n청크에만 있는 월간 점검 글입니다.");
        assertThat(DocumentLineMap.of(MD, more).regions()).singleElement().satisfies(r -> assertThat(r.start()).isEqualTo(r.end()));
        assertThat(String.join("\n", resolve(MD, more, Map.of("r0", EditPlanner.TO_CHUNKS)).lines()))
                .contains("\n\n### 월간\n\n청크에만 있는 월간 점검 글입니다.\n\n## 백업");
        assertThat(changed(resolve(MD, more, Map.of("r0", EditPlanner.TO_MD)))).singleElement().satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.GONE);
            assertThat(i.from()).isEqualTo(c + 1);
        });
    }

    @Test
    @DisplayName("MD 의 제목이 청크 내용으로 바뀌면, 그 제목을 숨은 줄로 가진 다른 청크도 따라 바뀐다")
    void resolvedHeadingIsFollowed() {
        List<String> chunks = editedChunk("### 매일", "## 점검", "## 정기 점검");
        Plan p = resolve(MD, chunks, Map.of("r0", EditPlanner.TO_CHUNKS));
        assertThat(p.items().get(chunk("### 주간"))).satisfies(i -> {
            assertThat(i.kind()).isEqualTo(Kind.FOLLOW);
            assertThat(i.text()).startsWith("## 정기 점검\n### 주간");
        });
    }

    @Test
    @DisplayName("분할기가 원래 빼는 줄은 어긋난 것이 아니다 — 합친 슬라이드의 반복 제목과 청크 사이의 구분선")
    void droppedLinesAreNotDiverged() {
        EditPlanner.Settings s = new EditPlanner.Settings(600, 200, 0, false, false);
        EditPlanner.Splitter sp = new SectionSplitter(LOADER, new ChunkSplitter(), "x.pptx", s);
        List<String> md = MdLines.split("[페이지: 1]\n\n## 장\n\n### 절\n\n" + p("첫 쪽", 200) + "\n\n[페이지: 2]\n\n## 장\n\n### 절\n\n" + p("둘째 쪽", 200));
        List<String> chunks = sp.split(String.join("\n", md));
        assertThat(chunks).as("같은 제목의 슬라이드 둘은 한 청크다").hasSize(1);
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        assertThat(map.regions()).isEmpty();
        assertThat(map.entries().get(0).omitted()).hasSize(2);

        // 고친 뒤에도 뺀 채로 둔다. 앞의 제목을 고쳐 더는 반복이 아니면 뒤의 제목이 나온다
        int l = md.size() - 1;
        Plan body = EditPlanner.plan(md, map, chunks, List.of(h(l, l + 1, md.get(l) + " 고침")), s, sp, Map.of());
        assertThat(body.items()).singleElement().satisfies(i -> assertThat(i.text().lines().filter("## 장"::equals)).hasSize(1));
        Plan head = EditPlanner.plan(md, map, chunks, List.of(h(2, 3, "## 새 장")), s, sp, Map.of());
        assertThat(reopen(head).regions()).isEmpty();
        assertThat(head.items().stream().map(Item::text).filter(java.util.Objects::nonNull)).anyMatch(t -> t.contains("## 새 장")).anyMatch(t -> t.lines().anyMatch("## 장"::equals));

        int second = md.lastIndexOf("## 장");
        for (EditPlanner.Hunk edit : List.of(h(second, second + 1, "## 다른 장"), h(second + 2, second + 3, "### 다른 절"), h(second, second + 1), h(4, 5, "### 새 절"),
                h(second - 1, second - 1, "", "쪽 표지와 제목 사이에 넣은 글"), h(second + 1, second + 1, "제목 사이에 넣은 글"))) {
            Plan other = EditPlanner.plan(md, map, chunks, List.of(edit), s, sp, Map.of());
            assertThat(reopen(other).regions()).as(edit.toString()).isEmpty();
        }

        List<String> ruled = new ArrayList<>(MD);
        ruled.addAll(at("## 백업"), List.of("---", ""));
        assertThat(DocumentLineMap.of(ruled, CHUNKS).regions()).isEmpty();
        ruled.set(ruled.indexOf("---"), "청크에 없는 글");
        assertThat(DocumentLineMap.of(ruled, CHUNKS).regions()).hasSize(1);
    }

    @Test
    @DisplayName("쪽 단위 문서를 청크 내용으로 맞춰도 쪽 표지는 제자리다")
    void keepsPageMarks() {
        List<String> md = MdLines.split("[페이지: 1]\n\n## 하나\n\n옛 글 하나\n\n[페이지: 2]\n\n## 둘\n\n옛 글 둘\n\n[페이지: 3]\n\n## 셋\n\n글 셋");
        List<String> chunks = List.of("## 하나\n\n새 글 하나", "## 둘\n\n새 글 둘", "## 셋\n\n글 셋");
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        assertThat(map.regions()).hasSize(1);
        EditPlanner.Hunk h = new RegionMerge(md, map.regions().get(0), chunks, false).toChunks();
        assertThat(String.join("\n", applied(md, List.of(h))))
                .isEqualTo("[페이지: 1]\n\n## 하나\n\n새 글 하나\n\n[페이지: 2]\n\n## 둘\n\n새 글 둘\n\n[페이지: 3]\n\n## 셋\n\n글 셋");
    }

    @Test
    @DisplayName("쪽 단위 문서 — 쪽을 넘어 합치지 않고, 쪽 표지 뒤에 넣은 글은 그 쪽의 것이다")
    void respectsPages() {
        EditPlanner.Settings s = new EditPlanner.Settings(600, 200, 0, false, false);
        EditPlanner.Splitter sp = new SectionSplitter(LOADER, new ChunkSplitter(), "x.pptx", s);
        List<String> md = MdLines.split("[페이지: 1]\n\n## 하나\n\n" + p("하나", 300) + "\n\n[페이지: 2]\n\n## 둘\n\n" + p("둘", 300));
        List<String> chunks = sp.split(String.join("\n", md));
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        assertThat(chunks).hasSize(2);
        Plan small = EditPlanner.plan(md, map, chunks, List.of(h(4, 5, "짧다")), s, sp, Map.of());
        assertThat(small.items()).extracting(Item::kind).containsExactly(Kind.EDIT, Kind.SAME);
        assertThat(small.items().get(0).options()).as("쪽을 넘는 합치기는 고를 수 없다").doesNotContain(EditPlanner.NEXT);
        int after = md.indexOf("[페이지: 2]") + 1;
        Plan own = EditPlanner.plan(md, map, chunks, List.of(h(after, after, "", "## 앞선 둘", "", p("앞선", 300))), s, sp, Map.of());
        assertThat(own.items()).extracting(Item::kind).containsExactly(Kind.SAME, Kind.NEW, Kind.SAME);
        assertThat(String.join("\n", own.lines())).contains("[페이지: 2]\n\n## 앞선 둘");
    }

    @Test
    @DisplayName("여러 청크에 걸친 표 — 머리글을 고치면 뒤 조각이 따라 바뀌고, 열을 넣으면 모든 조각의 열 수가 같다")
    void tableAcrossChunks() {
        List<String> md = new ArrayList<>(List.of("## 표", "", "| 항목 | 값 |", "| --- | --- |"));
        for (int i = 0; i < 40; i++) md.add("| 항목 이름 " + i + " | 값을 적은 칸 " + i + " 입니다 |");
        List<String> chunks = SPLITTER.split(String.join("\n", md));
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(map.regions()).isEmpty();

        Plan head = EditPlanner.plan(md, map, chunks, List.of(h(2, 3, "| 이름 | 값 |")), S, SPLITTER, Map.of());
        assertThat(head.items().get(0).kind()).isEqualTo(Kind.EDIT);
        assertThat(head.items().stream().skip(1)).isNotEmpty().allSatisfy(i -> {
            assertThat(i.kind()).isEqualTo(Kind.FOLLOW);
            assertThat(i.text()).contains("| 이름 | 값 |").doesNotContain("| 항목 | 값 |");
        });

        List<String> wide = md.subList(2, md.size()).stream().map(l -> l + (l.contains("---") ? " --- |" : " 새 |")).toList();
        Plan column = EditPlanner.plan(md, map, chunks, List.of(new EditPlanner.Hunk(2, md.size(), wide)), S, SPLITTER, Map.of());
        assertThat(column.items().stream().filter(i -> i.text() != null).flatMap(i -> i.text().lines()).filter(MdLines::table))
                .allMatch(l -> TableEdit.cells(l).size() == 3);
        assertThat(reopen(column).regions()).isEmpty();
    }

    @Test
    @DisplayName("코드가 두 청크에 걸쳐 있을 때 여는 줄을 고치면 뒤 조각의 다시 연 줄도 바뀐다")
    void codeAcrossChunks() {
        List<String> md = new ArrayList<>(List.of("## 코드", "", "```java"));
        for (int i = 0; i < 60; i++) md.add("int value" + i + " = compute(" + i + ");");
        md.add("```");
        List<String> chunks = SPLITTER.split(String.join("\n", md));
        DocumentLineMap map = DocumentLineMap.of(md, chunks);
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(map.regions()).isEmpty();
        Plan p = EditPlanner.plan(md, map, chunks, List.of(h(2, 3, "```kotlin")), S, SPLITTER, Map.of());
        assertThat(p.items().stream().skip(1)).isNotEmpty().allSatisfy(i -> assertThat(i.text()).contains("```kotlin").doesNotContain("```java"));
    }

    @Test
    @DisplayName("절 정보 — 인덱싱과 같은 장 번호를 줄마다 되짚는다")
    void sectionMeta() {
        SectionIndex x = SectionIndex.of(LOADER, MD, false);
        assertThat(x.meta(at("### 주간"), at("### 주간") + 3)).containsEntry(MetaKey.HEADING, "주간").containsEntry(MetaKey.CHAPTER_NO, "1.2");
        assertThat(x.meta(0, at("## 점검") + 1)).containsEntry(MetaKey.HEADING, "안내서").containsEntry(MetaKey.CHAPTER_NO, "1");
    }
}
