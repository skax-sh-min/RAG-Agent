package com.example.ragagent.service;

import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.ingestion.VersionFolderMover;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.repository.DocVersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 버전 이름 바꾸기 · 문서 옮기기 · 버전 복사 · 기본 버전 (DOCUMENT_VERSION_DESIGN §4). 이름 바꾸기와 옮기기에서 문서 id · 청크 id · 본문 · 임베딩 · 변환 MD · 그림은 바꾸지 않는다 — 버전
 * 이름표와 원본 파일의 자리만 바뀌므로 과거 답변의 출처와 신고, 편집 이력이 이어지고 LLM·임베딩 서버를 부르지 않는다.
 *
 * <p>순서(§4.3): 확인 → 문서 잠금 전부 → DB 백업 → 새 폴더에 원본 사본 → 도는 답변을 기다림 → <b>한 트랜잭션</b> → 사본을 제자리로, 옛 파일 삭제.
 * 어디서 멈춰도 {@link VersionFolderMover} 가 다음 기동에 마저 하거나 되돌린다.
 *
 * <p>버전 복사(§4.6)는 같은 순서로 하되 원래 버전을 건드리지 않는다 — 청크 · 벡터 · 변환 MD · 원본을 새 id 로 하나 더 둔다. 도는 답변도 기다리지 않는다.
 *
 * <p>벡터가 앱의 SQLite 트랜잭션에 들어가는 백엔드(sqlite-vec)에서만 한다. Chroma 는 버전마다 컬렉션이 다르고 트랜잭션이 없어 도중에 멈추면 두 버전에
 * 나뉜다 — 시험하지 않았으므로 거절한다.
 */
@Service
public class DocumentVersionService {

    private static final Logger log = LoggerFactory.getLogger(DocumentVersionService.class);

    /** 돌고 있는 답변을 기다리는 시간의 상한. */
    static final Duration ANSWER_WAIT = Duration.ofSeconds(60);
    /** 답변 뒤 정리(제목 · 요약)를 기다리는 시간 — 넘기면 그냥 한다. 놓쳐도 제목 하나가 "새 대화"로 남을 뿐이다. */
    private static final Duration AFTER_ANSWER_WAIT = Duration.ofSeconds(10);
    /** 청크 하나를 옮기는 시간 — 실측 2,388개에 1.3초(DB 가 캐시에 있을 때)~6초(앱을 막 띄웠을 때). 긴 쪽으로 말한다. */
    private static final double MILLIS_PER_CHUNK = 2.5;
    /** 버전을 정해 두고 오래 도는 작업 — 도중에 이름이 바뀌면 그 뒤의 검색이 0건이 된다. */
    private static final List<RunningWork.Kind> BLOCKING = List.of(RunningWork.Kind.IMPACT_ANALYSIS, RunningWork.Kind.CHANGE_DRAFT,
            RunningWork.Kind.CHANGE_APPLY, RunningWork.Kind.CHUNK_REINDEX, RunningWork.Kind.IMAGE_MOVE);

    /** 할 수 없는 까닭 — 문구는 번들 {@code version.why.<key>}. */
    public record Why(String key, List<Object> args) {
        static Why of(String key, Object... args) {
            return new Why(key, List.of(args));
        }

        public String messageKey() {
            return "version.why." + key;
        }
    }

    /** 하지 않았다 — 아무것도 바뀌지 않았다. */
    public static final class RefusedException extends RuntimeException {
        private final transient List<Why> reasons;

        public RefusedException(List<Why> reasons) {
            super(reasons.toString());
            this.reasons = List.copyOf(reasons);
        }

        public List<Why> reasons() {
            return reasons;
        }
    }

    public record Row(String name, boolean isDefault, int documents, int chunks, int conversations, boolean deletable) {}

    public enum Action { RENAME, MOVE, COPY }

    /**
     * 무엇이 바뀌는가 — 아무것도 쓰지 않고 만든다.
     *
     * @param action        버전 전체의 이름 바꾸기인가, 고른 문서 옮기기인가, 버전 전체의 복사인가
     * @param creates       {@code to} 가 새로 생기는 버전인가
     * @param conversations 이름이 함께 바뀌는 대화 수(이름 바꾸기만)
     * @param missing       원본 파일이 디스크에 없는 문서 — 막지 않고 알린다. 전부터 없던 것이라 옮긴 뒤의 동기화도 전과 같이 이 문서를 지운다
     * @param seconds       다른 요청이 기다리는 시간의 어림
     * @param bytes         디스크에 더 드는 크기(복사만) — 원본과 변환 MD
     * @param blockers      비어 있어야 할 수 있다
     */
    public record Plan(Action action, String from, String to, boolean creates, List<String> docIds, int chunks, int conversations,
                       List<String> missing, int seconds, long bytes, List<Why> blockers) {
        public boolean rename() {
            return action == Action.RENAME;
        }

        public boolean copy() {
            return action == Action.COPY;
        }

        /** 지나가는 단계 — 복사는 원래 버전을 바꾸지 않으므로 답변을 기다리지 않는다. */
        public List<Step> steps() {
            return copy() ? List.of(Step.BACKUP, Step.FILES, Step.COPY, Step.FINISH) : List.of(Step.BACKUP, Step.FILES, Step.WAIT, Step.MOVE, Step.FINISH);
        }

        public String size() {
            return StorageQuotaService.formatBytes(bytes);
        }

        public int documents() {
            return docIds.size();
        }

        public boolean possible() {
            return blockers.isEmpty();
        }
    }

    /** @param leftover 지우지 못한 옛 원본 — 다음 기동에 다시 지운다 */
    public record Result(Plan plan, int files, List<String> leftover, String backup, long millis) {}

    /** 진행 단계 — 문구는 번들 {@code version.step.<이름>}. */
    public enum Step { BACKUP, FILES, WAIT, MOVE, COPY, FINISH }

    private final DocVersionRepository repository;
    private final DocumentVersions versions;
    private final DocRegistry registry;
    private final VectorStoreFacade vectors;
    private final KeywordSearchRepository keywords;
    private final VersionFolderMover folders;
    private final DocumentWriteLocks locks;
    private final DatabaseBackupService backups;
    private final RunningWork runningWork;
    private final ObjectProvider<EmbeddingRebuildService> rebuild;
    private final DocumentFamilyService families;
    private final TransactionTemplate tx;

    public DocumentVersionService(DocVersionRepository repository, DocumentVersions versions, DocRegistry registry,
                                  VectorStoreFacade vectors, KeywordSearchRepository keywords, VersionFolderMover folders,
                                  DocumentWriteLocks locks, DatabaseBackupService backups, RunningWork runningWork,
                                  ObjectProvider<EmbeddingRebuildService> rebuild, DocumentFamilyService families,
                                  @Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc) {
        this.repository = repository;
        this.versions = versions;
        this.registry = registry;
        this.vectors = vectors;
        this.keywords = keywords;
        this.folders = folders;
        this.locks = locks;
        this.backups = backups;
        this.runningWork = runningWork;
        this.rebuild = rebuild;
        this.families = families;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    private StorageQuotaService quota;

    /** 저장 공간 상한 — 없으면(단위 테스트) 보지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQuota(StorageQuotaService quota) {
        this.quota = quota;
    }

    // ── 보기 ─────────────────────────────────────────────────────────────────

    /** 옮기기를 할 수 있는 벡터 저장소인가. */
    public boolean supported() {
        return vectors.transactional();
    }

    /** 버전 카드의 줄 — 기본 버전이 맨 앞. */
    public List<Row> overview() {
        Map<String, int[]> counts = new LinkedHashMap<>();
        registry.entries(DocRegistry.SHARED).forEach(e -> {
            int[] c = counts.computeIfAbsent(e.getValue().version(), v -> new int[2]);
            c[0]++;
            c[1] += e.getValue().chunks();
        });
        return versions.names().stream().map(name -> {
            int[] c = counts.getOrDefault(name, new int[2]);
            boolean isDefault = name.equals(versions.defaultName());
            return new Row(name, isDefault, c[0], c[1], repository.countConversations(name), !isDefault && c[0] == 0);
        }).toList();
    }

    // ── 미리보기 ───────────────────────────────────────────────────────────────

    public Plan planRename(String from, String rawTo) {
        List<Why> why = new ArrayList<>();
        String to = nameOf(rawTo, why);
        Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs = documentsOf(from);
        if (!versions.names().contains(from)) why.add(Why.of("gone", from));
        if (to != null && DocumentVersion.usesRootFolder(to) && !from.equals(versions.defaultName())) why.add(Why.of("latest-reserved"));
        if (to != null && versions.names().contains(to)) why.add(Why.of(to.equals(from) ? "same-name" : "name-taken", to));
        if (to != null && why.isEmpty()) {
            Map<String, Path> there = folders.filesIn(to);
            filesOf(from, docs).keySet().stream().filter(there::containsKey).forEach(f -> why.add(Why.of("file-exists", f, to)));
        }
        return plan(Action.RENAME, from, to, docs, repository.countConversations(from), 0, why);
    }

    /** 버전 전체를 새 이름으로 하나 더 — 색인한 문서만. 폴더에 넣어 두기만 한 파일은 그 버전에 남는다. */
    public Plan planCopy(String from, String rawTo) {
        List<Why> why = new ArrayList<>();
        String to = nameOf(rawTo, why);
        Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs = documentsOf(from);
        if (!versions.names().contains(from)) why.add(Why.of("gone", from));
        else if (docs.isEmpty()) why.add(Why.of("no-documents", from));
        if (to != null && DocumentVersion.usesRootFolder(to)) why.add(Why.of("latest-reserved"));
        else if (to != null && versions.names().contains(to)) why.add(Why.of("copy-name-taken", to));
        else if (to != null && !folders.filesIn(to).isEmpty()) why.add(Why.of("folder-has-files", to));
        Map<String, Path> sources = new LinkedHashMap<>();
        addSources(sources, docs);
        long bytes = folders.sizeOf(docs.stream().map(Map.Entry::getKey).toList(), sources.values());
        if (quota != null) {
            try {
                quota.checkCanAccept(bytes, String.valueOf(to));
            } catch (com.example.ragagent.exception.StorageQuotaExceededException e) {
                why.add(Why.of("storage-full", StorageQuotaService.formatBytes(bytes)));
            }
        }
        return plan(Action.COPY, from, to, docs, 0, bytes, why);
    }

    /** @param docIds 한 버전의 문서들 */
    public Plan planMove(Collection<String> docIds, String rawTo) {
        List<Why> why = new ArrayList<>();
        String name = nameOf(rawTo, why);
        String to = name == null ? null : versions.resolve(name);
        Set<String> wanted = new LinkedHashSet<>(docIds);
        Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs = new LinkedHashSet<>(registry.entries(DocRegistry.SHARED));
        Set<String> inTarget = new HashSet<>();
        docs.stream().filter(e -> e.getValue().version().equals(to)).forEach(e -> inTarget.add(DocRegistry.filenameFromDocId(e.getKey())));
        docs.removeIf(e -> !wanted.contains(e.getKey()));

        Set<String> from = new LinkedHashSet<>();
        docs.forEach(e -> from.add(e.getValue().version()));
        if (docs.size() < wanted.size()) why.add(Why.of("doc-gone", wanted.size() - docs.size()));
        if (wanted.isEmpty()) why.add(Why.of("nothing-chosen"));
        if (from.size() > 1) why.add(Why.of("mixed-versions"));
        if (to != null && from.contains(to)) why.add(Why.of("same-version", to));
        if (to != null && why.isEmpty()) {
            Map<String, Path> there = folders.filesIn(to);
            Map<String, String> family = registry.families();
            Set<String> familiesThere = new HashSet<>();
            registry.entries(DocRegistry.SHARED).stream().filter(e -> e.getValue().version().equals(to)).map(e -> family.get(e.getKey()))
                    .filter(Objects::nonNull).forEach(familiesThere::add);
            Set<String> chosen = new HashSet<>();
            for (Map.Entry<String, DocRegistry.DocRegistryEntry> e : docs) {
                String filename = DocRegistry.filenameFromDocId(e.getKey());
                if (inTarget.contains(filename) || there.containsKey(filename)) why.add(Why.of("file-exists", filename, to));
                else if (!chosen.add(filename)) why.add(Why.of("file-twice", filename));
                else if (familiesThere.contains(family.get(e.getKey()))) why.add(Why.of("linked-there", filename, to));
            }
        }
        return plan(Action.MOVE, from.isEmpty() ? null : from.iterator().next(), to, docs, 0, 0, why);
    }

    private Plan plan(Action action, String from, String to, Collection<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs,
                      int conversations, long bytes, List<Why> why) {
        if (!supported()) why.add(Why.of("chroma"));
        why.addAll(busy());
        int chunks = docs.stream().mapToInt(e -> e.getValue().chunks()).sum();
        List<String> missing = docs.stream().filter(e -> folders.sourceOf(e.getKey(), e.getValue()).isEmpty())
                .map(e -> DocRegistry.filenameFromDocId(e.getKey())).toList();
        return new Plan(action, from, to, to != null && action != Action.RENAME && !versions.names().contains(to),
                docs.stream().map(Map.Entry::getKey).toList(), chunks, conversations, missing,
                (int) Math.ceil(chunks * MILLIS_PER_CHUNK / 1000), bytes, List.copyOf(why));
    }

    private String nameOf(String raw, List<Why> why) {
        if (raw == null || raw.isBlank()) {
            why.add(Why.of("name-empty"));
            return null;
        }
        try {
            return DocumentVersion.ofNew(raw);
        } catch (IllegalArgumentException e) {
            why.add(Why.of("name-invalid"));
            return null;
        }
    }

    private List<Why> busy() {
        List<Why> why = new ArrayList<>();
        if (BLOCKING.stream().anyMatch(k -> runningWork.count(k) > 0)) why.add(Why.of("work-running"));
        EmbeddingRebuildService r = rebuild.getIfAvailable();
        if (r != null && r.status().running()) why.add(Why.of("rebuild-running"));
        return why;
    }

    private Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> documentsOf(String version) {
        Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> out = new LinkedHashSet<>(registry.entries(DocRegistry.SHARED));
        out.removeIf(e -> !e.getValue().version().equals(version));
        return out;
    }

    /** 이름을 바꿀 때 옮길 파일 — 폴더에 있는 것 전부(아직 색인하지 않은 것도)와, 문서 폴더 바로 아래에 남아 있는 옛 문서의 원본. */
    private Map<String, Path> filesOf(String version, Collection<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs) {
        Map<String, Path> out = new LinkedHashMap<>(folders.filesIn(version));
        out.keySet().removeIf(f -> folders.belongsToAnotherVersion(version, f));
        addSources(out, docs);
        return out;
    }

    private void addSources(Map<String, Path> out, Collection<Map.Entry<String, DocRegistry.DocRegistryEntry>> docs) {
        docs.forEach(e -> folders.sourceOf(e.getKey(), e.getValue())
                .ifPresent(p -> out.putIfAbsent(DocRegistry.filenameFromDocId(e.getKey()), p)));
    }

    // ── 하기 ─────────────────────────────────────────────────────────────────

    /**
     * 미리보기대로 한다. 잠근 뒤에 미리보기를 <b>다시 만들어</b> 그것으로 한다 — 보고 있는 사이에 문서가 늘었을 수 있다.
     *
     * @param beforeCommit DB 를 바꾸기 바로 앞 — 여기서 던지면 아무것도 바뀌지 않는다(취소)
     * @throws RefusedException 할 수 없다. 아무것도 바뀌지 않았다
     */
    public Result apply(Plan seen, Runnable beforeCommit, Consumer<Step> onStep) throws IOException {
        long t0 = System.nanoTime();
        try (DocumentWriteLocks.Lease all = locks.tryAcquireAll()) {
            if (all == null) throw new RefusedException(List.of(Why.of("documents-busy")));
            Plan now = switch (seen.action()) {
                case RENAME -> planRename(seen.from(), seen.to());
                case MOVE -> planMove(seen.docIds(), seen.to());
                case COPY -> planCopy(seen.from(), seen.to());
            };
            if (!now.possible()) throw new RefusedException(now.blockers());

            onStep.accept(Step.BACKUP);
            DatabaseBackupService.RunResult backup = backups.run("pre-version");
            if (!backup.ok()) throw new RefusedException(List.of(Why.of("backup-failed", String.valueOf(backup.error()))));

            onStep.accept(Step.FILES);
            if (now.copy()) return copy(now, beforeCommit, onStep, backup.file(), t0);
            VersionFolderMover.Finished finished;
            try {
                VersionFolderMover.Manifest manifest = folders.stage(now.from(), now.to(), now.rename(), now.docIds(), sourcesOf(now));
                onStep.accept(Step.WAIT);
                try (DocumentVersions.Stay quiet = versions.quiet(ANSWER_WAIT)) {
                    if (quiet == null) throw new RefusedException(List.of(Why.of("answers-running")));
                    awaitAfterAnswer();
                    beforeCommit.run();
                    onStep.accept(Step.MOVE);
                    tx.executeWithoutResult(s -> relabel(now));
                    versions.reload();
                }
                onStep.accept(Step.FINISH);
                finished = folders.finish(manifest);
            } catch (IOException | RuntimeException | Error e) {
                folders.settle(now.to());
                versions.reload();
                throw e;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            log.info("[VERSION] {} '{}' → '{}': 문서 {}개, 청크 {}개, 파일 {}개, {} ms", now.rename() ? "이름 바꿈" : "옮김", now.from(), now.to(),
                    now.documents(), now.chunks(), finished.files(), ms);
            return new Result(now, finished.files(), finished.leftover(), backup.file(), ms);
        }
    }

    /** 원래 버전은 읽기만 한다. 실패하면 새 버전에 아무것도 남지 않는다. */
    private Result copy(Plan p, Runnable beforeCommit, Consumer<Step> onStep, String backup, long t0) throws IOException {
        Map<String, DocRegistry.DocRegistryEntry> docs = new LinkedHashMap<>();
        documentsOf(p.from()).forEach(e -> docs.put(e.getKey(), e.getValue()));
        Map<String, String> docIds = new LinkedHashMap<>();
        docs.forEach((id, e) -> docIds.put(id, DocumentIndexer.versionedId(DocRegistry.filenameFromDocId(id), e.sha256(), p.to(),
                n -> !docIds.containsValue(n) && registry.findByDocId(n, DocRegistry.SHARED).isEmpty())));
        VersionFolderMover.Finished finished;
        try {
            VersionFolderMover.Manifest manifest = folders.stageCopy(p.from(), p.to(), docIds, sourcesOf(p));
            beforeCommit.run();
            onStep.accept(Step.COPY);
            tx.executeWithoutResult(s -> {
                Map<String, String> chunkIds = new LinkedHashMap<>();
                docs.values().forEach(e -> e.springDocIds().forEach(id -> chunkIds.put(id, UUID.randomUUID().toString())));
                int copied = vectors.copyToVersion(p.to(), chunkIds, docIds);
                // 레지스트리에 있는데 저장소에 없는 청크 — 반쪽짜리 사본을 만들지 않는다
                if (copied < chunkIds.size()) throw new RefusedException(List.of(Why.of("chunks-missing", chunkIds.size() - copied)));
                keywords.copyToVersion(p.to(), chunkIds, docIds);
                docs.forEach((id, e) -> registry.copy(id, docIds.get(id), p.to(), e.springDocIds().stream().map(chunkIds::get).toList()));
                repository.addIfAbsent(p.to());
                repository.widenCuratedScope(p.from(), p.to());
            });
            versions.reload();
            onStep.accept(Step.FINISH);
            finished = folders.finish(manifest);
        } catch (IOException | RuntimeException | Error e) {
            folders.settle(p.to());
            versions.reload();
            throw e;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        log.info("[VERSION] 복사 '{}' → '{}': 문서 {}개, 청크 {}개, 파일 {}개, {} ms", p.from(), p.to(), p.documents(), p.chunks(), finished.files(), ms);
        return new Result(p, finished.files(), finished.leftover(), backup, ms);
    }

    private Map<String, Path> sourcesOf(Plan p) {
        if (p.rename()) return filesOf(p.from(), documentsOf(p.from()));
        Map<String, Path> out = new LinkedHashMap<>();
        addSources(out, registry.entries(DocRegistry.SHARED).stream().filter(e -> p.docIds().contains(e.getKey())).toList());
        return out;
    }

    /** 이름표를 모두 바꾼다 — 한 트랜잭션. */
    private void relabel(Plan p) {
        Set<String> chunkIds = new LinkedHashSet<>();
        for (Map.Entry<String, DocRegistry.DocRegistryEntry> e : registry.entries(DocRegistry.SHARED)) {
            if (p.docIds().contains(e.getKey())) chunkIds.addAll(e.getValue().springDocIds());
        }
        if (p.rename()) {
            // 레지스트리가 모르는 청크도 데려간다 — 두고 가면 없는 버전에 남아 아무도 지우지 못한다
            chunkIds.addAll(vectors.idsInVersion(p.from()));
            chunkIds.addAll(keywords.springDocIdsForVersion(p.from()));
        }
        List<String> ids = List.copyOf(chunkIds);
        vectors.moveVersion(p.to(), ids);
        keywords.moveVersion(p.to(), ids);
        if (p.rename()) {
            repository.renameEverywhere(p.from(), p.to());
        } else {
            repository.addIfAbsent(p.to());
            repository.moveDocuments(p.docIds(), p.to());
        }
    }

    private void awaitAfterAnswer() {
        long until = System.nanoTime() + AFTER_ANSWER_WAIT.toNanos();
        while (runningWork.count(RunningWork.Kind.AFTER_ANSWER) > 0 && System.nanoTime() < until) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;                       // 취소 — 바로 뒤의 beforeCommit 이 본다
            }
        }
    }

    // ── 기본 버전 · 지우기 ─────────────────────────────────────────────────────

    /**
     * 기본 버전을 바꾸기 전에 보이는 것 (§7.4) — 바꾸면 기본 검색에서 빠지는 것들이다. 막는 것은 {@code blockers} 뿐이고 나머지는 알리기만 한다.
     *
     * @param onlyInOld  지금 기본 버전에만 있는 문서(이은 것도 후보도 없다) — 새 버전에 올리다 빠뜨렸을 수 있다
     * @param unfinished 새 버전에서 색인이 끝나지 않은 문서와, 폴더에는 있는데 색인하지 않은 파일
     * @param candidates 같은 문서로 보이는데 잇지 않은 짝 수
     * @param curated    지금 기본 버전에서는 쓰는데 새 버전에서는 쓰지 않는 지식 항목
     */
    public record SwitchCheck(String from, String to, int documents, List<DocumentFamilyService.Doc> onlyInOld, List<String> unfinished,
                              int candidates, List<String> curated, List<Why> blockers) {
        public boolean clean() {
            return documents > 0 && onlyInOld.isEmpty() && unfinished.isEmpty() && candidates == 0 && curated.isEmpty();
        }
    }

    public SwitchCheck checkDefault(String name) {
        String old = versions.defaultName();
        List<Why> why = new ArrayList<>();
        if (!versions.names().contains(name)) why.add(Why.of("gone", name));
        else if (name.equals(old)) why.add(Why.of("already-default", name));
        else if (DocumentVersion.usesRootFolder(old)) {
            if (hasDocumentsOrFiles(old)) why.add(Why.of("latest-has-documents"));
            int only = repository.countCuratedOnlyIn(old);
            if (only > 0) why.add(Why.of("curated-only", old, only));
        }
        DocumentFamilyService.Comparison c = families.compare(old, name);
        Set<Map.Entry<String, DocRegistry.DocRegistryEntry>> there = documentsOf(name);
        List<String> unfinished = new ArrayList<>();
        Set<String> indexed = new HashSet<>();
        for (Map.Entry<String, DocRegistry.DocRegistryEntry> e : there) {
            String filename = DocRegistry.filenameFromDocId(e.getKey());
            if (e.getValue().chunks() > 0) indexed.add(filename);
            else unfinished.add(filename);
        }
        folders.filesIn(name).keySet().stream().filter(f -> !indexed.contains(f) && !unfinished.contains(f) && DocumentIndexer.isSupportedExtension(f)
                && !folders.belongsToAnotherVersion(name, f)).forEach(unfinished::add);
        return new SwitchCheck(old, name, indexed.size(), c.onlyLeft(), List.copyOf(unfinished), c.candidates().size(),
                repository.curatedOnlyUsedIn(old, name), List.copyOf(why));
    }

    /**
     * 기본 버전을 바꾼다. {@code latest} 라는 이름은 기본 버전만 가질 수 있다(§4.2) — 거기 문서가 남아 있으면 아무도 닿지 못하게 되므로 거절하고, 비었으면
     * 그 버전을 지운다.
     */
    public void setDefault(String name) {
        try (DocumentWriteLocks.Lease all = lockAll()) {
            String old = versions.defaultName();
            if (!versions.names().contains(name)) throw new RefusedException(List.of(Why.of("gone", name)));
            if (name.equals(old)) return;
            boolean dropOld = DocumentVersion.usesRootFolder(old);
            if (dropOld) {
                if (hasDocumentsOrFiles(old)) throw new RefusedException(List.of(Why.of("latest-has-documents")));
                requireNoCuratedOnlyIn(old);
            }
            tx.executeWithoutResult(s -> {
                repository.setDefault(name);
                if (dropOld) repository.delete(old);
            });
            versions.reload();
            log.info("[VERSION] 기본 버전 '{}' → '{}'", old, name);
        }
    }

    /** 문서도 파일도 없는 버전을 지운다 — 기본 버전은 지우지 않는다. 그 버전으로 하던 대화는 남고, 검색 결과가 없다고 답한다. */
    public void delete(String name) {
        try (DocumentWriteLocks.Lease all = lockAll()) {
            if (!versions.names().contains(name)) throw new RefusedException(List.of(Why.of("gone", name)));
            if (name.equals(versions.defaultName())) throw new RefusedException(List.of(Why.of("is-default")));
            if (hasDocumentsOrFiles(name)) throw new RefusedException(List.of(Why.of("not-empty", name)));
            requireNoCuratedOnlyIn(name);
            repository.delete(name);
            versions.reload();
            folders.removeFolderIfEmpty(name);
            log.info("[VERSION] 빈 버전 '{}' 지움", name);
        }
    }

    private DocumentWriteLocks.Lease lockAll() {
        DocumentWriteLocks.Lease all = locks.tryAcquireAll();
        if (all == null) throw new RefusedException(List.of(Why.of("documents-busy")));
        return all;
    }

    private boolean hasDocumentsOrFiles(String version) {
        return registry.hasDocuments(version)
                || folders.filesIn(version).keySet().stream().anyMatch(f -> !folders.belongsToAnotherVersion(version, f));
    }

    private void requireNoCuratedOnlyIn(String version) {
        int n = repository.countCuratedOnlyIn(version);
        if (n > 0) throw new RefusedException(List.of(Why.of("curated-only", version, n)));
    }
}
