package com.example.ragagent.service;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 지금 앱이 멈추면 끊기는 작업의 장부 — app-launcher 의 정지 확인({@code LauncherIntegration})이 읽는다.
 *
 * <p>적는 단위는 LLM·임베딩 <b>호출</b>이 아니라 <b>작업</b>이다. 영향도 분석처럼 호출을 여러 번 하는 작업은 호출과 호출 사이에도 끝난 것이 아니라서,
 * 호출만 세면 그 틈에 "멈춰도 된다"고 답한다. 진행 화면이 있는 작업(↺ 재인덱싱·편집 저장·임베딩 재생성)은 {@link IndexingProgressService} 와
 * {@link EmbeddingRebuildService} 가 이미 알려 주므로 여기 적지 않는다(화면 업로드만 REST 업로드와 같은 메서드를 지나 양쪽에 적힌다).
 *
 * <p>막지는 않는다 — 세기만 한다. 쓰는 쪽은 세터로 받고, 받지 못하면(단위 테스트) 자기만의 빈 장부에 적는다.
 */
@Component
public class RunningWork {

    /** 작업의 종류 — 이름은 런처 화면과 「앱 관리」 카드에 사유로 그대로 보인다. */
    public enum Kind {
        CHAT("채팅 답변 생성 중"),
        AFTER_ANSWER("답변 뒤 정리 중"),
        DOCUMENT_INDEX("문서 인덱싱 중"),
        DOCUMENT_SYNC("문서 폴더 동기화 중"),
        CHUNK_REINDEX("청크 재인덱싱 중"),
        IMAGE_MOVE("문서 그림 옮기는 중"),
        CURATED_INDEX("지식 항목 색인 중"),
        CHANGE_APPLY("수정안 적용 중"),
        CHANGE_DRAFT("수정안 작성 중"),
        IMPACT_ANALYSIS("영향도 분석 중"),
        BENCHMARK("모델 성능 측정 중");

        private final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    private final Map<Kind, AtomicInteger> counts = new EnumMap<>(Kind.class);

    public RunningWork() {
        for (Kind k : Kind.values()) counts.put(k, new AtomicInteger());   // 뒤로는 맵을 바꾸지 않는다 — 여러 스레드가 읽는다
    }

    /** 작업을 시작한다 — 반환값을 try-with-resources 로 닫는다. */
    public Token begin(Kind kind) {
        AtomicInteger count = counts.get(kind);
        count.incrementAndGet();
        return new Token(count);
    }

    /** 지금 돌고 있는 이 종류의 작업 수. */
    public int count(Kind kind) {
        return counts.get(kind).get();
    }

    /** 다른 스레드에서 돌 작업 — <b>지금</b> 적고, 그 작업이 끝날 때(예외 포함) 지운다. 스레드가 뜨기 전의 틈도 "도는 중"이다. */
    public Runnable tracked(Kind kind, Runnable work) {
        Token token = begin(kind);
        return () -> {
            try (token) {
                work.run();
            }
        };
    }

    /** 도는 작업들을 한 줄로 — {@code "채팅 답변 생성 중 (2개), 영향도 분석 중 (1개)"}. 없으면 비어 있다. */
    public Optional<String> describe() {
        StringJoiner out = new StringJoiner(", ");
        counts.forEach((kind, count) -> {
            int n = count.get();
            if (n > 0) out.add(kind.label + " (" + n + "개)");
        });
        return out.length() == 0 ? Optional.empty() : Optional.of(out.toString());
    }

    /** 두 번 닫아도 한 번만 지운다. */
    public static final class Token implements AutoCloseable {
        private final AtomicInteger count;
        private final AtomicBoolean open = new AtomicBoolean(true);

        private Token(AtomicInteger count) {
            this.count = count;
        }

        @Override
        public void close() {
            if (open.compareAndSet(true, false)) count.decrementAndGet();
        }
    }
}
