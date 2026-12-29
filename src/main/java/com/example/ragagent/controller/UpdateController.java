package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherConnection;
import com.applauncher.client.LauncherException;
import com.applauncher.client.LauncherSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.ProblemDetail;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * {@code /admin} 의 「새 버전」 카드와 관리 메뉴의 배지 — 데이터는 전부 app-launcher 의 앱용 API 에서 온다({@link LauncherClient} —
 * app-launcher 연동 라이브러리가 주는 빈, 30초 캐시·루프백 확인·짧은 타임아웃은 그쪽이 지킨다).
 * 경로가 {@code /admin/**} 아래라 모든 인증 모드에서 관리자 전용이고 POST 는 CSRF 토큰이 필요하다. 런처 토큰은 브라우저로 나가지 않는다 —
 * 화면은 이 컨트롤러만 부르고 런처는 앱 서버가 부른다.
 *
 * <p>런처 밖에서 뜬 앱은 라이브러리가 스스로 런처에 등록한다({@link LauncherConnection} — 1·2·4·8분 간격 5회). 그보다 늦게 뜬 런처나
 * 거절의 원인을 고친 뒤에는 {@code /settings} 「앱 관리」 카드의 [런처 접속]이 {@link #connect()} 로 지금 한 번 더 묻는다.
 */
@RestController
public class UpdateController {

    /** [런처 접속]이 런처의 답을 기다리는 시간 — 연결 실패는 3초 안에 끝난다. 넘으면 {@code CONNECTING} 이고 화면이 상태를 다시 읽는다. */
    static final Duration CONNECT_WAIT = Duration.ofSeconds(10);

    private final LauncherClient launcher;
    private final LauncherConnection connection;
    private final AuditLogger auditLogger;

    /** 연동이 꺼져 있으면({@code app-launcher.enabled=false}) 라이브러리가 빈을 만들지 않는다 — 그때는 "꺼짐" 을 답하는 클라이언트. */
    public UpdateController(ObjectProvider<LauncherClient> launcher, ObjectProvider<LauncherConnection> connection,
                            AuditLogger auditLogger) {
        this.launcher = launcher.getIfAvailable(() -> new LauncherClient(new LauncherSettings(false, "", "", "rag-agent", null)));
        this.connection = connection.getIfAvailable(UpdateController::turnedOff);
        this.auditLogger = auditLogger;
    }

    private static LauncherConnection turnedOff() {
        LauncherConnection off = new LauncherConnection();
        off.markOff("turned off (app-launcher.enabled=false)");
        return off;
    }

    /**
     * 런처가 준 상태 그대로 — 재시작·중지의 정지 확인 대기({@code update.lifecycleOperation})와 그 결과({@code lastLifecycleResult})도 여기
     * 실린다. {@code fresh=true} 는 30초 캐시를 건너뛴다: 재시작을 따라가는 화면이 쓴다(대기는 요청 5초 뒤에 시작하므로 캐시를 읽으면
     * 대기 사유와 취소 버튼이 30초 늦게 보인다).
     */
    @GetMapping("/admin/update")
    public LauncherClient.Status status(@RequestParam(value = "fresh", defaultValue = "false") boolean fresh) {
        return fresh ? launcher.refresh() : launcher.status();
    }

    /** 지금 확인 — 런처가 결과를 저장할 때까지 기다린다. 런처 아래가 아니면 409, 런처가 거절하면 그 사유(간격 제한 429 등). */
    @PostMapping("/admin/update/check")
    public LauncherClient.Status check() {
        LauncherClient.Status status;
        try {
            status = launcher.check();
        } catch (LauncherException e) {
            throw rejected(e);
        }
        Map<String, Object> details = new HashMap<>();
        details.put("available", status.updateAvailable());
        if (status.update() != null && status.update().latest() != null) details.put("latest", status.update().latest());
        if (status.update() != null && status.update().checkError() != null) details.put("error", status.update().checkError());
        auditLogger.log("admin.update.check", launcher.appId(), details);
        return status;
    }

    /**
     * 적용 — {@code version} 은 관리자가 화면에서 본 최신 버전이다(런처가 최신과 다르면 거절). 런처가 받아들이면 곧 이 앱이 멈췄다가 새
     * 버전으로 뜨고, 새 버전이 정상 기동하지 못하면 런처가 이전 버전과 DB 백업으로 되돌린다.
     */
    @PostMapping("/admin/update/apply")
    public LauncherClient.Status apply(@RequestParam(value = "version", required = false) String version) {
        // required=false + 직접 400: 빠진 파라미터의 기본 예외는 이 앱의 공통 처리기에서 500 이 된다
        if (version == null || version.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "version 이 필요합니다 — 화면에서 확인한 최신 버전을 보내세요.");
        }
        LauncherClient.Status before = launcher.status();
        try {
            launcher.apply(version);
        } catch (LauncherException e) {
            throw rejected(e);
        }
        Map<String, Object> details = new HashMap<>();
        details.put("to", version);
        if (before.update() != null && before.update().current() != null) details.put("from", before.update().current());
        auditLogger.log("admin.update.apply", version, details);
        return launcher.refresh();
    }

    /** 정지 확인을 기다리는 업데이트 취소 — 런처가 앱이 바쁜 동안(인덱싱 등) 기다리는 단계에서만. 그 밖이면 런처가 409. */
    @PostMapping("/admin/update/cancel")
    public LauncherClient.Status cancel() {
        try {
            launcher.cancel();
        } catch (LauncherException e) {
            throw rejected(e);
        }
        auditLogger.log("admin.update.cancel", launcher.appId(), Map.of());
        return launcher.refresh();
    }

    /**
     * 이 앱의 재시작 요청 — {@code /settings} 「앱 관리」 카드의 [재시작]. 프로바이더 편집처럼 기동 때만 읽는 설정을 반영할 때 쓴다.
     * 런처가 202 를 돌려준 뒤 <b>약 5초 뒤</b> 정지 확인({@code StopGuard})을 묻고, 괜찮으면 이 앱만 정상 종료({@code shutdown.url})하고
     * 다시 띄운다 — 그래서 이 응답은 곧바로 나간다. 인덱싱 등으로 바쁘면 끝날 때까지 기다리고(기본 최대 30분, 사유는
     * {@code update.lifecycleOperation}) 시간을 넘기거나 {@link #cancelRestart() 취소}하면 앱은 그대로 돈다. 0.3.0 전의 런처는 묻지 않고
     * 끊는다. 런처 설정 {@code app-api.allow-restart=false} 면 런처가 403(→ 409 + 사유), 30초 안에 다시 누르면 429.
     */
    @PostMapping("/admin/update/restart")
    public Map<String, Object> restart() {
        try {
            launcher.restart();
        } catch (LauncherException e) {
            throw rejected(e);
        }
        auditLogger.log("admin.app.restart", launcher.appId(), Map.of());
        return Map.of("restarting", true, "delaySeconds", 5);
    }

    /**
     * 정지 확인을 기다리는 재시작 취소 — 앱은 그대로 돈다. 런처는 <b>이 앱이 요청한 재시작만</b> 앱 토큰으로 취소하게 한다: 런처 관리자가
     * 요청한 재시작·중지면 403(→ 409), 기다리는 요청이 없으면 409. 누가 요청했는지는 라이브러리의 대기 상태에 없어 런처의 판정에 맡긴다.
     */
    @PostMapping("/admin/update/restart/cancel")
    public LauncherClient.Status cancelRestart() {
        try {
            launcher.cancelLifecycle();
        } catch (LauncherException e) {
            if (e.status() == 403) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "이 앱이 요청한 재시작만 여기서 취소할 수 있습니다 — "
                        + "런처 관리자가 요청한 것은 런처에서 취소하세요 (" + e.getMessage() + ")");
            }
            throw rejected(e);
        }
        auditLogger.log("admin.app.restart.cancel", launcher.appId(), Map.of());
        return launcher.refresh();
    }

    /** 런처 접속 상태 — 런처를 부르지 않고 라이브러리가 들고 있는 자동 등록의 진행·결과만 읽는다. */
    @GetMapping("/admin/update/connection")
    public ConnectionView connection() {
        return ConnectionView.of(connection.status());
    }

    /**
     * [런처 접속] — 자동 등록과 같은 요청을 지금 한 번 보낸다. 이미 연결됐거나 런처가 띄운 앱이거나 자동 등록을 하지 않는 앱이면
     * 라이브러리가 아무것도 하지 않고 지금 상태를 돌려준다(그때는 감사 기록도 남기지 않는다). 런처의 거절은 오류가 아니라
     * {@code REFUSED} 상태 + 사유다 — 화면이 그대로 보인다.
     */
    @PostMapping("/admin/update/connect")
    public ConnectionView connect() {
        boolean asks = connection.status().canConnect();
        LauncherConnection.Status after = connection.connect(CONNECT_WAIT);
        if (asks) {
            Map<String, Object> details = new HashMap<>();
            details.put("state", after.state().name());
            if (after.launcherUrl() != null) details.put("launcher", after.launcherUrl());
            if (after.code() != null) details.put("code", after.code());
            auditLogger.log("admin.launcher.connect", launcher.appId(), details);
        }
        return ConnectionView.of(after);
    }

    /** 화면이 그리는 접속 상태. {@code message} 는 라이브러리·런처가 쓴 영문 사유이고, 받은 앱 토큰은 여기에 없다. */
    public record ConnectionView(LauncherConnection.State state, boolean canConnect, String message, String code,
                                 String launcherUrl, Instant nextAttemptAt) {
        static ConnectionView of(LauncherConnection.Status s) {
            return new ConnectionView(s.state(), s.canConnect(), s.message(), s.code(), s.launcherUrl(), s.nextAttemptAt());
        }
    }

    /** 헤더 배지가 60초마다 묻는 값 — 런처 조회는 {@link LauncherClient} 가 30초 캐시하므로 폴링이 런처로 그대로 가지 않는다. */
    @GetMapping("/admin/update/available")
    public Map<String, Object> available() {
        LauncherClient.Status status = launcher.status();
        Map<String, Object> body = new HashMap<>();
        body.put("available", status.updateAvailable());
        body.put("version", status.updateAvailable() ? status.update().latest() : null);
        return body;
    }

    /**
     * 이 컨트롤러가 던진 거절은 사유를 {@code detail} 에 담아 돌려준다 — 공통 처리기({@code GlobalExceptionHandler})는 사유를 버려
     * 카드가 "요청 실패"밖에 말하지 못한다. 사유는 런처(루프백)나 이 컨트롤러가 만든 문장이고 받는 사람은 관리자뿐이다.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail rejection(ResponseStatusException e) {
        ProblemDetail pd = ProblemDetail.forStatus(e.getStatusCode());
        pd.setTitle(HttpStatus.valueOf(e.getStatusCode().value()).getReasonPhrase());
        pd.setDetail(e.getReason());
        return pd;
    }

    /** 런처의 4xx 는 그대로(400·409·429), 연결 실패·5xx 는 503. */
    private static ResponseStatusException rejected(LauncherException e) {
        int s = e.status();
        HttpStatus status = s == 400 || s == 409 || s == 429 ? HttpStatus.valueOf(s)
                : s == 404 || s == 401 || s == 403 ? HttpStatus.CONFLICT : HttpStatus.SERVICE_UNAVAILABLE;
        return new ResponseStatusException(status, e.getMessage());
    }
}
