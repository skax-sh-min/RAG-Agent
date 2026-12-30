package com.example.ragagent.config;

import ch.qos.logback.core.rolling.RollingFileAppender;

/**
 * 앱 로그 파일({@code logs/rag-agent.log}) — {@code logback-spring.xml} 이 쓴다. 끄면({@code app.log-file.enabled=false}) 파일을 만들지도 않는다.
 * logback 의 {@code <if>} 는 따로 라이브러리가 있어야 해서 이 스위치 하나만 직접 둔다.
 */
public class SwitchableFileAppender<E> extends RollingFileAppender<E> {

    private boolean enabled = true;

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    public void start() {
        if (enabled) super.start();
    }

    @Override
    public void doAppend(E event) {
        if (enabled) super.doAppend(event);
    }
}
