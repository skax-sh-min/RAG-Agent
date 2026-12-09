package com.example.ragagent.service;

import com.example.ragagent.web.MdcPropagation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * 앱을 정상 종료한다 — {@link SpringApplication#exit} 로 컨텍스트를 닫고(진행 중 요청 마무리·풀 닫기·SQLite 정리) 종료 코드 0 으로
 * {@code System.exit}. app-launcher 가 {@code POST /internal/shutdown} 으로 부른다(Windows 에서는 프로세스 종료가 곧 강제 종료라
 * 이것이 정상 종료의 유일한 길이다). 다시 띄우는 것은 런처의 몫이다.
 */
@Component
public class AppShutdown {

    private static final Logger log = LoggerFactory.getLogger(AppShutdown.class);
    /** 호출한 요청의 응답이 클라이언트에 닿을 시간. */
    static final long GRACE_MILLIS = 300;

    private final ApplicationContext context;

    public AppShutdown(ApplicationContext context) {
        this.context = context;
    }

    /** 응답을 보낼 시간을 두고 다른 스레드에서 끝낸다. */
    public void exitLater(String reason) {
        Thread.ofVirtual().name("app-shutdown").start(MdcPropagation.wrap(() -> {
            try {
                Thread.sleep(GRACE_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.warn("[SHUTDOWN] {} — 앱을 정상 종료한다", reason);
            int code = SpringApplication.exit(context, () -> 0);
            System.exit(code);
        }));
    }
}
