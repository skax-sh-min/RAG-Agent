package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.security.AppUserDetails;
import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherClient.Mode;
import com.applauncher.client.LauncherConnection;
import com.applauncher.client.LauncherException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 「새 버전」 카드의 엔드포인트 — 관리자 전용 게이트, 런처의 거절을 상태 코드로, 감사 기록, 배지용 최소 응답, 토큰이 응답에 없음. */
@WebMvcTest(value = UpdateController.class, properties = {"app.auth.enabled=true"})
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class})
@ResourceLock("global-state")
class UpdateControllerWebMvcTest {

    private static final AppUserDetails ADMIN =
            new AppUserDetails("u1", "admin@example.com", null, "Admin", "ADMIN", true, false);
    private static final AppUserDetails USER =
            new AppUserDetails("u2", "user@example.com", null, "User", "USER", true, false);

    @Autowired MockMvc mvc;

    @MockitoBean LauncherClient launcher;
    @MockitoBean LauncherConnection connection;
    @MockitoBean AuditLogger auditLogger;
    @MockitoBean AppProperties props;                              // SecurityConfig 의존
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;   // WebConfig.chatClient 의존

    private static LauncherClient.Status sample(boolean available) {
        LauncherClient.Update u = new LauncherClient.Update("github", "0.5.6", available ? "0.5.7" : "0.5.6", available,
                "release notes", "2026-12-09T00:00:00Z", null, null, Map.of("status", "ok", "version", "0.5.6"), true, true, true);
        return new LauncherClient.Status(Mode.OK, null, "rag-agent", "http://127.0.0.1:7070", Instant.parse("2026-12-09T00:00:01Z"), u);
    }

    @Test
    @DisplayName("GET /admin/update — 관리자는 런처가 준 상태 JSON 을 받는다(토큰은 없다)")
    void statusForAdmin() throws Exception {
        when(launcher.status()).thenReturn(sample(true));

        mvc.perform(get("/admin/update").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("OK"))
                .andExpect(jsonPath("$.update.current").value("0.5.6"))
                .andExpect(jsonPath("$.update.latest").value("0.5.7"))
                .andExpect(jsonPath("$.update.available").value(true))
                .andExpect(jsonPath("$.update.lastResult.status").value("ok"))
                .andExpect(jsonPath("$.token").doesNotExist());
    }

    @Test
    @DisplayName("관리자가 아니면 상태·확인·적용·배지 모두 거절하고 런처를 건드리지 않는다")
    void nonAdminIsRejected() throws Exception {
        mvc.perform(get("/admin/update").with(user(USER))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/update/available").with(user(USER))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/check").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/apply?version=0.5.7").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(launcher);
    }

    @Test
    @DisplayName("POST /admin/update/check — 런처에 확인을 맡기고 감사 로그를 남긴다")
    void manualCheck() throws Exception {
        when(launcher.check()).thenReturn(sample(true));
        when(launcher.appId()).thenReturn("rag-agent");

        mvc.perform(post("/admin/update/check").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.update.available").value(true));

        verify(auditLogger).log(eq("admin.update.check"), eq("rag-agent"), anyMap());
    }

    @Test
    @DisplayName("런처의 거절은 그 상태 그대로 — 간격 제한 429, 런처 아님 409. 감사 로그는 남기지 않는다")
    void launcherRejectionsKeepTheirStatus() throws Exception {
        doThrow(new LauncherException(429, "wait 10s")).when(launcher).check();
        mvc.perform(post("/admin/update/check").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("wait 10s")));

        doThrow(new LauncherException(409, "app-launcher 로 실행되지 않았습니다")).when(launcher).check();
        mvc.perform(post("/admin/update/check").with(user(ADMIN)).with(csrf())).andExpect(status().isConflict());

        doThrow(new LauncherException(503, "연결할 수 없음")).when(launcher).check();
        mvc.perform(post("/admin/update/check").with(user(ADMIN)).with(csrf())).andExpect(status().isServiceUnavailable());
        verify(auditLogger, never()).log(eq("admin.update.check"), anyString(), anyMap());
    }

    @Test
    @DisplayName("POST /admin/update/apply — 화면이 본 버전을 그대로 런처에 넘기고 감사 로그를 남긴다")
    void applyForwardsTheVersion() throws Exception {
        when(launcher.status()).thenReturn(sample(true));
        when(launcher.refresh()).thenReturn(sample(true));

        mvc.perform(post("/admin/update/apply?version=0.5.7").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk());

        verify(launcher).apply("0.5.7");
        verify(auditLogger).log(eq("admin.update.apply"), eq("0.5.7"), anyMap());
    }

    @Test
    @DisplayName("apply — 버전이 없으면 400 이고 런처를 부르지 않는다, 런처가 버전 불일치로 거절하면 400")
    void applyValidation() throws Exception {
        mvc.perform(post("/admin/update/apply").with(user(ADMIN)).with(csrf())).andExpect(status().isBadRequest());
        verify(launcher, never()).apply(anyString());

        when(launcher.status()).thenReturn(sample(true));
        doThrow(new LauncherException(400, "the latest version is 0.5.8")).when(launcher).apply("0.5.7");
        mvc.perform(post("/admin/update/apply?version=0.5.7").with(user(ADMIN)).with(csrf())).andExpect(status().isBadRequest());
        verify(auditLogger, never()).log(eq("admin.update.apply"), anyString(), anyMap());
    }

    @Test
    @DisplayName("POST /admin/update/cancel — 대기 중인 업데이트를 런처에 취소시키고 감사 로그를 남긴다, 대기 중이 아니면 런처의 409")
    void cancelForwardsToTheLauncher() throws Exception {
        when(launcher.refresh()).thenReturn(sample(true));
        when(launcher.appId()).thenReturn("rag-agent");
        mvc.perform(post("/admin/update/cancel").with(user(ADMIN)).with(csrf())).andExpect(status().isOk());
        verify(launcher).cancel();
        verify(auditLogger).log(eq("admin.update.cancel"), eq("rag-agent"), anyMap());

        doThrow(new LauncherException(409, "no update waiting for stop-check")).when(launcher).cancel();
        mvc.perform(post("/admin/update/cancel").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("no update waiting")));
        mvc.perform(post("/admin/update/cancel").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /admin/update/restart — 런처에 이 앱의 재시작을 맡기고 감사 로그를 남긴다(응답은 곧바로)")
    void restartForwardsToTheLauncher() throws Exception {
        when(launcher.appId()).thenReturn("rag-agent");
        mvc.perform(post("/admin/update/restart").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restarting").value(true))
                .andExpect(jsonPath("$.delaySeconds").value(5));
        verify(launcher).restart();
        verify(auditLogger).log(eq("admin.app.restart"), eq("rag-agent"), anyMap());
    }

    @Test
    @DisplayName("restart — 런처 설정이 막으면(403) 409 + 사유, 30초 안에 다시 누르면 429. 감사 로그는 남기지 않는다")
    void restartRejections() throws Exception {
        doThrow(new LauncherException(403, "app-api.allow-restart is false")).when(launcher).restart();
        mvc.perform(post("/admin/update/restart").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("allow-restart")));

        doThrow(new LauncherException(429, "too-many-restarts")).when(launcher).restart();
        mvc.perform(post("/admin/update/restart").with(user(ADMIN)).with(csrf())).andExpect(status().isTooManyRequests());
        verify(auditLogger, never()).log(eq("admin.app.restart"), anyString(), anyMap());
    }

    @Test
    @DisplayName("restart — 관리자가 아니거나 CSRF 토큰이 없으면 거절하고 런처를 부르지 않는다")
    void restartIsAdminOnlyWithCsrf() throws Exception {
        mvc.perform(post("/admin/update/restart").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/restart").with(user(ADMIN))).andExpect(status().isForbidden());
        verifyNoInteractions(launcher);
    }

    /** 재시작이 작업이 끝나기를 기다리는 중 + 그 전 재시작은 취소됐다. */
    private static LauncherClient.Status waitingToRestart() {
        LauncherClient.Update u = new LauncherClient.Update("github", "0.5.6", "0.5.6", false, null, "2026-12-09T00:00:00Z", null,
                null, null,
                new LauncherClient.LifecycleOperation("restart", "waiting-stop", "2026-12-09T00:00:00Z", "문서 인덱싱 중 (작업 2개)",
                        "2026-12-09T00:30:00Z"),
                Map.of("operation", "restart", "status", "cancelled", "finishedAt", "2026-12-08T00:00:00Z"), true, true, true);
        return new LauncherClient.Status(Mode.OK, null, "rag-agent", "http://127.0.0.1:7070", Instant.parse("2026-12-09T00:00:01Z"), u);
    }

    @Test
    @DisplayName("GET /admin/update — 재시작 대기의 사유·한도와 마지막 결과가 실린다. fresh=true 만 30초 캐시를 건너뛴다")
    void lifecycleWaitIsInTheStatusAndFreshSkipsTheCache() throws Exception {
        when(launcher.refresh()).thenReturn(waitingToRestart());
        mvc.perform(get("/admin/update?fresh=true").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.update.lifecycleOperation.operation").value("restart"))
                .andExpect(jsonPath("$.update.lifecycleOperation.stage").value("waiting-stop"))
                .andExpect(jsonPath("$.update.lifecycleOperation.waitReason").value("문서 인덱싱 중 (작업 2개)"))
                .andExpect(jsonPath("$.update.lifecycleOperation.waitDeadline").value("2026-12-09T00:30:00Z"))
                .andExpect(jsonPath("$.update.lastLifecycleResult.status").value("cancelled"));
        verify(launcher, never()).status();

        when(launcher.status()).thenReturn(sample(false));
        mvc.perform(get("/admin/update").with(user(ADMIN))).andExpect(status().isOk());
        verify(launcher).status();
        verify(launcher).refresh();   // 위의 한 번뿐
    }

    @Test
    @DisplayName("POST /admin/update/restart/cancel — 기다리는 재시작을 취소시키고 감사 로그를 남긴다")
    void cancelRestartForwardsToTheLauncher() throws Exception {
        when(launcher.appId()).thenReturn("rag-agent");
        when(launcher.refresh()).thenReturn(sample(false));
        mvc.perform(post("/admin/update/restart/cancel").with(user(ADMIN)).with(csrf())).andExpect(status().isOk());
        verify(launcher).cancelLifecycle();
        verify(launcher, never()).cancel();       // 업데이트 취소와 다른 요청이다
        verify(auditLogger).log(eq("admin.app.restart.cancel"), eq("rag-agent"), anyMap());
    }

    @Test
    @DisplayName("restart/cancel — 런처 관리자가 요청한 것(403)과 기다리는 요청 없음(409)은 409 + 사유, 감사 로그는 남기지 않는다")
    void cancelRestartRejections() throws Exception {
        doThrow(new LauncherException(403, "an app token may only cancel its own restart request")).when(launcher).cancelLifecycle();
        mvc.perform(post("/admin/update/restart/cancel").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("런처 관리자가 요청한 것은 런처에서")));

        doThrow(new LauncherException(409, "rag-agent has no lifecycle request waiting for stop-check")).when(launcher).cancelLifecycle();
        mvc.perform(post("/admin/update/restart/cancel").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("no lifecycle request")));
        verify(auditLogger, never()).log(eq("admin.app.restart.cancel"), anyString(), anyMap());
    }

    @Test
    @DisplayName("restart/cancel — 관리자가 아니거나 CSRF 토큰이 없으면 거절하고 런처를 부르지 않는다")
    void cancelRestartIsAdminOnlyWithCsrf() throws Exception {
        mvc.perform(post("/admin/update/restart/cancel").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/restart/cancel").with(user(ADMIN))).andExpect(status().isForbidden());
        verifyNoInteractions(launcher);
    }

    private static LauncherConnection.Status conn(LauncherConnection.State state, String message, String code) {
        return new LauncherConnection.Status(state, message, code, "http://127.0.0.1:7070", 5, Instant.parse("2026-12-22T00:00:00Z"), null);
    }

    @Test
    @DisplayName("GET /admin/update/connection — 접속 상태와 버튼을 켤지. 런처도 등록 요청도 부르지 않는다")
    void connectionStatus() throws Exception {
        when(connection.status()).thenReturn(new LauncherConnection.Status(LauncherConnection.State.CONNECTING, "retry", null,
                "http://127.0.0.1:7070", 1, Instant.parse("2026-12-22T00:00:00Z"), Instant.parse("2026-12-22T00:01:00Z")));
        mvc.perform(get("/admin/update/connection").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CONNECTING"))
                .andExpect(jsonPath("$.canConnect").value(true))
                .andExpect(jsonPath("$.nextAttemptAt").value("2026-12-22T00:01:00Z"));

        when(connection.status()).thenReturn(conn(LauncherConnection.State.MANAGED, "started by the launcher", null));
        mvc.perform(get("/admin/update/connection").with(user(ADMIN)))
                .andExpect(jsonPath("$.state").value("MANAGED"))
                .andExpect(jsonPath("$.canConnect").value(false));
        verify(connection, never()).connect(any());
        verifyNoInteractions(launcher);
    }

    @Test
    @DisplayName("POST /admin/update/connect — 지금 한 번 묻고 결과를 감사 로그에 남긴다. 거절은 오류가 아니라 상태 + 사유다")
    void connectAsksOnce() throws Exception {
        when(launcher.appId()).thenReturn("rag-agent");
        when(connection.status()).thenReturn(conn(LauncherConnection.State.NO_LAUNCHER, "no launcher", null));
        when(connection.connect(any())).thenReturn(conn(LauncherConnection.State.REFUSED, "already registered for C:/other", "id-taken"));

        mvc.perform(post("/admin/update/connect").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("REFUSED"))
                .andExpect(jsonPath("$.code").value("id-taken"))
                .andExpect(jsonPath("$.message").value("already registered for C:/other"))
                .andExpect(jsonPath("$.canConnect").value(true));
        verify(connection).connect(UpdateController.CONNECT_WAIT);
        verify(auditLogger).log(eq("admin.launcher.connect"), eq("rag-agent"),
                eq(Map.of("state", "REFUSED", "launcher", "http://127.0.0.1:7070", "code", "id-taken")));
    }

    @Test
    @DisplayName("connect — 이미 연결됐으면 요청이 나가지 않으므로 감사 로그도 없다")
    void connectWhenAlreadyConnectedIsNotAudited() throws Exception {
        when(connection.status()).thenReturn(conn(LauncherConnection.State.CONNECTED, "registered", "registered"));
        when(connection.connect(any())).thenReturn(conn(LauncherConnection.State.CONNECTED, "registered", "registered"));
        mvc.perform(post("/admin/update/connect").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.canConnect").value(false));
        verifyNoInteractions(auditLogger);
    }

    @Test
    @DisplayName("접속 상태·접속 — 관리자가 아니거나 CSRF 토큰이 없으면 거절하고 등록 요청을 보내지 않는다")
    void connectIsAdminOnlyWithCsrf() throws Exception {
        mvc.perform(get("/admin/update/connection").with(user(USER))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/connect").with(user(USER)).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/connect").with(user(ADMIN))).andExpect(status().isForbidden());
        verifyNoInteractions(connection);
    }

    @Test
    @DisplayName("POST — CSRF 토큰 없이는 거절")
    void postsRequireCsrf() throws Exception {
        mvc.perform(post("/admin/update/check").with(user(ADMIN))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/update/apply?version=0.5.7").with(user(ADMIN))).andExpect(status().isForbidden());
        verifyNoInteractions(launcher);
    }

    @Test
    @DisplayName("GET /admin/update/available — 배지용 최소 응답(새 버전 있음 + 버전만, 노트는 없다)")
    void availableBadge() throws Exception {
        when(launcher.status()).thenReturn(sample(true));

        mvc.perform(get("/admin/update/available").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.version").value("0.5.7"))
                .andExpect(jsonPath("$.notes").doesNotExist());
    }

    @Test
    @DisplayName("새 버전이 없거나 런처 아래가 아니면 available=false, version=null")
    void availableBadgeWhenNothing() throws Exception {
        when(launcher.status()).thenReturn(sample(false));
        mvc.perform(get("/admin/update/available").with(user(ADMIN)))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.version").doesNotExist());

        when(launcher.status()).thenReturn(new LauncherClient.Status(Mode.UNMANAGED, "x", "rag-agent", null, null, null));
        mvc.perform(get("/admin/update/available").with(user(ADMIN)))
                .andExpect(jsonPath("$.available").value(false));
    }
}
