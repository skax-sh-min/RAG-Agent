package com.example.ragagent.exception;

import com.example.ragagent.readiness.Requirement;

/**
 * 이 작업을 받을 LLM 프로바이더가 <b>처음부터 하나도 없다</b> — 모두 차단·실패한 소진과 다르다(FIRST_RUN_SETUP_DESIGN §5.1).
 *
 * <p>소진의 하위 타입인 이유는 {@link LlmContextOverflowException} 과 같다: 소진을 잡아 물러나던 자리(인덱싱의 빈도 키워드,
 * 그림 설명 건너뛰기, 백그라운드 요약 …)가 설정 없는 배포에서도 그대로 물러나야 한다. 채팅 화면만 문장을 바꾼다
 * ({@code LlmOutageMessages}).
 */
public final class LlmNotConfiguredException extends LlmProviderExhaustedException implements FeatureNotConfigured {

    public LlmNotConfiguredException(String message) {
        super(ERROR_CODE, message, null);
    }

    @Override public Requirement requirement() { return Requirement.LLM; }
}
