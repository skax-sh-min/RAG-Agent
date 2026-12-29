package com.example.ragagent.editor;

import com.example.ragagent.editor.EditionDiff.Change;
import com.example.ragagent.editor.EditionDiff.Piece;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.CarryOver;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.TextFiles;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.IndexingCancelledException;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.TagUtils;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DocumentLoaderService;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.MarkdownCorrectionService;
import com.example.ragagent.web.MdcPropagation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * 같은 문서의 이전 판에서 이어받아 색인한다(DOCUMENT_VERSION_DESIGN §7.3).
 *
 * <p>청크끼리는 견주지 않는다 — 청크 하나가 절을 다섯쯤 담고 분할기가 덧붙인 줄도 있어 짝이 맞지 않는다. 두 판의 원본 변환을 절로 견줘({@link EditionDiff}) 이전
 * 판의 지금 MD 에 얹을 수정을 만들고, 문서 편집이 쓰는 계획({@link EditPlanner})으로 어떤 청크가 그대로고 어떤 청크를 새로 만들지 정한다.
 */
@Service
public class CarryOverService implements CarryOver {

    private static final Logger log = LoggerFactory.getLogger(CarryOverService.class);

    /** 소제목 경로가 이만큼은 겹쳐야 이어받는다 — 다른 문서끼리의 최대는 0.7%, 개정판 흉내는 80% 위였다. */
    static final double MIN_OVERLAP = 0.5;

    private final DocumentEditService edits;
    private final DocRegistry registry;
    private final VectorStoreFacade vectorStore;
    private final KeywordExtractor keywordExtractor;
    private final MarkdownCorrectionService correction;
    private final DocumentLoaderService loader;
    private final AppProperties props;
    private final Path dataDir;
    private final DocumentHeadings headings;
    private ImageStorage images;
    private DocumentVersions versions = DocumentVersions.latestOnly();

    public CarryOverService(DocumentEditService edits, DocRegistry registry, VectorStoreFacade vectorStore, KeywordExtractor keywordExtractor,
                            MarkdownCorrectionService correction, DocumentLoaderService loader, AppProperties props) {
        this.edits = edits;
        this.registry = registry;
        this.vectorStore = vectorStore;
        this.keywordExtractor = keywordExtractor;
        this.correction = correction;
        this.loader = loader;
        this.props = props;
        this.dataDir = Path.of(props.dataDir());
        this.headings = new DocumentHeadings(dataDir);
        this.images = ImageStorage.localOnly(props);
    }

    @Autowired(required = false)
    public void setImages(ImageStorage images) {
        this.images = images;
    }

    @Autowired(required = false)
    public void setVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    // ── 이어받을 문서 ──────────────────────────────────────────────────────────

    /** @param percent 소제목 경로가 겹치는 정도 */
    public record Match(String docId, String version, int percent) {}

    /** 원본이 줄 글(제목이 장 구조인 형식)인가 — 슬라이드 · 쪽 단위 문서와 LLM 이 구조를 붙이는 TXT 는 두 판의 변환이 절로 맞지 않는다. */
    public static boolean supports(String filename) {
        String f = filename.toLowerCase(Locale.ROOT);
        return f.endsWith(".docx") || f.endsWith(".md");
    }

    /** @param self 이 파일이 이미 이 버전의 문서면 그 id — 다시 올린 것이라 자기가 이어져 있는 것은 상관없다 */
    private Optional<Match> source(String rawMd, String version, Previous previous, String replaces, String self) {
        String fixed = replaces != null ? replaces : previous.docId();
        if (fixed != null) return match(rawMd, e -> e.getKey().equals(fixed));
        // 다른 버전의 문서 가운데 — 이 버전에 이미 이어진 문서가 있는 것은 뺀다(한 버전에 같은 문서는 하나다)
        Map<String, String> families = registry.families();
        Set<String> here = new HashSet<>();
        registry.entries(DocRegistry.SHARED).stream().filter(e -> e.getValue().version().equals(version) && !e.getKey().equals(self))
                .forEach(e -> here.add(families.get(e.getKey())));
        here.remove(null);
        return match(rawMd, e -> !e.getValue().version().equals(version) && !here.contains(families.get(e.getKey())));
    }

    /** 같은 버전에서 새 판으로 바꿀 만한 문서 — 화면이 "새 판으로 바꾸기"를 권할 때 쓴다. */
    public Optional<Match> sameVersion(String rawMd, String version) {
        return match(rawMd, e -> e.getValue().version().equals(version));
    }

    private Optional<Match> match(String rawMd, Predicate<Map.Entry<String, DocRegistry.DocRegistryEntry>> among) {
        Set<String> paths = HeadingPaths.of(rawMd);
        String first = versions.defaultName();
        return registry.entries(DocRegistry.SHARED).stream()
                .filter(e -> e.getValue().chunks() > 0 && supports(DocRegistry.filenameFromDocId(e.getKey())) && among.test(e))
                .map(e -> new Match(e.getKey(), e.getValue().version(), (int) Math.round(100 * DocumentHeadings.overlap(paths, headings.of(e.getKey())))))
                .filter(m -> m.percent() >= 100 * MIN_OVERLAP)
                .max(Comparator.comparingInt(Match::percent).thenComparing(m -> m.version().equals(first)));
    }

    // ── 견주기 ────────────────────────────────────────────────────────────────

    /**
     * 두 판을 견준 결과 — 청크 계획은 고칠 글이 정해진 뒤에 세운다.
     *
     * @param stored 이전 판의 청크(id → 저장된 모양). 처음에 한 번만 읽는다 — LLM 을 기다리는 사이 이전 판이 고쳐져도 이 색인은 읽은 모습으로 끝낸다
     */
    private record Draft(Match from, EditorDocument base, Map<String, Document> stored, EditionImages images, EditionDiff.Result diff, UnaryOperator<String> numbering) {}

    /** @param stage 작업 폴더 — 새 원본의 그림이 {@code images/{imageId}} 에 있다 */
    private Optional<Draft> draft(String filename, String version, String rawMd, Path stage, String imageId, ImageLocation target, boolean numberHeadings,
                                  String replaces, Previous previous, String self) {
        if (previous.off() || !supports(filename)) return Optional.empty();
        Match from = source(rawMd, version, previous, replaces, self).orElse(null);
        if (from == null) return Optional.empty();
        EditorDocument d = edits.open(from.docId());
        Path again = stage.resolve("previous");
        String oldRaw = previousRaw(from, again);
        Map<String, Document> stored = new HashMap<>();
        vectorStore.findByIds(DocRegistry.SHARED, d.version(), d.chunks().stream().map(AdminService.ChunkRow::id).toList()).forEach(c -> stored.put(c.getId(), c));
        boolean torn = d.chunks().stream().anyMatch(c -> stored.get(c.id()) == null || !c.fullText().equals(stored.get(c.id()).getText()));
        if (d.state() != EditorDocument.State.OK || oldRaw == null || torn) {
            log.info("[CARRY] 이어받을 수 없는 문서: {} (상태 {}, 원본 변환 {})", from.docId(), d.state(), oldRaw == null ? "없음" : torn ? "있음, 방금 바뀜" : "있음");
            return Optional.empty();
        }
        String imported = read(from.docId() + "_imported.md");
        EditionImages pictures = new EditionImages(images, stage.resolve("images").resolve(imageId), imageId, target, again, oldRaw, String.join("\n", d.lines()), rawMd);
        EditionDiff.Result diff = EditionDiff.compare(MdLines.split(oldRaw), d.lines(), imported == null ? null : MdLines.split(imported), MdLines.split(rawMd), pictures::key);
        return Optional.of(new Draft(from, d, stored, pictures, diff, numberHeadings ? correction::numberHeadings : correction::reapplyHeadingNumbers));
    }

    /**
     * 이전 판의 원본 변환. 원본 파일이 남아 있으면 <b>지금 변환기로 다시</b> 변환한다 — 저장된 변환은 색인하던 때의 변환기가 만든 것이라, 그사이 변환기가
     * 고쳐졌으면 원본이 그대로인 절도 달라 보인다(로컬 DOCX 하나에서 501절 중 38절이 그랬다).
     */
    private String previousRaw(Match from, Path pictures) {
        String filename = DocRegistry.filenameFromDocId(from.docId());
        Path source = DocumentIndexer.sourceFolder(dataDir.resolve("documents"), from.version()).resolve(filename);
        String sha256 = registry.findByDocId(from.docId(), DocRegistry.SHARED).map(DocRegistry.DocRegistryEntry::sha256).orElse(null);
        try {
            if (Files.isRegularFile(source) && DocumentIndexer.computeSha256(source).equals(sha256)) return raw(source, filename, DocumentIndexer.imageId(sha256), pictures);
        } catch (IOException | RuntimeException e) {
            log.warn("[CARRY] 이전 판의 원본을 다시 변환하지 못해 저장된 변환을 쓴다: {} — {}", filename, e.toString());
        }
        return read(from.docId() + ".md");
    }

    /** 색인할 때와 같은 변환(LLM 교정 전). */
    private String raw(Path file, String filename, String imageId, Path pictures) throws IOException {
        return filename.toLowerCase(Locale.ROOT).endsWith(".docx") ? loader.convertDocxToMd(file, imageId, pictures) : TextFiles.read(file);
    }

    private String read(String file) {
        Path p = dataDir.resolve("converted").resolve(file);
        try {
            return Files.isRegularFile(p) ? Files.readString(p) : null;
        } catch (IOException e) {
            throw new UncheckedIOException("변환 MD 를 읽지 못했습니다: " + file, e);
        }
    }

    /** 앱에서 고친 글을 남기기로 한 절은 빼고, 나머지를 이전 판의 지금 MD 에 얹는다. */
    private static List<EditPlanner.Hunk> hunks(Draft x, Set<Integer> keep, List<List<String>> texts) {
        return x.diff().hunks(x.base().lines(), texts, p -> p.change() == Change.CHANGED && keep.contains(p.key()) && !Boolean.FALSE.equals(p.edited()));
    }

    /** @param keep 앱에서 고친 글을 남기기로 한 절 — 새 원본을 따른 것으로 세지 않는다 */
    private Report report(Draft x, EditPlanner.Plan plan, int remade, Set<Integer> keep) {
        List<Section> edited = new ArrayList<>(), unsure = new ArrayList<>(), dropped = new ArrayList<>();
        for (Piece p : x.diff().pieces()) {
            if (keep.contains(p.key())) continue;
            if (p.change() == Change.CHANGED && Boolean.TRUE.equals(p.edited())) edited.add(section(p));
            if (p.change() == Change.CHANGED && p.edited() == null) unsure.add(section(p));
            if (p.change() == Change.REMOVED && Boolean.TRUE.equals(p.edited())) dropped.add(section(p));
        }
        int live = (int) plan.items().stream().filter(i -> i.kind() != EditPlanner.Kind.GONE).count();
        int numbered = (int) plan.count(EditPlanner.Kind.FOLLOW);
        return new Report(x.from().docId(), x.base().title(), x.from().version(), x.from().percent(), live - numbered - remade, numbered, remade,
                (int) plan.count(EditPlanner.Kind.GONE), x.diff().same(), sections(x, Change.CHANGED), sections(x, Change.ADDED), sections(x, Change.REMOVED),
                edited, unsure, dropped);
    }

    private static List<Section> sections(Draft x, Change c) {
        return x.diff().pieces().stream().filter(p -> p.change() == c && p.count() > 0).map(CarryOverService::section).toList();
    }

    private static Section section(Piece p) {
        return new Section(p.key(), p.heading() + (p.count() > 1 ? " (+" + (p.count() - 1) + ")" : ""));
    }

    /**
     * 올리기 전에 견준 결과. 아무것도 저장하지 않고 LLM · 임베딩을 부르지 않는다.
     *
     * @param replace 같은 버전에서 새 판으로 바꿀 만한 문서, 없으면 {@code null}
     * @param report  이어받을 문서와 견준 결과, 이어받을 수 없으면 {@code null}
     */
    public record Comparison(Match replace, String replaceName, Report report) {}

    public Comparison compare(Path file, String filename, String version, boolean numberHeadings, String replaces, Previous previous) throws IOException {
        if (!supports(filename)) return new Comparison(null, null, null);
        Path stage = Files.createTempDirectory(Files.createDirectories(dataDir), ".comparing-");
        try {
            String sha256 = DocumentIndexer.computeSha256(file);
            String imageId = DocumentIndexer.imageId(sha256);
            String rawMd = raw(file, filename, imageId, stage.resolve("images").resolve(imageId));
            Match replace = replaces != null ? null : sameVersion(rawMd, version).orElse(null);
            Report report = null;
            Draft x = draft(filename, version, rawMd, stage, imageId, images.defaultLocation(), numberHeadings, replaces, previous,
                    registry.findDocIdOfFile(filename, sha256, version).orElse(null)).orElse(null);
            if (x != null) {
                // 고칠 글은 교정 전의 것이라 청크 수는 어림이다
                List<List<String>> texts = x.diff().pieces().stream().map(p -> MdLines.split(x.images().toBase(String.join("\n", p.lines())))).toList();
                EditPlanner.Plan plan = edits.planEdition(x.base(), hunks(x, previous.keep(), texts), x.numbering()).plan();
                if (plan.problem() == null) report = report(x, plan, (int) (plan.count(EditPlanner.Kind.EDIT) + plan.count(EditPlanner.Kind.NEW)), Set.of());
            }
            return new Comparison(replace, replace == null ? null : name(replace.docId()), report);
        } finally {
            org.springframework.util.FileSystemUtils.deleteRecursively(stage);
        }
    }

    private String name(String docId) {
        String name = registry.findByDocId(docId, DocRegistry.SHARED).map(DocRegistry.DocRegistryEntry::displayName).orElse(null);
        return name == null || name.isBlank() ? DocRegistry.filenameFromDocId(docId) : name;
    }

    // ── 이어받기 ───────────────────────────────────────────────────────────────

    @Override
    public Optional<Carried> carry(Request r) {
        try {
            long t0 = System.currentTimeMillis();
            Draft x = draft(r.filename(), r.version(), r.rawMd(), r.stage(), r.imageId(), r.images(), r.numberHeadings(),
                    r.replaces(), r.previous(), r.docId()).orElse(null);
            if (x == null) return Optional.empty();
            // LLM 을 부르기 전에 계획이 서는지부터 — 서지 않으면 교정한 것이 버려진다
            List<List<String>> raw = x.diff().pieces().stream().map(p -> MdLines.split(x.images().toBase(String.join("\n", p.lines())))).toList();
            EditPlanner.Plan rough = edits.planEdition(x.base(), hunks(x, r.previous().keep(), raw), x.numbering()).plan();
            if (rough.problem() != null) return refused(x, rough);
            r.progress().accept(IndexingProgressEvent.of("correcting", 0, 0, r.filename(), x.base().title() + " (" + x.from().version() + ") 에서 이어받습니다"));
            List<List<String>> texts = corrected(r, x);
            DocumentEditService.Planned planned = edits.planEdition(x.base(), hunks(x, r.previous().keep(), texts), x.numbering());
            if (planned.plan().problem() != null) return refused(x, planned.plan());
            Carried out = build(r, x, planned.plan(), texts);
            Report p = out.report();
            log.info("[CARRY] {} ← {} (겹침 {}%): 청크 같음={} 번호만={} 새로={} 없어짐={} · 절 같음={} 바뀜={} 생김={} 없어짐={} · {}ms", r.docId(), p.docId(),
                    p.percent(), p.same(), p.numbered(), p.remade(), p.removed(), p.sameSections(), p.changed().size(), p.added().size(),
                    p.removedSections().size(), System.currentTimeMillis() - t0);
            return Optional.of(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Optional<Carried> refused(Draft x, EditPlanner.Plan plan) {
        log.info("[CARRY] {} 에서 이어받을 계획을 세우지 못해 전체를 새로 색인한다: {} {}", x.from().docId(), plan.problem().code(), plan.problem().args());
        return Optional.empty();
    }

    /** 새 원본에서 온 절만 LLM 으로 교정한다 — 결과의 그림 경로는 이전 판의 것이다. */
    private List<List<String>> corrected(Request r, Draft x) {
        List<Piece> pieces = x.diff().pieces();
        List<Piece> work = pieces.stream().filter(p -> p.change() == Change.CHANGED || p.change() == Change.ADDED).toList();
        AtomicInteger done = new AtomicInteger();
        Semaphore gate = new Semaphore(Math.max(1, props.indexingSafe().maxConcurrentLlmCalls()));
        Map<Piece, CompletableFuture<List<String>>> made = new java.util.IdentityHashMap<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Executor exec = MdcPropagation.propagating(pool);
            for (int i = 0; i < work.size(); i++) {
                Piece p = work.get(i);
                Path out = r.stage().resolve("converted").resolve("piece-" + i + ".md");
                made.put(p, CompletableFuture.supplyAsync(() -> {
                    gate.acquireUninterruptibly();
                    try {
                        String md = correction.correct(x.images().described(String.join("\n", p.lines())), r.docId(), out, r.describeImages(), false, false,
                                r.skipLlm(), null, null);
                        r.progress().accept(IndexingProgressEvent.of("correcting", done.incrementAndGet(), work.size(), r.filename(),
                                done.get() + "/" + work.size() + " 바뀐 절 교정 중"));
                        return stripped(MdLines.split(x.images().toBase(md)));
                    } finally {
                        gate.release();
                    }
                }, exec));
            }
            List<List<String>> texts = new ArrayList<>(pieces.size());
            try {
                for (Piece p : pieces) texts.add(made.containsKey(p) ? made.get(p).get() : p.lines());
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IndexingCancelledException("carry over cancelled: " + r.filename());
            } catch (ExecutionException e) {
                throw e.getCause() instanceof RuntimeException x2 ? x2 : new IllegalStateException(e.getCause());
            }
            return texts;
        }
    }

    private static List<String> stripped(List<String> lines) {
        int s = 0;
        int e = lines.size();
        while (s < e && lines.get(s).isBlank()) s++;
        while (e > s && lines.get(e - 1).isBlank()) e--;
        return List.copyOf(lines.subList(s, e));
    }

    /** 청크 하나 — {@code source} 는 맥락 · 키워드를 가져온 이전 청크, 새로 만들어야 하면 {@code null}. */
    private record Made(Document doc, Document source, boolean fresh, boolean added) {}

    private Carried build(Request r, Draft x, EditPlanner.Plan plan, List<List<String>> texts) throws IOException {
        EditorDocument d = x.base();
        DocRegistry.DocRegistryEntry entry = registry.findByDocId(d.docId(), DocRegistry.SHARED).orElseThrow(() -> new IllegalStateException("이어받을 문서가 지워졌습니다: " + d.docId()));
        String name = r.name() != null && !r.name().isBlank() ? r.name() : entry.displayName();
        List<String> tags = r.tags().isEmpty() ? registry.tagsByDocIds(List.of(d.docId())).getOrDefault(d.docId(), List.of()) : r.tags();
        String searchName = registry.searchName(d.docId());

        String md = String.join("\n", plan.lines());
        x.images().bring(DocumentIndexer.imageId(entry.sha256()), md);

        Map<String, Document> stored = x.stored();
        Map<String, Document> byText = new HashMap<>();
        d.chunks().forEach(c -> byText.putIfAbsent(sameText(c.fullText()), stored.get(c.id())));

        boolean keepIds = r.replaces() != null && vectorStore.transactional();
        SectionIndex sections = edits.sections(d, plan.lines());
        List<Made> made = new ArrayList<>();
        Set<String> kept = new LinkedHashSet<>();
        for (EditPlanner.Item i : plan.items()) {
            if (i.kind() == EditPlanner.Kind.GONE) continue;
            Document own = i.from() < 0 ? null : stored.get(d.chunks().get(i.from()).id());
            boolean same = i.kind() == EditPlanner.Kind.SAME || i.kind() == EditPlanner.Kind.FOLLOW;
            Document source = same ? own : byText.get(sameText(i.text()));
            String id = keepIds && own != null ? own.getId() : UUID.randomUUID().toString();
            if (keepIds && own != null) kept.add(id);
            made.add(new Made(chunk(r, x, i, id, made.size(), own, source, sections, name, tags, searchName), source, source == null, own == null));
        }

        List<Document> docs = new ArrayList<>(made.stream().map(Made::doc).toList());
        List<Integer> fresh = new ArrayList<>();
        for (int i = 0; i < made.size(); i++) if (made.get(i).fresh()) fresh.add(i);
        ChunkNotes.make(keywordExtractor, docs, fresh, i -> made.get(i).added(), r.gate(), r.filename(), r.progress());
        docs.replaceAll(SearchTextBuilder::precompute);
        List<float[]> vectors = vectors(r, d.version(), docs, made);

        Set<String> changed = new HashSet<>();
        for (int i : fresh) if (kept.contains(docs.get(i).getId())) changed.add(docs.get(i).getId());
        return new Carried(d.docId(), name, tags, x.images().toNew(md), x.images().toNew(imported(x, texts)), List.copyOf(docs), vectors, kept, changed,
                entry.chunkOverlap(), x.images().originals(), report(x, plan, fresh.size(), r.previous().keep()));
    }

    private Document chunk(Request r, Draft x, EditPlanner.Item i, String id, int index, Document own, Document source, SectionIndex sections, String name,
                           List<String> tags, String searchName) {
        Map<String, Object> m = new HashMap<>(own == null ? Map.of(MetaKey.SOURCE_TYPE, "file", MetaKey.VISIBILITY, "private") : own.getMetadata());
        for (String k : List.of(MetaKey.DOC_NAME, MetaKey.TAGS, MetaKey.CHUNK_CONTEXT, MetaKey.EXCERPT_KEYWORDS, MetaKey.IMAGE_PATHS, "section")) m.remove(k);
        // 고친 내용은 변환 MD 에 있어 재인덱싱해도 남는다 — MD 에 없는 청크만의 편집을 그대로 옮긴 것만 표식을 둔다
        if (i.kind() != EditPlanner.Kind.SAME || i.start() >= 0) m.remove(MetaKey.EDITED_AT);
        if (i.start() >= 0) {
            SectionIndex.KEYS.forEach(m::remove);
            m.putAll(sections.meta(i.start(), i.end()));
        }
        m.putAll(r.meta());
        if (name != null && !name.isBlank()) m.put(MetaKey.DOC_NAME, name);
        if (!tags.isEmpty()) m.put(MetaKey.TAGS, TagUtils.toMetaValue(tags));
        m.put(MetaKey.CHUNK_INDEX, index);
        m.putIfAbsent(MetaKey.PAGE_OR_SLIDE, index + 1);
        String paths = AdminService.syncImagePaths(own == null ? null : Objects.toString(own.getMetadata().get(MetaKey.IMAGE_PATHS), null), own == null ? null : own.getText(), i.text());
        if (paths != null) m.put(MetaKey.IMAGE_PATHS, x.images().listToNew(paths));

        Document notes = source != null ? source : own;     // 내용이 바뀐 청크도 모델이 답하지 않을 때를 위해 옛 맥락을 갖고 시작한다
        String structural = KeywordExtractor.buildStructuralContext(new Document("", new HashMap<>(m)));
        String context = notes == null ? "" : x.images().toNew(Objects.toString(notes.getMetadata().get(MetaKey.CHUNK_CONTEXT), ""));
        m.put(MetaKey.CHUNK_CONTEXT, context.isBlank() ? structural : KeywordExtractor.withStructuralLine(context, notes.getMetadata(), m, searchName));
        Object keywords = notes == null ? null : notes.getMetadata().get(MetaKey.EXCERPT_KEYWORDS);
        if (keywords != null) m.put(MetaKey.EXCERPT_KEYWORDS, keywords);
        return new Document(id, x.images().toNew(i.text()), m);
    }

    /** 글이 같은 청크를 찾는 열쇠 — 제목 번호와 공백은 보지 않는다. */
    private static String sameText(String text) {
        List<String> lines = MdLines.split(text);
        int[] fence = MdLines.fenceOpen(lines);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (MdLines.empty(lines.get(i))) continue;
            int level = fence[i] < 0 ? MdLines.headingLevel(lines.get(i)) : 0;
            sb.append(level > 0 ? level + " " + HeadingPaths.normal(lines.get(i).substring(level)) : MdLines.norm(lines.get(i))).append('\n');
        }
        return sb.toString();
    }

    /** 검색용 글이 그대로인 청크는 벡터를 가져오고, 나머지만 임베딩한다. */
    private List<float[]> vectors(Request r, String version, List<Document> docs, List<Made> made) {
        Map<Integer, String> reusable = new HashMap<>();
        for (int i = 0; i < docs.size(); i++) {
            Document source = made.get(i).source();
            if (source != null && SearchTextBuilder.build(docs.get(i)).equals(SearchTextBuilder.build(source))) reusable.put(i, source.getId());
        }
        Map<String, float[]> known = vectorStore.vectors(version, new ArrayList<>(new LinkedHashSet<>(reusable.values())));
        List<float[]> out = new ArrayList<>(docs.size());
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            float[] v = reusable.containsKey(i) ? known.get(reusable.get(i)) : null;
            out.add(v);
            if (v == null) missing.add(i);
        }
        int step = 32;
        for (int at = 0; at < missing.size(); at += step) {
            if (Thread.currentThread().isInterrupted()) throw new IndexingCancelledException("carry over cancelled: " + r.filename());
            r.progress().accept(IndexingProgressEvent.of("storing", at, missing.size(), r.filename(), at + "/" + missing.size() + " 임베딩"));
            List<Integer> part = missing.subList(at, Math.min(missing.size(), at + step));
            List<float[]> v = vectorStore.embed(part.stream().map(docs::get).toList());
            for (int k = 0; k < part.size(); k++) out.set(part.get(k), v.get(k));
        }
        log.debug("[CARRY] {} 벡터 가져옴={} 임베딩={}", r.docId(), docs.size() - missing.size(), missing.size());
        return out;
    }

    /** 새 원본을 그대로 가져온 모습 — 다음 판에서 "앱에서 고친 절"을 가리는 기준이다. 모르는 절은 지금 글을 쓴다. */
    private static String imported(Draft x, List<List<String>> texts) {
        record Part(int at, boolean inserted, List<String> lines) {}
        List<Part> parts = new ArrayList<>();
        for (EditionDiff.Kept k : x.diff().kept()) {
            parts.add(new Part(k.start(), k.start() == k.end(), k.imported() != null ? k.imported() : x.base().lines().subList(k.start(), k.end())));
        }
        for (int i = 0; i < x.diff().pieces().size(); i++) {
            Piece p = x.diff().pieces().get(i);
            if (p.change() != Change.REMOVED) parts.add(new Part(p.start(), p.start() == p.end(), texts.get(i)));
        }
        List<String> out = new ArrayList<>();
        // 같은 자리에 넣은 절은 거기서 시작하는 절보다 먼저다
        parts.stream().sorted(Comparator.comparingInt(Part::at).thenComparing(Part::inserted, Comparator.reverseOrder())).forEach(p -> {
            out.addAll(p.lines());
            if (!out.isEmpty() && !out.getLast().isBlank()) out.add("");
        });
        return String.join("\n", out);
    }
}
