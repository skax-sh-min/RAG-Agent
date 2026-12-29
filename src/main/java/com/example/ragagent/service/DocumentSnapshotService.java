package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentHistory;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.repository.DocumentSnapshotRepository;
import com.example.ragagent.repository.DocumentSnapshotRepository.Body;
import com.example.ragagent.repository.DocumentSnapshotRepository.Chunk;
import com.example.ragagent.repository.DocumentSnapshotRepository.Snapshot;
import com.example.ragagent.repository.DocumentSnapshotRepository.Stored;
import com.example.ragagent.service.DocumentVersionService.RefusedException;
import com.example.ragagent.service.DocumentVersionService.Why;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * 문서의 지금 모습을 굳혀 두고 되돌린다(DOCUMENT_VERSION_DESIGN §8). 굳히는 것은 변환 MD 셋 · 청크(글 · 맥락 · 키워드 · 벡터) · 원본 파일이고 LLM 을 부르지
 * 않는다. 굳힌 것은 검색에 나오지 않는다.
 *
 * <p>원본 파일은 {@code {DATA_DIR}/history/{sha256}} 에 내용마다 한 벌만 둔다. 그림은 복사하지 않고 그 원본의 그림 폴더를 이력이 있는 동안 지우지 않는다
 * ({@link #keepsImagesOf}).
 *
 * <p>되돌리기는 지금 모습을 먼저 찍고, 굳힌 청크를 <b>같은 id 로</b> 다시 쓴다 — 과거 답변의 출처가 이어진다. 이름과 태그는 지금 것을 쓰고, 판(v1.7)은 내용에
 * 딸린 것이라 그때 것으로 돌아간다. 벡터가 앱의 트랜잭션에 들지 않는 저장소(Chroma)에서는 되돌리지 않는다.
 */
@Service
public class DocumentSnapshotService implements DocumentHistory {

    private static final Logger log = LoggerFactory.getLogger(DocumentSnapshotService.class);

    /** 자동으로 찍은 것은 문서마다 최근 이만큼만 둔다. */
    static final int KEEP_AUTO = 10;
    private static final int MAX_LABEL = 100;
    private static final int MAX_NOTE = 1000;
    private static final int EMBED_STEP = 32;
    private static final List<String> SUFFIXES = List.of(".md", "_corrected.md", "_imported.md");

    /**
     * @param now        지금 모습과 같은가
     * @param restorable 되돌릴 수 있는가 — 원본 파일이 달라졌는데 그때의 원본이 남아 있지 않으면 비교만 할 수 있다
     */
    public record Item(Snapshot snapshot, boolean now, boolean restorable) {}

    /** @param embedded 다시 임베딩한 청크 수 — 나머지는 굳혀 둔 벡터를 썼다 */
    public record Restored(String docId, int chunks, int embedded) {}

    private final DocumentSnapshotRepository repository;
    private final DocRegistry registry;
    private final VectorStoreFacade vectors;
    private final KeywordSearchRepository keywords;
    private final QuestionReuseService reuse;
    private final DocumentWriteLocks locks;
    private final AppProperties props;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Path dataDir;
    private ImageStorage images;

    public DocumentSnapshotService(DocumentSnapshotRepository repository, DocRegistry registry, VectorStoreFacade vectors, KeywordSearchRepository keywords,
                                   QuestionReuseService reuse, DocumentWriteLocks locks, AppProperties props, ObjectMapper json,
                                   @Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc) {
        this.repository = repository;
        this.registry = registry;
        this.vectors = vectors;
        this.keywords = keywords;
        this.reuse = reuse;
        this.locks = locks;
        this.props = props;
        this.json = json;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        this.dataDir = Path.of(props.dataDir());
        this.images = ImageStorage.localOnly(props);
    }

    @Autowired(required = false)
    public void setImages(ImageStorage images) {
        this.images = images;
    }

    public boolean restoreSupported() {
        return vectors.transactional();
    }

    // ── 찍기 ─────────────────────────────────────────────────────────────────

    /**
     * 사람이 찍는다 — 지울 때까지 남는다.
     *
     * @throws DocumentBusyException 이 문서에 다른 쓰기 작업이 진행 중이다
     */
    public Snapshot take(String docId, String label, String note, String by) {
        String cleanLabel = clean(label, MAX_LABEL);
        String cleanNote = clean(note, MAX_NOTE);
        try (DocumentWriteLocks.Lease lease = locks.tryAcquire(docId)) {
            if (lease == null) throw busy();
            return save(docId, DocumentSnapshotRepository.MANUAL, null, cleanLabel, cleanNote, by);
        }
    }

    /** 자동으로 찍은 것에 이름을 붙이면 지워지지 않는 것이 된다. */
    public void describe(long id, String label, String note) {
        require(id);
        repository.describe(id, clean(label, MAX_LABEL), clean(note, MAX_NOTE));
    }

    @Override
    public void beforeChange(String docId, Reason reason) {
        DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId).orElse(null);
        if (entry == null || entry.chunks() == 0) return;
        try {
            save(docId, DocumentSnapshotRepository.AUTO, reason.name().toLowerCase(java.util.Locale.ROOT), null, null, null);
        } catch (RefusedException e) {
            // 청크가 레지스트리와 맞지 않는 문서 — 재인덱싱이 바로 그것을 고치는 길이라 막지 않는다
            log.warn("[HISTORY] 찍을 수 없는 문서라 그냥 진행한다 doc={}: {}", docId, e.getMessage());
        }
    }

    private Snapshot save(String docId, String kind, String reason, String label, String note, String by) {
        DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId).orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        List<Document> docs = chunks(entry);
        if (docs.isEmpty()) throw new RefusedException(List.of(Why.of("history-no-chunks")));
        String model = model();
        List<Chunk> chunks = new ArrayList<>(docs.size());
        Map<String, Body> bodies = new LinkedHashMap<>();
        Map<String, float[]> stored = vectors.vectors(entry.version(), docs.stream().map(Document::getId).toList());
        for (int i = 0; i < docs.size(); i++) {
            Document d = docs.get(i);
            Map<String, Object> meta = new HashMap<>(d.getMetadata());
            meta.remove(MetaKey.SEARCH_TEXT);
            String context = Objects.toString(meta.remove(MetaKey.CHUNK_CONTEXT), null), words = Objects.toString(meta.remove(MetaKey.EXCERPT_KEYWORDS), null);
            String hash = TextHash.sha256(model + "\u0000" + d.getText() + "\u0000" + context + "\u0000" + words);
            bodies.putIfAbsent(hash, new Body(hash, d.getText(), context, words, model, stored.get(d.getId())));
            chunks.add(new Chunk(i, d.getId(), hash, json.writeValueAsString(meta)));
        }
        List<String> md = SUFFIXES.stream().map(s -> read(docId + s)).toList();
        List<String> hashes = md.stream().map(t -> t == null ? null : TextHash.sha256(t)).toList();
        String state = state(entry.sha256(), hashes.get(1) != null ? hashes.get(1) : hashes.get(0), chunks);
        List<Snapshot> before = repository.findByDoc(docId);
        if (DocumentSnapshotRepository.AUTO.equals(kind) && !before.isEmpty() && before.getFirst().state().equals(state)) {
            keepSource(docId, entry);
            return before.getFirst();
        }
        keepSource(docId, entry);
        List<String> gone = new ArrayList<>();
        long id = Objects.requireNonNull(tx.execute(s -> {
            repository.saveBodies(bodies.values());
            for (int i = 0; i < md.size(); i++) if (md.get(i) != null) repository.saveText(hashes.get(i), md.get(i));
            long made = repository.insert(new Snapshot(0, docId, docId, kind, reason, label, note, by, null, entry.sha256(), registry.editions().get(docId),
                    entry.chunkOverlap(), registry.searchName(docId), chunks.size(), state, hashes.get(0), hashes.get(1), hashes.get(2)));
            repository.insertChunks(made, chunks);
            List<Snapshot> extra = repository.findByDoc(docId).stream().filter(x -> !x.manual()).skip(KEEP_AUTO).toList();
            repository.delete(extra.stream().map(Snapshot::id).toList());
            extra.forEach(x -> gone.add(x.sha256()));
            return made;
        }));
        gone.forEach(this::dropUnused);
        log.info("[HISTORY] 찍음 doc={} snapshot={} {} 청크={} 새 글={}", docId, id, reason == null ? kind : reason, chunks.size(), bodies.size());
        return repository.find(id).orElseThrow();
    }

    private List<Document> chunks(DocRegistry.DocRegistryEntry entry) {
        List<Document> found = vectors.findByIds(DocRegistry.SHARED, entry.version(), entry.springDocIds());
        // 조금이라도 못 읽었으면 찍지 않는다 — 되돌릴 때 그만큼이 사라진다
        if (found.size() != entry.springDocIds().size()) throw new RefusedException(List.of(Why.of("history-unreadable", found.size(), entry.springDocIds().size())));
        return found.stream().sorted(Comparator.comparingInt(d -> number(d.getMetadata().get(MetaKey.CHUNK_INDEX)))).toList();
    }

    private static int number(Object o) {
        try {
            return o == null ? Integer.MAX_VALUE : (int) Double.parseDouble(o.toString());
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    private static String state(String sha256, String md, List<Chunk> chunks) {
        StringBuilder sb = new StringBuilder(sha256).append('\n').append(md);
        for (Chunk c : chunks) sb.append('\n').append(c.body());
        return TextHash.sha256(sb.toString());
    }

    /** 지금 모습의 지문 — 이력에서 "지금과 같음"을 가린다. 읽지 못하면 {@code null}. */
    private String currentState(DocRegistry.DocRegistryEntry entry, String docId) {
        try {
            String model = model();
            List<Chunk> chunks = new ArrayList<>();
            for (Document d : chunks(entry)) {
                Map<String, Object> m = d.getMetadata();
                chunks.add(new Chunk(0, d.getId(), TextHash.sha256(model + "\u0000" + d.getText() + "\u0000" + Objects.toString(m.get(MetaKey.CHUNK_CONTEXT), null) + "\u0000"
                        + Objects.toString(m.get(MetaKey.EXCERPT_KEYWORDS), null)), ""));
            }
            String md = read(docId + "_corrected.md");
            if (md == null) md = read(docId + ".md");
            return state(entry.sha256(), md == null ? null : TextHash.sha256(md), chunks);
        } catch (RuntimeException e) {
            log.debug("[HISTORY] 지금 모습을 읽지 못했다 doc={}: {}", docId, e.toString());
            return null;
        }
    }

    private String model() {
        AppProperties.EmbeddingConfig e = props.embeddingSafe();
        return e.model() + "/" + e.dimensions();
    }

    // ── 목록 · 지우기 ──────────────────────────────────────────────────────────

    public List<Item> list(String docId) {
        DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId).orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
        List<Snapshot> found = repository.findByDoc(docId);
        if (found.isEmpty()) return List.of();
        String now = currentState(entry, docId);
        return found.stream().map(s -> new Item(s, s.state().equals(now), s.sha256().equals(entry.sha256()) || Files.isRegularFile(kept(s.sha256())))).toList();
    }

    public Snapshot require(long id) {
        return repository.find(id).orElseThrow(() -> new IllegalArgumentException("이력을 찾을 수 없습니다: " + id));
    }

    public void delete(long id) {
        Snapshot s = require(id);
        tx.executeWithoutResult(x -> repository.delete(List.of(id)));
        dropUnused(s.sha256());
        log.info("[HISTORY] 지움 doc={} snapshot={}", s.docId(), id);
    }

    @Override
    public boolean keepsImagesOf(String sha256) {
        return repository.usesSource(sha256);
    }

    @Override
    public void forget(String docId) {
        List<Snapshot> all = repository.findByDoc(docId);
        if (all.isEmpty()) return;
        tx.executeWithoutResult(x -> repository.delete(all.stream().map(Snapshot::id).toList()));
        all.stream().map(Snapshot::sha256).distinct().forEach(this::dropUnused);
    }

    /** 아무 이력도 쓰지 않게 된 원본 사본과, 문서도 쓰지 않는 그 그림을 지운다. */
    private void dropUnused(String sha256) {
        if (repository.usesSource(sha256)) return;
        try {
            Files.deleteIfExists(kept(sha256));
        } catch (IOException e) {
            log.warn("[HISTORY] 원본 사본을 지우지 못했다: {} — {}", sha256, e.getMessage());
        }
        if (registry.docIdsBySha256(sha256).isEmpty()) images.deleteDir(DocumentIndexer.imageId(sha256));
    }

    // ── 되돌리기 ───────────────────────────────────────────────────────────────

    /**
     * 굳힌 모습으로 되돌린다. 지금 모습은 먼저 찍어 둔다.
     *
     * @param beginCommit 이제부터는 취소하지 않는다
     * @throws RefusedException 되돌릴 수 없다 — 아무것도 바뀌지 않았다
     */
    public Restored restore(long id, BiConsumer<Integer, Integer> embedding, Runnable beginCommit) {
        Snapshot s = require(id);
        String docId = s.docId();
        String target = s.originId();
        if (!restoreSupported()) throw new RefusedException(List.of(Why.of("history-chroma")));
        try (DocumentWriteLocks.Lease folder = locks.tryShare(); DocumentWriteLocks.Lease mine = locks.tryAcquire(docId);
             DocumentWriteLocks.Lease other = target.equals(docId) ? mine : locks.tryAcquire(target)) {
            if (folder == null || mine == null || other == null) throw busy();
            DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId).orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
            Source source = source(s, entry);
            if (!target.equals(docId) && registry.findByDocId(target).isPresent()) {
                throw new RefusedException(List.of(Why.of("history-name-taken", DocRegistry.filenameFromDocId(target))));
            }
            save(docId, DocumentSnapshotRepository.AUTO, Reason.RESTORE.name().toLowerCase(java.util.Locale.ROOT), null, null, null);
            if (source != null && !Files.isRegularFile(kept(entry.sha256())) && Files.exists(source.now())) {
                throw new RefusedException(List.of(Why.of("history-source-changed", source.now().getFileName().toString())));
            }

            String name = entry.displayName();
            List<String> tags = registry.tagsByDocIds(List.of(docId)).getOrDefault(docId, List.of());
            List<Stored> stored = repository.chunks(id);
            Map<String, ImageLocation> places = places(stored);
            List<Document> docs = new ArrayList<>(stored.size());
            List<float[]> ready = new ArrayList<>(stored.size());
            for (Stored c : stored) {
                Document d = SearchTextBuilder.precompute(chunk(c, s, entry, target, name, tags, places));
                docs.add(d);
                Map<String, Object> was = new HashMap<>();
                if (c.body().context() != null) was.put(MetaKey.CHUNK_CONTEXT, c.body().context());
                boolean same = model().equals(c.body().model()) && SearchTextBuilder.build(new Document("x", c.body().content(), was)).equals(SearchTextBuilder.build(d));
                ready.add(same ? c.body().vector() : null);
            }
            int embedded = embed(docs, ready, embedding);
            write(s, docId, target, entry, docs, ready, name, tags, places, source, beginCommit);
            log.info("[HISTORY] 되돌림 {} → {} snapshot={} 청크={} 다시 임베딩={}", docId, target, id, docs.size(), embedded);
            return new Restored(target, docs.size(), embedded);
        }
    }

    /** 원본 파일도 바꿔야 할 때 — 지금 파일과 되돌릴 파일의 자리. */
    private record Source(Path now, Path then) {}

    private Source source(Snapshot s, DocRegistry.DocRegistryEntry entry) {
        if (s.sha256().equals(entry.sha256())) return null;
        Path folder = DocumentIndexer.sourceFolder(dataDir.resolve("documents"), entry.version());
        String then = DocRegistry.filenameFromDocId(s.originId());
        if (!Files.isRegularFile(kept(s.sha256()))) throw new RefusedException(List.of(Why.of("history-no-source", then)));
        Source out = new Source(folder.resolve(DocRegistry.filenameFromDocId(s.docId())), folder.resolve(then));
        // 같은 이름의 다른 파일이 이미 그 자리에 있으면 덮지 않는다
        if (!out.now().equals(out.then()) && Files.exists(out.then())) throw new RefusedException(List.of(Why.of("history-name-taken", then)));
        return out;
    }

    /** 그때의 그림이 지금 어디 있는가 — 찍은 뒤에 디스크와 DB 사이를 옮겼을 수 있다. */
    private Map<String, ImageLocation> places(List<Stored> stored) {
        Map<String, ImageLocation> out = new HashMap<>();
        for (Stored c : stored) {
            for (ImageRef r : ImageRef.markerRefs(c.body().content())) {
                if (out.containsKey(r.dir()) || images.exists(r)) continue;
                ImageLocation other = r.location() == ImageLocation.DB ? ImageLocation.LOCAL : ImageLocation.DB;
                if (images.exists(r.withLocation(other))) out.put(r.dir(), other);
            }
        }
        return out;
    }

    private static String moved(String text, Map<String, ImageLocation> places) {
        String out = text;
        for (Map.Entry<String, ImageLocation> p : places.entrySet()) out = ImageRef.relocateMarkers(out, p.getKey(), p.getValue());
        return out;
    }

    private Document chunk(Stored c, Snapshot s, DocRegistry.DocRegistryEntry entry, String target, String name, List<String> tags, Map<String, ImageLocation> places) {
        Map<String, Object> then = json.readValue(c.chunk().metadata(), new TypeReference<Map<String, Object>>() {});
        Map<String, Object> m = new HashMap<>(then);
        for (String k : List.of(MetaKey.DOC_NAME, MetaKey.TAGS)) m.remove(k);
        m.put(MetaKey.DOC_ID, target);
        m.put(MetaKey.FILENAME, DocRegistry.filenameFromDocId(target));
        m.put(MetaKey.VERSION, entry.version());
        m.put(MetaKey.SHA256, s.sha256());
        m.put(MetaKey.COLLECTED_AT, Instant.now().toString());
        if (name != null && !name.isBlank()) m.put(MetaKey.DOC_NAME, name);
        if (!tags.isEmpty()) m.put(MetaKey.TAGS, com.example.ragagent.model.TagUtils.toMetaValue(tags));
        if (m.get(MetaKey.IMAGE_PATHS) != null) {
            String paths = m.get(MetaKey.IMAGE_PATHS).toString();
            for (Map.Entry<String, ImageLocation> p : places.entrySet()) paths = ImageRef.relocatePathList(paths, p.getKey(), p.getValue());
            m.put(MetaKey.IMAGE_PATHS, paths);
        }
        if (c.body().context() != null) {
            m.put(MetaKey.CHUNK_CONTEXT, KeywordExtractor.withStructuralLine(moved(c.body().context(), places), then, m, s.searchName()));
        }
        if (c.body().keywords() != null) m.put(MetaKey.EXCERPT_KEYWORDS, c.body().keywords());
        return new Document(c.chunk().chunkId(), moved(c.body().content(), places), m);
    }

    private int embed(List<Document> docs, List<float[]> ready, BiConsumer<Integer, Integer> progress) {
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) if (ready.get(i) == null) missing.add(i);
        for (int at = 0; at < missing.size(); at += EMBED_STEP) {
            if (Thread.currentThread().isInterrupted()) throw new com.example.ragagent.exception.IndexingCancelledException("restore cancelled");
            progress.accept(at, missing.size());
            List<Integer> part = missing.subList(at, Math.min(missing.size(), at + EMBED_STEP));
            List<float[]> v = vectors.embed(part.stream().map(docs::get).toList());
            for (int k = 0; k < part.size(); k++) ready.set(part.get(k), v.get(k));
        }
        return missing.size();
    }

    private void write(Snapshot s, String docId, String target, DocRegistry.DocRegistryEntry entry, List<Document> docs, List<float[]> ready, String name, List<String> tags,
                       Map<String, ImageLocation> places, Source source, Runnable beginCommit) {
        List<String> ids = docs.stream().map(Document::getId).toList();
        Set<String> then = new HashSet<>(ids);
        List<String> gone = entry.springDocIds().stream().filter(x -> !then.contains(x)).toList();
        Set<String> still = new HashSet<>(entry.springDocIds());
        Map<Path, Path> files = new LinkedHashMap<>();
        try {
            List<String> md = java.util.Arrays.asList(s.mdRaw(), s.mdCurrent(), s.mdImported());
            for (int i = 0; i < SUFFIXES.size(); i++) {
                String text = repository.text(md.get(i));
                Path to = converted(target + SUFFIXES.get(i));
                files.put(to, text == null ? null : Files.writeString(Files.createDirectories(to.getParent()).resolve(to.getFileName() + ".restoring"), moved(text, places)));
            }
            Path sourceTmp = source == null ? null : Files.copy(kept(s.sha256()), source.then().resolveSibling("." + source.then().getFileName() + ".restoring"),
                    StandardCopyOption.REPLACE_EXISTING);
            beginCommit.run();
            tx.executeWithoutResult(x -> {
                Map<String, String> hashes = new HashMap<>();
                ids.stream().filter(still::contains).forEach(i -> hashes.put(i, reuse.currentChunkHash(i)));
                vectors.write(entry.version(), docs, ready);
                if (!gone.isEmpty()) vectors.deleteByDocIds(DocRegistry.SHARED, entry.version(), gone);
                List<String> stale = new ArrayList<>(ids);
                stale.addAll(gone);
                keywords.deleteBySpringDocIds(stale);
                keywords.indexChunks(docs);
                registry.put(target, DocRegistry.SHARED, new DocRegistry.DocRegistryEntry(s.sha256(), entry.version(), Instant.now().toString(), ids.size(), ids, List.of(),
                        s.chunkOverlap(), name));
                registry.markSearchName(target, name);
                registry.updateTags(target, DocRegistry.SHARED, com.example.ragagent.model.TagUtils.toMetaValue(tags));
                if (!target.equals(docId)) {
                    registry.carryLabels(docId, target);
                    registry.replaceReferences(docId, target);
                    registry.remove(docId, DocRegistry.SHARED);
                }
                registry.updateEdition(target, s.edition());
                hashes.forEach((i, was) -> reuse.invalidateChunkIfHashChanged(i, was));
                reuse.markChunksDeleted(gone);
                reuse.reviveChunks(ids);
                try {
                    for (Map.Entry<Path, Path> f : files.entrySet()) {
                        if (f.getValue() == null) Files.deleteIfExists(f.getKey());
                        else move(f.getValue(), f.getKey());
                    }
                    if (source != null) {
                        move(sourceTmp, source.then());
                        if (!source.now().equals(source.then())) Files.deleteIfExists(source.now());
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            if (!target.equals(docId)) for (String suffix : SUFFIXES) Files.deleteIfExists(converted(docId + suffix));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            for (Path tmp : files.values()) if (tmp != null) quietly(tmp);
            if (source != null) quietly(source.then().resolveSibling("." + source.then().getFileName() + ".restoring"));
        }
    }

    // ── 파일 ─────────────────────────────────────────────────────────────────

    /** 원본 사본의 자리. */
    private Path kept(String sha256) {
        return dataDir.resolve("history").resolve(sha256);
    }

    /** 원본을 내용마다 한 벌 떠 둔다 — 폴더의 파일이 이미 다른 내용이면(동기화가 바뀐 파일을 색인하는 중) 뜰 것이 없다. */
    private void keepSource(String docId, DocRegistry.DocRegistryEntry entry) {
        Path to = kept(entry.sha256());
        if (Files.isRegularFile(to)) return;
        Path from = DocumentIndexer.sourceFolder(dataDir.resolve("documents"), entry.version()).resolve(DocRegistry.filenameFromDocId(docId));
        try {
            if (!Files.isRegularFile(from) || !entry.sha256().equals(DocumentIndexer.computeSha256(from))) return;
            Path tmp = Files.createDirectories(to.getParent()).resolve(entry.sha256() + ".tmp");
            Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING);
            move(tmp, to);
        } catch (IOException e) {
            throw new UncheckedIOException("원본 파일을 이력에 남기지 못했습니다: " + from.getFileName(), e);
        }
    }

    /** 찍은 때의 변환 MD — 앱에서 고친 것까지. 없으면(스캔 PDF) {@code null}. */
    public String markdown(Snapshot s) {
        return repository.text(s.mdCurrent() != null ? s.mdCurrent() : s.mdRaw());
    }

    /** 찍은 때의 원본 변환(LLM 교정 전). */
    public String rawMarkdown(Snapshot s) {
        return repository.text(s.mdRaw());
    }

    public Map<String, Integer> counts() {
        return repository.counts();
    }

    private Path converted(String file) {
        return dataDir.resolve("converted").resolve(file);
    }

    private String read(String file) {
        try {
            return Files.isRegularFile(converted(file)) ? Files.readString(converted(file)) : null;
        } catch (IOException e) {
            throw new UncheckedIOException("변환 MD 를 읽지 못했습니다: " + file, e);
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void quietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("[HISTORY] 임시 파일을 지우지 못했다: {}", file);
        }
    }

    private static String clean(String raw, int max) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.strip();
        if (t.length() > max) throw new IllegalArgumentException(max + "자까지 쓸 수 있습니다.");
        return t;
    }

    private static DocumentBusyException busy() {
        return new DocumentBusyException("이 문서에 다른 작업이 진행 중입니다. 끝난 뒤 다시 하세요.");
    }
}
