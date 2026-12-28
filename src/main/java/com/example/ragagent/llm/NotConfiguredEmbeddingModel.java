package com.example.ragagent.llm;

import com.example.ragagent.exception.FeatureNotConfiguredException;
import com.example.ragagent.readiness.Requirement;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * 임베딩 주소({@code EMBED_BASE_URLS})가 없을 때의 임베딩 모델 — 기동은 막지 않고, 부르면 {@code RAG-CFG-001}
 * (FIRST_RUN_SETUP_DESIGN §5.1 · D6). 예전에는 마지막 대체값 {@code http://localhost:1234/v1} 로 떨어져 "설정 안 함"과
 * "그 주소로 설정함"을 가를 수 없었다.
 */
public final class NotConfiguredEmbeddingModel implements EmbeddingModel {

    private static FeatureNotConfiguredException notConfigured() {
        return new FeatureNotConfiguredException(Requirement.EMBEDDING,
                "임베딩 서버가 설정되지 않았습니다 — EMBED_BASE_URLS 를 정하거나 /settings 에서 연결하세요");
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        throw notConfigured();
    }

    @Override
    public float[] embed(Document document) {
        throw notConfigured();
    }

    @Override
    public int dimensions() {
        throw notConfigured();
    }
}
