package com.example.ragagent.service;

import com.example.ragagent.llm.ThinkingObservations;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.function.Function;

/**
 * LLM 이 <b>다시 쓴 본문</b>을 원문 대신 써도 되는가 — 인덱싱의 두 재작성(MD 교정·TXT 구조화)이 함께 쓴다.
 *
 * <p>두 호출 모두 "내용은 바꾸지 말라"는 지시로 원문을 통째로 다시 받아 오므로, 답이 비었거나(모델이 생각만 하다 끝남) 출력 상한에서
 * 잘렸거나 내용이 뭉텅이로 빠졌으면 그대로 믿는 순간 그 부분이 문서에서 사라진다. 오류도 나지 않는다. 그럴 때는 형식 교정을 포기하고
 * 원문을 남긴다 — 표 자리표시자·경계 마커·펜스 개수 검사와 같은 "추측하지 않는다"의 하나다.
 */
final class RewriteGuard {

    /** 원문의 글자·숫자 가운데 이만큼은 남아야 한다(%). 오타를 고치고 끊긴 문장을 잇는 정도로는 이 아래로 내려가지 않는다. */
    static final int MIN_KEPT_PERCENT = 80;
    /** 짧은 조각은 몇 글자만 달라도 비율이 크게 흔들린다 — 이만큼까지는 빠져도 위 비율을 보지 않는다. */
    static final int SLACK_CHARS = 40;
    /** 그래도 절반 넘게 사라졌으면 교정이 아니다 — 위의 여유만 두면 한두 문장짜리 문서는 무엇으로든 바뀔 수 있다. 이보다 짧은 조각은 보지 않는다. */
    static final int MIN_JUDGED_CHARS = 10;

    private boolean truncated;

    /** 호출을 감싸 답이 출력 상한에서 잘렸는지 본다. 다른 프로바이더로 넘어가 다시 부르면 마지막 답의 것이 남는다. */
    Function<ChatModel, ChatResponse> watching(Function<ChatModel, ChatResponse> call) {
        return model -> {
            ChatResponse response = call.apply(model);
            truncated = response != null && response.getResult() != null
                    && ThinkingObservations.isTruncation(ThinkingObservations.finishReasonOf(response.getResult()));
            return response;
        };
    }

    /** @return 쓰면 안 되는 까닭(로그용). 써도 되면 {@code null} */
    String reject(String original, String rewritten) {
        int before = letters(original);
        if (before > 0 && (rewritten == null || rewritten.isBlank())) return "빈 답";
        if (truncated) return "출력 상한에서 잘린 답";
        int after = letters(rewritten);
        boolean shrunk = before - after > SLACK_CHARS && after * 100L < before * (long) MIN_KEPT_PERCENT;
        boolean halved = before >= MIN_JUDGED_CHARS && after * 2L < before;
        return shrunk || halved
                ? "글자가 " + before + "자에서 " + after + "자로 줄어든 답" : null;
    }

    /** 공백·문장부호·마크다운 기호를 뺀 글자 수 — 형식만 바뀐 것은 세지 않는다. */
    private static int letters(String s) {
        return s == null ? 0 : (int) s.codePoints().filter(Character::isLetterOrDigit).count();
    }
}
