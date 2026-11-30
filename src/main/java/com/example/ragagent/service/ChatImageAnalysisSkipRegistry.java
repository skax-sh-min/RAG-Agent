package com.example.ragagent.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-turn "skip image analysis" signal for the chat SSE path.
 *
 * <p>Deliberately not the same mechanism as the SSE emitter's abort/timeout/error interrupt
 * ({@code ChatController.streamChat()}) — that tears down the whole turn. A user who clicks
 * "건너뛰기" while "이미지 분석 중 (2/5)" is showing wants the answer to proceed with whatever
 * descriptions are already done, not to abort the question entirely. {@code LazyVisionService}
 * polls {@link #isSkipRequested} instead of blocking on every in-flight Vision call; images still
 * in flight when skip fires keep running in the background so their result still lands in the
 * {@code image_descriptions} cache for the next turn that needs them — skip only stops *this*
 * turn's answer from waiting on them.
 *
 */
@Component
public class ChatImageAnalysisSkipRegistry {

    private record Turn(String owner, AtomicBoolean requested) {}

    private final Map<String, Turn> flags = new ConcurrentHashMap<>();

    public void begin(String userId, String token) {
        flags.put(token, new Turn(userId, new AtomicBoolean()));
    }

    /** Called from the turn's {@code finally} block so a flag never outlives its turn. */
    public void end(String token) {
        flags.remove(token);
    }

    /**
     * User-initiated: stop waiting on remaining Lazy Vision calls for the turn currently streaming
     * on this thread. A no-op (not an error) if no turn is currently in the image-analysis phase —
     * the click race (button clicked just as analysis finishes) is harmless either way.
     */
    public void requestSkip(String userId, String token) {
        Turn turn = flags.get(token);
        if (turn != null && turn.owner().equals(userId)) turn.requested().set(true);
    }

    /** Polled by {@code LazyVisionService} between/at each completed image. */
    public boolean isSkipRequested(String token) {
        Turn turn = token == null ? null : flags.get(token);
        return turn != null && turn.requested().get();
    }
}
