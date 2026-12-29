package com.example.ragagent.service;

import com.example.ragagent.exception.DocumentBusyException;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.MessageSource;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * 문서의 이름과 판 (DOCUMENT_VERSION_DESIGN §5). 문서 id 와 원본 파일명은 바꾸지 않는다 — 출처 · 신고 · 수정안 · 편집 이력이 id 로 이어져 있다.
 *
 * <p>이름은 두 걸음으로 바뀐다. ① {@link #rename} 이 레지스트리(출처)와 청크 메타데이터의 사본({@link MetaKey#DOC_NAME})을 바로 바꾼다 — 목록 ·
 * 프롬프트 · 출처 표시는 이때 바뀐다. ② {@link #refresh} 가 뒤에서 검색용 글의 첫 줄을 새 이름으로 갈고 다시 임베딩한다(LLM 은 부르지 않는다). 문서마다
 * 임베딩을 <b>모두 끝낸 뒤</b> 한 트랜잭션으로 바꾸므로, 임베딩 서버가 죽으면 옛 색인이 그대로 남아 검색은 계속되고 화면이 "옛 이름"이라 말한다
 * ({@link DocRegistry#docIdsWithOldSearchName}).
 *
 * <p>내용은 그대로이므로 재사용 스냅샷의 해시를 옮기고 {@code edited_at} 은 찍지 않는다 — {@link DocumentImageMoveService} 와 같은 규칙이다.
 */
@Service
public class DocumentRenameService {

    private static final Logger log = LoggerFactory.getLogger(DocumentRenameService.class);

    static final int MAX_NAME = 200;
    static final int MAX_EDITION = 30;
    /** 임베딩하는 사이 청크가 바뀌면 그 청크만 다시 한다 — 그 횟수의 상한. */
    private static final int MAX_ATTEMPTS = 3;
    /** 다른 작업이 쥔 문서를 기다리는 시간. */
    static Duration lockWait = Duration.ofSeconds(60);

    private final DocRegistry registry;
    private final VectorStoreFacade vectors;
    private final KeywordSearchRepository keywords;
    private final QuestionReuseService reuse;
    private final DocumentWriteLocks locks;
    private final RagService rag;
    private final IndexingProgressService progress;
    private final MessageSource messages;
    private final TransactionTemplate tx;

    /** 검색용 글을 고칠 문서 — 한 번에 하나씩 한다. 작업이 도는 동안 이름을 더 바꾸면 여기에 쌓인다. */
    private final Set<String> queue = new LinkedHashSet<>();
    private String running;

    public DocumentRenameService(DocRegistry registry, VectorStoreFacade vectors, KeywordSearchRepository keywords,
                                 QuestionReuseService reuse, DocumentWriteLocks locks, RagService rag, IndexingProgressService progress,
                                 MessageSource messages, @Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc) {
        this.registry = registry;
        this.vectors = vectors;
        this.keywords = keywords;
        this.reuse = reuse;
        this.locks = locks;
        this.rag = rag;
        this.progress = progress;
        this.messages = messages;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    // ── ① 이름과 판 ─────────────────────────────────────────────────────────

    /**
     * @param rawName    비우면 원본 파일명이 이름이다
     * @param rawEdition 판({@code v1.7}). 비우면 지우고, {@code null} 이면 그대로 둔다
     * @throws IllegalArgumentException 문서가 없거나 이름이 너무 길다
     * @throws DocumentBusyException    이 문서에 다른 쓰기 작업이 진행 중이다 — 색인은 시작할 때 읽은 이름을 끝에 적으므로 그사이 바꾼 이름을 되돌린다
     */
    public DocumentInfo rename(String userId, String docId, String rawName, String rawEdition) {
        String name = clean(rawName, MAX_NAME, "이름은 " + MAX_NAME + "자까지 쓸 수 있습니다.");
        String edition = clean(rawEdition, MAX_EDITION, "개정 번호는 " + MAX_EDITION + "자까지 쓸 수 있습니다.");
        if (DocRegistry.filenameFromDocId(docId).equals(name)) name = null;
        String newName = name;
        try (DocumentWriteLocks.Lease lease = locks.tryAcquire(docId)) {
            if (lease == null) throw new DocumentBusyException("이 문서에 다른 작업이 진행 중입니다. 끝난 뒤 다시 하세요.");
            DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId)
                    .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
            Runnable write = () -> {
                registry.updateDisplayName(docId, DocRegistry.SHARED, newName);
                if (rawEdition != null) registry.updateEdition(docId, edition);
                copyName(entry, newName);
            };
            // 트랜잭션이 없는 저장소(Chroma)는 네트워크를 기다리는 동안 하나뿐인 DB 연결을 쥐지 않는다
            if (vectors.transactional()) tx.executeWithoutResult(s -> write.run());
            else write.run();
        }
        return rag.findDocument(userId, docId).orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
    }

    /** 줄바꿈과 제어 문자는 공백으로 — 이름은 검색용 글의 첫 줄이고, 둘째 줄부터는 다른 뜻이다. */
    private static String clean(String raw, int max, String tooLong) {
        if (raw == null) return null;
        String v = Normalizer.normalize(raw, Normalizer.Form.NFC).replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").strip();
        if (v.length() > max) throw new IllegalArgumentException(tooLong);
        return v.isEmpty() ? null : v;
    }

    /** 청크 메타데이터의 이름 사본을 맞춘다 — 임베딩은 그대로다. */
    private int copyName(DocRegistry.DocRegistryEntry entry, String name) {
        Map<String, Map<String, Object>> changes = new LinkedHashMap<>();
        for (Document d : vectors.findByIds(DocRegistry.SHARED, entry.version(), entry.springDocIds())) {
            if (Objects.equals(d.getMetadata().get(MetaKey.DOC_NAME), name)) continue;
            Map<String, Object> change = new HashMap<>();
            change.put(MetaKey.DOC_NAME, name);            // null 이면 그 키를 지운다
            changes.put(d.getId(), change);
        }
        vectors.updateMetadata(entry.version(), changes);
        return changes.size();
    }

    // ── ② 검색용 글 ──────────────────────────────────────────────────────────

    /** 검색용 글이 옛 이름으로 만들어진 문서. */
    public Set<String> outdated() {
        return registry.docIdsWithOldSearchName();
    }

    /**
     * 검색용 글의 첫 줄을 지금 이름으로 고치고 다시 임베딩한다 — 뒤에서 하나씩. 이미 돌고 있으면 그 작업에 더한다.
     *
     * @return 진행을 볼 작업 번호({@link IndexingProgressService}). 고칠 것이 없으면 {@code null}
     */
    public String refresh(Collection<String> docIds, Locale locale) {
        Set<String> todo = new LinkedHashSet<>(docIds);
        todo.retainAll(outdated());
        if (todo.isEmpty()) return null;
        synchronized (queue) {
            queue.addAll(todo);
            if (running != null) return running;
            String taskId = running = progress.newTaskId();
            progress.startWorker(taskId, "doc-name-", () -> drain(taskId, locale));
            return taskId;
        }
    }

    /** 이 문서만의 사정으로 못 했다 — 다음 문서는 계속한다. */
    private static final class DocumentProblem extends RuntimeException {
        DocumentProblem(String message) {
            super(message);
        }
    }

    private void drain(String taskId, Locale locale) {
        int documents = 0, chunks = 0;
        List<String> failed = new ArrayList<>();
        IndexingProgressEvent end = null;
        while (end == null) {
            String docId;
            synchronized (queue) {
                docId = queue.isEmpty() ? null : queue.iterator().next();
                if (docId == null) {
                    running = null;
                    end = failed.isEmpty() ? IndexingProgressEvent.of("done", chunks, chunks, null, text("doc.name.done", locale, documents, chunks))
                            : IndexingProgressEvent.error(null, text("doc.name.failed", locale, String.join("\n", failed)));
                    break;
                }
                queue.remove(docId);
            }
            String label = DocRegistry.filenameFromDocId(docId);
            try {
                String shown = registry.findByDocId(docId).map(DocRegistry.DocRegistryEntry::displayName).filter(n -> !n.isBlank()).orElse(label);
                chunks += rebuild(docId, (done, total) -> progress.publish(taskId, IndexingProgressEvent.of("renaming", done, total, shown, null)));
                documents++;
            } catch (DocumentProblem e) {
                failed.add(label + " — " + e.getMessage());
            } catch (Exception | Error e) {
                boolean cancelled = Thread.interrupted();
                log.warn("[DOC-NAME] 검색용 글을 고치지 못했다(옛 색인은 그대로다): {} — {}", docId, e.getMessage());
                synchronized (queue) {
                    queue.clear();                                             // 임베딩 서버가 죽었으면 나머지도 같은 까닭으로 실패한다
                    running = null;
                }
                end = cancelled ? IndexingProgressEvent.cancelled()
                        : IndexingProgressEvent.error(null, text("doc.name.failed", locale, label + " — " + e.getMessage()));
            }
        }
        progress.publish(taskId, end);
    }

    /** @return 다시 임베딩한 청크 수 */
    private int rebuild(String docId, BiConsumer<Integer, Integer> onProgress) {
        long t0 = System.nanoTime();
        try (DocumentWriteLocks.Lease lease = await(docId)) {
            String name = null, indexedAs = registry.searchName(docId);
            int written = 0;
            for (int attempt = 1; ; attempt++) {
                // 청크 화면의 삭제는 문서 잠금을 잡지 않는다 — 다시 할 때마다 지금의 청크 목록으로
                DocRegistry.DocRegistryEntry entry = registry.findByDocId(docId).orElse(null);
                if (entry == null) return written;                             // 그사이 문서를 지웠다
                String current = name = entry.displayName();
                List<Document> stored = vectors.findByIds(DocRegistry.SHARED, entry.version(), entry.springDocIds());
                if (stored.size() < entry.springDocIds().size()) {
                    // 넘어가면 고치지 않은 청크를 두고 "고쳤다"고 적는다
                    throw new DocumentProblem("청크를 다 읽지 못했습니다(" + stored.size() + "/" + entry.springDocIds().size() + "개)");
                }
                List<Document> todo = stored.stream().filter(d -> !renamed(d, current, indexedAs).equals(context(d))).toList();
                List<float[]> embeddings = new ArrayList<>(todo.size());
                onProgress.accept(0, todo.size());
                for (Document d : todo) {
                    // 하나씩 보낸다 — 여러 글을 한꺼번에 받으면 다른 벡터를 주는 서버가 있다(설계 부록 A.7). 걸리는 시간은 같다
                    embeddings.addAll(vectors.embed(List.of(withName(d, name, indexedAs))));
                    onProgress.accept(embeddings.size(), todo.size());
                }
                int left = write(entry.version(), docId, name, indexedAs, todo, embeddings);
                written += todo.size() - left;
                if (left == 0) break;
                if (attempt == MAX_ATTEMPTS) throw new DocumentProblem("청크가 계속 바뀌고 있습니다. 잠시 뒤 다시 하세요.");
            }
            log.info("[DOC-NAME] {} → '{}': 청크 {}개, {} ms", docId, name, written, (System.nanoTime() - t0) / 1_000_000);
            return written;
        }
    }

    /**
     * 임베딩이 모두 끝난 뒤 한 번에 쓴다. 쓰기 직전에 다시 읽어, 임베딩하는 사이 바뀐 청크는 쓰지 않고 남긴다 — 새 글을 옛 글로 덮지 않게. 태그처럼
     * 검색용 글과 상관없는 메타데이터는 지금 저장된 값을 따른다.
     *
     * @return 남긴 청크 수. 0 이면 이 문서는 끝났고, 그 사실도 같은 트랜잭션에서 적는다
     */
    private int write(String version, String docId, String name, String indexedAs, List<Document> read, List<float[]> embeddings) {
        Supplier<Integer> work = () -> {
            Map<String, Document> now = new HashMap<>();
            vectors.findByIds(DocRegistry.SHARED, version, read.stream().map(Document::getId).toList()).forEach(d -> now.put(d.getId(), d));
            List<Document> docs = new ArrayList<>();
            List<float[]> kept = new ArrayList<>();
            int left = 0;
            for (int i = 0; i < read.size(); i++) {
                Document was = read.get(i), current = now.get(was.getId());
                if (current == null) {
                    if (!vectors.transactional()) left++;                      // Chroma 는 읽지 못한 것도 없는 것으로 돌려준다
                    continue;                                                  // 그사이 지웠다
                }
                if (!Objects.equals(current.getText(), was.getText()) || !context(current).equals(context(was))) {
                    left++;
                    continue;
                }
                docs.add(withName(current, name, indexedAs));
                kept.add(embeddings.get(i));
            }
            List<String> ids = docs.stream().map(Document::getId).toList();
            Map<String, String> hashes = new HashMap<>();
            ids.forEach(id -> hashes.put(id, reuse.currentChunkHash(id)));
            vectors.write(version, docs, kept);
            keywords.deleteBySpringDocIds(ids);
            keywords.indexChunks(docs);
            ids.forEach(id -> reuse.carryChunkHash(id, hashes.get(id), reuse.currentChunkHash(id)));
            if (left == 0) registry.markSearchName(docId, name);
            return left;
        };
        return vectors.transactional() ? Objects.requireNonNull(tx.execute(s -> work.get())) : work.get();
    }

    private static String context(Document d) {
        return Objects.toString(d.getMetadata().get(MetaKey.CHUNK_CONTEXT), "");
    }

    private static String renamed(Document d, String name, String indexedAs) {
        return KeywordExtractor.withStructuralLine(context(d), d.getMetadata(), named(d, name), indexedAs);
    }

    private static Map<String, Object> named(Document d, String name) {
        Map<String, Object> meta = new HashMap<>(d.getMetadata());
        if (name == null || name.isBlank()) meta.remove(MetaKey.DOC_NAME);
        else meta.put(MetaKey.DOC_NAME, name);
        return meta;
    }

    private static Document withName(Document d, String name, String indexedAs) {
        Map<String, Object> meta = named(d, name);
        meta.put(MetaKey.CHUNK_CONTEXT, renamed(d, name, indexedAs));
        return SearchTextBuilder.precompute(new Document(d.getId(), Objects.toString(d.getText(), ""), meta));
    }

    private DocumentWriteLocks.Lease await(String docId) {
        long until = System.nanoTime() + lockWait.toNanos();
        while (true) {
            DocumentWriteLocks.Lease lease = locks.tryAcquire(docId);
            if (lease != null) return lease;
            if (System.nanoTime() > until) throw new DocumentProblem("이 문서에 다른 작업이 진행 중입니다. 끝난 뒤 다시 하세요.");
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("중단했습니다");
            }
        }
    }

    private String text(String key, Locale locale, Object... args) {
        return messages.getMessage(key, args, locale);
    }

    // ── 기존 배포 ───────────────────────────────────────────────────────────

    /**
     * 이름은 있는데 청크에 사본이 없는 문서를 채운다 — 이 기능이 생기기 전에 이름을 붙인 문서. 임베딩은 하지 않고, 검색용 글은 화면이 알려 관리자가 고친다.
     * 문서마다 청크 하나만 보고 가르므로 채울 것이 없으면 금방 끝난다. 실패해도 기동을 막지 않는다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void copyMissingNames() {
        try {
            int documents = 0, chunks = 0;
            for (Map.Entry<String, DocRegistry.DocRegistryEntry> e : registry.entries(DocRegistry.SHARED)) {
                DocRegistry.DocRegistryEntry entry = e.getValue();
                String name = entry.displayName();
                if (name == null || name.isBlank() || entry.springDocIds().isEmpty()) continue;
                List<Document> first = vectors.findByIds(DocRegistry.SHARED, entry.version(), entry.springDocIds().subList(0, 1));
                if (first.isEmpty() || name.equals(first.getFirst().getMetadata().get(MetaKey.DOC_NAME))) continue;
                try (DocumentWriteLocks.Lease lease = locks.tryAcquire(e.getKey())) {
                    if (lease == null) continue;
                    chunks += copyName(entry, name);
                    documents++;
                }
            }
            if (documents > 0) log.info("[DOC-NAME] 문서 {}개의 이름을 청크 {}개에 적었다", documents, chunks);
        } catch (Exception e) {
            log.warn("[DOC-NAME] 이름을 청크에 적지 못했다(다음 기동에 다시 한다): {}", e.getMessage());
        }
    }
}
