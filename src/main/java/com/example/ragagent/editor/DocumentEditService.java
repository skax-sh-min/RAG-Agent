package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.ChunkImageEditor;
import com.example.ragagent.service.CuratedImageStore;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.MarkdownCorrectionService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 문서 편집 화면(DOCUMENT_EDITOR_DESIGN)의 문서 열기와 저장 계획 — 변환 MD 와 저장된 청크를 읽어 줄로 잇고,
 * 화면이 보낸 수정이 어떤 청크를 바꾸는지 정한다. 아무것도 쓰지 않는다(쓰기는 {@link DocumentSaveService}).
 *
 * <p>고치는 대상은 <b>변환 MD</b> 이고 청크는 거기에 줄로 대응시킨다: 재인덱싱이 청크를 MD 에서 다시 만들므로, 청크만 고치면 다음 재인덱싱이 그 수정을 버린다.
 */
@Service
public class DocumentEditService {

    /** 화면이 연 뒤 문서가 바뀌었다 — 화면은 다시 불러와야 한다. */
    public static final class ChangedException extends RuntimeException implements Reason.Explained {
        private static final Reason WHY = Reason.of("editor.why.changed");

        public ChangedException() {
            super(WHY.korean());
        }

        @Override
        public Reason reason() {
            return WHY;
        }
    }

    public static final class NotFoundException extends RuntimeException implements Reason.Explained {
        private final Reason why;

        public NotFoundException(String docId) {
            super(Reason.of("editor.why.not-found", docId).korean());
            this.why = Reason.of("editor.why.not-found", docId);
        }

        @Override
        public Reason reason() {
            return why;
        }
    }

    private final AdminService adminService;
    private final DocRegistry docRegistry;
    private final AppProperties props;
    private final DocumentLoaderService loader;
    private final ChunkSplitter splitter;
    /** 최근에 연 문서 — 구간을 나눠 받는 동안과 계획을 다시 세우는 동안 같은 것을 거듭 읽지 않는다. 저장은 이것을 쓰지 않고 새로 읽는다. */
    private final Cache<String, EditorDocument> opened = Caffeine.newBuilder().maximumSize(6).expireAfterAccess(Duration.ofMinutes(30)).build();

    public DocumentEditService(AdminService adminService, DocRegistry docRegistry, AppProperties props, DocumentLoaderService loader, ChunkSplitter splitter) {
        this.adminService = adminService;
        this.docRegistry = docRegistry;
        this.props = props;
        this.loader = loader;
        this.splitter = splitter;
    }

    /**
     * 화면이 모은 수정.
     *
     * @param token   화면이 연 문서의 표({@link EditorDocument#token()})
     * @param touches 고친 블록들
     * @param choices 청크마다 고른 처리 방법({@link EditPlanner.Item#key()} → {@code one}·{@code prev}·{@code next}·{@code own}·{@code keep}).
     *                지킬 수 없는 선택은 자동으로 본다
     */
    public record Draft(String token, List<BlockEdits.Touch> touches, Map<String, String> choices) {}

    /** 처리 방법의 하나 — 번호가 어긋난 제목을 모두 다시 매긴다(값은 무엇이든). */
    public static final String NUMBERS = "num";

    /**
     * @param digest     계획의 지문 — 화면이 본 계획과 저장할 때 다시 세운 계획이 같은지 가린다
     * @param renumbered 번호를 다시 매긴 제목 수
     */
    public record Planned(EditorDocument doc, BlockEdits.Resolved edits, EditPlanner.Plan plan, String digest, int renumbered) {
        /** 저장하면 달라지는 것이 있는가 — MD 는 그대로인데 어긋난 청크만 다시 만드는 저장도 있다. */
        public boolean changed() {
            return !plan.lines().equals(doc.lines()) || plan.changed();
        }
    }

    /**
     * 저장 계획을 세운다. 미리보기와 저장이 같은 이 함수를 부른다.
     *
     * @throws IllegalArgumentException 고칠 수 없는 문서·자리이거나 쓸 수 없는 내용
     */
    public Planned plan(EditorDocument d, Draft draft) {
        if (d.state() != EditorDocument.State.OK) throw new RefusedException("editor.why.not-editable");
        for (BlockEdits.Touch t : draft.touches() == null ? List.<BlockEdits.Touch>of() : draft.touches()) {
            checkImages(t.content());
            if (t.after() != null) t.after().forEach(this::checkImages);
        }
        BlockEdits.Resolved edits = BlockEdits.resolve(d.lines(), d.blocks(), draft.touches());
        EditPlanner.Settings settings = settings(d);
        Map<String, String> choices = draft.choices() == null ? Map.of() : draft.choices();
        SectionSplitter sections = new SectionSplitter(loader, splitter, d.filename(), settings);
        EditPlanner.Plan plan = EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), edits.hunks(), settings, sections, choices);
        if (!choices.containsKey(NUMBERS) || plan.problem() != null || !numbered(d)) return checked(d, edits, choices, plan, 0);
        // 번호는 다른 수정이 끝난 모습에서 정해진다 — 그 MD 의 틀린 제목을 수정에 얹어 계획을 다시 세운다
        HeadingNumbers.Fixed f = HeadingNumbers.fix(d, edits, plan, HeadingNumbers.wrong(plan.lines(), numbering::reapplyHeadingNumbers),
                r -> EditPlanner.TO_MD.equals(resolution(choices, d.map().regions().indexOf(r))));
        if (f.count() == 0) return checked(d, edits, choices, plan, 0);
        return checked(d, f.edits(), choices, EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), f.edits().hunks(), settings, sections, choices, f.numbering()), f.count());
    }

    /**
     * 청크 화면에서 고친 본문의 계획 — 이 청크의 자리만 바꾸고, 다른 청크는 이 청크의 제목·표 머리글을 숨은 줄로 갖고 있을 때만 따라 바뀐다.
     *
     * @throws IllegalArgumentException MD 로 옮길 수 없는 수정(사유는 화면에 그대로 보인다)
     */
    public Planned planChunk(EditorDocument d, int chunk, String text) {
        for (String path : ChunkImageEditor.paths(text)) {
            if (!d.chunks().get(chunk).fullText().contains(path)) checkImage(path);
        }
        return focused(d, ChunkTextEdit.edit(d.lines(), d.map().entries().get(chunk), d.chunks().get(chunk).fullText(), text), new EditPlanner.Focus(chunk, false));
    }

    /** 청크 화면에서 지우는 계획 — MD 에서도 이 청크의 글을 지운다. */
    public Planned planRemoval(EditorDocument d, int chunk) {
        if (d.chunks().size() == 1) throw new RefusedException("editor.why.only-chunk");
        EditPlanner.Hunk h = ChunkTextEdit.remove(d.lines(), d.map(), chunk, settings(d).chapters());
        Planned p = focused(d, List.of(h), new EditPlanner.Focus(chunk, true));
        if (!gone(p, chunk)) throw notLinked();
        return p;
    }

    private static boolean gone(Planned p, int chunk) {
        return p.plan().problem() == null && p.plan().items().stream().anyMatch(i -> i.from() == chunk && i.kind() == EditPlanner.Kind.GONE);
    }

    /**
     * 지우면서 번호까지 다시 매기는 계획.
     *
     * @param from 이 삭제로 번호가 어긋나는 첫 제목({@code 1.2.3 월간})
     * @param to   다시 매긴 그 제목({@code 1.2.2 월간})
     */
    public record Renumbered(Planned planned, String from, String to) {}

    /**
     * {@link #planRemoval} 에 번호 다시 매기기를 얹는다. 규칙은 {@link #NUMBERS} 와 같아서, 전부터 어긋나 있던 제목도 함께 바로잡는다.
     *
     * @return 이 삭제로 새로 어긋나는 제목이 없으면(번호를 쓰지 않는 문서도 그렇다) {@code null}
     */
    public Renumbered planRenumbering(Planned removal, int chunk) {
        EditorDocument d = removal.doc();
        if (!numbered(d)) return null;
        List<String> lines = removal.plan().lines();
        SortedMap<Integer, String> wrong = HeadingNumbers.wrong(lines, numbering::reapplyHeadingNumbers);
        Set<String> before = HeadingNumbers.wrong(d.lines(), numbering::reapplyHeadingNumbers).keySet().stream().map(d.lines()::get).collect(Collectors.toSet());
        Integer first = wrong.keySet().stream().filter(i -> !before.contains(lines.get(i))).findFirst().orElse(null);
        if (first == null) return null;
        HeadingNumbers.Fixed f = HeadingNumbers.fix(d, removal.edits(), removal.plan(), wrong, r -> false);
        if (f.count() == 0) return null;
        Planned p = focused(d, f.edits(), new EditPlanner.Focus(chunk, true), f.numbering(), f.count());
        return gone(p, chunk) ? new Renumbered(p, title(lines.get(first)), title(wrong.get(first))) : null;
    }

    /** 화면에 글로 보일 제목 — 꾸밈 글자를 뺀다. */
    private static String title(String heading) {
        return heading.strip().substring(MdLines.headingLevel(heading)).replaceAll("[*`\\\\]", "").strip();
    }

    private Planned focused(EditorDocument d, List<EditPlanner.Hunk> hunks, EditPlanner.Focus focus) {
        Planned p = focused(d, new BlockEdits.Resolved(hunks, List.of()), focus, Set.of(), 0);
        if (p.plan().problem() != null) throw notLinked();
        return p;
    }

    private Planned focused(EditorDocument d, BlockEdits.Resolved edits, EditPlanner.Focus focus, Set<EditPlanner.Hunk> numbering, int renumbered) {
        EditPlanner.Settings settings = settings(d);
        return checked(d, edits, Map.of(), EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), edits.hunks(), settings,
                new SectionSplitter(loader, splitter, d.filename(), settings), focus, numbering), renumbered);
    }

    /**
     * 새 판을 이어받는 계획 — 화면의 수정이 아니라 두 판의 차이({@link EditionDiff})를 얹는다. 어긋난 구간은 손대야 할 때만 MD 내용으로 다시 만들고, 나머지는
     * 어긋난 채 옮긴다.
     *
     * @param rule 제목 번호를 매기는 규칙
     */
    Planned planEdition(EditorDocument d, List<EditPlanner.Hunk> hunks, UnaryOperator<String> rule) {
        EditPlanner.Settings settings = settings(d);
        SectionSplitter sections = new SectionSplitter(loader, splitter, d.filename(), settings);
        BlockEdits.Resolved edits = new BlockEdits.Resolved(hunks, List.of());
        List<DocumentLineMap.Region> regions = d.map().regions();
        Map<String, String> choices = new HashMap<>();
        for (int i = 0; i < regions.size(); i++) {
            DocumentLineMap.Region r = regions.get(i);
            if (hunks.stream().anyMatch(h -> EditPlanner.touches(h, r))) choices.put(EditPlanner.regionKey(i), EditPlanner.REMAKE);
        }
        EditPlanner.Plan plan = EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), hunks, settings, sections, choices);
        if (plan.problem() != null) return checked(d, edits, choices, plan, 0);
        SortedMap<Integer, String> wrong = HeadingNumbers.wrong(plan.lines(), rule);
        Set<String> headings = wrong.keySet().stream().map(plan.lines()::get).collect(Collectors.toSet());
        boolean more = false;
        for (int i = 0; i < regions.size(); i++) {
            if (choices.containsKey(EditPlanner.regionKey(i)) || d.lines().subList(regions.get(i).start(), regions.get(i).end()).stream().noneMatch(headings::contains)) {
                continue;
            }
            choices.put(EditPlanner.regionKey(i), EditPlanner.REMAKE);
            more = true;
        }
        if (more) {
            plan = EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), hunks, settings, sections, choices);
            if (plan.problem() != null) return checked(d, edits, choices, plan, 0);
        }
        if (wrong.isEmpty()) return checked(d, edits, choices, plan, 0);
        HeadingNumbers.Fixed f = HeadingNumbers.fix(d, edits, plan, wrong, r -> choices.containsKey(EditPlanner.regionKey(regions.indexOf(r))));
        return checked(d, f.edits(), choices, EditPlanner.plan(d.lines(), d.map(), d.chunkTexts(), f.edits().hunks(), settings, sections, choices, f.numbering()), f.count());
    }

    private static IllegalArgumentException notLinked() {
        return new RefusedException("editor.why.not-linked");
    }

    private EditPlanner.Settings settings(EditorDocument d) {
        return new EditPlanner.Settings(props.chunkSizeSafe(), props.minChunkSizeSafe(), props.embeddingSafe().maxChunkChars(), props.chunkSplitGranularSafe(),
                !SectionSplitter.pageStructured(d.filename()));
    }

    /** 계획을 저장한 뒤 다시 열었을 때 이어지는지 확인하고 지문을 붙인다. */
    private static Planned checked(EditorDocument d, BlockEdits.Resolved edits, Map<String, String> choices, EditPlanner.Plan plan, int renumbered) {
        if (plan.problem() == null) {
            // 저장한 뒤 다시 열었을 때 모든 청크가 새 MD 와 이어져야 한다 — 이어지지 않는 계획은 쓰지 않는다
            DocumentLineMap back = DocumentLineMap.of(plan.lines(),
                    plan.items().stream().filter(i -> i.kind() != EditPlanner.Kind.GONE).map(EditPlanner.Item::text).toList());
            int left = 0;           // 맞추지 않고 그대로 둔 구간은 어긋난 채 남는다
            int open = 0;
            for (int i = 0; i < d.map().regions().size(); i++) {
                if (resolution(choices, i) != null) continue;
                open++;
                left += d.map().regions().get(i).chunkCount();
            }
            if (back.divergedChunks() != left || back.regions().size() > open) {
                plan = new EditPlanner.Plan(plan.lines(), plan.items(), EditPlanner.Why.of("mismatch"), plan.hunks());
            }
        }
        StringBuilder sb = new StringBuilder();
        for (EditPlanner.Item i : plan.items()) if (i.kind() != EditPlanner.Kind.SAME) sb.append(i.kind()).append(i.from()).append(TextHash.sha256(i.text()));
        return new Planned(d, edits, plan, TextHash.sha256(sb.append(String.join("\n", plan.lines())).toString()), renumbered);
    }

    /** 어긋난 구간 {@code index} 를 맞추기로 한 방향({@link EditPlanner#TO_MD}·{@link EditPlanner#TO_CHUNKS}), 그대로 두면 {@code null}. */
    static String resolution(Map<String, String> choices, int index) {
        String how = choices.get(EditPlanner.regionKey(index));
        return EditPlanner.TO_MD.equals(how) || EditPlanner.TO_CHUNKS.equals(how) || EditPlanner.REMAKE.equals(how) ? how : null;
    }

    /** 그림 파일이 실제로 있는지 — 세터 주입(없으면 새 그림을 받지 않는다). */
    private CuratedImageStore images;

    @Autowired(required = false)
    public void setImages(CuratedImageStore images) {
        this.images = images;
    }

    /** 새로 쓰는 그림은 허용된 모양이고 실제로 있는 파일이어야 한다 — 화면이 보낸 경로를 그대로 믿으면 임의 경로가 청크에 박힌다. */
    private void checkImages(BlockEdits.Content c) {
        BlockEdits.newImages(c).forEach(this::checkImage);
    }

    private void checkImage(String path) {
        if (images == null || !images.isResolvable(path)) throw new RefusedException("editor.why.bad-image", String.valueOf(path));
    }

    /** 제목 번호 규칙 — 세터 주입(없으면 어긋난 번호를 세지 않는다). */
    private MarkdownCorrectionService numbering;

    @Autowired(required = false)
    public void setNumbering(MarkdownCorrectionService numbering) {
        this.numbering = numbering;
    }

    /**
     * 번호가 없거나 순서와 어긋나는 제목 수. 저장은 시키지 않으면 번호를 고치지 않는다(뒤쪽 청크가 줄줄이 바뀐다) — {@link #NUMBERS} 를 고르거나, 다음
     * 재인덱싱이 다시 매긴다. 번호를 쓰지 않는 문서와 슬라이드·쪽 단위 문서는 0 이다.
     */
    public int misnumbered(EditorDocument d, List<String> lines) {
        return numbered(d) ? HeadingNumbers.wrong(lines, numbering::reapplyHeadingNumbers).size() : 0;
    }

    private boolean numbered(EditorDocument d) {
        return numbering != null && !SectionSplitter.pageStructured(d.filename());
    }

    /** 절마다의 제목·장 번호·쪽 — 저장이 청크 메타데이터를 맞출 때 쓴다. */
    SectionIndex sections(EditorDocument d, List<String> lines) {
        return SectionIndex.of(loader, lines, SectionSplitter.pageStructured(d.filename()));
    }

    /**
     * 문서가 바뀐 뒤 앞서 모아 둔 수정을 새 문서에 다시 얹는다 — 고치기 전 글이 지금도 그대로인 블록에만. 같은 글이 여럿이면 원래 자리에 가까운 쪽이다.
     *
     * @param was 고칠 때의 블록 원문
     */
    public record Moved(BlockEdits.Touch touch, String was) {}

    public record Rebased(List<Moved> placed, List<Moved> lost) {}

    public Rebased rebase(EditorDocument d, List<Moved> moved) {
        List<Moved> found = new ArrayList<>();
        List<Moved> lost = new ArrayList<>();
        Set<Integer> used = new HashSet<>();
        Map<Integer, Integer> now = new HashMap<>();       // 그때의 블록 → 지금의 블록
        for (Moved m : moved == null ? List.<Moved>of() : moved) {
            BlockEdits.Touch t = m.touch();
            int at = BlockEdits.TOP;
            if (t.block() != BlockEdits.TOP) {
                at = d.blocks().stream().filter(b -> b.raw().equals(m.was()) && !used.contains(b.start()) && d.map().regionAt(b.start()) == null)
                        .map(MarkdownBlocks.Block::start).min(Comparator.comparingInt(s -> Math.abs(s - t.block()))).orElse(-2);
            }
            if (at == -2) lost.add(m);
            else {
                used.add(at);
                now.put(t.block(), at);
                found.add(m);
            }
        }
        List<Moved> placed = new ArrayList<>();
        for (Moved m : found) {
            BlockEdits.Touch t = m.touch();
            List<BlockEdits.Content> after = t.after() == null ? List.of() : t.after();
            // 옮긴 표는 손대지 않은 칸의 글을 원래 자리에서 읽는다 — 그 자리를 못 찾으면 이 수정도 얹을 수 없다
            if (after.stream().anyMatch(c -> c.from() != null && !now.containsKey(c.from()))) {
                lost.add(m);
                continue;
            }
            placed.add(new Moved(new BlockEdits.Touch(now.get(t.block()), t.action(), t.content(),
                    after.stream().map(c -> c.from() == null ? c : c.movedTo(now.get(c.from()))).toList()), m.was()));
        }
        return new Rebased(placed, lost);
    }

    /** 화면에서 고치던 블록을 MD 글자로 — [MD 글자로 고치기]가 고친 내용을 이어받게 한다. */
    public String markdown(EditorDocument d, Integer block, BlockEdits.Content content) {
        checkImages(content);
        return BlockEdits.markdown(d.lines(), d.blocks(), block, content);
    }

    /** 문서를 새로 읽는다. */
    public EditorDocument open(String docId) {
        DocRegistry.DocRegistryEntry entry = docRegistry.findByDocId(docId).orElseThrow(() -> new NotFoundException(docId));
        String filename = DocRegistry.filenameFromDocId(docId);
        List<AdminService.ChunkRow> chunks = adminService.getAllChunks(adminService.collectionFor(entry.version()), docId);
        Path md = markdownPath(docId);
        String text = "";
        if (md != null) {
            try {
                text = Files.readString(md, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("변환 MD 를 읽지 못했습니다: " + md.getFileName(), e);
            }
        }
        List<String> lines = MdLines.split(text);
        DocumentLineMap map = DocumentLineMap.of(lines, chunks.stream().map(AdminService.ChunkRow::fullText).toList());
        EditorDocument.State state = md == null ? EditorDocument.State.NO_MD
                : chunks.isEmpty() ? EditorDocument.State.NO_CHUNKS
                : map.mostlyDiverged() ? EditorDocument.State.DIVERGED : EditorDocument.State.OK;
        StringBuilder all = new StringBuilder(text);
        for (AdminService.ChunkRow c : chunks) all.append('\u0000').append(c.id()).append('\u0000').append(c.fullText());
        EditorDocument d = new EditorDocument(docId, filename, entry.displayName(), entry.version(), md, MdLines.crlf(text), lines,
                MarkdownBlocks.parse(lines), chunks, map, TextHash.sha256(all.toString()), state);
        opened.put(key(docId, d.token()), d);
        return d;
    }

    /** 화면이 연 그 문서 — 메모리에 없으면 다시 읽고, 그때와 달라졌으면 {@link ChangedException}. */
    public EditorDocument opened(String docId, String token) {
        EditorDocument d = token == null ? null : opened.getIfPresent(key(docId, token));
        if (d != null) return d;
        d = open(docId);
        if (token != null && !token.equals(d.token())) throw new ChangedException();
        return d;
    }

    private static String key(String docId, String token) {
        return token + ":" + docId;
    }

    /** 재인덱싱이 읽는 것과 같은 파일 — 교정본 먼저, 없으면 원본 변환본, 둘 다 없으면 {@code null}. */
    private Path markdownPath(String docId) {
        Path dir = Path.of(props.dataDir()).resolve("converted");
        for (String name : List.of(docId + "_corrected.md", docId + ".md")) {
            Path p = dir.resolve(name);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }
}
