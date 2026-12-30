package com.example.ragagent.ingestion;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.exception.VectorStoreException;
import com.example.ragagent.llm.CachingEmbeddingModel;
import com.example.ragagent.model.MetaKey;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * sqlite-vec 기반 {@link VectorStoreProvider}.
 *
 * <p>벡터는 {@code vec_embeddings}(vec0 가상 테이블), 텍스트·JSON 메타데이터는
 * {@code vec_document_chunks}({@code SqliteVecSchemaInitializer} 참고)에 저장하며
 * {@code spring_doc_id}로 JOIN한다. KNN은 vec0 파티션 키로 버전을 필터링하므로
 * 단일 쿼리({@code WHERE embedding MATCH ? AND k = ? AND version = ?})로 동작한다.
 * 유사도 지표는 cosine({@code similarity = 1 - distance})으로 Chroma 경로와 동일하다.
 *
 * <p>{@code VectorStoreProviderConfig}가 {@code app.vectorstore.type=sqlite-vec}일 때
 * 정확히 하나의 {@link VectorStoreProvider} 빈으로 등록한다. 이 클래스 자체는 POJO이므로
 * 기본 프로파일의 Chroma 빈과 충돌하지 않는다.
 *
 * <p>전달되는 version 값은 {@link VectorStoreFacade}에서 이미 검증된 것으로 간주한다.
 */
public class SqliteVecVectorStoreProvider implements VectorStoreProvider {

    private static final Logger log = LoggerFactory.getLogger(SqliteVecVectorStoreProvider.class);

    private static final String INSERT_EMBEDDING =
            "INSERT INTO vec_embeddings(spring_doc_id, version, embedding) VALUES (?, ?, ?)";
    private static final String INSERT_CHUNK =
            "INSERT INTO vec_document_chunks(spring_doc_id, content, metadata, version, doc_id, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    // vec0 KNN with version partition filter; JOIN only enriches with text + metadata.
    private static final String SEARCH = """
            SELECT c.spring_doc_id AS spring_doc_id, c.content AS content, c.metadata AS metadata, knn.distance AS distance
            FROM (
                SELECT spring_doc_id, distance FROM vec_embeddings
                WHERE embedding MATCH ? AND k = ? AND version = ?
            ) knn
            JOIN vec_document_chunks c ON c.spring_doc_id = knn.spring_doc_id
            ORDER BY knn.distance
            """;
    private static final int MIN_EMBED_TEXT_LENGTH = 128;
    private static final int MAX_EMBED_RETRY = 8;
    private static final double EMBED_SHRINK_RATIO = 0.8;
    // §10.7.4 — post-filtering by similarityThreshold can shrink the pool below topK when the
    // KNN query only ever asks for exactly topK candidates; over-fetch when a threshold is
    // actually active (it is by default: app.search-similarity-threshold ships at 0.3). Only a
    // threshold of 0.0 (accept-all) skips the over-fetch — nothing gets filtered out there.
    private static final double THRESHOLD_OVERFETCH_MULTIPLIER = 2.0;
        private static final Pattern TOKEN_LIMIT_PATTERN = Pattern.compile(
            "input \\((\\d+) tokens\\).+?current batch size: (\\d+)",
            Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbc;
    private final EmbeddingModel embeddingModel;
    // §10.9.4 — indexing embeds chunk text (rarely reused) via the uncached delegate so it
    // doesn't evict query-cache entries that would otherwise serve repeated search questions.
    private final EmbeddingModel indexingEmbeddingModel;
    private final ObjectMapper objectMapper;
    // Hot-editable (search family, SettingsKeys.SEARCH_SIMILARITY_THRESHOLD) — read fresh via
    // props.searchSimilarityThresholdSafe() in searchByEmbedding(), never cached in a field. Used
    // to be cached here at construction, which silently defeated the /settings override: the page
    // showed the new value as "applied" but real searches kept using the startup value until a
    // restart.
    private final AppProperties props;
    // §10.8.3 — lazily built from jdbc.getDataSource() (never null in real wiring; null only for
    // fully-mocked JdbcTemplate test doubles, where the transaction wrap is harmlessly skipped —
    // see insertSubBatch()).
    private volatile TransactionTemplate transactionTemplate;
    // Same default Spring AI applies internally to ChromaVectorStore.add() — splits by token
    // count (8191 default, 10% reserve) so add() never sends an entire large document's chunks
    // (e.g. 500+) as one unbounded embed() call. Without this, only the Chroma backend got this
    // safety net "for free"; sqlite-vec bypassed it by calling embeddingModel.embed() directly.
    private final BatchingStrategy batchingStrategy = new TokenCountBatchingStrategy();

    public SqliteVecVectorStoreProvider(JdbcTemplate jdbc, EmbeddingModel embeddingModel,
                                        ObjectMapper objectMapper, AppProperties props) {
        this.jdbc = jdbc;
        this.embeddingModel = embeddingModel;
        this.indexingEmbeddingModel = CachingEmbeddingModel.unwrapForIndexing(embeddingModel);
        this.objectMapper = objectMapper;
        this.props = props;
    }

    @Override
    public List<Document> search(String userId, String query, String version, int topK) {
        return searchByEmbedding(embedSingleWithFallback(embeddingModel, query), version, topK);
    }

    @Override
    public List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK) {
        if (queries == null || queries.isEmpty()) return List.of();
        List<float[]> embeddings = embedBatchWithFallback(embeddingModel, queries);
        List<List<Document>> out = new ArrayList<>(queries.size());
        for (float[] embedding : embeddings) {
            out.add(searchByEmbedding(embedding, version, topK));
        }
        return out;
    }

    @Override
    public void add(String userId, String version, List<Document> docs) {
        add(userId, version, docs, (done, total) -> { });
    }

    @Override
    public void add(String userId, String version, List<Document> docs,
                     BiConsumer<Integer, Integer> onProgress) {
        if (docs == null || docs.isEmpty()) return;

        // vec0 does not support INSERT OR REPLACE, so re-indexing must delete the old rows — but NOT before embedding:
        // the delete used to run here, ahead of every embed call, so an embedding failure (server down, timeout) left the
        // chunk deleted and the index silently one chunk short. The delete now happens per sub-batch inside the same
        // transaction as its insert (insertSubBatch), i.e. only after that batch's embeddings exist.

        // Embed per token-bounded sub-batch (not all of docs in one call) so a large document's
        // chunk count can't turn into a single oversized HTTP request that times out against a
        // slow local embedding server. Keyed by doc id since batchingStrategy.batch() does not
        // guarantee it preserves docs' original order.
        // Batches over the derived (context+normalized) text, not raw text — that's what actually
        // gets embedded, so that's what the token-count estimate must be sized against (§10.1).
        // §10.9.3 — each sub-batch is inserted as soon as it's embedded instead of accumulating
        // every embedding + chunk row for the whole document before a single insert at the end;
        // peak heap is now bounded by sub-batch size, not document size, and each completed
        // sub-batch reports real incremental progress instead of the caller only seeing a single
        // 0%→100% jump.
        Map<String, Document> docsById = docs.stream().collect(Collectors.toMap(Document::getId, d -> d));
        List<Document> embedInputDocs = docs.stream()
                .map(d -> new Document(d.getId(), SearchTextBuilder.build(d), Map.of()))
                .toList();

        int total = docs.size();
        int done = 0;
        onProgress.accept(0, total);
        String now = Instant.now().toString();
        TransactionTemplate tx = transactionTemplate();

        List<List<Document>> subBatches = batchingStrategy.batch(embedInputDocs);
        int maxConcurrentBatches = embeddingMaxConcurrentBatches();
        if (maxConcurrentBatches <= 1 || subBatches.size() <= 1) {
            // §10.9.3 streaming: embed + insert per sub-batch so peak heap stays bounded by
            // sub-batch size rather than whole-document size (unchanged default behavior).
            for (List<Document> batch : subBatches) {
                List<float[]> batchEmbeddings = embedBatchWithFallback(
                        indexingEmbeddingModel, batch.stream().map(Document::getText).toList());
                insertSubBatch(batch, docsById, batchEmbeddings, version, now, tx);
                done += batch.size();
                onProgress.accept(done, total);
            }
        } else {
            // §6.21 E2 — embed all sub-batches in parallel (the E1 load balancer spreads them across
            // endpoints), then insert serially (SQLite pool=1 requires serial writes). This trades
            // §10.9.3's streaming memory bound (all embeddings held at once) for indexing throughput,
            // so it stays strictly opt-in behind app.embedding.max-concurrent-batches.
            Map<String, float[]> embeddingByDocId = concurrentEmbed(subBatches, maxConcurrentBatches);
            for (List<Document> batch : subBatches) {
                List<float[]> batchEmbeddings = batch.stream()
                        .map(d -> embeddingByDocId.get(d.getId())).toList();
                insertSubBatch(batch, docsById, batchEmbeddings, version, now, tx);
                done += batch.size();
                onProgress.accept(done, total);
            }
        }
    }

    /**
     * §10.8.3 — inserts one sub-batch's vec_embeddings + vec_document_chunks rows together in a
     * single transaction (one round-trip) so a mid-write failure never leaves orphaned vector rows
     * with no matching chunk row. {@code batchEmbeddings} aligns index-for-index with {@code batch}.
     */
    private void insertSubBatch(List<Document> batch, Map<String, Document> docsById,
                                List<float[]> batchEmbeddings, String version, String now, TransactionTemplate tx) {
        List<Document> originals = batch.stream().map(d -> docsById.get(d.getId())).toList();

        BatchPreparedStatementSetter embeddingSetter = new BatchPreparedStatementSetter() {
            @Override public void setValues(PreparedStatement ps, int i) throws SQLException {
                ps.setString(1, originals.get(i).getId());
                ps.setString(2, version);
                ps.setBytes(3, toVectorBlob(batchEmbeddings.get(i)));
            }
            @Override public int getBatchSize() { return originals.size(); }
        };

        List<Object[]> chunkRows = new ArrayList<>(originals.size());
        for (Document d : originals) {
            Map<String, Object> meta = d.getMetadata() == null ? new HashMap<>() : new HashMap<>(d.getMetadata());
            // CHUNK_CONTEXT is a normal persisted key (like EXCERPT_KEYWORDS) — the /admin chunk
            // editor reads/writes it. Only SEARCH_TEXT (the fully-computed derived text) is
            // transient, since it's cheaply re-derivable from CHUNK_CONTEXT + the stored text.
            meta.remove(MetaKey.SEARCH_TEXT);   // transient — never persisted (§10.8.5)
            chunkRows.add(new Object[]{
                    d.getId(),
                    d.getText() == null ? "" : d.getText(),
                    toJson(meta),
                    version,
                    String.valueOf(meta.getOrDefault(MetaKey.DOC_ID, "")),
                    now
            });
        }

        List<String> batchIds = originals.stream().map(Document::getId).toList();
        Runnable insertBoth = () -> {
            deleteBySpringDocIds(batchIds);   // 임베딩이 이미 있는 지금에야 옛 행을 지운다 — 삽입과 한 트랜잭션
            jdbc.batchUpdate(INSERT_EMBEDDING, embeddingSetter);
            jdbc.batchUpdate(INSERT_CHUNK, chunkRows);
        };
        if (tx != null) {
            tx.executeWithoutResult(status -> insertBoth.run());
        } else {
            insertBoth.run();
        }
    }

    /** §6.21 E2 — parallel sub-batch embedding degree (1 = serial streaming, the default). */
    private int embeddingMaxConcurrentBatches() {
        AppProperties.EmbeddingConfig ec = props.embeddingSafe();
        return (ec != null && ec.maxConcurrentBatches() != null && ec.maxConcurrentBatches() > 1)
                ? ec.maxConcurrentBatches() : 1;
    }

    /**
     * §6.21 E2 — embeds every sub-batch concurrently (bounded by {@code maxConcurrent}; the E1 load
     * balancer distributes the calls across endpoints), returning docId → embedding. Inserts stay
     * the caller's responsibility so SQLite writes remain serial (pool=1).
     */
    private Map<String, float[]> concurrentEmbed(List<List<Document>> subBatches, int maxConcurrent) {
        Map<String, float[]> out = new ConcurrentHashMap<>();
        Semaphore gate = new Semaphore(maxConcurrent);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(subBatches.size());
            for (List<Document> batch : subBatches) {
                acquire(gate);
                futures.add(exec.submit(MdcPropagation.wrap(() -> {
                    try {
                        List<float[]> emb = embedBatchWithFallback(
                                indexingEmbeddingModel, batch.stream().map(Document::getText).toList());
                        for (int i = 0; i < batch.size(); i++) {
                            out.put(batch.get(i).getId(), emb.get(i));
                        }
                    } finally {
                        gate.release();
                    }
                })));
            }
            awaitAll(futures);
        }
        return out;
    }

    private static void acquire(Semaphore gate) {
        try {
            gate.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting to embed a sub-batch", e);
        }
    }

    /** Waits for all embedding tasks, propagating the first failure (unwrapped) after awaiting the rest. */
    private static void awaitAll(List<Future<?>> futures) {
        RuntimeException failure = null;
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (failure == null) failure = new RuntimeException("Interrupted during parallel embedding", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (failure == null) {
                    failure = (cause instanceof RuntimeException re) ? re : new RuntimeException(cause);
                }
            }
        }
        if (failure != null) throw failure;
    }

    /**
     * Builds (once) and caches the transaction template around {@code jdbc}'s DataSource. Returns
     * null when no DataSource is available — a fully-mocked {@code JdbcTemplate} in unit tests,
     * never the case in real Spring wiring — so {@link #add} falls back to the pre-§10.8.3
     * sequential (non-transactional) inserts instead of failing.
     */
    private TransactionTemplate transactionTemplate() {
        TransactionTemplate tt = transactionTemplate;
        if (tt == null) {
            DataSource ds = jdbc.getDataSource();
            tt = ds != null ? new TransactionTemplate(new DataSourceTransactionManager(ds)) : null;
            transactionTemplate = tt;
        }
        return tt;
    }

    @Override
    public void deleteByDocIds(String userId, String version, List<String> springDocIds) {
        deleteBySpringDocIds(springDocIds);
    }

    @Override
    public List<float[]> embed(List<Document> docs) {
        return embed(docs, (done, total) -> { });
    }

    @Override
    public List<float[]> embed(List<Document> docs, BiConsumer<Integer, Integer> onProgress) {
        Map<String, float[]> byId = new HashMap<>();
        List<Document> inputs = docs.stream().map(d -> new Document(d.getId(), SearchTextBuilder.build(d), Map.of())).toList();
        List<List<Document>> batches = VectorStoreProvider.batches(batchingStrategy, inputs);
        onProgress.accept(0, docs.size());
        if (embeddingMaxConcurrentBatches() > 1 && batches.size() > 1) {        // add() 와 같은 설정
            byId.putAll(concurrentEmbed(batches, embeddingMaxConcurrentBatches()));
            onProgress.accept(docs.size(), docs.size());
        } else {
            for (List<Document> batch : batches) {
                List<float[]> v = embedBatchWithFallback(indexingEmbeddingModel, batch.stream().map(Document::getText).toList());
                for (int i = 0; i < batch.size(); i++) byId.put(batch.get(i).getId(), v.get(i));
                onProgress.accept(byId.size(), docs.size());
            }
        }
        return docs.stream().map(d -> byId.get(d.getId())).toList();
    }

    /** 이미 도는 트랜잭션이 있으면 거기에 든다 — 같은 DataSource 라 한 커넥션을 나눠 쓴다. */
    @Override
    public void write(String version, List<Document> docs, List<float[]> embeddings) {
        insertSubBatch(docs, docs.stream().collect(Collectors.toMap(Document::getId, d -> d)), embeddings, version, Instant.now().toString(), transactionTemplate());
    }

    @Override
    public void updateMetadata(String version, Map<String, Map<String, Object>> changes) {
        List<Object[]> updates = new ArrayList<>(changes.size());
        changes.forEach((id, change) -> {
            List<String> stored = jdbc.queryForList("SELECT metadata FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, id);
            if (stored.isEmpty()) throw new VectorStoreException("청크를 찾을 수 없습니다: " + id, null);
            Map<String, Object> meta = parseMetadata(stored.get(0));
            change.forEach((k, v) -> {
                if (v == null) meta.remove(k);
                else meta.put(k, v);
            });
            updates.add(new Object[] {toJson(meta), id});
        });
        jdbc.batchUpdate("UPDATE vec_document_chunks SET metadata = ? WHERE spring_doc_id = ?", updates);
    }

    /** 한 번에 옮기는 청크 수 — 벡터를 하나씩 지우면 두 배 넘게 느리고(실측 2,388개 7.9초 → 3.3초), 전부 읽어 두면 메모리가 코퍼스만큼 든다. */
    private static final int MOVE_BATCH = 500;

    /** vec0 의 파티션 키는 UPDATE 할 수 없다 — 벡터를 읽고 지운 뒤 새 파티션에 그대로 다시 넣는다. */
    @Override
    public void moveVersion(String to, List<String> springDocIds) {
        for (int i = 0; i < springDocIds.size(); i += MOVE_BATCH) {
            List<String> ids = springDocIds.subList(i, Math.min(springDocIds.size(), i + MOVE_BATCH));
            String in = " WHERE spring_doc_id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
            Object[] args = ids.toArray();
            List<Object[]> rows = jdbc.query("SELECT spring_doc_id, embedding FROM vec_embeddings" + in,
                    (rs, n) -> new Object[] {rs.getString(1), to, rs.getBytes(2)}, args);
            jdbc.update("DELETE FROM vec_embeddings" + in, args);
            if (!rows.isEmpty()) jdbc.batchUpdate(INSERT_EMBEDDING, rows);
            List<Object> relabel = new ArrayList<>(List.of(to, to));
            relabel.addAll(ids);
            jdbc.update("UPDATE vec_document_chunks SET version = ?, metadata = json_set(metadata, '$." + MetaKey.VERSION + "', ?)" + in,
                    relabel.toArray());
        }
    }

    @Override
    public int copyToVersion(String to, Map<String, String> chunkIds, Map<String, String> docIds) {
        List<String> all = List.copyOf(chunkIds.keySet());
        int copied = 0;
        for (int i = 0; i < all.size(); i += MOVE_BATCH) {
            List<String> ids = all.subList(i, Math.min(all.size(), i + MOVE_BATCH));
            String in = " WHERE spring_doc_id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
            Object[] args = ids.toArray();
            List<Object[]> embeddings = jdbc.query("SELECT spring_doc_id, embedding FROM vec_embeddings" + in,
                    (rs, n) -> new Object[] {chunkIds.get(rs.getString(1)), to, rs.getBytes(2)}, args);
            List<Object[]> chunks = jdbc.query("SELECT spring_doc_id, content, metadata, doc_id, created_at FROM vec_document_chunks" + in, (rs, n) -> {
                String docId = docIds.get(rs.getString(4));
                return new Object[] {chunkIds.get(rs.getString(1)), rs.getString(2), rs.getString(3), docId, to, to, docId, rs.getString(5)};
            }, args);
            if (!embeddings.isEmpty()) jdbc.batchUpdate(INSERT_EMBEDDING, embeddings);
            if (!chunks.isEmpty()) {
                jdbc.batchUpdate("INSERT INTO vec_document_chunks(spring_doc_id, content, metadata, version, doc_id, created_at) VALUES (?, ?, json_set(?, '$."
                        + MetaKey.DOC_ID + "', ?, '$." + MetaKey.VERSION + "', ?), ?, ?, ?)", chunks);
            }
            copied += chunks.size();
        }
        return copied;
    }

    @Override
    public List<String> idsInVersion(String version) {
        return jdbc.queryForList("SELECT spring_doc_id FROM vec_document_chunks WHERE version = ?", String.class, version);
    }

    @Override
    public boolean transactional() {
        return true;
    }

    @Override
    public Map<String, float[]> vectors(String version, List<String> springDocIds) {
        Map<String, float[]> out = new HashMap<>();
        for (int i = 0; i < springDocIds.size(); i += MOVE_BATCH) {
            List<String> ids = springDocIds.subList(i, Math.min(springDocIds.size(), i + MOVE_BATCH));
            jdbc.query("SELECT spring_doc_id, embedding FROM vec_embeddings WHERE spring_doc_id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        java.nio.FloatBuffer floats = ByteBuffer.wrap(rs.getBytes(2)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                        float[] v = new float[floats.remaining()];
                        floats.get(v);
                        out.put(rs.getString(1), v);
                    }, ids.toArray());
        }
        return out;
    }

    @Override
    public void updateTags(String userId, String version, List<String> springDocIds, String tagsCsv) {
        if (springDocIds == null || springDocIds.isEmpty()) return;
        // 읽어서 고쳐 쓰는 사이에 끝난 저장이 바꾼 순번·맥락을 옛 값으로 덮지 않게 한 트랜잭션으로 한다
        TransactionTemplate tx = transactionTemplate();
        if (tx == null) retag(springDocIds, tagsCsv);
        else tx.executeWithoutResult(s -> retag(springDocIds, tagsCsv));
    }

    private void retag(List<String> springDocIds, String tagsCsv) {
        String placeholders = springDocIds.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object[]> rows = jdbc.query(
                "SELECT spring_doc_id, metadata FROM vec_document_chunks WHERE spring_doc_id IN (" + placeholders + ")",
                (rs, i) -> new Object[]{rs.getString("spring_doc_id"), rs.getString("metadata")},
                springDocIds.toArray());
        if (rows.isEmpty()) return;

        List<Object[]> updates = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            String springDocId = (String) row[0];
            Map<String, Object> meta = parseMetadata((String) row[1]);
            if (tagsCsv == null || tagsCsv.isEmpty()) meta.remove(MetaKey.TAGS);
            else meta.put(MetaKey.TAGS, tagsCsv);
            updates.add(new Object[]{toJson(meta), springDocId});
        }
        jdbc.batchUpdate("UPDATE vec_document_chunks SET metadata = ? WHERE spring_doc_id = ?", updates);
    }

    /** spring_doc_id 가 전역 기본키라 버전과 무관하게 한 번에 읽는다(PK 조회). */
    @Override
    public List<Document> findByIds(String userId, String version, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return List.of();
        String placeholders = springDocIds.stream().map(id -> "?").collect(Collectors.joining(","));
        return jdbc.query(
                "SELECT spring_doc_id, content, metadata FROM vec_document_chunks WHERE spring_doc_id IN (" + placeholders + ")",
                (rs, i) -> Document.builder()
                        .id(rs.getString("spring_doc_id"))
                        .text(rs.getString("content"))
                        .metadata(parseMetadata(rs.getString("metadata")))
                        .build(),
                springDocIds.toArray());
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /**
     * §10.7.4 — over-fetches {@code k} when a similarity threshold is active (post-filtering can
     * otherwise shrink the pool below {@code topK}) and caps the filtered result back to
     * {@code topK} — rows arrive pre-sorted by ascending distance, so taking the first
     * {@code topK} that pass the threshold is exactly "closest topK above threshold". If too few
     * pass, the threshold is lowered once over the same rows ({@link SimilarityFallback}).
     */
    private List<Document> searchByEmbedding(float[] embedding, String version, int topK) {
        double similarityThreshold = props.searchSimilarityThresholdSafe();
        byte[] vector = toVectorBlob(embedding);
        int fetchK = similarityThreshold > 0.0
                ? (int) Math.ceil(topK * THRESHOLD_OVERFETCH_MULTIPLIER) : topK;
        List<Document> rows = jdbc.query(SEARCH, (rs, i) -> Document.builder()
                .id(rs.getString("spring_doc_id"))
                .text(rs.getString("content"))
                .metadata(parseMetadata(rs.getString("metadata")))
                .score(1.0 - rs.getDouble("distance"))
                .build(), vector, fetchK, version);
        // 0.0 = accept all but negatives (similarity < 0 still fails "≥ 0.0").
        int minWanted = SimilarityFallback.appliesTo(version)
                ? SimilarityFallback.minWanted(topK, props.searchTopKSafe()) : 0;
        SimilarityFallback.Selection<Document> picked =
                SimilarityFallback.select(rows, SimilarityFallback::scoreOf, topK, similarityThreshold, minWanted);
        if (picked.relaxed()) {
            log.debug("[SEARCH] 유사도 임계값 {} 통과가 {}개 미만 — {} 로 낮춰 {}개",
                    similarityThreshold, minWanted, picked.threshold(), picked.rows().size());
        }
        return picked.rows();
    }

    /** spring_doc_id is the global primary key, so a single delete per table covers every version. */
    private void deleteBySpringDocIds(List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return;
        String placeholders = springDocIds.stream().map(id -> "?").collect(Collectors.joining(","));
        Object[] args = springDocIds.toArray();
        jdbc.update("DELETE FROM vec_embeddings WHERE spring_doc_id IN (" + placeholders + ")", args);
        jdbc.update("DELETE FROM vec_document_chunks WHERE spring_doc_id IN (" + placeholders + ")", args);
    }

    /**
     * §10.9.2 — float[] → raw little-endian float32 blob, the binary format sqlite-vec's vec0
     * accepts directly at insert/KNN-query time (auto-detected by SQLite value type — BLOB vs.
     * the legacy JSON-text literal this replaces). Roughly 2.5x smaller than the JSON form and
     * skips vec0's per-call text parse on both insert and search. vec0 stores vectors in its own
     * internal binary representation regardless of which input format was used, so this is a
     * drop-in replacement — no backfill needed for rows inserted by the old JSON-literal path.
     * Byte order follows the platform-native convention every vec0 build assumes (little-endian
     * on the x86/x86_64/ARM64 platforms this project targets).
     */
    static byte[] toVectorBlob(float[] vector) {
        ByteBuffer buf = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vector) buf.putFloat(v);
        return buf.array();
    }

    private String toJson(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception e) {
            throw new VectorStoreException("메타데이터 직렬화 실패", e);
        }
    }

    private Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) return new HashMap<>();
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[sqlite-vec] metadata 파싱 실패, 빈 맵으로 대체: {}", e.getMessage());
            return new HashMap<>();
        }
    }

    private List<float[]> embedBatchWithFallback(EmbeddingModel model, List<String> texts) {
        try {
            return model.embed(texts); // fast path: single batched call
        } catch (RuntimeException e) {
            if (isInputTooLargeError(e)) {
                logInputTooLarge("embed-batch", e, texts == null ? 0 : texts.size(),
                        texts == null || texts.isEmpty() ? 0 : texts.get(0) == null ? 0 : texts.get(0).length());
                log.warn("[sqlite-vec] batched embedding rejected by model token limit, retrying per item with shrinking");
                List<float[]> out = new ArrayList<>(texts.size());
                for (String text : texts) {
                    out.add(embedSingleWithFallback(model, text));
                }
                return out;
            }
            // A read timeout is a wall-clock problem, not a token-limit one — retrying the exact
            // same batch (the SDK client's retry, see EmbeddingBeanConfig) just times out again. Halving the
            // batch shrinks the request until it fits within the read-timeout window, without
            // needing to know the embedding server's actual throughput up front.
            if (isTimeoutLike(e) && texts.size() > 1) {
                log.warn("[sqlite-vec] embedding batch timed out (n={}), splitting in half and retrying",
                        texts.size());
                int mid = texts.size() / 2;
                List<float[]> left = embedBatchWithFallback(model, texts.subList(0, mid));
                List<float[]> right = embedBatchWithFallback(model, texts.subList(mid, texts.size()));
                List<float[]> combined = new ArrayList<>(texts.size());
                combined.addAll(left);
                combined.addAll(right);
                return combined;
            }
            throw e;
        }
    }

    private static boolean isTimeoutLike(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException || cur instanceof InterruptedIOException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private float[] embedSingleWithFallback(EmbeddingModel model, String text) {
        String candidate = text == null ? "" : text;
        final int originalLength = candidate.length();
        RuntimeException lastTooLarge = null;

        for (int i = 0; i < MAX_EMBED_RETRY; i++) {
            try {
                return model.embed(candidate);
            } catch (RuntimeException e) {
                if (!isInputTooLargeError(e)) throw e;
                logInputTooLarge("embed-single", e, i + 1, candidate.length());
                lastTooLarge = e;
                if (candidate.length() <= MIN_EMBED_TEXT_LENGTH) {
                    throw new VectorStoreException("임베딩 입력이 모델 제한을 초과하여 축소 재시도 후에도 실패했습니다.", e);
                }
                int nextLength = computeNextLength(candidate.length(), e);
                if (nextLength >= candidate.length()) nextLength = candidate.length() - 1;
                candidate = candidate.substring(0, nextLength);
            }
        }

        log.warn("[sqlite-vec] embedding text truncated due to model token limit but still rejected: {} -> {} chars",
                originalLength, candidate.length());
        throw new VectorStoreException("임베딩 입력이 모델 제한을 초과하여 축소 재시도 후에도 실패했습니다.", lastTooLarge);
    }

    private int computeNextLength(int currentLength, RuntimeException error) {
        Optional<TokenLimitHint> hint = parseTokenLimitHint(error);
        if (hint.isPresent() && hint.get().inputTokens() > 0 && hint.get().batchLimit() > 0) {
            // token 비율로 다음 길이를 크게 줄여 재시도 횟수를 절약한다.
            double ratio = ((double) hint.get().batchLimit() / hint.get().inputTokens()) * 0.9;
            int byHint = (int) Math.floor(currentLength * Math.max(0.1, Math.min(ratio, 0.95)));
            return Math.max(MIN_EMBED_TEXT_LENGTH, byHint);
        }
        return Math.max(MIN_EMBED_TEXT_LENGTH, (int) (currentLength * EMBED_SHRINK_RATIO));
    }

    private Optional<TokenLimitHint> parseTokenLimitHint(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                Matcher m = TOKEN_LIMIT_PATTERN.matcher(msg);
                if (m.find()) {
                    try {
                        int inputTokens = Integer.parseInt(m.group(1));
                        int batchLimit = Integer.parseInt(m.group(2));
                        return Optional.of(new TokenLimitHint(inputTokens, batchLimit));
                    } catch (NumberFormatException ignored) {
                        // continue parsing outer causes
                    }
                }
            }
            cur = cur.getCause();
        }
        return Optional.empty();
    }

    private void logInputTooLarge(String stage, Throwable error, int countOrAttempt, int textLength) {
        Optional<TokenLimitHint> hint = parseTokenLimitHint(error);
        if (hint.isPresent()) {
            TokenLimitHint h = hint.get();
            log.warn("[sqlite-vec] token-limit stage={} inputTokens={} limit={} n={} len={}",
                    stage, h.inputTokens(), h.batchLimit(), countOrAttempt, textLength);
            return;
        }

        log.warn("[sqlite-vec] token-limit stage={} n={} len={}", stage, countOrAttempt, textLength);
    }

    private boolean isInputTooLargeError(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lowered = msg.toLowerCase(Locale.ROOT);
                if (lowered.contains("too large to process")
                        || lowered.contains("maximum context length")
                        || (lowered.contains("tokens") && lowered.contains("batch size"))) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private record TokenLimitHint(int inputTokens, int batchLimit) {
    }
}
