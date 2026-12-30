package com.example.ragagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 런처의 정지 확인이 읽는 "도는 작업" 장부. 지워지지 않은 표시 하나가 재시작·업데이트를 대기 한도까지 붙잡는다. */
class RunningWorkTest {

    private final RunningWork work = new RunningWork();

    @Test
    @DisplayName("도는 것이 없으면 비어 있고, 있으면 종류별 개수를 한 줄로 말한다")
    void describesWhatIsRunning() {
        assertThat(work.describe()).isEmpty();
        try (RunningWork.Token a = work.begin(RunningWork.Kind.IMPACT_ANALYSIS);
             RunningWork.Token b = work.begin(RunningWork.Kind.CHAT);
             RunningWork.Token c = work.begin(RunningWork.Kind.CHAT)) {
            assertThat(work.describe()).contains("채팅 답변 생성 중 (2개), 영향도 분석 중 (1개)");
        }
        assertThat(work.describe()).isEmpty();
    }

    @Test
    @DisplayName("두 번 닫아도 남의 몫을 지우지 않는다")
    void closingTwiceReleasesOnce() {
        RunningWork.Token a = work.begin(RunningWork.Kind.CHAT);
        RunningWork.Token b = work.begin(RunningWork.Kind.CHAT);
        a.close();
        a.close();
        assertThat(work.describe()).contains("채팅 답변 생성 중 (1개)");
        b.close();
        assertThat(work.describe()).isEmpty();
    }

    @Test
    @DisplayName("배경 작업은 스레드가 뜨기 전부터 도는 중이고, 예외로 끝나도 지워진다")
    void trackedWorkIsMarkedBeforeItStartsAndReleasedOnFailure() {
        Runnable job = work.tracked(RunningWork.Kind.CHANGE_APPLY, () -> {
            throw new IllegalStateException("boom");
        });
        assertThat(work.describe()).contains("수정안 적용 중 (1개)");
        assertThatThrownBy(job::run).isInstanceOf(IllegalStateException.class);
        assertThat(work.describe()).isEmpty();
    }

    /**
     * 스레드를 띄우지만 장부에 적지 않는 파일과 그 횟수. 새로 여기 넣으려면 "앱이 멈춰도 잃는 것이 없다" 또는 "다른 곳이 이미 적는다"여야 한다.
     */
    private static final Map<String, Integer> NOT_TRACKED = Map.of(
            "ChatController.java", 2,               // 띄운 서비스(StreamingAgentService·ConversationSummarizerService)가 적는다
            "IndexingProgressService.java", 1,      // activeWorkerCount() 를 정지 확인이 따로 읽는다
            "EmbeddingRebuildService.java", 1,      // status() 를 정지 확인이 따로 읽는다
            "DocumentIndexer.java", 1,              // 동기화 안의 파일 풀 — RagService 가 동기화 전체를 적는다
            "ProbingContextWindowRefresher.java", 1,    // 아래 다섯은 상태 확인 · SSE 하트비트
            "ModelServersStartupCheck.java", 1,
            "ModelServerWatch.java", 1,
            "ServerModelResolver.java", 1,
            "FeatureReadinessService.java", 1,
            "SseHeartbeat.java", 1);

    @Test
    @DisplayName("배경 스레드를 띄우는 자리는 장부에 적는다 — 빠진 한 곳은 런처가 도는 중인 줄 모르고 앱을 멈춘다")
    void backgroundThreadsAreTracked() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(p);
                int untracked = 0;
                for (int at = src.indexOf("Thread.ofVirtual()"); at >= 0; at = src.indexOf("Thread.ofVirtual()", at + 1)) {
                    if (!src.substring(at, Math.min(src.length(), at + 200)).contains("runningWork.tracked(")) untracked++;
                }
                String name = p.getFileName().toString();
                if (untracked != NOT_TRACKED.getOrDefault(name, 0)) violations.add(name + ": " + untracked);
            }
        }
        assertThat(violations).as("runningWork.tracked(…) 로 감싸거나, 까닭과 함께 NOT_TRACKED 에 넣을 것").isEmpty();
    }
}
