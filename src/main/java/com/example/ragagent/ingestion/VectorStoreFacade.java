package com.example.ragagent.ingestion;

import com.example.ragagent.model.DocumentVersion;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Backend-agnostic façade over {@link VectorStoreProvider}.
 *
 * <p>Fills in the default version and delegates all
 * vector-store I/O to the active provider (Chroma or sqlite-vec, selected via
 * {@code app.vectorstore.type}). Call sites ({@code RagService}, {@code DocumentIndexer})
 * inject this façade — the backend swap is invisible to them.
 */
@Component
public class VectorStoreFacade {

    private final VectorStoreProvider provider;
    /** sqlite-vec 가 쓸 수 없는 상태면 벡터 연산 앞에서 "설정 안 됨"으로 거절한다 — 없으면(chroma·테스트) 검사하지 않는다. */
    private com.example.ragagent.config.SqliteVecStatus sqliteVecStatus;
    private boolean sqliteVec;

    public VectorStoreFacade(VectorStoreProvider provider) {
        this.provider = provider;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSqliteVecStatus(com.example.ragagent.config.SqliteVecStatus status,
                                   @org.springframework.beans.factory.annotation.Value("${app.vectorstore.type:chroma}") String type) {
        this.sqliteVecStatus = status;
        this.sqliteVec = "sqlite-vec".equalsIgnoreCase(type == null ? "" : type.trim());
    }

    /** 벡터를 읽고 쓸 수 있는가 — 준비 상태 계산이 읽는다. */
    public boolean vectorsReady() {
        return !sqliteVec || sqliteVecStatus == null || sqliteVecStatus.ready();
    }

    /** sqlite-vec 를 쓸 수 없으면 그 사유. */
    public java.util.Optional<com.example.ragagent.exception.FeatureNotConfiguredException> notReady() {
        return vectorsReady() ? java.util.Optional.empty() : sqliteVecStatus.notReady();
    }

    private void requireReady() {
        java.util.Optional<com.example.ragagent.exception.FeatureNotConfiguredException> e = notReady();
        if (e.isPresent()) throw e.get();
    }

    public List<Document> search(String userId, String query, String version, int topK) {
        requireReady();
        return provider.search(userId, query, orLatest(version), topK);
    }

    public List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK) {
        requireReady();
        return provider.searchBatch(userId, queries, orLatest(version), topK);
    }

    public void add(String userId, String version, List<Document> docs) {
        requireReady();
        provider.add(userId, orLatest(version), docs);
    }

    public void add(String userId, String version, List<Document> docs,
                     BiConsumer<Integer, Integer> onProgress) {
        requireReady();
        provider.add(userId, orLatest(version), docs, onProgress);
    }

    public void deleteByDocIds(String userId, String version, List<String> springDocIds) {
        provider.deleteByDocIds(userId, orLatest(version), springDocIds);
    }

    /** 문서 편집 저장 — 임베딩과 쓰기를 나눈다({@link VectorStoreProvider#embed}). */
    public List<float[]> embed(List<Document> docs) {
        if (docs == null || docs.isEmpty()) return List.of();
        requireReady();
        return provider.embed(docs);
    }

    public List<float[]> embed(List<Document> docs, BiConsumer<Integer, Integer> onProgress) {
        if (docs == null || docs.isEmpty()) return List.of();
        requireReady();
        return provider.embed(docs, onProgress);
    }

    public void write(String version, List<Document> docs, List<float[]> embeddings) {
        if (docs == null || docs.isEmpty()) return;
        if (embeddings == null || embeddings.size() != docs.size()) throw new IllegalArgumentException("청크와 임베딩의 수가 다릅니다");
        provider.write(orLatest(version), docs, embeddings);
    }

    public void updateMetadata(String version, Map<String, Map<String, Object>> changes) {
        if (changes == null || changes.isEmpty()) return;
        provider.updateMetadata(orLatest(version), changes);
    }

    /** {@link VectorStoreProvider#moveVersion} */
    public void moveVersion(String to, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return;
        requireReady();
        provider.moveVersion(to, springDocIds);
    }

    /** {@link VectorStoreProvider#copyToVersion} */
    public int copyToVersion(String to, Map<String, String> chunkIds, Map<String, String> docIds) {
        if (chunkIds.isEmpty()) return 0;
        requireReady();
        return provider.copyToVersion(to, chunkIds, docIds);
    }

    /** {@link VectorStoreProvider#idsInVersion} */
    public List<String> idsInVersion(String version) {
        return provider.idsInVersion(version);
    }

    /** {@link VectorStoreProvider#vectors} */
    public Map<String, float[]> vectors(String version, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return Map.of();
        return provider.vectors(orLatest(version), springDocIds);
    }

    public boolean transactional() {
        return provider.transactional();
    }

    public void updateTags(String userId, String version, List<String> springDocIds, String tagsCsv) {
        provider.updateTags(userId, orLatest(version), springDocIds, tagsCsv);
    }

    public List<Document> findByIds(String userId, String version, List<String> springDocIds) {
        if (springDocIds == null || springDocIds.isEmpty()) return List.of();
        return provider.findByIds(userId, orLatest(version), springDocIds);
    }

    /** 비었을 때만 {@code latest}. 이름이 낯설다고 다른 이름으로 바꾸지 않는다 — 벡터만 다른 버전과 섞인다(검사는 {@link DocumentVersion}). */
    static String orLatest(String version) {
        return version == null || version.isBlank() ? DocumentVersion.LATEST : version;
    }
}
