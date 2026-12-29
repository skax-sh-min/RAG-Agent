package com.example.ragagent.restart;

import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * 앱을 다시 시작한다 — FIRST_RUN_SETUP_DESIGN §5.4. 위에서부터 되는 것을 쓴다:
 * <ol>
 *   <li><b>런처</b>가 관리하는 앱({@link LauncherClient} 가 {@code OK}) — {@code LauncherClient.restart()}. 런처는 진행 중인
 *       작업(채팅 답변·인덱싱 등, {@code LauncherIntegration} 의 정지 확인)이 끝나기를 기다렸다가 다시 띄운다. 런처가 거절하면(재시작 미허용) 다음으로 — 단 이미 재시작·중지·업데이트를
 *       진행 중이라 거절한 것이면 거기서 멈춘다: 다음 방법(종료 코드 3)은 런처가 기다려 주던 작업을 끊는다</li>
 *   <li><b>감독 실행</b>({@code RAG_AGENT_SUPERVISED=1}) — 종료 코드 {@value #SUPERVISED_EXIT_CODE} 로 끝낸다. 실행 스크립트는 3 이면 다시 띄우고,
 *       Docker 는 {@code restart: unless-stopped} 가 다시 띄운다</li>
 *   <li>그 밖(IDE · 맨 {@code java -jar}) — 안내만(D3). 프로세스 안에서 컨텍스트를 다시 띄우지 않는다</li>
 * </ol>
 * 그때그때 실제 상태를 보고 고른다 — 자동 등록만 된 앱({@code UNMANAGED})은 런처 재시작을 쓸 수 없다(§5.9).
 */
@Component
public class AppRestarter {

    private static final Logger log = LoggerFactory.getLogger(AppRestarter.class);

    /** 감독 실행이 "다시 띄워라"로 읽는 종료 코드. */
    public static final int SUPERVISED_EXIT_CODE = 3;

    public enum Method { LAUNCHER, SUPERVISED, MANUAL }

    private final ObjectProvider<LauncherClient> launcher;
    private final ApplicationContext context;
    private final Supplier<String> supervisedFlag;

    @org.springframework.beans.factory.annotation.Autowired
    public AppRestarter(ObjectProvider<LauncherClient> launcher, ApplicationContext context) {
        this(launcher, context, () -> System.getenv("RAG_AGENT_SUPERVISED"));
    }

    AppRestarter(ObjectProvider<LauncherClient> launcher, ApplicationContext context, Supplier<String> supervisedFlag) {
        this.launcher = launcher;
        this.context = context;
        this.supervisedFlag = supervisedFlag;
    }

    /** 순수한 선택 규칙 — 테스트한다. */
    static Method choose(boolean launcherManaged, boolean supervised) {
        if (launcherManaged) return Method.LAUNCHER;
        if (supervised) return Method.SUPERVISED;
        return Method.MANUAL;
    }

    /** 지금 쓸 수 있는 방법 — 화면이 [다시 시작] 버튼과 안내 중 무엇을 그릴지 정한다. */
    public Method available() {
        return choose(launcherManaged(), supervised());
    }

    boolean supervised() {
        String v = supervisedFlag.get();
        return v != null && (v.trim().equals("1") || v.trim().equalsIgnoreCase("true"));
    }

    private boolean launcherManaged() {
        LauncherClient c = launcher.getIfAvailable();
        if (c == null || !c.managed()) return false;
        try {
            return c.status().mode() == LauncherClient.Mode.OK;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 다시 시작을 요청한다. 실제로 쓴 방법을 돌려준다 — {@code MANUAL} 이면 아무것도 하지 않았다(화면이 방법을 안내한다).
     * 감독 실행의 종료는 응답이 나간 뒤에 일어나도록 잠깐 미룬다.
     */
    public Method restart() {
        Method m = available();
        if (m == Method.LAUNCHER) {
            try {
                launcher.getObject().restart();
                log.info("[RESTART] 런처에 재시작을 요청했다");
                return Method.LAUNCHER;
            } catch (RuntimeException e) {
                if (launcherAlreadyOnIt(e)) {
                    log.info("[RESTART] 런처가 이미 이 앱의 요청을 처리하고 있다({}) — 그대로 맡긴다", e.getMessage());
                    return Method.LAUNCHER;
                }
                log.warn("[RESTART] 런처가 재시작을 받지 않았다({}) — 다른 방법을 본다", e.getMessage());
                m = supervised() ? Method.SUPERVISED : Method.MANUAL;
            }
        }
        if (m == Method.SUPERVISED) {
            log.info("[RESTART] 감독 실행 — 종료 코드 {} 로 끝내고 실행 스크립트가 다시 띄운다", SUPERVISED_EXIT_CODE);
            // 플랫폼 스레드 — 컨텍스트를 닫는 동안 가상 스레드 실행기가 먼저 멈출 수 있다.
            Thread.ofPlatform().name("app-restart").daemon(false).start(() -> {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exit();
            });
        }
        return m;
    }

    /**
     * 런처의 거절이 "이미 하고 있다"인가 — 429 는 30초 안에 받은 재시작 요청이 있다는 뜻이고, 409 는 여러 사유가 같은 코드를 쓰므로
     * (승인 전 · 다른 런처가 관리 등) 진행 중인 작업이 실제로 보일 때만 그렇다고 본다.
     */
    private boolean launcherAlreadyOnIt(RuntimeException e) {
        if (!(e instanceof LauncherException le)) return false;
        if (le.status() == 429) return true;
        if (le.status() != 409) return false;
        LauncherClient.Update u = launcher.getObject().refresh().update();
        return u != null && (u.lifecycleOperation() != null || u.job() != null);
    }

    /**
     * 컨텍스트를 닫고 종료 코드 3 으로 끝낸다. 닫다가 무엇이 던지든 <b>반드시</b> 3 으로 끝낸다 — 예외로 {@code System.exit} 에 닿지
     * 못하면 컨텍스트만 닫힌 JVM 이 종료 코드 0 으로 끝나 실행 스크립트가 다시 띄우지 않는다(실측).
     */
    void exit() {
        try {
            SpringApplication.exit(context, () -> SUPERVISED_EXIT_CODE);
        } catch (Throwable t) {
            System.err.println("[RESTART] 컨텍스트를 닫다가 실패했다 — 그래도 종료 코드 3 으로 끝낸다: " + t);
        } finally {
            System.exit(SUPERVISED_EXIT_CODE);
        }
    }
}
