package com.example.ragagent.editor;

import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.editor.DocumentLineMap.Entry;
import com.example.ragagent.editor.DocumentLineMap.Hidden;
import com.example.ragagent.editor.DocumentLineMap.HiddenGroup;
import com.example.ragagent.editor.DocumentLineMap.HiddenKind;
import com.example.ragagent.editor.DocumentLineMap.Region;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 저장 계획 — 변환 MD 의 수정이 어떤 청크를 어떻게 바꾸는가(DOCUMENT_EDITOR_DESIGN §5). 화면의 미리보기와 실제 저장이 <b>같은 함수</b>를 부른다.
 *
 * <p><b>문서를 다시 나누지 않는다.</b> 손댄 청크만 보고, 크기에 맞으면 그 자리에서 고치고, 크거나 새 제목이 들어왔으면 그 청크의 글만 기존 분할기로 나누고,
 * 너무 작아졌으면 이웃과 합친다. 계획 밖의 청크는 본문이 바뀌지 않는다. 예외가 하나 있다 — 다른 자리의 제목·표 머리글을 숨은 줄로 옮겨 둔 청크는 원래 줄이
 * 바뀌면 함께 고친다({@link Kind#FOLLOW}).
 *
 * <p>청크와 MD 가 어긋난 구간은 건드리지 않는다. 고른 방법에 그 구간을 맞추는 방향이 있으면({@link #TO_MD}·{@link #TO_CHUNKS}) 함께 계획한다 — 편집과 같은
 * 저장·취소 경로를 타게 하려는 것이다.
 *
 * <p>순수 클래스다: DB 도 LLM 도 부르지 않는다. 나누기는 {@link Splitter} 로 받는다(실제로는 {@code DocumentLoaderService} + {@link ChunkSplitter}).
 */
public final class EditPlanner {

    /** MD 줄 [{@code start}, {@code end}) 를 {@code lines} 로 바꾼다. 넣기만 하면 {@code start == end}. */
    public record Hunk(int start, int end, List<String> lines) {}

    /**
     * @param chapters 제목이 실제 장 구조인 형식(md·docx·txt)인가 — 슬라이드·쪽 단위 형식(pptx·pdf)은 상위 제목을 덧붙이지 않는다
     * @param maxChars 임베딩 서버의 길이 상한(0 = 없음)
     */
    public record Settings(int chunkSize, int minSize, int maxChars, boolean granular, boolean chapters) {
        int min() {
            return granular ? 0 : minSize;
        }

        /** 나누지 않고 한 청크로 두는 길이. 이 아래는 둘로 나눠도 한쪽이 최소 크기보다 작아지기 쉽다. */
        int limit() {
            int l = chunkSize + min();
            return maxChars > 0 ? Math.min(l, maxChars) : l;
        }

        int hardMax() {
            return maxChars > 0 ? maxChars : Integer.MAX_VALUE;
        }
    }

    /** MD 조각을 청크 본문들로 나눈다. */
    public interface Splitter {
        List<String> split(String md);
    }

    public enum Kind { SAME, EDIT, NEW, GONE, FOLLOW }

    /** 사람에게 보일 이유 — 메시지 키의 끝({@code editor.why.*})과 인자. */
    public record Why(String code, List<Object> args) {
        static Why of(String code, Object... args) {
            return new Why(code, List.of(args));
        }
    }

    /**
     * 저장 뒤의 청크 하나(또는 없어지는 청크 하나).
     *
     * @param from    원래 청크 번호, 새 청크면 -1
     * @param text    새 본문({@link Kind#GONE} 이면 {@code null})
     * @param start   새 MD 에서 자기 줄의 시작(어긋난 청크·없어지는 청크는 -1)
     * @param key     처리 방법을 고를 때의 이름, 고를 것이 없으면 {@code null}
     * @param options 고를 수 있는 처리 방법({@code auto} 포함) — 지킬 수 없는 것은 넣지 않는다
     * @param choice  이 계획이 실제로 따른 처리 방법. 고른 것을 지킬 수 없게 됐으면 {@code auto}
     */
    public record Item(Kind kind, int from, String text, String oldText, int start, int end, Why why, String key, List<String> options,
                       String choice) {}

    /**
     * @param problem 저장할 수 없는 까닭(메시지 키의 끝), 없으면 {@code null}
     * @param hunks   MD 에 실제로 하는 수정 전부 — 화면이 보낸 것과, 어긋난 구간을 청크 내용으로 맞추는 것(줄 순서)
     */
    public record Plan(List<String> lines, List<Item> items, Why problem, List<Hunk> hunks) {
        public long count(Kind k) {
            return items.stream().filter(i -> i.kind() == k).count();
        }

        public boolean changed() {
            return items.stream().anyMatch(i -> i.kind() != Kind.SAME);
        }
    }

    public static final String AUTO = "auto";
    public static final String ONE = "one";
    public static final String PREV = "prev";
    public static final String NEXT = "next";
    public static final String OWN = "own";
    /** 짧아진 청크를 이웃과 합치지 않고 그대로 둔다. */
    public static final String KEEP = "keep";

    /** 어긋난 구간을 MD 내용으로(청크를 다시 만든다) · 청크 내용으로(MD 를 고친다) 맞춘다 — 이름은 {@link #regionKey}. */
    public static final String TO_MD = "md";
    public static final String TO_CHUNKS = "chunks";
    /** {@link #TO_MD} 와 같되 그 구간 안을 고치는 수정도 받는다 — 새 판 이어받기만 쓴다(화면에서는 어긋난 구간을 맞춘 뒤에야 고칠 수 있다). */
    static final String REMAKE = "remake";

    /**
     * 청크 하나만 다루는 계획(청크 화면의 저장·삭제) — 수정은 모두 이 청크의 것이고, 나누거나 이웃과 합치지 않는다(임베딩 길이 상한을 넘을 때만 나눈다).
     *
     * @param remove 이 청크를 없앤다. MD 에 남긴 줄(이어지는 절의 제목 등, {@link ChunkTextEdit#remove})은 다음 청크로 옮긴다
     */
    public record Focus(int chunk, boolean remove) {}

    /** 어긋난 구간의 이름 — {@link DocumentLineMap#regions()} 의 순번. */
    public static String regionKey(int index) {
        return "r" + index;
    }

    private static final Pattern PIECE_NO = Pattern.compile(" \\((\\d+)\\)$");
    private static final Pattern PAGE = Pattern.compile("^\\[페이지:\\s*\\d+]$");

    private final List<String> old;
    private final DocumentLineMap map;
    private final List<String> chunks;
    private final Settings settings;
    private final Splitter splitter;
    private final Map<String, String> choices;
    private final Focus focus;
    private final Set<Hunk> numbering;
    private final Context was;

    private EditPlanner(List<String> md, DocumentLineMap map, List<String> chunks, Settings settings, Splitter splitter, Map<String, String> choices, Focus focus,
                        Set<Hunk> numbering) {
        this.old = md;
        this.map = map;
        this.chunks = chunks;
        this.settings = settings;
        this.splitter = splitter;
        this.choices = choices == null ? Map.of() : choices;
        this.focus = focus;
        this.numbering = numbering;
        this.was = new Context(md);
    }

    public static Plan plan(List<String> md, DocumentLineMap map, List<String> chunks, List<Hunk> hunks, Settings settings, Splitter splitter,
                            Map<String, String> choices) {
        return plan(md, map, chunks, hunks, settings, splitter, choices, Set.of());
    }

    /**
     * @param numbering {@code hunks} 가운데 제목 번호만 고치는 것(같은 객체인지로 가리는 집합) — 그것만 닿은 청크는 내용이 그대로이므로 나누거나 합치지 않고
     *                  {@link Kind#FOLLOW} 로 센다
     */
    static Plan plan(List<String> md, DocumentLineMap map, List<String> chunks, List<Hunk> hunks, Settings settings, Splitter splitter,
                     Map<String, String> choices, Set<Hunk> numbering) {
        return new EditPlanner(md, map, chunks, settings, splitter, choices, null, numbering).run(hunks);
    }

    /** 청크 화면의 계획 — {@code hunks} 는 {@link ChunkTextEdit} 이 만든, 이 청크의 자리 안의 수정이다. */
    public static Plan plan(List<String> md, DocumentLineMap map, List<String> chunks, List<Hunk> hunks, Settings settings, Splitter splitter, Focus focus) {
        return plan(md, map, chunks, hunks, settings, splitter, focus, Set.of());
    }

    /** @param numbering {@code hunks} 가운데 제목 번호만 고치는 것 — 이 청크의 자리 밖이어도 된다 */
    static Plan plan(List<String> md, DocumentLineMap map, List<String> chunks, List<Hunk> hunks, Settings settings, Splitter splitter, Focus focus, Set<Hunk> numbering) {
        return new EditPlanner(md, map, chunks, settings, splitter, null, focus, numbering).run(hunks);
    }

    private boolean numbers(Hunk h) {
        return numbering.contains(h);
    }

    private boolean focused(Unit u) {
        return focus != null && u.chunk == focus.chunk();
    }

    // ── 줄과 묶음 ────────────────────────────────────────────────────────────

    /** 새 MD 의 한 줄. {@code old} 는 이 줄이 이어받은 옛 줄(없으면 -1), {@code fresh} 는 짝 없이 새로 생긴 제목. */
    private static final class Line {
        final String text;
        final int old;
        final boolean changed;
        final boolean fresh;
        int at;

        Line(String text, int old, boolean changed, boolean fresh) {
            this.text = text;
            this.old = old;
            this.changed = changed;
            this.fresh = fresh;
        }
    }

    /** 청크 하나 몫의 새 줄들 — 원래 청크, 어긋난 구간, 또는 경계에 새로 넣은 내용. */
    private static final class Unit {
        final int chunk;            // 원래 청크 번호, 아니면 -1
        final Region region;        // 어긋난 구간
        final List<Line> lines = new ArrayList<>();
        boolean touched;
        boolean renumbered;         // 제목 번호만 고친 줄이 있다
        String key;                 // 경계에 넣은 내용의 이름
        boolean resolved;           // MD 에만 있던 어긋난 구간 — 처리 방법을 묻지 않는다
        boolean canPrev;            // 그 내용을 앞·뒤 청크에 붙일 수 있는가
        boolean canNext;

        Unit(int chunk, Region region) {
            this.chunk = chunk;
            this.region = region;
        }

        boolean locked() {
            return region != null;
        }

        boolean hasContent() {
            return lines.stream().anyMatch(l -> !MdLines.empty(l.text));
        }

        Line first() {
            return lines.stream().filter(l -> !MdLines.empty(l.text)).findFirst().orElse(null);
        }

        Line last() {
            Line out = null;
            for (Line l : lines) if (!MdLines.empty(l.text)) out = l;
            return out;
        }
    }

    /** 한 MD 에서 줄마다의 제목·펜스·표 정보. */
    private static final class Context {
        final List<String> lines;
        final int[] level;
        final int[] fence;
        final int[] section;        // 이 줄이 속한 절의 제목 줄(자신이 제목이면 자신), 없으면 -1
        final int[] page;           // 앞에 나온 [페이지: N] 수

        Context(List<String> lines) {
            this.lines = lines;
            int n = lines.size();
            fence = MdLines.fenceOpen(lines);
            level = new int[n];
            section = new int[n];
            page = new int[n];
            int s = -1;
            int p = 0;
            for (int i = 0; i < n; i++) {
                level[i] = fence[i] >= 0 ? 0 : MdLines.headingLevel(lines.get(i));
                if (level[i] > 0) s = i;
                if (fence[i] < 0 && PAGE.matcher(lines.get(i).strip()).matches()) p++;
                section[i] = s;
                page[i] = p;
            }
        }

        /** 이 제목의 바로 위 제목 줄, 없으면 -1. */
        int parent(int heading) {
            for (int k = heading - 1; k >= 0; k--) if (level[k] > 0 && level[k] < level[heading]) return k;
            return -1;
        }

        /** 이 줄이 든 표의 첫 줄, 표가 아니면 -1. */
        int table(int i) {
            if (fence[i] >= 0 || !MdLines.table(lines.get(i))) return -1;
            int s = i;
            while (s > 0 && fence[s - 1] < 0 && MdLines.table(lines.get(s - 1))) s--;
            return s;
        }

        /** 이 줄 <b>뒤</b>가 아직 코드 블록 안인가. */
        boolean openAfter(int i) {
            return fence[i] >= 0 && (fence[i] == i || !MdLines.fence(lines.get(i)));
        }
    }

    // ── 계획 ────────────────────────────────────────────────────────────────

    private Plan run(List<Hunk> hunks) {
        List<Hunk> edits = new ArrayList<>(hunks);
        Map<Hunk, Region> ofRegion = new IdentityHashMap<>();
        for (Region r : map.regions()) {
            if (!TO_CHUNKS.equals(how(r))) continue;
            Hunk h = new RegionMerge(old, r, chunks, settings.chapters()).toChunks();
            if (h == null) return refused(Why.of("resolve.failed", r.firstChunk() + 1));
            edits.add(h);
            ofRegion.put(h, r);
        }
        edits.sort(Comparator.comparingInt(Hunk::start).thenComparingInt(Hunk::end));
        List<Hunk> small = new ArrayList<>();
        for (Hunk h : edits) {
            if (ofRegion.containsKey(h) || numbers(h)) {
                small.add(h);
                continue;
            }
            for (Region r : map.regions()) {
                if (touches(h, r) && !REMAKE.equals(how(r))) return refused(Why.of("locked"));
            }
            small.addAll(refine(h));
        }
        List<Unit> units = assign(small, freshHeadings(hunks), ofRegion);
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            if (!u.locked() || u.region.chunkCount() > 0 || !byMd(u.region)) continue;
            Unit found = new Unit(-1, null);        // MD 에만 있던 글 — 새로 넣은 글처럼 청크로 만든다
            found.lines.addAll(u.lines);
            found.touched = true;
            found.resolved = true;
            found.key = regionKey(map.regions().indexOf(u.region));
            units.set(i, found);
        }
        List<Line> all = new ArrayList<>();
        int[] moved = new int[old.size()];
        Arrays.fill(moved, -1);
        for (Unit u : units) {
            for (Line l : u.lines) {
                l.at = all.size();
                if (l.old >= 0) moved[l.old] = l.at;
                all.add(l);
            }
        }
        List<String> now = all.stream().map(l -> l.text).toList();
        Context ctx = new Context(now);
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit u = units.get(i);
            if (u.locked()) {
                if (byMd(u.region)) {
                    items.addAll(remake(u, ctx));
                    continue;
                }
                for (int c = u.region.firstChunk(); c <= u.region.lastChunk(); c++) items.add(same(c, chunks.get(c), -1, -1));
                continue;
            }
            if (!u.touched) {
                items.add(follow(u, ctx, moved));
                continue;
            }
            if (!u.hasContent()) {
                if (u.chunk >= 0) items.add(gone(u.chunk, Why.of("gone.deleted")));
                continue;
            }
            int lo = i;
            int hi = i;
            Room room = room(units, i, ctx, items);
            String choice = room.settle(!focused(u) ? choices.getOrDefault(key(u), AUTO) : focus.remove() ? NEXT : ONE);
            boolean widened = false;
            for (int round = 0; round < 2; round++) {
                boolean wantPrev = round == 0 && PREV.equals(choice) && u.key == null;
                boolean wantNext = round == 0 && NEXT.equals(choice) && u.key == null;
                boolean tooSmall = !focused(u) && tooSmall(u, length(units, lo, hi)) && !OWN.equals(choice) && !ONE.equals(choice) && !KEEP.equals(choice);
                if (!wantPrev && !wantNext && !tooSmall) break;
                boolean next = mergeable(units, hi, hi + 1, ctx);
                boolean prev = mergeable(units, lo - 1, lo, ctx) && absorbable(items, units.get(lo - 1));
                boolean continues = next && ctx.level[units.get(hi + 1).first().at] == 0;
                if (wantNext ? next : !wantPrev && continues) hi++;
                else if (prev) lo--;
                else if (next && !wantPrev) hi++;
                else break;
                widened = true;
            }
            if (lo < i) {
                // 앞 청크와 합친다 — 이미 낸 결과를 거둔다
                Unit p = units.get(lo);
                items.removeIf(x -> x.from() == p.chunk && x.from() >= 0);
            }
            items.addAll(render(units, lo, hi, i, ctx, widened, choice, room));
            i = hi;
        }
        Why failed = ofRegion.isEmpty() ? null : place(items, now);
        return new Plan(now, List.copyOf(items), failed, List.copyOf(edits));
    }

    private boolean byMd(Region r) {
        return TO_MD.equals(how(r)) || REMAKE.equals(how(r));
    }

    /** 이 수정이 어긋난 구간의 줄에 닿는가. */
    static boolean touches(Hunk h, Region r) {
        return h.end() > h.start() ? h.start() < r.end() && r.start() < h.end() : h.start() > r.start() && h.start() < r.end();
    }

    private Plan refused(Why why) {
        return new Plan(old, List.of(), why, List.of());
    }

    /** 이 어긋난 구간을 어느 쪽으로 맞추기로 했나, 그대로 두면 {@code null}. */
    private String how(Region r) {
        return choices.get(regionKey(map.regions().indexOf(r)));
    }

    /** 청크 내용으로 맞춘 구간의 청크들이 새 MD 의 어디인지 채운다 — 이어지지 않는 청크가 있으면 그 까닭을 돌려준다. */
    private Why place(List<Item> items, List<String> now) {
        List<Integer> live = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) if (items.get(i).kind() != Kind.GONE) live.add(i);
        List<Entry> entries = DocumentLineMap.of(now, live.stream().map(i -> items.get(i).text()).toList()).entries();
        for (int k = 0; k < live.size(); k++) {
            Item i = items.get(live.get(k));
            Region r = i.start() >= 0 ? null : map.regions().stream().filter(x -> i.from() >= x.firstChunk() && i.from() <= x.lastChunk()).findFirst().orElse(null);
            if (r == null || !TO_CHUNKS.equals(how(r))) continue;
            Entry e = entries.get(k);
            if (!e.aligned()) return Why.of("resolve.failed", i.from() + 1);
            items.set(live.get(k), new Item(i.kind(), i.from(), i.text(), i.oldText(), e.start(), e.end(), i.why(), i.key(), i.options(), i.choice()));
        }
        return null;
    }

    /** 어긋난 구간의 청크를 MD 내용으로 다시 만든다 — 글이 가장 많이 겹치는 청크의 id 를 잇는다. */
    private List<Item> remake(Unit u, Context ctx) {
        List<Integer> free = new ArrayList<>();
        for (int c = u.region.firstChunk(); c <= u.region.lastChunk(); c++) free.add(c);
        List<Item> out = new ArrayList<>();
        if (u.hasContent()) {
            Range whole = range(u.lines);
            boolean one = free.size() == 1 && ctx.page[whole.start()] == ctx.page[whole.end() - 1] && body(u.lines).length() <= settings.limit();
            List<Range> ranges = one ? List.of(whole) : pieces(u.lines, ctx);
            int[] number = {0};
            for (int r = 0; r < ranges.size(); r++) {
                Range g = ranges.get(r);
                String text = decorate(g, r == 0 ? u : null, r > 0 ? ranges.get(r - 1) : null, ctx, number);
                Set<String> lines = own(g, ctx).stream().filter(l -> !MdLines.empty(l)).map(MdLines::norm).collect(Collectors.toSet());
                int best = -1;
                int most = ranges.size() == 1 && free.size() == 1 ? -1 : 0;
                for (int c : free) {
                    int hits = MdLines.split(chunks.get(c)).stream().map(MdLines::norm).filter(lines::contains).mapToInt(String::length).sum();
                    if (hits > most) {
                        most = hits;
                        best = c;
                    }
                }
                free.remove((Integer) best);
                String was = best < 0 ? null : chunks.get(best);
                if (text.equals(was)) out.add(same(best, text, g.start(), g.end()));
                else out.add(new Item(best < 0 ? Kind.NEW : Kind.EDIT, best, text, was, g.start(), g.end(), Why.of(best < 0 ? "new.resolved" : "edit.resolved"), null, List.of(), AUTO));
            }
        }
        for (int c : free) out.add(gone(c, Why.of("gone.resolved")));
        return out;
    }

    private static String key(Unit u) {
        return u.key != null ? u.key : "c" + u.chunk;
    }

    /** 최소 크기보다 작아진 묶음인가 — 원래부터 작던 청크는 아니다. */
    private boolean tooSmall(Unit u, int length) {
        return length < settings.min() && (u.chunk < 0 || chunks.get(u.chunk).length() >= settings.min());
    }

    /**
     * 이 묶음에서 지킬 수 있는 처리 방법.
     *
     * @param prev  앞 청크에 붙일 수 있는가(쪽을 넘거나 어긋난 구간이거나 이미 나뉜 청크면 아니다)
     * @param small 자동이면 이웃과 합칠 만큼 작아졌는가
     * @param join  원래 청크라 이웃과 통째로 합치는 것인가 — 거짓이면 경계에 넣은 글만 옮긴다
     */
    private record Room(boolean prev, boolean next, boolean small, boolean join) {
        String settle(String choice) {
            boolean ok = switch (choice) {
                case PREV -> prev;
                case NEXT -> next;
                case OWN -> !join;
                case KEEP -> join && small;
                case ONE -> true;
                default -> false;
            };
            return ok ? choice : AUTO;
        }
    }

    private Room room(List<Unit> units, int i, Context ctx, List<Item> items) {
        Unit u = units.get(i);
        if (u.key != null) return new Room(u.canPrev, u.canNext, false, false);
        boolean prev = mergeable(units, i - 1, i, ctx) && absorbable(items, units.get(i - 1));
        boolean next = mergeable(units, i, i + 1, ctx) && units.get(i + 1).chunk >= 0;
        return new Room(prev, next, tooSmall(u, length(units, i, i)) && (prev || next), true);
    }

    /** 이미 결과를 낸 앞 묶음과 합쳐도 되는가 — 통째로 청크 하나일 때만(이미 나뉘거나 합쳐진 것은 다시 건드리지 않는다). */
    private static boolean absorbable(List<Item> items, Unit prev) {
        if (prev.chunk < 0) return false;
        List<Item> made = items.stream().filter(x -> x.from() == prev.chunk).toList();
        if (made.size() != 1 || made.get(0).kind() == Kind.GONE || items.get(items.size() - 1) != made.get(0)) return false;
        // 나뉜 청크의 끝 조각이 원래 id 를 가진 경우 — 합치면 앞 조각의 글이 두 번 들어간다
        return made.get(0).start() == prev.first().at && made.get(0).end() == prev.last().at + 1;
    }

    private boolean mergeable(List<Unit> units, int a, int b, Context ctx) {
        if (a < 0 || b >= units.size()) return false;
        Unit x = units.get(a);
        Unit y = units.get(b);
        if (x.locked() || y.locked() || !x.hasContent() || !y.hasContent()) return false;
        return ctx.page[x.last().at] == ctx.page[y.first().at];
    }

    private static int length(List<Unit> units, int lo, int hi) {
        int n = 0;
        for (int i = lo; i <= hi; i++) n += body(units.get(i).lines).length() + (i > lo ? 2 : 0);
        return n;
    }

    private static String body(List<Line> lines) {
        List<String> out = new ArrayList<>();
        boolean started = false;
        for (Line l : lines) {
            if (!started && MdLines.empty(l.text)) continue;
            started = true;
            out.add(l.text);
        }
        while (!out.isEmpty() && MdLines.empty(out.get(out.size() - 1))) out.remove(out.size() - 1);
        return String.join("\n", out).strip();
    }

    private Item same(int chunk, String text, int start, int end) {
        return new Item(Kind.SAME, chunk, text, text, start, end, null, null, List.of(), AUTO);
    }

    private Item gone(int chunk, Why why) {
        return new Item(Kind.GONE, chunk, null, chunks.get(chunk), -1, -1, why, null, List.of(), AUTO);
    }

    // ── 수정을 청크에 나눠 맡기기 ─────────────────────────────────────────────

    /** 짝 없이 새로 생긴 제목 줄(정규화한 글). 고치거나 수준만 바꾼 제목은 새 제목이 아니다. */
    private Map<Hunk, List<String>> freshHeadings(List<Hunk> hunks) {
        Map<Hunk, List<String>> out = new HashMap<>();
        for (Hunk h : hunks) {
            int removed = 0;
            for (int i = h.start(); i < h.end(); i++) if (was.level[i] > 0) removed++;
            List<String> added = new ArrayList<>();
            int[] fence = MdLines.fenceOpen(h.lines());
            for (int i = 0; i < h.lines().size(); i++) if (fence[i] < 0 && MdLines.headingLevel(h.lines().get(i)) > 0) added.add(h.lines().get(i));
            if (added.size() > removed) out.put(h, List.copyOf(added.subList(removed, added.size())));
        }
        return out;
    }

    /** 긴 블록의 수정을 줄 단위로 쪼갠다 — 블록 하나(표·목록·코드)가 여러 청크에 걸쳐 있을 때 바뀐 줄만 그 청크의 것이 된다. */
    static List<Hunk> refineLines(List<String> old, Hunk h) {
        int a = h.start();
        int b = h.end();
        List<String> n = h.lines();
        int s = 0;
        while (a + s < b && s < n.size() && old.get(a + s).equals(n.get(s))) s++;
        int e = 0;
        while (b - e > a + s && n.size() - e > s && old.get(b - 1 - e).equals(n.get(n.size() - 1 - e))) e++;
        List<String> mid = n.subList(s, n.size() - e);
        int from = a + s;
        int to = b - e;
        int rows = to - from;
        List<Hunk> out = new ArrayList<>();
        if (rows == 0 && mid.isEmpty()) return out;
        if (rows <= 1 || mid.size() <= 1 || (long) rows * mid.size() > 4_000_000L) {
            pairUp(from, to, mid, out);
            return out;
        }
        // 가운데의 같은 줄을 기준으로 더 쪼갠다(LCS)
        int[][] lcs = new int[rows + 1][mid.size() + 1];
        for (int i = rows - 1; i >= 0; i--) {
            for (int j = mid.size() - 1; j >= 0; j--) {
                lcs[i][j] = old.get(from + i).equals(mid.get(j)) && !mid.get(j).isBlank() ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        int si = 0;
        int sj = 0;
        while (i < rows && j < mid.size()) {
            if (old.get(from + i).equals(mid.get(j)) && !mid.get(j).isBlank() && lcs[i][j] == lcs[i + 1][j + 1] + 1) {
                if (i > si || j > sj) pairUp(from + si, from + i, mid.subList(sj, j), out);
                i++;
                j++;
                si = i;
                sj = j;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        if (rows > si || mid.size() > sj) pairUp(from + si, to, mid.subList(sj, mid.size()), out);
        return out;
    }

    private List<Hunk> refine(Hunk h) {
        return refineLines(old, h);
    }

    /** 바뀐 줄끼리 차례로 짝짓고 남는 것은 마지막 짝에 붙인다. */
    private static void pairUp(int from, int to, List<String> mid, List<Hunk> out) {
        int rows = to - from;
        int k = Math.min(rows, mid.size());
        if (k == 0) {
            out.add(new Hunk(from, to, List.copyOf(mid)));
            return;
        }
        for (int i = 0; i < k; i++) {
            boolean last = i == k - 1;
            out.add(new Hunk(from + i, last ? to : from + i + 1, List.copyOf(last ? mid.subList(i, mid.size()) : mid.subList(i, i + 1))));
        }
    }

    private List<Unit> assign(List<Hunk> hunks, Map<Hunk, List<String>> fresh, Map<Hunk, Region> ofRegion) {
        List<String> freshLines = new ArrayList<>(fresh.values().stream().flatMap(List::stream).toList());
        // 원래 순서의 묶음들: 맞은 청크와 어긋난 구간
        List<Unit> base = new ArrayList<>();
        int[] owner = new int[old.size()];
        Arrays.fill(owner, -1);
        List<Object[]> order = new ArrayList<>();
        for (Entry e : map.entries()) if (e.aligned()) order.add(new Object[] {e.start(), 1, e});
        for (Region r : map.regions()) order.add(new Object[] {r.start(), 0, r});
        order.sort((x, y) -> {
            int c = Integer.compare((Integer) x[0], (Integer) y[0]);
            return c != 0 ? c : Integer.compare((Integer) x[1], (Integer) y[1]);
        });
        for (Object[] o : order) {
            Unit u = o[2] instanceof Entry e ? new Unit(e.index(), null) : new Unit(-1, (Region) o[2]);
            int s = o[2] instanceof Entry e ? e.start() : ((Region) o[2]).start();
            int t = o[2] instanceof Entry e ? e.end() : ((Region) o[2]).end();
            for (int i = s; i < t; i++) owner[i] = base.size();
            base.add(u);
        }
        if (base.isEmpty()) base.add(new Unit(-1, null));
        // 묶음 사이의 줄: 표지부터는 뒤 묶음, 그 앞의 빈 줄은 앞 묶음
        for (int i = 0; i < old.size(); ) {
            if (owner[i] >= 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < old.size() && owner[j] < 0) j++;
            int prev = i > 0 ? owner[i - 1] : -1;
            int next = j < old.size() ? owner[j] : -1;
            boolean marker = prev < 0;
            for (int k = i; k < j; k++) {
                marker |= MdLines.marker(old.get(k));
                owner[k] = marker && next >= 0 || prev < 0 ? Math.max(next, 0) : prev;
            }
            i = j;
        }
        Map<Integer, List<Unit>> own = new HashMap<>();        // 앞 묶음 번호 → 그 뒤에 서는 새 묶음들
        int at = 0;
        for (Hunk h : hunks) {
            for (; at < h.start(); at++) base.get(owner[at]).lines.add(new Line(old.get(at), at, false, false));
            Unit target;
            Region r = ofRegion.get(h);
            if (r != null) {
                target = base.stream().filter(u -> u.region == r).findFirst().orElseThrow();
            } else if (h.end() > h.start()) {
                int o = owner[h.start()];
                if (numbers(h)) base.get(o).renumbered = true;
                else for (int i = h.start(); i < h.end(); i++) {
                    base.get(owner[i]).touched |= !MdLines.empty(old.get(i));
                    if (!MdLines.empty(old.get(i)) && MdLines.empty(old.get(h.start()))) o = owner[i];
                }
                target = base.get(o);
            } else {
                target = focus == null ? boundary(h, base, owner, own) : base.stream().filter(this::focused).findFirst().orElseThrow();
            }
            boolean pair = h.end() - h.start() >= 1 && !h.lines().isEmpty();
            for (int i = 0; i < h.lines().size(); i++) {
                String t = h.lines().get(i);
                target.lines.add(new Line(t, pair && i == 0 && !MdLines.empty(t) ? h.start() : -1, true, r == null && !numbers(h) && freshLines.remove(t)));
            }
            if (!numbers(h) && h.lines().stream().anyMatch(l -> !MdLines.empty(l))) target.touched = true;
            at = Math.max(at, h.end());
            if (h.end() == h.start()) keepOrder(h.start(), target, base, owner);
        }
        for (; at < old.size(); at++) base.get(owner[at]).lines.add(new Line(old.get(at), at, false, false));
        List<Unit> out = new ArrayList<>(own.getOrDefault(-1, List.of()));
        for (int i = 0; i < base.size(); i++) {
            if (!out.contains(base.get(i))) out.add(base.get(i));
            out.addAll(own.getOrDefault(i, List.of()));
        }
        return out;
    }

    /**
     * 경계에 넣은 글이 앞 묶음의 것이 아니면, 그 뒤에 남은 빈 줄도 앞 묶음에서 뗀다 — 앞 묶음에 두면 새 MD 에서 넣은 글보다 앞으로 올라가 줄 순서가
     * 바뀐다.
     */
    private void keepOrder(int at, Unit target, List<Unit> base, int[] owner) {
        int after = at;
        while (after < old.size() && MdLines.empty(old.get(after))) after++;
        if (after == at || base.get(owner[at]) == target) return;
        int prev = owner[at];
        if (after < old.size()) {
            for (int k = at; k < after && owner[k] == prev; k++) owner[k] = owner[after];
        } else {
            base.add(target);       // 문서 끝 — 뒤 묶음이 없어 넣은 묶음이 남은 빈 줄을 갖는다
            for (int k = at; k < after; k++) owner[k] = base.size() - 1;
        }
    }

    /** 넣기만 하는 수정이 어느 청크의 것인가(§5.1). */
    private Unit boundary(Hunk h, List<Unit> base, int[] owner, Map<Integer, List<Unit>> own) {
        int before = h.start() - 1;
        while (before >= 0 && MdLines.empty(old.get(before)) && !MdLines.marker(old.get(before))) before--;
        boolean startsPage = before >= 0 && MdLines.marker(old.get(before));
        int after = h.start();
        while (after < old.size() && old.get(after).isBlank()) after++;
        boolean endsPage = after < old.size() && MdLines.marker(old.get(after));
        while (after < old.size() && MdLines.empty(old.get(after))) after++;
        while (before >= 0 && MdLines.empty(old.get(before))) before--;
        int p = before < 0 ? -1 : owner[before];
        int n = after >= old.size() ? -1 : owner[after];
        if (p == n && p >= 0) return base.get(p);
        boolean canPrev = p >= 0 && !base.get(p).locked() && !startsPage;
        boolean canNext = n >= 0 && !base.get(n).locked() && !endsPage;
        String key = "n" + h.start();
        String choice = choices.getOrDefault(key, AUTO);
        String first = h.lines().stream().filter(l -> !MdLines.empty(l)).findFirst().orElse("");
        boolean heading = MdLines.headingLevel(first) > 0;
        int size = String.join("\n", h.lines()).strip().length();
        Unit pick;
        if (OWN.equals(choice)) pick = null;
        else if (PREV.equals(choice) && canPrev) pick = base.get(p);
        else if (NEXT.equals(choice) && canNext) pick = base.get(n);
        else if (heading) pick = size >= Math.max(1, settings.min()) || !canPrev ? null : base.get(p);
        else if (canPrev && (!canNext || was.level[after] > 0)) pick = base.get(p);
        else if (canPrev) pick = chunks.get(base.get(p).chunk).length() <= chunks.get(base.get(n).chunk).length() ? base.get(p) : base.get(n);
        else pick = canNext ? base.get(n) : null;
        if (pick != null) {
            // 앞뒤 경계에 모두 넣어 같은 청크로 모였으면, 이미 고른 쪽의 칸을 남긴다
            if (pick.key == null || AUTO.equals(choices.getOrDefault(pick.key, AUTO))) {
                pick.key = key;
                pick.canPrev = canPrev;
                pick.canNext = canNext;
            }
            return pick;
        }
        Unit fresh = new Unit(-1, null);
        fresh.key = key;
        fresh.canPrev = canPrev;
        fresh.canNext = canNext;
        if (n >= 0 && !base.get(n).hasContent()) {      // 쪽 표지 바로 뒤에 넣었다 — 이미 뒤 묶음에 담긴 표지를 이리로 옮겨 순서를 지킨다
            fresh.lines.addAll(base.get(n).lines);
            base.get(n).lines.clear();
        }
        own.computeIfAbsent(n >= 0 ? n - 1 : p, k -> new ArrayList<>()).add(fresh);
        return fresh;
    }

    // ── 새 본문 만들기 ────────────────────────────────────────────────────────

    /** 한 청크 몫으로 정해진 새 MD 줄 구간. */
    private record Range(int start, int end) {}

    private List<Item> render(List<Unit> units, int lo, int hi, int asked, Context ctx, boolean widened, String choice, Room room) {
        List<Line> lines = new ArrayList<>();
        for (int i = lo; i <= hi; i++) lines.addAll(units.get(i).lines);
        Unit u = units.get(asked);
        int len = length(units, lo, hi);
        int before = 0;
        for (int i = lo; i <= hi; i++) if (units.get(i).chunk >= 0) before += chunks.get(units.get(i).chunk).length();
        boolean fresh = lines.stream().anyMatch(l -> l.fresh);
        // 경계에 통째로 새로 선 묶음의 첫 제목은 그 묶음의 제목이라 나눌 까닭이 아니다
        if (u.chunk < 0 && lo == hi) fresh = lines.stream().filter(l -> l.fresh).count() > 1;
        boolean fits = settings.maxChars() <= 0 || whole(units, lo, hi, lines, ctx).length() <= settings.maxChars();
        if (ONE.equals(choice) && !fits) choice = AUTO;
        boolean one = (len <= settings.limit() || len <= before) && !fresh || ONE.equals(choice);
        List<Range> ranges = one ? List.of(range(lines)) : pieces(lines, ctx);

        // 원래 청크의 id 는 그 글이 가장 많이 남은 조각이 갖는다
        Map<Integer, Integer> ownerOf = new HashMap<>();
        for (int i = lo; i <= hi; i++) for (Line l : units.get(i).lines) if (units.get(i).chunk >= 0 && l.old >= 0 && !MdLines.empty(l.text)) ownerOf.put(l.at, units.get(i).chunk);
        int[] keep = new int[ranges.size()];
        Arrays.fill(keep, -1);
        for (int i = lo; i <= hi; i++) {
            int c = units.get(i).chunk;
            if (c < 0 || focused(units.get(i)) && focus.remove()) continue;
            int best = -1;
            int most = 0;
            for (int r = 0; r < ranges.size(); r++) {
                if (keep[r] >= 0) continue;
                int hits = 0;
                for (int k = ranges.get(r).start(); k < ranges.get(r).end(); k++) if (ownerOf.getOrDefault(k, -1) == c) hits += ctx.lines.get(k).length() + 1;
                if (hits > most) {
                    most = hits;
                    best = r;
                }
            }
            if (best >= 0) keep[best] = c;
        }

        List<Item> out = new ArrayList<>();
        List<Item> lost = new ArrayList<>();
        for (int i = lo; i <= hi; i++) {
            int c = units.get(i).chunk;
            if (c >= 0 && Arrays.stream(keep).noneMatch(k -> k == c)) lost.add(gone(c, units.get(i).hasContent() && !focused(units.get(i)) ? Why.of("gone.merged") : Why.of("gone.deleted")));
        }
        List<String> options = options(u, room, ranges.size() > 1, fits, length(units, asked, asked), choice);
        Unit lead = units.get(lo);
        int[] number = {pieceNumber(lead)};
        boolean offered = false;
        for (int r = 0; r < ranges.size(); r++) {
            Range g = ranges.get(r);
            String text = ranges.size() == 1 ? whole(units, lo, hi, lines, ctx) : decorate(g, r == 0 ? lead : null, r > 0 ? ranges.get(r - 1) : null, ctx, number);
            boolean mine = keep[r] >= 0;
            String was = mine ? chunks.get(keep[r]) : null;
            Why why;
            if (!mine) why = u.chunk < 0 && r == 0 ? Why.of("new.own") : ctx.level[g.start()] > 0 ? Why.of("new.heading") : Why.of("new.overflow");
            else if (ranges.size() > 1) why = Why.of("edit.split", len, ranges.size());
            else if (widened) why = Why.of(PREV.equals(choice) || NEXT.equals(choice) ? "edit.joined" : "edit.merged", text.length());
            else if (len > settings.limit() && ONE.equals(choice)) why = Why.of("edit.one", text.length());
            else why = Why.of("edit.fits", text.length());
            if (mine && text.equals(was)) {
                out.add(same(keep[r], text, g.start(), g.end()));
                continue;
            }
            // 고르는 칸은 이 묶음에서 처음으로 바뀐 청크에 단다(원래 청크가 글자까지 그대로일 수 있다)
            boolean choosable = !offered && options.size() > 1 && !u.resolved;
            offered |= choosable;
            out.add(new Item(mine ? Kind.EDIT : Kind.NEW, keep[r], text, was, g.start(), g.end(), why, choosable ? key(u) : null, choosable ? options : List.of(), choice));
        }
        out.addAll(lost);
        return out;
    }

    /** 묶음 전체를 나누지 않고 한 청크로 둘 때의 본문. */
    private String whole(List<Unit> units, int lo, int hi, List<Line> lines, Context ctx) {
        Unit lead = units.get(lo);
        return lo == hi && lead.chunk >= 0 ? inPlace(lead, ctx) : decorate(range(lines), lead, null, ctx, new int[] {pieceNumber(lead)});
    }

    /** @param length 고른 묶음만의 길이 */
    private List<String> options(Unit u, Room room, boolean split, boolean fits, int length, String choice) {
        List<String> out = new ArrayList<>(List.of(AUTO));
        if ((split || ONE.equals(choice)) && fits) out.add(ONE);
        // 이웃과 합치기는 짧은 청크에서만 묻는다 — 긴 청크를 합치면 곧바로 다시 나뉜다
        if (!room.join() || room.small() || PREV.equals(choice) || NEXT.equals(choice) || length < settings.chunkSize() / 2) {
            if (room.prev()) out.add(PREV);
            if (room.next()) out.add(NEXT);
        }
        if (!room.join()) out.add(OWN);
        else if (room.small()) out.add(KEEP);
        return List.copyOf(out);
    }

    private static Range range(List<Line> lines) {
        int s = -1;
        int e = -1;
        for (Line l : lines) {
            if (MdLines.empty(l.text)) continue;
            if (s < 0) s = l.at;
            e = l.at + 1;
        }
        return new Range(s, e);
    }

    /** 이 줄들을 기존 분할기로 나눠, 조각마다의 줄 구간을 돌려준다. */
    private List<Range> pieces(List<Line> lines, Context ctx) {
        Range whole = range(lines);
        List<String> body = ctx.lines.subList(whole.start(), whole.end());
        String page = null;
        for (int k = whole.start() - 1; k >= 0 && page == null; k--) if (ctx.fence[k] < 0 && PAGE.matcher(ctx.lines.get(k).strip()).matches()) page = ctx.lines.get(k).strip();
        // 코드 블록이나 표의 중간에서 시작하면 앞머리를 붙여야 분할기가 그 안임을 안다
        List<String> head = new ArrayList<>();
        int s = whole.start();
        if (ctx.fence[s] >= 0 && ctx.fence[s] < s) head.add(ctx.lines.get(ctx.fence[s]));
        String text = (page == null ? "" : page + "\n\n") + (head.isEmpty() ? "" : head.get(0) + "\n") + String.join("\n", body)
                + (ctx.openAfter(whole.end() - 1) ? "\n```" : "");
        List<Range> out = new ArrayList<>();
        try {
            List<String> made = splitter.split(text).stream().filter(t -> !t.isBlank()).toList();
            List<String> full = MdLines.split(text);
            int shift = full.size() - (ctx.openAfter(whole.end() - 1) ? 1 : 0) - body.size();
            DocumentLineMap m = DocumentLineMap.of(full, made);
            if (m.regions().isEmpty() && !made.isEmpty()) {
                for (Entry e : m.entries()) {
                    int a = Math.max(whole.start(), e.start() - shift + whole.start());
                    int b = Math.min(whole.end(), e.end() - shift + whole.start());
                    while (a < b && MdLines.empty(ctx.lines.get(a))) a++;
                    if (a < b) out.add(new Range(a, b));
                }
            }
        } catch (RuntimeException e) {
            out.clear();
        }
        return out.isEmpty() ? pack(whole, ctx) : out;
    }

    /** 분할기의 결과를 줄로 되짚지 못했을 때 — 블록(표·코드)을 가르지 않고 크기만 맞춰 담는다. */
    private List<Range> pack(Range whole, Context ctx) {
        List<Range> out = new ArrayList<>();
        int s = whole.start();
        int size = 0;
        for (int k = whole.start(); k < whole.end(); k++) {
            boolean cut = ctx.fence[k] < 0 && (ctx.lines.get(k).isBlank() && size >= settings.chunkSize() || MdLines.marker(ctx.lines.get(k)) && size > 0);
            if (cut) {
                out.add(new Range(s, k));
                s = k + 1;
                size = 0;
            } else {
                size += ctx.lines.get(k).length() + 1;
            }
        }
        while (s < whole.end() && MdLines.empty(ctx.lines.get(s))) s++;
        if (s < whole.end()) out.add(new Range(s, whole.end()));
        return out;
    }

    private Entry entry(Unit u) {
        return u.chunk < 0 ? null : map.entries().get(u.chunk);
    }

    private static Hidden leadHeading(Entry e) {
        if (e == null) return null;
        for (HiddenGroup g : e.hidden()) {
            if (g.before() != e.start()) continue;
            for (Hidden h : g.lines()) if (h.kind() == HiddenKind.PARENT || h.kind() == HiddenKind.CONTINUED) return h;
        }
        return null;
    }

    private int pieceNumber(Unit u) {
        Hidden h = leadHeading(entry(u));
        if (h == null || h.kind() != HiddenKind.CONTINUED) return 0;
        Matcher m = PIECE_NO.matcher(h.suffix());
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** 조각의 본문 = 숨은 앞머리(제목 · 코드 이어짐 · 표 머리글) + 자기 줄 + 코드 닫기. */
    private String decorate(Range g, Unit lead, Range previous, Context ctx, int[] number) {
        List<String> out = new ArrayList<>();
        int first = g.start();
        if (lead != null) {
            Entry e = entry(lead);
            boolean bare = e != null && leadHeading(e) == null && was.level[e.start()] == 0;    // 원래 제목 없이 시작하던 청크
            if (!bare || ctx.level[first] > 0) out.addAll(heading(ctx, first, " (" + Math.max(1, number[0]) + ")"));
        } else {
            boolean sameSection = previous != null && ctx.section[first] >= 0 && ctx.level[first] == 0 && ctx.section[previous.end() - 1] == ctx.section[first];
            number[0] = sameSection ? number[0] + 1 : 0;
            out.addAll(heading(ctx, first, " (" + Math.max(1, number[0]) + ")"));
        }
        if (ctx.level[first] > 0) number[0] = 0;
        int fence = ctx.fence[first];
        if (fence >= 0 && fence < first) {
            out.add(ChunkSplitter.CODE_CONTINUATION_BEFORE);
            out.add(ctx.lines.get(fence).strip());
        }
        int table = ctx.table(first);
        if (table >= 0 && table < first) {
            out.add(ctx.lines.get(table).strip());
            if (table + 1 < first) out.add(ctx.lines.get(table + 1).strip());
        }
        out.addAll(own(g, ctx));
        if (ctx.openAfter(g.end() - 1)) {
            out.add("```");
            out.add(ChunkSplitter.CODE_CONTINUATION_AFTER);
        }
        return String.join("\n", out).strip();
    }

    private static List<String> own(Range g, Context ctx) {
        return ctx.lines.subList(g.start(), g.end());
    }

    /** 청크 첫 줄 앞에 둘 제목 — 첫 줄이 제목이면 상위 제목, 아니면 그 절의 제목 + 번호. */
    private List<String> heading(Context ctx, int first, String suffix) {
        if (ctx.level[first] > 0) {
            if (!settings.chapters() || ctx.level[first] < 3) return List.of();
            int p = ctx.parent(first);
            return p < 0 ? List.of() : List.of(ctx.lines.get(p).strip());
        }
        int h = ctx.section[first];
        if (h < 0 || !settings.chapters() && ctx.page[h] != ctx.page[first]) return List.of();
        return List.of(ctx.lines.get(h).strip() + suffix, "");
    }

    /** 청크를 그 자리에서 고친다 — 숨은 줄은 자리를 지키고, 원래 줄이 바뀐 것만 새 내용으로 갈아 끼운다. */
    private String inPlace(Unit u, Context ctx) {
        Entry e = entry(u);
        List<HiddenGroup> groups = new ArrayList<>(e.hidden());
        List<String> out = new ArrayList<>();
        Line first = u.first();
        boolean leadChanged = first.old != e.start() || was.level[e.start()] != ctx.level[first.at];
        boolean started = false;
        Map<Integer, Boolean> dropped = new HashMap<>();        // 쪽마다 — 반복 제목을 계속 빼는가
        for (Line l : u.lines) {
            if (!started) {
                if (MdLines.empty(l.text)) continue;
                started = true;
                HiddenGroup g = groups.stream().filter(x -> x.before() == e.start()).findFirst().orElse(null);
                if (g != null) groups.remove(g);
                if (leadChanged) {
                    Hidden h = leadHeading(e);
                    if (h != null || was.level[e.start()] > 0) out.addAll(heading(ctx, l.at, h != null && !h.suffix().isEmpty() ? h.suffix() : " (1)"));
                    if (g != null) out.addAll(refresh(new HiddenGroup(g.before(), g.lines().stream()
                            .filter(x -> x.kind() != HiddenKind.PARENT && x.kind() != HiddenKind.CONTINUED && x.kind() != HiddenKind.BLANK).toList()), l.at, ctx));
                } else if (g != null) {
                    out.addAll(refresh(g, l.at, ctx));
                }
            } else if (l.old >= 0) {
                if (e.omitted().contains(l.old) && dropped.computeIfAbsent(was.page[l.old], page -> stillRepeated(u, e, page, out, ctx))) continue;
                for (HiddenGroup g : List.copyOf(groups)) {
                    if (g.before() < 0 || g.before() > l.old) continue;
                    groups.remove(g);
                    out.addAll(refresh(g, l.at, ctx));
                }
            }
            out.add(l.text);
        }
        while (!out.isEmpty() && MdLines.empty(out.get(out.size() - 1))) out.remove(out.size() - 1);
        for (HiddenGroup g : groups) if (g.before() < 0) out.addAll(refresh(g, u.last().at, ctx));
        return String.join("\n", out).strip();
    }

    /**
     * 분할기가 이 쪽에서 뺀 제목들이 지금도 모두 앞 제목의 되풀이인가 — 그러면 고친 뒤에도 뺀다. 하나라도 달라졌으면 그 쪽의 제목을 모두 되살린다(일부만
     * 빠지면 무엇이 빠졌는지 되짚을 수 없다). 쪽 표지 바로 뒤에 이어져 있어야 한다 — 사이에 글을 넣었으면 되풀이가 아니라 그 글의 다음 제목이다. 그 뒤에 글도
     * 있어야 한다 — 그 쪽의 글을 모두 지워 제목만 남았으면, 청크에 없는 제목을 줄 대응표가 알아볼 수 없다.
     */
    private boolean stillRepeated(Unit u, Entry e, int page, List<String> before, Context ctx) {
        Set<String> seen = before.stream().map(MdLines::norm).collect(Collectors.toSet());
        int after = -1;         // 앞의 반복 제목이 놓인 자리
        for (int k : e.omitted()) {
            if (was.page[k] != page) continue;
            Line l = u.lines.stream().filter(x -> x.old == k && !x.changed).findFirst().orElse(null);
            if (l == null || !seen.contains(MdLines.norm(l.text))) return false;
            int prev = l.at - 1;
            while (prev >= 0 && ctx.lines.get(prev).isBlank()) prev--;
            if (after < 0 ? prev < 0 || !MdLines.marker(ctx.lines.get(prev)) : prev != after) return false;
            after = l.at;
        }
        for (Line l : u.lines) if (l.at > after && !MdLines.empty(l.text)) return ctx.page[l.at] == ctx.page[after];
        return false;
    }

    /** 숨은 줄 묶음의 새 모습. */
    private List<String> refresh(HiddenGroup g, int anchor, Context ctx) {
        List<String> out = new ArrayList<>();
        for (Hidden h : g.lines()) {
            if (h.kind() == HiddenKind.BLANK) {
                if (!out.isEmpty()) out.add("");
            } else {
                String t = wanted(h, g.before(), anchor, ctx);
                if (t != null) out.add(t);
            }
        }
        return out;
    }

    /** 이 숨은 줄이 지금 무엇이어야 하는가 — 없어야 하면 {@code null}. */
    private String wanted(Hidden h, int before, int anchor, Context ctx) {
        if (h.kind() == HiddenKind.PAGE) return h.text();
        String wasWanted = before < 0 ? h.text() : rule(h, was, before);
        String nowWanted = rule(h, ctx, anchor);
        if (wasWanted != null && MdLines.norm(wasWanted).equals(MdLines.norm(h.text()))) {
            return nowWanted != null && MdLines.norm(nowWanted).equals(MdLines.norm(h.text())) ? h.text() : nowWanted;
        }
        // 지금 규칙으로는 설명되지 않는 줄(예전 분할기가 붙인 것) — 원래 줄이 남아 있으면 그대로 둔다
        if (h.src() < 0) return h.text();
        String base = MdLines.norm(old.get(h.src()));
        for (int k = Math.min(anchor, ctx.lines.size() - 1); k >= 0; k--) if (MdLines.norm(ctx.lines.get(k)).equals(base)) return h.text();
        return nowWanted;
    }

    private String rule(Hidden h, Context c, int anchor) {
        switch (h.kind()) {
            case PARENT, CONTINUED -> {
                List<String> l = heading(c, anchor, h.suffix().isEmpty() ? " (1)" : h.suffix());
                return l.isEmpty() ? null : l.get(0);
            }
            case TABLE -> {
                int now = c.table(anchor);
                int then = h.src() < 0 ? -1 : was.table(h.src());
                int offset = then < 0 ? -1 : h.src() - then;
                return now < 0 || offset < 0 || offset > 1 || now + offset >= anchor ? null : c.lines.get(now + offset).strip();
            }
            case CODE_BEFORE -> {
                return c.fence[anchor] >= 0 && c.fence[anchor] < anchor ? h.text() : null;
            }
            case FENCE_OPEN -> {
                return c.fence[anchor] >= 0 && c.fence[anchor] < anchor ? c.lines.get(c.fence[anchor]).strip() : null;
            }
            case FENCE_CLOSE, CODE_AFTER -> {
                return c.openAfter(anchor) ? h.text() : null;
            }
            default -> {
                return h.text();
            }
        }
    }

    /** 손대지 않은 청크 — 숨은 줄의 원래 줄이 바뀌었으면 그 줄만 갈아 끼운다(§5.4). 제목 번호만 고친 청크도 그 줄만 바꾼다. */
    private Item follow(Unit u, Context ctx, int[] moved) {
        String text = chunks.get(u.chunk);
        Entry e = entry(u);
        int start = moved[e.start()];
        int end = moved[e.end() - 1] + 1;
        List<String> lines = null;
        Why why = null;
        for (HiddenGroup g : e.hidden()) {
            int anchor = g.before() < 0 ? end - 1 : moved[g.before()];
            for (Hidden h : g.lines()) {
                if (h.kind() == HiddenKind.BLANK || h.kind() == HiddenKind.PAGE) continue;
                String t = wanted(h, g.before() < 0 ? e.end() - 1 : g.before(), anchor, ctx);
                if (t != null && MdLines.norm(t).equals(MdLines.norm(h.text()))) continue;
                if (lines == null) lines = new ArrayList<>(MdLines.split(text));
                lines.set(h.at(), t);
                if (why == null) {
                    why = h.kind() == HiddenKind.TABLE ? Why.of("follow.table")
                            : h.kind() == HiddenKind.PARENT || h.kind() == HiddenKind.CONTINUED
                                    ? (t == null ? Why.of("follow.gone", MdLines.norm(h.text())) : Why.of("follow.heading", MdLines.norm(h.text())))
                                    : Why.of("follow.code");
                }
            }
        }
        if (u.renumbered) {
            if (lines == null) lines = new ArrayList<>(MdLines.split(text));
            int[] src = ChunkTextEdit.sources(old, e, MdLines.split(text));
            for (int k = 0; k < src.length; k++) if (src[k] >= 0 && !old.get(src[k]).equals(ctx.lines.get(moved[src[k]]))) lines.set(k, ctx.lines.get(moved[src[k]]));
            why = Why.of("follow.number");
        }
        if (lines == null) return same(u.chunk, text, start, end);
        lines.removeIf(l -> l == null);
        String now = String.join("\n", lines).strip();
        return new Item(Kind.FOLLOW, u.chunk, now, text, start, end, why, null, List.of(), AUTO);
    }
}
