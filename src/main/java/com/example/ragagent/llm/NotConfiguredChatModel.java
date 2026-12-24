package com.example.ragagent.llm;

import com.example.ragagent.exception.LlmNotConfiguredException;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * 등록된 LLM 프로바이더가 하나도 없을 때의 기본 {@code ChatModel} — 기동을 멈추지 않고, 부르는 순간
 * {@link LlmNotConfiguredException} 을 던진다(FIRST_RUN_SETUP_DESIGN §5.1). 앱의 호출부는 라우터를 지나므로 이 빈을
 * 부르는 것은 라우터 밖의 프레임워크 경로뿐이다.
 */
public final class NotConfiguredChatModel implements ChatModel {

    @Override
    public ChatResponse call(Prompt prompt) {
        throw new LlmNotConfiguredException("LLM 프로바이더가 설정되지 않았습니다 — /settings 에서 답변 LLM 을 연결하세요");
    }
}
