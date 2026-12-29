package com.example.ragagent.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SteadyEmbeddingModelTest {

    /** {@code drifts} 면 둘 이상을 함께 받았을 때 다른 벡터를 준다. */
    private static final class Server implements EmbeddingModel {
        boolean drifts;
        boolean down;
        final List<Integer> sizes = new ArrayList<>();

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            if (down) throw new IllegalStateException("down");
            List<String> texts = request.getInstructions();
            sizes.add(texts.size());
            List<Embedding> out = new ArrayList<>();
            for (String t : texts) out.add(new Embedding(drifts && texts.size() > 1 ? new float[] {-1, t.length()} : new float[] {t.length(), 1}, out.size()));
            return new EmbeddingResponse(out);
        }

        @Override
        public float[] embed(Document document) {
            throw new UnsupportedOperationException();
        }
    }

    private static final List<String> TEXTS = List.of("하나", "둘둘둘", "셋셋셋셋", "넷넷넷넷넷", "다섯다섯다섯");

    private final Server server = new Server();
    private final AtomicLong now = new AtomicLong();
    private final SteadyEmbeddingModel model = new SteadyEmbeddingModel(server, "http://embed", now::get);

    @Test
    @DisplayName("묶음에도 같은 벡터를 주는 서버 — 한 번만 견주고 계속 묶어서 보낸다")
    void steadyServerGetsBatches() {
        model.embed(TEXTS);
        server.sizes.clear();

        model.embed(TEXTS);

        assertThat(server.sizes).containsExactly(5);
    }

    @Test
    @DisplayName("묶음에 다른 벡터를 주는 서버 — 하나씩 보내 홀로 보낸 것과 같은 벡터를 돌려준다")
    void driftingServerGetsOneAtATime() {
        server.drifts = true;

        List<float[]> out = model.embed(TEXTS);

        assertThat(out).hasSize(5);
        for (int i = 0; i < 5; i++) assertThat(out.get(i)).containsExactly(TEXTS.get(i).length(), 1);
        server.sizes.clear();
        assertThat(model.embed(List.of("가", "나나"))).hasSize(2);
        assertThat(server.sizes).containsExactly(1, 1);
    }

    @Test
    @DisplayName("서버를 고쳐 다시 띄웠으면 얼마 뒤 다시 묶어서 보낸다")
    void checksAgainLater() {
        server.drifts = true;
        model.embed(TEXTS);
        server.drifts = false;
        now.addAndGet(Duration.ofMinutes(11).toNanos());

        model.embed(TEXTS);
        server.sizes.clear();
        model.embed(TEXTS);

        assertThat(server.sizes).containsExactly(5);
    }

    @Test
    @DisplayName("작은 묶음으로는 견주지 않고, 확인하다 실패하면 원래 요청의 오류가 나간다")
    void smallBatchAndFailure() {
        model.embed(List.of("가", "나"));
        assertThat(server.sizes).containsExactly(2);

        server.down = true;
        assertThatThrownBy(() -> model.embed(TEXTS)).hasMessage("down");
        server.down = false;
        server.sizes.clear();
        model.embed(TEXTS);
        assertThat(server.sizes).as("다음 묶음이 다시 확인한다").hasSize(7);
    }
}
