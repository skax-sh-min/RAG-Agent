package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.editor.HeadingPaths;
import com.example.ragagent.exception.RagException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersionService.Why;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 버전이 다른 같은 문서 잇기 (DOCUMENT_VERSION_DESIGN §7.1). 앱은 후보를 보이고 사람이 확정한다 — 확정한 것만 {@code doc_registry.family_id} 에 적는다.
 *
 * <p>후보는 <b>소제목 경로가 겹치는 정도</b>로 찾는다({@link HeadingPaths}). 이름으로는 가릴 수 없다 — 서로 다른 문서도 이름이 91% 까지 비슷하다. 소제목이
 * 없거나 많이 바뀐 문서를 위해 원본 파일명이 글자까지 같은 것도 후보로 본다. 한 문서는 한 후보에만 나온다(많이 겹치는 짝부터).
 */
@Service
public class DocumentFamilyService {

    private static final Logger log = LoggerFactory.getLogger(DocumentFamilyService.class);

    /** 후보로 보이는 겹침의 하한 — 로컬 문서에서 서로 다른 문서의 최대는 0.7%, 개정판 흉내의 92~98% 가 이 위였다. */
    static final double MIN_OVERLAP = 0.20;
    /** 이 위면 화면이 미리 골라 둔다. */
    private static final int PRESELECT_PERCENT = 50;

    /** @param named 관리자가 정한 이름이 있는가 */
    public record Doc(String docId, String name, String filename, boolean named, String version, int chunks, List<String> tags) {
        static Doc of(DocumentInfo d) {
            boolean named = d.displayName() != null && !d.displayName().isBlank();
            return new Doc(d.docId(), d.displayLabel(), d.filename(), named, d.version(), d.chunks(), d.tags() == null ? List.of() : d.tags());
        }
    }

    public record Pair(Doc left, Doc right) {
        /** 한쪽에만 이름이 있으면 그 이름 — 이을 때 다른 쪽에 채운다. 없으면 {@code null}. */
        public String fillName() {
            return left.named() == right.named() ? null : left.named() ? left.name() : right.name();
        }

        /** 한쪽에만 태그가 있으면 그 태그. */
        public List<String> fillTags() {
            return left.tags().isEmpty() == right.tags().isEmpty() ? List.of() : left.tags().isEmpty() ? right.tags() : left.tags();
        }
    }

    /**
     * @param percent  소제목 경로가 겹치는 정도
     * @param sameFile 원본 파일명이 같은가
     */
    public record Candidate(Pair pair, int percent, boolean sameFile) {
        public boolean preselected() {
            return percent >= PRESELECT_PERCENT;
        }
    }

    /** @param onlyLeft 잇지 않았고 후보도 없는 문서 */
    public record Comparison(String left, String right, List<Pair> linked, List<Candidate> candidates, List<Doc> onlyLeft, List<Doc> onlyRight) {}

    /**
     * @param linked  이은 짝 수
     * @param refused 잇지 못한 짝의 까닭
     * @param renamed 이름을 채운 문서 — 검색용 글도 새 이름으로 만들어야 한다
     * @param tagged  태그를 채운 문서 수
     * @param skipped 채우지 못한 문서와 까닭(잇기는 됐다)
     */
    public record Linked(int linked, List<Why> refused, List<String> renamed, int tagged, List<String> skipped) {}

    private final DocRegistry registry;
    private final RagService rag;
    private final DocumentRenameService names;
    private final Path converted;

    private record Headings(long modified, long size, Set<String> paths) {}

    /** 문서마다의 소제목 경로 — 변환 MD 가 바뀌면 다시 읽는다. */
    private final Map<String, Headings> headings = new ConcurrentHashMap<>();

    public DocumentFamilyService(DocRegistry registry, RagService rag, DocumentRenameService names, AppProperties props) {
        this.registry = registry;
        this.rag = rag;
        this.names = names;
        this.converted = Path.of(props.dataDir()).resolve("converted");
    }

    // ── 견주기 ────────────────────────────────────────────────────────────────

    public Comparison compare(String left, String right) {
        Map<String, String> families = registry.families();
        List<Doc> all = rag.listDocuments(DocRegistry.SHARED).stream().map(Doc::of).sorted(Comparator.comparing(Doc::name)).toList();
        Map<String, Doc> rights = new LinkedHashMap<>();
        Map<String, Doc> rightByFamily = new HashMap<>();
        all.stream().filter(d -> d.version().equals(right)).forEach(d -> {
            rights.put(d.docId(), d);
            if (families.containsKey(d.docId())) rightByFamily.put(families.get(d.docId()), d);
        });
        List<Pair> linked = new ArrayList<>();
        List<Doc> lefts = new ArrayList<>();
        for (Doc d : all) {
            if (!d.version().equals(left)) continue;
            Doc partner = families.containsKey(d.docId()) ? rightByFamily.get(families.get(d.docId())) : null;
            if (partner == null) lefts.add(d);
            else {
                linked.add(new Pair(d, partner));
                rights.remove(partner.docId());
            }
        }
        List<Candidate> candidates = candidates(lefts, List.copyOf(rights.values()), families, all);
        Set<String> matched = new HashSet<>();
        candidates.forEach(c -> {
            matched.add(c.pair().left().docId());
            matched.add(c.pair().right().docId());
        });
        return new Comparison(left, right, linked, candidates, lefts.stream().filter(d -> !matched.contains(d.docId())).toList(),
                rights.values().stream().filter(d -> !matched.contains(d.docId())).toList());
    }

    /** 많이 겹치는 짝부터 하나씩 — 한 문서가 두 후보에 나오지 않는다. 이미 다른 문서와 이어져 이을 수 없는 짝은 뺀다. */
    private List<Candidate> candidates(List<Doc> lefts, List<Doc> rights, Map<String, String> families, List<Doc> all) {
        Map<String, List<Integer>> byPath = new HashMap<>();
        List<Set<String>> leftPaths = lefts.stream().map(this::paths).toList();
        for (int i = 0; i < lefts.size(); i++) for (String p : leftPaths.get(i)) byPath.computeIfAbsent(p, k -> new ArrayList<>()).add(i);

        List<Candidate> found = new ArrayList<>();
        for (Doc r : rights) {
            Set<String> paths = paths(r);
            int[] shared = new int[lefts.size()];
            for (String p : paths) for (int i : byPath.getOrDefault(p, List.of())) shared[i]++;
            for (int i = 0; i < shared.length; i++) {
                double overlap = shared[i] == 0 ? 0 : (double) shared[i] / (paths.size() + leftPaths.get(i).size() - shared[i]);
                boolean sameFile = lefts.get(i).filename().equals(r.filename());
                if (overlap >= MIN_OVERLAP || sameFile) found.add(new Candidate(new Pair(lefts.get(i), r), (int) Math.round(overlap * 100), sameFile));
            }
        }
        found.sort(Comparator.comparingInt(Candidate::percent).reversed().thenComparing(c -> !c.sameFile()).thenComparing(c -> c.pair().left().name()));
        Set<String> used = new HashSet<>();
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : found) {
            String l = c.pair().left().docId(), r = c.pair().right().docId();
            if (used.contains(l) || used.contains(r) || clash(l, r, families, all) != null) continue;
            used.add(l);
            used.add(r);
            out.add(c);
        }
        return out;
    }

    /** 변환 MD 의 소제목 경로 — MD 가 없거나(스캔 PDF) 읽지 못하면 빈 집합이고, 그 문서는 파일명으로만 후보가 된다. */
    private Set<String> paths(Doc d) {
        for (String suffix : List.of("_corrected.md", ".md")) {
            Path md = converted.resolve(d.docId() + suffix);
            try {
                if (!Files.isRegularFile(md)) continue;
                long modified = Files.getLastModifiedTime(md).toMillis(), size = Files.size(md);
                Headings known = headings.get(d.docId());
                if (known == null || known.modified() != modified || known.size() != size) {
                    known = new Headings(modified, size, HeadingPaths.of(Files.readString(md)));
                    headings.put(d.docId(), known);
                }
                return known.paths();
            } catch (IOException e) {
                log.warn("[FAMILY] 변환 MD 를 읽지 못했다: {} — {}", md.getFileName(), e.getMessage());
            }
        }
        return Set.of();
    }

    // ── 잇기 · 끊기 ────────────────────────────────────────────────────────────

    /**
     * 두 문서를 같은 문서의 다른 버전으로 잇는다. 이미 다른 버전의 문서와 이어져 있으면 그 문서들과도 이어진다.
     *
     * @throws RefusedException 같은 버전이거나, 이으면 한 버전에 같은 문서가 둘이 된다
     */
    public void link(String a, String b) {
        List<Doc> all = rag.listDocuments(DocRegistry.SHARED).stream().map(Doc::of).toList();
        Map<String, String> families = registry.families();
        Why why = clash(a, b, families, all);
        if (why != null) throw new RefusedException(List.of(why));
        String fa = families.get(a), fb = families.get(b);
        registry.link(fa != null ? fa : fb != null ? fb : UUID.randomUUID().toString(), a, b, fa != null && !fa.equals(fb) ? fb : null);
        log.info("[FAMILY] 이음: {} ↔ {}", a, b);
    }

    /** 이으면 안 되는 까닭 — 이을 수 있으면 {@code null}. */
    private static Why clash(String a, String b, Map<String, String> families, List<Doc> all) {
        Map<String, Doc> versions = new HashMap<>();
        Doc da = null, db = null;
        for (Doc d : all) {
            if (d.docId().equals(a)) da = d;
            if (d.docId().equals(b)) db = d;
        }
        if (da == null || db == null) return Why.of("doc-gone", 1);
        if (da.version().equals(db.version())) return Why.of("link-same-version", da.version());
        String fa = families.get(a), fb = families.get(b);
        for (Doc d : all) {
            String f = families.get(d.docId());
            boolean member = d == da || d == db || f != null && (f.equals(fa) || f.equals(fb));
            if (!member) continue;
            Doc other = versions.putIfAbsent(d.version(), d);
            if (other != null) return Why.of("link-taken", d.version(), other.name(), d.name());
        }
        return null;
    }

    public void unlink(String docId) {
        registry.unlink(docId);
        log.info("[FAMILY] 끊음: {}", docId);
    }

    /**
     * 고른 짝을 잇는다.
     *
     * @param fill 한쪽에만 있는 이름과 태그를 다른 쪽에도 채우는가. 채우지 못해도 잇기는 된다
     */
    public Linked linkAll(String userId, Collection<Map.Entry<String, String>> pairs, boolean fill) {
        List<String> renamed = new ArrayList<>(), skipped = new ArrayList<>();
        List<Why> refused = new ArrayList<>();
        int linked = 0, tagged = 0;
        for (Map.Entry<String, String> p : pairs) {
            try {
                link(p.getKey(), p.getValue());
            } catch (RefusedException e) {
                refused.addAll(e.reasons());         // 이 짝만의 사정이다 — 고른 나머지는 잇는다
                continue;
            }
            linked++;
            if (!fill) continue;
            Doc a = rag.findDocument(userId, p.getKey()).map(Doc::of).orElse(null), b = rag.findDocument(userId, p.getValue()).map(Doc::of).orElse(null);
            if (a == null || b == null) continue;
            Pair pair = new Pair(a, b);
            try {
                if (pair.fillName() != null) {
                    Doc blank = a.named() ? b : a;
                    names.rename(userId, blank.docId(), pair.fillName(), null);
                    renamed.add(blank.docId());
                }
                if (!pair.fillTags().isEmpty()) {
                    rag.updateDocumentTags(userId, (a.tags().isEmpty() ? a : b).docId(), pair.fillTags());
                    tagged++;
                }
            } catch (RagException | IllegalArgumentException e) {
                log.warn("[FAMILY] 이름 · 태그를 채우지 못했다: {} — {}", p, e.getMessage());
                skipped.add((a.named() ? b : a).filename() + " — " + e.getMessage());
            }
        }
        return new Linked(linked, refused, renamed, tagged, skipped);
    }

    // ── 목록 표시 ───────────────────────────────────────────────────────────────

    /** 문서마다 이은 문서들 — {@code 10.0 · 개발가이드} 의 목록. 잇지 않은 문서는 빠진다. */
    public Map<String, List<String>> partners(Collection<DocumentInfo> docs) {
        Map<String, String> families = registry.families();
        if (families.isEmpty()) return Map.of();
        Map<String, Map<String, DocumentInfo>> members = new HashMap<>();
        for (DocumentInfo d : docs) {
            String f = families.get(d.docId());
            if (f != null) members.computeIfAbsent(f, k -> new TreeMap<>()).put(d.version(), d);
        }
        Map<String, List<String>> out = new HashMap<>();
        members.values().stream().filter(m -> m.size() > 1).forEach(m -> m.values().forEach(d -> out.put(d.docId(),
                m.values().stream().filter(o -> o != d).map(o -> o.version() + " · " + o.displayLabel()).toList())));
        return out;
    }
}
