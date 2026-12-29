package com.example.ragagent.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 여러 글을 한꺼번에 처리하면 다른 벡터를 주는 임베딩 서버를 가려, 그런 서버에는 하나씩 보낸다(DOCUMENT_VERSION_DESIGN D6 · 부록 A.7).
 *
 * <p>llama.cpp 서버를 슬롯 여러 개로 띄우면 같은 글에도 홀로 보낼 때와 다른 벡터가 온다(유사도 평균 0.93, 최소 0.83). 오류가 아니라서 아무도 모르는 채 색인과
 * 검색이 함께 나빠진다. 그래서 묶음을 보내기 전에 같은 글을 묶어서, 그리고 하나씩 보내 견준다. 다르면 이 서버로 가는 요청을 한 번에 하나로 줄인다 — 걸리는 시간은
 * 같다. 서버가 다시 떴을 수 있어 가끔 다시 본다.
 *
 * <p>서버 주소마다 하나씩 감싼다. 설정이 다른 두 서버가 한쪽만 그럴 수 있다.
 */
public class SteadyEmbeddingModel implements EmbeddingModel {

    private static final Logger log = LoggerFactory.getLogger(SteadyEmbeddingModel.class);

    /** 이보다 작은 묶음으로는 견주지 않는다 — 여럿을 함께 처리하는 모습이 나오지 않을 수 있다. */
    private static final int LEAST = 4;
    private static final int MOST = 8;
    private static final int SAMPLE_CHARS = 400;
    /** 같은 글의 두 벡터가 이보다 덜 닮았으면 다른 것이다. */
    private static final double SAME = 0.99;
    private static final long RECHECK_NANOS = java.time.Duration.ofMinutes(10).toNanos();

    private final EmbeddingModel delegate;
    private final String address;
    private final LongSupplier clock;
    private final ReentrantLock oneAtATime = new ReentrantLock(true);
    private final ReentrantLock checking = new ReentrantLock();
    private volatile boolean unsteady;
    private volatile Long checkedAt;

    public SteadyEmbeddingModel(EmbeddingModel delegate, String address) {
        this(delegate, address, System::nanoTime);
    }

    SteadyEmbeddingModel(EmbeddingModel delegate, String address, LongSupplier clock) {
        this.delegate = delegate;
        this.address = address;
        this.clock = clock;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> texts = request.getInstructions();
        if (texts.size() >= LEAST) check(request);
        if (!unsteady) return delegate.call(request);
        List<Embedding> out = new ArrayList<>(texts.size());
        long tokens = 0;
        EmbeddingResponse one = null;
        for (String text : texts) {
            one = alone(text, request);
            out.add(new Embedding(one.getResults().getFirst().getOutput(), out.size()));
            var usage = one.getMetadata() == null ? null : one.getMetadata().getUsage();
            if (usage != null && usage.getPromptTokens() != null) tokens += usage.getPromptTokens();
        }
        String model = one == null || one.getMetadata() == null ? null : one.getMetadata().getModel();
        return new EmbeddingResponse(out, new EmbeddingResponseMetadata(model == null ? "" : model, new DefaultUsage((int) tokens, 0)));
    }

    private EmbeddingResponse alone(String text, EmbeddingRequest request) {
        oneAtATime.lock();
        try {
            return delegate.call(new EmbeddingRequest(List.of(text), request.getOptions()));
        } finally {
            oneAtATime.unlock();
        }
    }

    /** 확인하는 사이에 온 다른 묶음은 기다리지 않고 지금 아는 대로 간다. 확인이 실패하면(서버 장애 등) 다음 묶음이 다시 한다. */
    private void check(EmbeddingRequest request) {
        Long last = checkedAt;
        if (last != null && clock.getAsLong() - last < RECHECK_NANOS || !checking.tryLock()) return;
        try {
            List<String> sample = request.getInstructions().stream().filter(t -> t != null && !t.isBlank())
                    .map(t -> t.length() > SAMPLE_CHARS ? t.substring(0, SAMPLE_CHARS) : t).distinct().limit(MOST).toList();
            if (sample.size() < LEAST) return;
            List<Embedding> together = delegate.call(new EmbeddingRequest(sample, request.getOptions())).getResults();
            double worst = 1;
            for (int i = 0; i < sample.size(); i++) worst = Math.min(worst, cosine(together.get(i).getOutput(), alone(sample.get(i), request).getResults().getFirst().getOutput()));
            boolean was = unsteady;
            unsteady = worst < SAME;
            checkedAt = clock.getAsLong();
            if (unsteady && !was) {
                log.warn("[EMBED] {} 는 여러 글을 함께 처리하면 다른 벡터를 줍니다(가장 낮은 유사도 {}). 이 서버에는 하나씩 보냅니다. llama.cpp 라면 --parallel 1 로 띄우세요. "
                        + "이미 색인한 문서의 벡터도 그렇게 만들어졌을 수 있습니다(관리 화면의 임베딩 재생성으로 다시 만들 수 있습니다).", address, String.format("%.3f", worst));
            } else if (was && !unsteady) {
                log.info("[EMBED] {} 가 이제 묶음에도 같은 벡터를 줍니다 — 다시 묶어서 보냅니다.", address);
            }
        } catch (RuntimeException e) {
            log.debug("[EMBED] {} 를 확인하지 못했다: {}", address, e.toString());
        } finally {
            checking.unlock();
        }
    }

    private static double cosine(float[] a, float[] b) {
        double ab = 0, aa = 0, bb = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            ab += a[i] * b[i];
            aa += a[i] * a[i];
            bb += b[i] * b[i];
        }
        return aa == 0 || bb == 0 ? 1 : ab / Math.sqrt(aa * bb);
    }

    @Override
    public float[] embed(Document document) {
        return this.embed(getEmbeddingContent(document));
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }
}
