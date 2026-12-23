package com.example.ragagent.ingestion;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.web.MdcPropagation;
import com.example.ragagent.llm.CachingEmbeddingModel;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.service.VectorStoreRegistry;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaFilterExpressionConverter;
import org.springframework.ai.chroma.vectorstore.common.ChromaApiConstants;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.FilterExpressionConverter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * ChromaDB-backed {@link VectorStoreProvider}.
 *
 * <p>Holds all Chroma-specific I/O (previously inlined in {@link VectorStoreFacade}):
 * {@link VectorStoreRegistry} for per-(userId, version) collections, the raw
 * {@link ChromaApi} for batched multi-query search, the collection-id cache, and
 * the similarity threshold. Each (userId, version) pair maps to its own
 * Chroma collection.
 *
 * <p>Registered as a {@code VectorStoreProvider} bean by {@code VectorStoreProviderConfig} only when
 * {@code app.vectorstore.type=chroma} (default); the sqlite-vec backend selects the other provider.
 */
public class ChromaVectorStoreProvider implements VectorStoreProvider {

    private static final Logger log = LoggerFactory.getLogger(ChromaVectorStoreProvider.class);

    private static final String TENANT = ChromaApiConstants.DEFAULT_TENANT_NAME;
    private static final String DATABASE = ChromaApiConstants.DEFAULT_DATABASE_NAME;
    private static final String SHARED_OWNER = DocRegistry.SHARED;
    // §10.7.4 — post-filtering by similarityThreshold can shrink the pool below topK when the
    // KNN query only ever asks for exactly topK candidates; over-fetch when a threshold is
    // actually active (it is by default: app.search-similarity-threshold ships at 0.3). Only a
    // threshold of 0.0 (accept-all) skips the over-fetch — nothing gets filtered out there.
    private static final double THRESHOLD_OVERFETCH_MULTIPLIER = 2.0;
    // §10.9.1 — Include.all also requests EMBEDDINGS, which mapPerQuery() never reads.
    private static final List<ChromaApi.QueryRequest.Include> RESULT_INCLUDE = List.of(
            ChromaApi.QueryRequest.Include.METADATAS,
            ChromaApi.QueryRequest.Include.DOCUMENTS,
            ChromaApi.QueryRequest.Include.DISTANCES);

    private final VectorStoreRegistry registry;
    private final ChromaApi chromaApi;
    private final EmbeddingModel embeddingModel;
    // §10.9.4 — indexing embeds chunk text (rarely reused) via the uncached delegate so it
    // doesn't evict query-cache entries that would otherwise serve repeated search questions.
    private final EmbeddingModel indexingEmbeddingModel;
    private final ObjectMapper objectMapper;
    // Hot-editable (search family, SettingsKeys.SEARCH_SIMILARITY_THRESHOLD) — read fresh via
    // props.searchSimilarityThresholdSafe() in search()/searchBatch(), never cached in a field.
    // Used to be cached here at construction, which silently defeated the /settings override:
    // the page showed the new value as "applied" but real searches kept using the startup value
    // until a restart.
    private final AppProperties props;

    private final FilterExpressionConverter filterConverter = new ChromaFilterExpressionConverter();
    private final ConcurrentHashMap<String, String> collectionIdCache = new ConcurrentHashMap<>();
    // Spring AI's VectorStore.add() gave this for free before add() started embedding a derived
    // (context+normalized) string instead of doc.getText() directly (§10.1) — same batching
    // strategy SqliteVecVectorStoreProvider already uses, so both backends share the same
    // token-count safety net.
    private final BatchingStrategy batchingStrategy = new TokenCountBatchingStrategy();

    public ChromaVectorStoreProvider(VectorStoreRegistry registry, ChromaApi chromaApi,
                                     EmbeddingModel embeddingModel, ObjectMapper objectMapper, AppProperties props) {
        this.registry = registry;
        this.chromaApi = chromaApi;
        this.embeddingModel = embeddingModel;
        this.indexingEmbeddingModel = CachingEmbeddingModel.unwrapForIndexing(embeddingModel);
        this.objectMapper = objectMapper;
        this.props = props;
    }

    @Override
    public List<Document> search(String userId, String query, String version, int topK) {
        double similarityThreshold = props.searchSimilarityThresholdSafe();
        VectorStore store = registry.getStore(userId, version);
        List<Document> hits = store.similaritySearch(searchRequest(query, version, topK, similarityThreshold));
        // SimilarityFallback — this path delegates to Spring AI, which asks Chroma for exactly topK and
        // filters afterwards, so there is no over-fetched pool to re-filter: lowering the threshold
        // costs one more query (the embedding comes from the query cache), and only on a shortfall.
        int minWanted = SimilarityFallback.appliesTo(version)
                ? SimilarityFallback.minWanted(topK, props.searchTopKSafe()) : 0;
        if (similarityThreshold > 0.0 && hits.size() < minWanted) {
            double lower = SimilarityFallback.relaxed(similarityThreshold);
            hits = store.similaritySearch(searchRequest(query, version, topK, lower));
            log.debug("[SEARCH] 유사도 임계값 {} 통과가 {}개 미만 — {} 로 낮춰 {}개",
                    similarityThreshold, minWanted, lower, hits.size());
        }
        return hits;
    }

    private static SearchRequest searchRequest(String query, String version, int topK, double similarityThreshold) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        SearchRequest.Builder request = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .filterExpression(b.eq(MetaKey.VERSION, version).build());
        // Only set when configured (>0) so 0.0 keeps Spring AI accept-all behavior.
        if (similarityThreshold > 0.0) {
            request.similarityThreshold(similarityThreshold);
        }
        return request.build();
    }

    /**
     * Batched multi-query search. Embeds all query variants in a single
     * {@link EmbeddingModel#embed(List)} call and issues one Chroma {@code queryCollection}
     * with all embeddings, instead of N separate embed+query round-trips.
     *
     * <p>Mirrors {@code ChromaVectorStore.doSimilaritySearch} semantics:
     * {@code similarity = 1 - distance}, threshold applied, same filter converter.
     */
    @Override
    public List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK) {
        if (queries == null || queries.isEmpty()) return List.of();
        double similarityThreshold = props.searchSimilarityThresholdSafe();
        String collectionId = resolveCollectionId(userId, version);
        if (collectionId == null) {
            return queries.stream().map(q -> List.<Document>of()).toList();
        }
        List<float[]> embeddings = embeddingModel.embed(queries);          // single batched HTTP call
        Map<String, Object> where = whereForVersion(version);
        int fetchK = similarityThreshold > 0.0
                ? (int) Math.ceil(topK * THRESHOLD_OVERFETCH_MULTIPLIER) : topK;
        // §10.9.1 — mapPerQuery() never reads embeddings; skip fetching/parsing them (Include.all
        // includes EMBEDDINGS, which at rerank-scale is ~1MB of dead JSON per search).
        var request = new ChromaApi.QueryRequest(embeddings, fetchK, where, RESULT_INCLUDE);
        var response = chromaApi.queryCollection(TENANT, DATABASE, collectionId, request);
        int minWanted = SimilarityFallback.appliesTo(version)
                ? SimilarityFallback.minWanted(topK, props.searchTopKSafe()) : 0;
        return mapPerQuery(response, topK, similarityThreshold, minWanted);
    }

    @Override
    public void add(String userId, String version, List<Document> docs) {
        add(userId, version, docs, (done, total) -> { });
    }

    /**
     * Manual embed + upsert, replacing the former {@code registry.getStore(userId,
     * version).add(docs)} delegation to Spring AI's {@code VectorStore.add()} — that call embeds
     * AND stores the exact same {@code document.getText()}, which no longer works now that the
     * embedding input is a derived context+normalized string (§10.1) while the stored/retrievable
     * content must stay the untouched original (source accordion, {@code /admin} chunk view).
     */
    @Override
    public void add(String userId, String version, List<Document> docs,
                     BiConsumer<Integer, Integer> onProgress) {
        if (docs == null || docs.isEmpty()) { onProgress.accept(0, 0); return; }
        registry.getStore(userId, version); // ensure collection exists (idempotent) — mirrors resolveCollectionId()
        String collectionName = registry.collectionName(userId, version);

        int total = docs.size();
        onProgress.accept(0, total);
        List<Document> embedInputDocs = docs.stream()
                .map(d -> new Document(d.getId(), SearchTextBuilder.build(d), Map.of()))
                .toList();
        int maxConcurrentBatches = embeddingMaxConcurrentBatches();
        List<List<Document>> subBatches = batchingStrategy.batch(embedInputDocs);
        Map<String, float[]> embeddingByDocId = new ConcurrentHashMap<>(docs.size() * 2);
        AtomicInteger done = new AtomicInteger();
        if (maxConcurrentBatches <= 1 || subBatches.size() <= 1) {
            for (List<Document> batch : subBatches) {
                embedInto(batch, embeddingByDocId);
                onProgress.accept(done.addAndGet(batch.size()), total);
            }
        } else {
            // §6.21 E2 — embed sub-batches in parallel (the E1 load balancer spreads them across
            // endpoints), bounded by the gate so the embedding server(s) aren't overrun. Chroma
            // buffers all embeddings before its single upsert below, so parallelizing only the embed
            // step is safe — order is reconstructed from embeddingByDocId, not iteration order.
            Semaphore gate = new Semaphore(maxConcurrentBatches);
            Object progressLock = new Object();
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>(subBatches.size());
                for (List<Document> batch : subBatches) {
                    acquire(gate);
                    futures.add(exec.submit(MdcPropagation.wrap(() -> {
                        try {
                            embedInto(batch, embeddingByDocId);
                            int d = done.addAndGet(batch.size());
                            synchronized (progressLock) { onProgress.accept(d, total); }
                        } finally {
                            gate.release();
                        }
                    })));
                }
                awaitAll(futures);
            }
        }

        List<String> ids = new ArrayList<>(docs.size());
        List<float[]> embeddings = new ArrayList<>(docs.size());
        List<Map<String, Object>> metadatas = new ArrayList<>(docs.size());
        List<String> contents = new ArrayList<>(docs.size());
        for (Document d : docs) {
            ids.add(d.getId());
            embeddings.add(embeddingByDocId.get(d.getId()));
            Map<String, Object> meta = new HashMap<>(d.getMetadata());
            // CHUNK_CONTEXT is a normal persisted key (like EXCERPT_KEYWORDS) — the /admin chunk
            // editor reads/writes it. Only SEARCH_TEXT (the fully-computed derived text) is
            // transient, since it's cheaply re-derivable from CHUNK_CONTEXT + the stored text.
            meta.remove(MetaKey.SEARCH_TEXT);                      // transient — never persisted (§10.8.5)
            metadatas.add(meta);
            contents.add(d.getText() == null ? "" : d.getText()); // untouched original
        }
        chromaApi.upsertEmbeddings(TENANT, DATABASE, collectionName,
                new ChromaApi.AddEmbeddingsRequest(ids, embeddings, metadatas, contents));
    }

    /** §6.21 E2 — parallel sub-batch embedding degree (1 = serial, the default; zero regression). */
    private int embeddingMaxConcurrentBatches() {
        AppProperties.EmbeddingConfig ec = props.embeddingSafe();
        return (ec != null && ec.maxConcurrentBatches() != null && ec.maxConcurrentBatches() > 1)
                ? ec.maxConcurrentBatches() : 1;
    }

    private void embedInto(List<Document> batch, Map<String, float[]> out) {
        List<float[]> emb = indexingEmbeddingModel.embed(batch.stream().map(Document::getText).toList());
        for (int i = 0; i < batch.size(); i++) {
            out.put(batch.get(i).getId(), emb.get(i));
        }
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

    @Override
    public void deleteByDocIds(String userId, String version, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return;
        registry.getStore(userId, version).delete(springDocIds);
    }

    @Override
    public List<float[]> embed(List<Document> docs) {
        Map<String, float[]> byId = new HashMap<>();
        for (List<Document> batch : VectorStoreProvider.batches(batchingStrategy, docs.stream().map(d -> new Document(d.getId(), SearchTextBuilder.build(d), Map.of())).toList())) {
            embedInto(batch, byId);
        }
        return docs.stream().map(d -> byId.get(d.getId())).toList();
    }

    @Override
    public void write(String version, List<Document> docs, List<float[]> embeddings) {
        registry.getStore(SHARED_OWNER, version);     // 컬렉션이 없으면 만든다
        List<Map<String, Object>> metadatas = new ArrayList<>(docs.size());
        for (Document d : docs) {
            Map<String, Object> meta = new HashMap<>(d.getMetadata());
            meta.remove(MetaKey.SEARCH_TEXT);
            metadatas.add(meta);
        }
        chromaApi.upsertEmbeddings(TENANT, DATABASE, registry.collectionName(SHARED_OWNER, version), new ChromaApi.AddEmbeddingsRequest(
                docs.stream().map(Document::getId).toList(), embeddings, metadatas, docs.stream().map(d -> d.getText() == null ? "" : d.getText()).toList()));
    }

    /** 벡터를 읽어 그대로 다시 넣으면서 메타데이터만 바꾼다({@link #updateTags} 와 같은 방법). */
    @Override
    public void updateMetadata(String version, Map<String, Map<String, Object>> changes) {
        String collectionId = resolveCollectionId(SHARED_OWNER, version);
        if (collectionId == null) throw new IllegalStateException("Chroma 컬렉션을 찾을 수 없습니다: " + version);
        ChromaApi.GetEmbeddingResponse rows = chromaApi.getEmbeddings(TENANT, DATABASE, collectionId, new ChromaApi.GetEmbeddingsRequest(
                List.copyOf(changes.keySet()), null, null, null, List.of(ChromaApi.QueryRequest.Include.EMBEDDINGS,
                        ChromaApi.QueryRequest.Include.DOCUMENTS, ChromaApi.QueryRequest.Include.METADATAS)));
        if (rows == null || rows.ids() == null || rows.ids().size() != changes.size()) throw new IllegalStateException("Chroma 에서 청크를 다 읽지 못했습니다");
        List<Map<String, Object>> metadatas = new ArrayList<>();
        for (int i = 0; i < rows.ids().size(); i++) {
            Map<String, Object> meta = new HashMap<>(rows.metadata() == null || rows.metadata().get(i) == null ? Map.of() : rows.metadata().get(i));
            changes.get(rows.ids().get(i)).forEach((k, v) -> {
                if (v == null) meta.remove(k);
                else meta.put(k, v);
            });
            metadatas.add(meta);
        }
        chromaApi.upsertEmbeddings(TENANT, DATABASE, registry.collectionName(SHARED_OWNER, version),
                new ChromaApi.AddEmbeddingsRequest(rows.ids(), rows.embeddings(), metadatas, rows.documents()));
    }

    @Override
    public boolean transactional() {
        return false;
    }

    /**
     * Fetches the existing embeddings for the given chunk ids in one round-trip, patches the
     * {@code tags} metadata key in-place, and re-upserts in a single batched call — the vector
     * itself is round-tripped unchanged (fetch → same value → upsert), never recomputed.
     */
    @Override
    public void updateTags(String userId, String version, List<String> springDocIds, String tagsCsv) {
        if (springDocIds == null || springDocIds.isEmpty()) return;
        String collectionId = resolveCollectionId(userId, version);
        if (collectionId == null) return;
        String collectionName = registry.collectionName(userId, version);

        ChromaApi.GetEmbeddingResponse existing;
        try {
            existing = chromaApi.getEmbeddings(TENANT, DATABASE, collectionId,
                    new ChromaApi.GetEmbeddingsRequest(springDocIds, null, null, null,
                            List.of(ChromaApi.QueryRequest.Include.EMBEDDINGS,
                                    ChromaApi.QueryRequest.Include.DOCUMENTS,
                                    ChromaApi.QueryRequest.Include.METADATAS)));
        } catch (Exception e) {
            log.warn("[updateTags] fetch failed: {}", e.getMessage());
            return;
        }
        if (existing == null || existing.ids() == null || existing.ids().isEmpty()) return;

        List<Map<String, Object>> newMeta = new ArrayList<>(existing.ids().size());
        List<Map<String, String>> metaList = existing.metadata();
        for (int i = 0; i < existing.ids().size(); i++) {
            Map<String, Object> merged = (metaList != null && i < metaList.size() && metaList.get(i) != null)
                    ? new HashMap<>(metaList.get(i)) : new HashMap<>();
            if (tagsCsv == null || tagsCsv.isEmpty()) merged.remove(MetaKey.TAGS);
            else merged.put(MetaKey.TAGS, tagsCsv);
            newMeta.add(merged);
        }

        try {
            chromaApi.upsertEmbeddings(TENANT, DATABASE, collectionName,
                    new ChromaApi.AddEmbeddingsRequest(existing.ids(), existing.embeddings(), newMeta,
                            existing.documents()));
        } catch (Exception e) {
            log.warn("[updateTags] upsert failed: {}", e.getMessage());
        }
    }

    /** 버전마다 컬렉션이 따로라 {@code version} 의 컬렉션에서 id 로 읽는다. 실패하면 빈 목록(호출부가 받은 문서를 그대로 쓴다). */
    @Override
    public List<Document> findByIds(String userId, String version, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return List.of();
        try {
            String collectionId = resolveCollectionId(userId, version);
            if (collectionId == null) return List.of();
            ChromaApi.GetEmbeddingResponse rows = chromaApi.getEmbeddings(TENANT, DATABASE, collectionId,
                    new ChromaApi.GetEmbeddingsRequest(springDocIds, null, null, null,
                            List.of(ChromaApi.QueryRequest.Include.DOCUMENTS,
                                    ChromaApi.QueryRequest.Include.METADATAS)));
            if (rows == null || rows.ids() == null) return List.of();
            List<Document> out = new ArrayList<>(rows.ids().size());
            for (int i = 0; i < rows.ids().size(); i++) {
                String text = rows.documents() != null && i < rows.documents().size() ? rows.documents().get(i) : null;
                Map<String, String> meta = rows.metadata() != null && i < rows.metadata().size() ? rows.metadata().get(i) : null;
                if (text == null) continue;
                out.add(Document.builder().id(rows.ids().get(i)).text(text)
                        .metadata(meta == null ? new HashMap<>() : new HashMap<>(meta)).build());
            }
            return out;
        } catch (Exception e) {
            log.warn("[findByIds] fetch failed: {}", e.getMessage());
            return List.of();
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** Resolves (and caches) the Chroma collection id. null when the collection does not exist yet. */
    private String resolveCollectionId(String userId, String version) {
        String name = registry.collectionName(userId, version);
        // computeIfAbsent does not store null → unresolved names are retried on the next call.
        return collectionIdCache.computeIfAbsent(name, n -> {
            registry.getStore(userId, version); // ensure the collection is created (idempotent)
            ChromaApi.Collection c = chromaApi.getCollection(TENANT, DATABASE, n);
            return c == null ? null : c.id();
        });
    }

    /** Builds the Chroma {@code where} map from a version-eq filter, reusing the library converter. */
    private Map<String, Object> whereForVersion(String version) {
        Filter.Expression expr = new FilterExpressionBuilder().eq(MetaKey.VERSION, version).build();
        try {
            String json = filterConverter.convertExpression(expr);
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[searchBatch] filter conversion failed, querying without filter: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Maps a batched QueryResponse into one Document list per query (outer index = query).
     * §10.7.4 — caps each per-query list at {@code topK} even though the request may have
     * over-fetched more candidates than that to survive threshold filtering; results arrive
     * pre-sorted by ascending distance, so taking the first {@code topK} that pass the threshold
     * is exactly "closest topK above threshold".
     */
    private List<List<Document>> mapPerQuery(ChromaApi.QueryResponse resp, int topK, double similarityThreshold,
                                             int minWanted) {
        if (resp == null || resp.ids() == null) return List.of();
        List<List<Document>> out = new ArrayList<>(resp.ids().size());
        for (int i = 0; i < resp.ids().size(); i++) {
            List<String> ids = resp.ids().get(i);
            List<String> docs = nth(resp.documents(), i);
            List<Map<String, Object>> metas = nth(resp.metadata(), i);
            List<Double> dists = nth(resp.distances(), i);

            List<Document> all = new ArrayList<>();
            for (int j = 0; ids != null && j < ids.size(); j++) {
                double distance = (dists != null && j < dists.size() && dists.get(j) != null) ? dists.get(j) : 0.0;
                String text = (docs != null && j < docs.size()) ? docs.get(j) : "";
                Map<String, Object> meta = (metas != null && j < metas.size() && metas.get(j) != null)
                        ? new HashMap<>(metas.get(j)) : new HashMap<>();
                all.add(Document.builder()
                        .id(ids.get(j))
                        .text(text)
                        .metadata(meta)
                        .score(1.0 - distance)
                        .build());
            }
            // SimilarityFallback — too few above the threshold: lower it once over the same over-fetched rows.
            SimilarityFallback.Selection<Document> picked =
                    SimilarityFallback.select(all, SimilarityFallback::scoreOf, topK, similarityThreshold, minWanted);
            if (picked.relaxed()) {
                log.debug("[SEARCH] 유사도 임계값 {} 통과가 {}개 미만 — {} 로 낮춰 {}개",
                        similarityThreshold, minWanted, picked.threshold(), picked.rows().size());
            }
            out.add(picked.rows());
        }
        return out;
    }

    private static <T> List<T> nth(List<List<T>> outer, int i) {
        return (outer != null && i < outer.size()) ? outer.get(i) : null;
    }
}
