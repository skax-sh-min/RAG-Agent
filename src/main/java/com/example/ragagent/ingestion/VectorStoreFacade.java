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

    public VectorStoreFacade(VectorStoreProvider provider) {
        this.provider = provider;
    }

    public List<Document> search(String userId, String query, String version, int topK) {
        return provider.search(userId, query, orLatest(version), topK);
    }

    public List<List<Document>> searchBatch(String userId, List<String> queries, String version, int topK) {
        return provider.searchBatch(userId, queries, orLatest(version), topK);
    }

    public void add(String userId, String version, List<Document> docs) {
        provider.add(userId, orLatest(version), docs);
    }

    public void add(String userId, String version, List<Document> docs,
                     BiConsumer<Integer, Integer> onProgress) {
        provider.add(userId, orLatest(version), docs, onProgress);
    }

    public void deleteByDocIds(String userId, String version, List<String> springDocIds) {
        provider.deleteByDocIds(userId, orLatest(version), springDocIds);
    }

    /** 문서 편집 저장 — 임베딩과 쓰기를 나눈다({@link VectorStoreProvider#embed}). */
    public List<float[]> embed(List<Document> docs) {
        return docs == null || docs.isEmpty() ? List.of() : provider.embed(docs);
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
