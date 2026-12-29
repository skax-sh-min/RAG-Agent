package com.example.ragagent.editor;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.editor.EditionDiff.Change;
import com.example.ragagent.editor.EditionDiff.Piece;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.repository.DocumentSnapshotRepository.Snapshot;
import com.example.ragagent.service.DocumentFamilyService;
import com.example.ragagent.service.DocumentSnapshotService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 문서의 두 모습을 절로 견준다(DOCUMENT_VERSION_DESIGN §8) — 두 버전의 같은 문서, 또는 한 문서의 두 시점. 견주는 것은 <b>지금 검색에 쓰이는 글</b>(변환 MD)이고,
 * 절을 짝짓는 규칙은 이어받기와 같다({@link EditionDiff}). 아무것도 쓰지 않고 LLM 을 부르지 않는다.
 */
@Service
public class DocumentDiffService {

    /** 견줄 한쪽 — {@code doc:<문서 id>} 는 지금 모습, {@code snap:<번호>} 는 찍어 둔 모습. */
    public record Side(String ref, String docId, String name, String version, Snapshot snapshot) {}

    /**
     * 달라진 절 하나.
     *
     * @param before     왼쪽의 글, 생긴 절이면 빈 문자열
     * @param after      오른쪽의 글, 없어진 절이면 빈 문자열
     * @param sourceSame 원본의 이 절은 같다 — 글이 다른 것은 교정이나 앱에서 고친 것 때문이다
     */
    public record Section(String change, String heading, int count, String before, String after, boolean sourceSame) {}

    /** @param same 그대로인 절 수 */
    public record Diff(Side left, Side right, int same, List<Section> sections) {
        public long count(String change) {
            return sections.stream().filter(s -> s.change().equals(change)).mapToInt(Section::count).sum();
        }

        public boolean identical() {
            return sections.isEmpty();
        }
    }

    /** @param onlyLeft 오른쪽 버전에 이은 문서가 없는 것 */
    public record VersionDiff(String left, String right, List<Diff> documents, List<DocumentFamilyService.Doc> onlyLeft, List<DocumentFamilyService.Doc> onlyRight) {}

    private static final String DOC = "doc:";
    private static final String SNAP = "snap:";

    private final DocRegistry registry;
    private final DocumentSnapshotService snapshots;
    private final DocumentFamilyService families;
    private final Path converted;
    private ImageStorage images;

    /** 같은 두 글은 다시 견주지 않는다 — 열쇠는 두 쪽 글의 해시라 문서가 바뀌면 저절로 새로 견준다. */
    private final Cache<String, List<Section>> known = Caffeine.newBuilder().maximumSize(200).build();
    private final Cache<String, Integer> knownSame = Caffeine.newBuilder().maximumSize(200).build();

    public DocumentDiffService(DocRegistry registry, DocumentSnapshotService snapshots, DocumentFamilyService families, AppProperties props) {
        this.registry = registry;
        this.snapshots = snapshots;
        this.families = families;
        this.converted = Path.of(props.dataDir()).resolve("converted");
        this.images = ImageStorage.localOnly(props);
    }

    @Autowired(required = false)
    public void setImages(ImageStorage images) {
        this.images = images;
    }

    public static String ref(String docId) {
        return DOC + docId;
    }

    public static String ref(long snapshotId) {
        return SNAP + snapshotId;
    }

    /** @throws IllegalArgumentException 없는 문서나 이력 */
    public Side side(String ref) {
        if (ref != null && ref.startsWith(SNAP)) {
            Snapshot s;
            try {
                s = snapshots.require(Long.parseLong(ref.substring(SNAP.length())));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("잘못된 이력 번호입니다: " + ref);
            }
            return new Side(ref, s.docId(), name(s.docId()), version(s.docId()), s);
        }
        if (ref != null && ref.startsWith(DOC)) {
            String docId = ref.substring(DOC.length());
            return new Side(ref, docId, name(docId), version(docId), null);
        }
        throw new IllegalArgumentException("견줄 문서를 고르세요");
    }

    private String version(String docId) {
        return entry(docId).version();
    }

    private String name(String docId) {
        String name = entry(docId).displayName();
        return name == null || name.isBlank() ? DocRegistry.filenameFromDocId(docId) : name;
    }

    private DocRegistry.DocRegistryEntry entry(String docId) {
        return registry.findByDocId(docId).orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
    }

    /** 이 문서와 견줄 수 있는 것들 — 자신의 지금 모습과 이력, 이은 다른 버전의 문서와 그 이력. */
    public List<Side> choices(String docId) {
        Map<String, String> family = registry.families();
        String mine = family.get(docId);
        List<Side> out = new ArrayList<>();
        List<String> docs = new ArrayList<>(List.of(docId));
        if (mine != null) family.forEach((d, f) -> {
            if (f.equals(mine) && !d.equals(docId)) docs.add(d);
        });
        for (String d : docs) {
            Side now = side(ref(d));
            out.add(now);
            for (DocumentSnapshotService.Item i : snapshots.list(d)) out.add(new Side(ref(i.snapshot().id()), d, now.name(), now.version(), i.snapshot()));
        }
        return out;
    }

    // ── 견주기 ────────────────────────────────────────────────────────────────

    /**
     * @throws IllegalArgumentException 한쪽에 견줄 글이 없다(스캔 PDF 처럼 변환 MD 가 없는 문서)
     */
    public Diff diff(Side left, Side right) {
        String a = text(left), b = text(right);
        if (a == null || b == null) throw new IllegalArgumentException("변환된 글이 없는 문서라 견줄 수 없습니다: " + (a == null ? left : right).name());
        String rawA = raw(left), rawB = raw(right);
        String key = TextHash.sha256(a + "\u0000" + rawA) + TextHash.sha256(b + "\u0000" + rawB);
        List<Section> sections = known.getIfPresent(key);
        Integer same = knownSame.getIfPresent(key);
        if (sections == null || same == null) {
            List<String> lines = MdLines.split(a);
            Map<String, String> pictures = new HashMap<>();
            EditionDiff.Result r = EditionDiff.compare(lines, lines, lines, MdLines.split(b), p -> pictures.computeIfAbsent(p, this::picture));
            Set<String> unchanged = rawA == null || rawB == null ? Set.of() : unchangedInSource(rawA, rawB, pictures);
            List<Section> made = new ArrayList<>();
            for (Piece p : r.pieces()) {
                if (p.count() == 0) continue;           // 옮긴 절의 옛 자리
                String before = p.change() == Change.MOVED ? String.join("\n", p.lines()) : String.join("\n", lines.subList(p.start(), p.end())).strip();
                made.add(new Section(p.change().name().toLowerCase(java.util.Locale.ROOT), p.heading(), p.count(), before, String.join("\n", p.lines()),
                        p.change() == Change.CHANGED && unchanged.contains(HeadingPaths.normal(p.heading()))));
            }
            sections = List.copyOf(made);
            same = r.same();
            known.put(key, sections);
            knownSame.put(key, same);
        }
        return new Diff(left, right, same, sections);
    }

    /**
     * 두 원본에 모두 있고 달라지지 않은 절의 제목들. 같은 제목이 여럿이면 하나만 달라도 모두 뺀다. 교정이 고쳐 쓴 제목도 원본에 없으므로 들지 않는다 — "원본은
     * 같다"고 잘못 말하지 않는다.
     */
    private Set<String> unchangedInSource(String a, String b, Map<String, String> pictures) {
        List<String> lines = MdLines.split(a);
        EditionDiff.Result r = EditionDiff.compare(lines, lines, lines, MdLines.split(b), p -> pictures.computeIfAbsent(p, this::picture));
        Set<String> changed = new HashSet<>();
        for (Piece p : r.pieces()) {
            changed.add(HeadingPaths.normal(p.heading()));
            changed.addAll(titles(p.lines()));
            changed.addAll(titles(lines.subList(p.start(), p.end())));
        }
        Set<String> out = titles(lines);
        out.retainAll(titles(MdLines.split(b)));
        out.removeAll(changed);
        return out;
    }

    private static Set<String> titles(List<String> lines) {
        Set<String> out = new HashSet<>();
        for (String l : lines) {
            int level = MdLines.headingLevel(l);
            if (level > 0) out.add(HeadingPaths.normal(l.substring(level)));
        }
        return out;
    }

    /** 그림은 내용으로 견준다 — 경로에는 원본 파일의 해시가 들어 있다. */
    private String picture(String path) {
        Optional<ImageRef> ref = ImageRef.parse(path);
        if (ref.isEmpty()) return path;
        return images.read(ref.get()).map(bytes -> TextHash.sha256(java.util.Base64.getEncoder().encodeToString(bytes))).orElse(ref.get().file());
    }

    private String text(Side s) {
        if (s.snapshot() != null) return snapshots.markdown(s.snapshot());
        String t = read(s.docId() + "_corrected.md");
        return t != null ? t : read(s.docId() + ".md");
    }

    private String raw(Side s) {
        return s.snapshot() != null ? snapshots.rawMarkdown(s.snapshot()) : read(s.docId() + ".md");
    }

    private String read(String file) {
        Path p = converted.resolve(file);
        try {
            return Files.isRegularFile(p) ? Files.readString(p) : null;
        } catch (IOException e) {
            throw new UncheckedIOException("변환 MD 를 읽지 못했습니다: " + file, e);
        }
    }

    /** 두 버전 — 이은 문서끼리 견주고, 짝이 없는 문서를 따로 센다. 견줄 글이 없는 짝은 빠진다. */
    public VersionDiff versions(String left, String right) {
        DocumentFamilyService.Comparison c = families.compare(left, right);
        List<Diff> docs = new ArrayList<>();
        for (DocumentFamilyService.Pair p : c.linked()) {
            Side a = side(ref(p.left().docId())), b = side(ref(p.right().docId()));
            if (text(a) != null && text(b) != null) docs.add(diff(a, b));
        }
        List<DocumentFamilyService.Doc> onlyLeft = new ArrayList<>(c.onlyLeft()), onlyRight = new ArrayList<>(c.onlyRight());
        // 후보는 아직 확정하지 않은 짝이라 "한쪽에만 있다"고도, 같은 문서라고도 말하지 않는다
        return new VersionDiff(left, right, docs, onlyLeft, onlyRight);
    }
}
