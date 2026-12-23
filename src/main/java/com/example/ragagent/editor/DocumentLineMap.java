package com.example.ragagent.editor;

import com.example.ragagent.ingestion.ChunkSplitter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 줄 대응표 — 청크마다 변환 MD 의 몇 줄부터 몇 줄까지가 자기 것인지(DOCUMENT_EDITOR_DESIGN §2·§3). 저장하지 않고 문서를 열 때마다 계산한다.
 *
 * <p>청크 본문에는 MD 에 없는 <b>숨은 줄</b>이 섞여 있다: 상위 제목, {@code (2)} 가 붙은 제목, 코드 이어짐 표시와 다시 연 펜스, 다시 넣은 표 머리글.
 * 분할기가 검색을 위해 덧붙인 것이고, 작은 청크를 합칠 때 본문 <b>중간</b>에도 남는다 — 그래서 앞뒤만 떼어 비교하면 맞지 않는다. 여기서는 청크를 줄 단위로
 * 따라가며 MD 의 다음 줄과 같으면 자기 줄, 아니면 앞에 나온 줄의 사본인지 본다. 둘 다 아니면 그 청크는 MD 와 <b>어긋난</b> 것이다(청크 화면에서 따로
 * 고쳤거나 인덱싱 뒤에 MD 가 바뀌었다).
 *
 * <p>빈 줄과 페이지 표지는 비교에서 뺀다. 줄은 공백을 접어 비교한다. 분할기가 <b>원래 빼는 줄</b>도 어긋난 것이 아니다: 제목이 같은 슬라이드를 합칠 때 뒤
 * 슬라이드의 반복 제목({@link Entry#omitted()}), 청크 사이에 홀로 남은 구분선.
 */
public final class DocumentLineMap {

    /** 숨은 줄의 종류. {@code BLANK}·{@code PAGE} 는 숨은 줄 사이에 낀 빈 줄과 페이지 표지다. */
    public enum HiddenKind { PARENT, CONTINUED, TABLE, CODE_BEFORE, FENCE_OPEN, FENCE_CLOSE, CODE_AFTER, PAGE, BLANK }

    /**
     * 숨은 줄 하나.
     *
     * @param at     청크 본문에서의 줄 번호
     * @param src    사본의 원래 MD 줄(모르면 -1)
     * @param suffix 이어지는 제목에 붙은 번호({@code " (2)"}) — 없으면 빈 문자열
     */
    public record Hidden(HiddenKind kind, int at, String text, int src, String suffix) {}

    /** 자기 줄 {@code before}(MD 줄 번호) 바로 앞에 놓인 숨은 줄들. {@code before == -1} 이면 마지막 자기 줄 뒤. */
    public record HiddenGroup(int before, List<Hidden> lines) {}

    /**
     * 청크 하나.
     *
     * @param start   자기 줄의 시작(MD 줄 번호) — 어긋난 청크는 -1
     * @param end     자기 줄의 끝(다음 줄)
     * @param omitted 자기 줄이지만 본문에는 없는 MD 줄 — 쪽이 바뀐 뒤 되풀이된 제목
     */
    public record Entry(int index, boolean aligned, int start, int end, List<HiddenGroup> hidden, List<Integer> omitted) {}

    /**
     * 청크와 MD 가 다른 구간 — MD 의 [{@code start}, {@code end}) 와 청크 {@code firstChunk}~{@code lastChunk}. 청크가 없으면(MD 에만 있는 내용)
     * {@code lastChunk < firstChunk}, MD 가 없으면(청크에만 있는 내용) {@code start == end}.
     */
    public record Region(int start, int end, int firstChunk, int lastChunk) {
        public int chunkCount() {
            return lastChunk - firstChunk + 1;
        }
    }

    private static final Pattern PIECE_NO = Pattern.compile(" \\(\\d+\\)$");
    /** 어긋난 청크 뒤에서 다시 맞는 자리를 찾을 때 MD 를 얼마나 앞서 볼지(내용 줄 수). */
    private static final int LOOKAHEAD = 200;
    private static final int HEAD_LINES = 8;

    private final List<Entry> entries;
    private final List<Region> regions;

    private DocumentLineMap(List<Entry> entries, List<Region> regions) {
        this.entries = List.copyOf(entries);
        this.regions = List.copyOf(regions);
    }

    public List<Entry> entries() {
        return entries;
    }

    public List<Region> regions() {
        return regions;
    }

    public long divergedChunks() {
        return entries.stream().filter(e -> !e.aligned()).count();
    }

    /** 문서의 절반 넘게 어긋났는가 — 그러면 편집하지 않고 재인덱싱을 권한다. */
    public boolean mostlyDiverged() {
        return divergedChunks() * 2 > entries.size();
    }

    /** MD 줄이 속한 어긋난 구간, 없으면 {@code null}. */
    public Region regionAt(int line) {
        for (Region r : regions) if (line >= r.start() && line < r.end()) return r;
        return null;
    }

    /** 이 MD 줄을 가진 청크 번호, 없으면(빈 줄·표지·어긋난 구간) -1. */
    public int chunkAt(int line) {
        int lo = 0, hi = entries.size() - 1, best = -1;
        // 어긋난 청크는 자리가 없으므로 이분 탐색 대신 순서대로 본다 — 항목은 많아야 수백 개다
        for (int i = lo; i <= hi; i++) {
            Entry e = entries.get(i);
            if (e.aligned() && line >= e.start() && line < e.end()) best = i;
        }
        return best;
    }

    public static DocumentLineMap of(List<String> md, List<String> chunkTexts) {
        return new Aligner(md).align(chunkTexts);
    }

    private static final class Aligner {
        /** 내용 줄만 모은 MD(정규화)와 그 원래 줄 번호. */
        private final List<String> text = new ArrayList<>();
        private final List<Integer> raw = new ArrayList<>();
        /** 이 내용 줄 바로 앞에서 쪽이 바뀌는가. */
        private final List<Boolean> newPage = new ArrayList<>();
        /** 내용 → 나오는 자리들(오름차순). */
        private final Map<String, List<Integer>> positions = new HashMap<>();

        Aligner(List<String> md) {
            boolean page = false;
            for (int i = 0; i < md.size(); i++) {
                page |= MdLines.marker(md.get(i));
                if (MdLines.empty(md.get(i))) continue;
                newPage.add(page);
                page = false;
                String n = MdLines.norm(md.get(i));
                positions.computeIfAbsent(n, k -> new ArrayList<>()).add(text.size());
                text.add(n);
                raw.add(i);
            }
        }

        DocumentLineMap align(List<String> chunkTexts) {
            List<Entry> entries = new ArrayList<>();
            List<Region> regions = new ArrayList<>();
            int p = 0;                  // 다음에 맞춰 볼 내용 줄
            int pendingFrom = -1;       // 자리를 못 찾은 청크들의 첫 번호
            int pendingLines = 0;
            for (int c = 0; c < chunkTexts.size(); c++) {
                List<String> lines = MdLines.split(chunkTexts.get(c));
                Match m = match(c, lines, p);
                int from = p;
                if (m == null) {
                    List<String> head = lines.stream().filter(l -> !MdLines.empty(l)).limit(HEAD_LINES).map(MdLines::norm).toList();
                    int limit = Math.min(text.size(), p + LOOKAHEAD + 2 * pendingLines);
                    for (int q = p + 1; q < limit && m == null; q++) {
                        if (head.contains(text.get(q))) {
                            m = match(c, lines, q);
                            from = q;
                        }
                    }
                }
                if (m == null) {
                    entries.add(new Entry(c, false, -1, -1, List.of(), List.of()));
                    if (pendingFrom < 0) pendingFrom = c;
                    pendingLines += lines.size();
                    continue;
                }
                if (pendingFrom >= 0 || !rulesOnly(p, from)) {
                    regions.add(region(p, from, pendingFrom < 0 ? c : pendingFrom, c - 1));
                    pendingFrom = -1;
                    pendingLines = 0;
                }
                entries.add(m.entry);
                p = m.next;
            }
            if (pendingFrom >= 0 || !rulesOnly(p, text.size())) {
                regions.add(region(p, text.size(), pendingFrom < 0 ? chunkTexts.size() : pendingFrom, chunkTexts.size() - 1));
            }
            return new DocumentLineMap(entries, regions);
        }

        /** 청크 사이에 남은 줄이 없거나 구분선뿐인가. */
        private boolean rulesOnly(int from, int to) {
            for (int i = from; i < to; i++) if (!MdLines.rule(text.get(i))) return false;
            return true;
        }

        private Region region(int from, int to, int firstChunk, int lastChunk) {
            int start = from < raw.size() ? raw.get(from) : (raw.isEmpty() ? 0 : raw.get(raw.size() - 1) + 1);
            int end = to > from ? raw.get(to - 1) + 1 : start;
            return new Region(start, end, firstChunk, lastChunk);
        }

        private record Match(Entry entry, int next) {}

        /** 청크의 모든 줄이 MD 의 {@code p} 부터 순서대로 맞거나 숨은 줄이면 그 결과, 아니면 {@code null}. */
        private Match match(int index, List<String> lines, int p) {
            List<HiddenGroup> groups = new ArrayList<>();
            List<Hidden> pending = new ArrayList<>();
            int first = -1;
            int last = -1;
            boolean afterCodeMark = false;
            List<Integer> omitted = new ArrayList<>();
            Set<String> headings = new HashSet<>();
            for (int k = 0; k < lines.size(); k++) {
                String line = lines.get(k);
                if (line.isBlank()) {
                    if (!pending.isEmpty()) pending.add(new Hidden(HiddenKind.BLANK, k, "", -1, ""));
                    continue;
                }
                if (MdLines.marker(line)) {
                    pending.add(new Hidden(HiddenKind.PAGE, k, line, -1, ""));
                    continue;
                }
                String n = MdLines.norm(line);
                int skip = repeatedHeadings(p, headings);
                if (skip > 0 && !text.get(p).equals(n) && p + skip < text.size() && text.get(p + skip).equals(n)) {
                    for (int q = p; q < p + skip; q++) omitted.add(raw.get(q));
                    p += skip;
                }
                if (MdLines.headingLevel(n) > 0) headings.add(n);
                if (p < text.size() && text.get(p).equals(n)) {
                    int at = raw.get(p);
                    if (first < 0) first = at;
                    last = at;
                    if (pending.stream().anyMatch(h -> h.kind() != HiddenKind.BLANK)) groups.add(new HiddenGroup(at, List.copyOf(pending)));
                    pending.clear();
                    afterCodeMark = false;
                    p++;
                    continue;
                }
                Hidden h = hidden(k, line, n, p, afterCodeMark);
                if (h == null) return null;
                afterCodeMark = h.kind() == HiddenKind.CODE_BEFORE;
                pending.add(h);
            }
            if (first < 0) return null;
            if (pending.stream().anyMatch(h -> h.kind() != HiddenKind.BLANK)) groups.add(new HiddenGroup(-1, List.copyOf(pending)));
            return new Match(new Entry(index, true, first, last + 1, List.copyOf(groups), List.copyOf(omitted)), p);
        }

        /** 쪽이 바뀐 자리에서 이 청크에 이미 나온 제목이 몇 줄 되풀이되는가 — 분할기는 제목이 같은 슬라이드를 합칠 때 이 줄들을 뺀다. */
        private int repeatedHeadings(int p, Set<String> seen) {
            if (p >= text.size() || !newPage.get(p)) return 0;
            int n = 0;
            while (p + n < text.size() && (n == 0 || !newPage.get(p + n)) && MdLines.headingLevel(text.get(p + n)) > 0 && seen.contains(text.get(p + n))) n++;
            return n;
        }

        private Hidden hidden(int at, String line, String n, int p, boolean afterCodeMark) {
            if (n.equals(ChunkSplitter.CODE_CONTINUATION_BEFORE)) return new Hidden(HiddenKind.CODE_BEFORE, at, line, -1, "");
            if (n.equals(ChunkSplitter.CODE_CONTINUATION_AFTER)) return new Hidden(HiddenKind.CODE_AFTER, at, line, -1, "");
            if (MdLines.fence(n)) {
                return new Hidden(afterCodeMark ? HiddenKind.FENCE_OPEN : HiddenKind.FENCE_CLOSE, at, line, lastBefore(n, p), "");
            }
            if (MdLines.headingLevel(n) > 0) {
                int src = lastBefore(n, p);
                if (src >= 0) return new Hidden(HiddenKind.PARENT, at, line, src, "");
                String base = PIECE_NO.matcher(n).replaceAll("");
                src = lastBefore(base, p);
                return src < 0 ? null : new Hidden(HiddenKind.CONTINUED, at, line, src, n.substring(base.length()));
            }
            if (MdLines.table(n)) {
                int src = lastBefore(n, p);
                return src < 0 ? null : new Hidden(HiddenKind.TABLE, at, line, src, "");
            }
            return null;
        }

        /** {@code p} 앞에 마지막으로 나온 같은 줄의 MD 줄 번호, 없으면 -1. */
        private int lastBefore(String n, int p) {
            List<Integer> at = positions.get(n);
            if (at == null) return -1;
            int best = -1;
            for (int q : at) {
                if (q >= p) break;
                best = q;
            }
            return best < 0 ? -1 : raw.get(best);
        }
    }
}
