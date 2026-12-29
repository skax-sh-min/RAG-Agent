package com.example.ragagent.editor;

import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import org.springframework.ai.document.Document;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/** 내용이 바뀐 청크의 맥락 · 키워드를 LLM 으로 다시 만든다 — 문서 편집의 저장과 새 판 이어받기가 함께 쓴다. */
final class ChunkNotes {

    private ChunkNotes() {}

    /**
     * {@code docs} 의 {@code at} 번째들을 새 맥락 · 키워드로 바꿔 놓는다. 모델이 답하지 않으면 원래 있던 청크는 옛 값을 두고, 새 청크는 추출기가 물러난 값
     * (위치만 있는 맥락 · 단어 빈도 키워드)을 쓴다.
     *
     * @param added 옛 값이 없는 새 청크인가
     * @return 모델이 답하지 않은 청크 수
     */
    static int make(KeywordExtractor extractor, List<Document> docs, List<Integer> at, IntPredicate added, Semaphore gate, String filename,
                    Consumer<IndexingProgressEvent> progress) {
        if (at.isEmpty()) return 0;
        List<Document> made = extractor.enrichParallel(at.stream().map(docs::get).toList(), gate, filename, progress);
        int failed = 0;
        for (int i = 0; i < at.size(); i++) {
            Document doc = docs.get(at.get(i));
            Map<String, Object> m = new HashMap<>(doc.getMetadata());
            String context = Objects.toString(made.get(i).getMetadata().get(MetaKey.CHUNK_CONTEXT), "");
            boolean answered = !context.isBlank() && !context.equals(KeywordExtractor.buildStructuralContext(doc));
            if (!answered) failed++;
            if (answered || added.test(at.get(i))) {
                m.put(MetaKey.CHUNK_CONTEXT, context);
                m.put(MetaKey.EXCERPT_KEYWORDS, Objects.toString(made.get(i).getMetadata().get(MetaKey.EXCERPT_KEYWORDS), ""));
            }
            docs.set(at.get(i), new Document(doc.getId(), doc.getText(), m));
        }
        return failed;
    }
}
