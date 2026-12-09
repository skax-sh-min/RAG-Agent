package com.example.ragagent.controller;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.service.AppShutdown;
import com.example.ragagent.service.DatabaseBackupService;
import com.example.ragagent.service.EmbeddingRebuildService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.LauncherClient;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * app-launcher 가 이 앱에 보내는 요청 — app-launcher DESIGN §10.1.
 * <ul>
 *   <li>{@code POST /internal/update/prepare} — 업데이트 직전({@code hook.pre-update}): DB 백업을 뜨고 {@code dbBackup=<경로>} 를 돌려준다.
 *       런처는 롤백할 때 그 경로로 {@code builtin:restore-sqlite} 를 돌린다. 인덱싱·임베딩 재생성 중이거나 백업이 실패하면 2xx 가 아니라
 *       런처가 업데이트를 시작하지 않는다(아무것도 바뀌지 않는다).</li>
 *   <li>{@code POST /internal/shutdown} — 정상 종료({@code shutdown.url}).</li>
 * </ul>
 * <b>보호</b>: 앱 토큰이 있을 때만 열리고(없으면 404 — 런처로 실행되지 않은 앱), 요청이 <b>루프백에서 직접</b> 와야 하며(프록시를 거친
 * 요청 — {@code X-Forwarded-For} 가 있으면 거절), {@code X-Launcher-Token} 이 앱 토큰과 같아야 한다. 경로는 전용 보안 체인
 * ({@code LauncherSecurityConfig})이 세 인증 모드와 상관없이 CSRF·세션 없이 통과시키고 확인은 여기서 한다.
 */
@RestController
public class LauncherEndpointController {

    private static final Logger log = LoggerFactory.getLogger(LauncherEndpointController.class);
    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+-]{1,64}");
    private static final MediaType TEXT = new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8);

    private final LauncherClient launcher;
    private final DatabaseBackupService backups;
    private final IndexingProgressService indexing;
    private final ObjectProvider<EmbeddingRebuildService> rebuild;
    private final AppShutdown shutdown;
    private final AuditLogger audit;

    public LauncherEndpointController(LauncherClient launcher, DatabaseBackupService backups, IndexingProgressService indexing,
                                      ObjectProvider<EmbeddingRebuildService> rebuild, AppShutdown shutdown, AuditLogger audit) {
        this.launcher = launcher;
        this.backups = backups;
        this.indexing = indexing;
        this.rebuild = rebuild;
        this.shutdown = shutdown;
        this.audit = audit;
    }

    @PostMapping("/internal/update/prepare")
    public ResponseEntity<String> prepare(HttpServletRequest req,
                                          @RequestHeader(value = "X-Launcher-Token", required = false) String token,
                                          @RequestParam(value = "to", required = false) String to) {
        ResponseEntity<String> denied = guard(req, token);
        if (denied != null) return denied;
        String target = to != null && VERSION.matcher(to).matches() ? to : null;
        if (indexing.activeWorkerCount() > 0) {
            return text(HttpStatus.CONFLICT, "문서 인덱싱이 진행 중입니다 — 끝난 뒤 다시 시도하세요.");
        }
        EmbeddingRebuildService r = rebuild.getIfAvailable();
        if (r != null && r.status().running()) {
            return text(HttpStatus.CONFLICT, "임베딩 재생성이 진행 중입니다 — 끝난 뒤 다시 시도하세요.");
        }
        DatabaseBackupService.RunResult backup = backups.run(target == null ? "pre-update" : "pre-update-" + target);
        if (!backup.ok()) {
            log.error("[LAUNCHER] 업데이트 전 DB 백업 실패 — 런처가 업데이트를 멈춘다: {}", backup.error());
            return text(HttpStatus.INTERNAL_SERVER_ERROR, "업데이트 전 DB 백업에 실패했습니다: " + backup.error());
        }
        String path = backups.backupFile(backup.file()).toString();
        audit.log("launcher.update.prepare", target == null ? "-" : target, Map.of("dbBackup", backup.file()));
        log.warn("[LAUNCHER] 업데이트 준비 완료 — 백업 {} (런처가 곧 이 앱을 멈추고 {} 를 띄운다)", backup.file(),
                target == null ? "새 버전" : target);
        return text(HttpStatus.OK, "dbBackup=" + path + "\n");
    }

    @PostMapping("/internal/shutdown")
    public ResponseEntity<String> shutdown(HttpServletRequest req,
                                           @RequestHeader(value = "X-Launcher-Token", required = false) String token) {
        ResponseEntity<String> denied = guard(req, token);
        if (denied != null) return denied;
        audit.log("launcher.shutdown", "-", Map.of());
        shutdown.exitLater("app-launcher 가 정상 종료를 요청했다");
        return text(HttpStatus.ACCEPTED, "bye\n");
    }

    /** 통과면 null. */
    private ResponseEntity<String> guard(HttpServletRequest req, String token) {
        if (!launcher.endpointsEnabled()) return text(HttpStatus.NOT_FOUND, "not found");
        if (!isLoopback(req.getRemoteAddr()) || req.getHeader("X-Forwarded-For") != null) {
            log.warn("[LAUNCHER] {} 를 루프백이 아닌 곳({})에서 불렀다 — 거절", req.getRequestURI(), req.getRemoteAddr());
            return text(HttpStatus.FORBIDDEN, "loopback only");
        }
        if (!launcher.acceptsLauncherToken(token)) {
            log.warn("[LAUNCHER] {} 의 X-Launcher-Token 이 맞지 않는다 — 거절", req.getRequestURI());
            return text(HttpStatus.FORBIDDEN, "bad launcher token");
        }
        return null;
    }

    static boolean isLoopback(String addr) {
        if (addr == null || !addr.matches("[0-9a-fA-F.:\\[\\]]+")) return false;
        try {
            return InetAddress.getByName(addr.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static ResponseEntity<String> text(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(TEXT).body(body);
    }
}
