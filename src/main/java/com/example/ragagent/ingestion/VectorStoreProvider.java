package com.example.ragagent.ingestion;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Backend-agnostic vector-store operations. One implementation per backend
 * ({@link ChromaVectorStoreProvider}, {@link SqliteVecVectorStoreProvider}).
 * Selected at runtime via {@code app.vectorstore.type}.
 *
 * <p>Contract: {@code version} strings are assumed already validated/normalised
 * by {@link VectorStoreFacade#safe(String)} — implementations must not re-validate.
 */
public interface VectorStoreProvider {

    /** Single-query ANN search. */
    List<Document> search(String userId, String query, String version, int topK);

    /**
     * Batched multi-query search. Returns one ranked {@code List<Document>} per
     * input query (input order preserved), ready to feed RRF fusion.
     */
    List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK);

    void add(String userId, String version, List<Document> docs);

    /**
     * Same as {@link #add(String, String, List)} but reports incremental progress via
     * {@code onProgress.accept(done, total)} as sub-batches of the embedding call complete.
     * Default has no sub-batch visibility and reports a single 0→total jump; override where
     * real incremental progress is available (see {@link SqliteVecVectorStoreProvider}).
     */
    default void add(String userId, String version, List<Document> docs,
                      BiConsumer<Integer, Integer> onProgress) {
        int total = docs == null ? 0 : docs.size();
        onProgress.accept(0, total);
        add(userId, version, docs);
        onProgress.accept(total, total);
    }

    void deleteByDocIds(String userId, String version, List<String> springDocIds);

    // ── 문서 편집(DOCUMENT_EDITOR_DESIGN §6) — 임베딩과 쓰기를 나눈다 ──────────────
    // add() 는 임베딩하면서 묶음마다 쓴다. 편집 저장은 여러 청크의 고침·추가·지움이 한 번에 바뀌거나 전혀 바뀌지 않아야 하므로, 임베딩을 전부
    // 끝낸 뒤 쓰기만 따로 한다(sqlite-vec 에서는 호출자의 트랜잭션 하나에 들어간다 — 그 안에서 임베딩을 부르면 유일한 커넥션이 서버를 기다린다).

    /**
     * 청크들의 임베딩을 순서대로 만든다. 아무것도 쓰지 않는다.
     *
     * @throws InputTooLongException 모델이 받는 길이를 넘는 글이 있다 — 다시 해도 같다
     */
    List<float[]> embed(List<Document> docs);

    /** {@link #embed(List)} 와 같되 묶음이 끝날 때마다 {@code onProgress.accept(done, total)} 을 부른다. */
    default List<float[]> embed(List<Document> docs, BiConsumer<Integer, Integer> onProgress) {
        onProgress.accept(0, docs.size());
        List<float[]> out = embed(docs);
        onProgress.accept(docs.size(), docs.size());
        return out;
    }

    /** 묶음으로 나눈다. 너무 긴 글은 서버를 부르기도 전에 여기서 막히는데, 그대로 던지면 서버에 닿지 못한 것과 구별되지 않는다. */
    static List<List<Document>> batches(BatchingStrategy strategy, List<Document> docs) {
        try {
            return strategy.batch(docs);
        } catch (IllegalArgumentException e) {
            throw new InputTooLongException(e);
        }
    }

    /** 이미 만든 임베딩으로 청크를 쓴다(같은 id 는 갈아 끼운다). 임베딩 서버를 부르지 않는다. */
    void write(String version, List<Document> docs, List<float[]> embeddings);

    /**
     * 본문·벡터는 그대로 두고 메타데이터의 일부 키만 바꾼다. 값이 {@code null} 이면 그 키를 지운다. 실패하면 예외다({@link #updateTags} 는 삼킨다).
     *
     * @param changes 청크 id → 바꿀 키와 값
     */
    void updateMetadata(String version, Map<String, Map<String, Object>> changes);

    /**
     * 청크를 다른 버전의 자리로 옮긴다 — 본문·id·임베딩은 그대로이고 임베딩 서버를 부르지 않는다. 저장된 것이 없는 id 는 건너뛴다.
     * 호출자의 트랜잭션 안에서 부른다.
     *
     * @throws UnsupportedOperationException 이 백엔드에서는 옮길 수 없다({@link #transactional} 이 거짓 — 도중에 멈추면 두 버전에 나뉜다)
     */
    default void moveVersion(String to, List<String> springDocIds) {
        throw new UnsupportedOperationException("이 벡터 저장소에서는 문서를 다른 버전으로 옮길 수 없습니다");
    }

    /**
     * 청크를 다른 버전에 하나 더 둔다 — 본문 · 메타데이터 · 임베딩을 그대로 베끼고 임베딩 서버를 부르지 않는다. 호출자의 트랜잭션 안에서 부른다.
     *
     * @param chunkIds 원래 청크 id → 사본의 id
     * @param docIds   원래 문서 id → 사본의 문서 id
     * @return 베낀 청크 수
     */
    default int copyToVersion(String to, Map<String, String> chunkIds, Map<String, String> docIds) {
        throw new UnsupportedOperationException("이 벡터 저장소에서는 버전을 복사할 수 없습니다");
    }

    /** 이 버전의 자리에 있는 청크 id 전부 — 레지스트리가 모르는 것까지. {@link #moveVersion} 과 짝이다. */
    default List<String> idsInVersion(String version) {
        return List.of();
    }

    /** 쓰기가 앱의 SQLite 트랜잭션에 들어가는가 — 거짓이면 도중에 실패했을 때 스스로 되돌아가지 않는다. */
    boolean transactional();

    /** 저장된 벡터 그대로 — 없거나 이 저장소가 주지 않는 청크는 빠지고, 부르는 쪽이 새로 임베딩한다. */
    default Map<String, float[]> vectors(String version, List<String> springDocIds) {
        return Map.of();
    }

    /**
     * Overwrites the {@code tags} metadata field on the given chunks in place — the stored
     * embedding is untouched (tags never influence the vector, so no re-embedding is needed).
     * {@code tagsCsv} is the comma-joined, already-normalized form ({@link
     * com.example.ragagent.model.TagUtils#toMetaValue}); an empty string clears tags.
     */
    void updateTags(String userId, String version, List<String> springDocIds, String tagsCsv);

    /**
     * 청크 id 로 <b>저장된 원문과 메타데이터</b>를 읽는다(임베딩은 읽지 않는다). 없는 id 는 결과에서 빠지고, 순서는
     * 보장하지 않는다. 키워드(BM25) 축으로만 찾힌 청크를 원문으로 되돌리는 데 쓴다 — {@code chunk_fts} 에는 원문이
     * 아니라 검색용 파생 텍스트(맥락 + 장식을 걷은 본문)가 있다({@code RetrievalService#withStoredText}).
     *
     * <p>기본 구현은 빈 목록이다 — 호출부는 그때 받은 문서를 그대로 쓴다(되돌리지 못할 뿐 틀리지는 않는다).
     */
    default List<Document> findByIds(String userId, String version, List<String> springDocIds) {
        return List.of();
    }
}
