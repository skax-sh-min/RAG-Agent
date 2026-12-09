package com.example.ragagent.controller;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.context.ThreadContextResolver;
import com.example.ragagent.service.AppShutdown;
import com.example.ragagent.service.DatabaseBackupService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.LauncherClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * app-launcher 가 부르는 {@code /internal/**} — full-auth 모드(CSRF·세션이 켜진 가장 엄한 모드)에서도 로그인·CSRF 없이 닿고, 확인은
 * 루프백 + {@code X-Launcher-Token} 이 한다. 백업이 실패하거나 인덱싱 중이면 2xx 가 아니어서 런처가 업데이트를 멈춘다.
 */
@WebMvcTest(value = LauncherEndpointController.class, properties = {"app.auth.enabled=true"})
@Import({com.example.ragagent.context.WebMvcConfig.class, com.example.ragagent.security.SecurityConfig.class,
        com.example.ragagent.security.LauncherSecurityConfig.class})
@ResourceLock("global-state")
class LauncherEndpointControllerWebMvcTest {

    private static final String TOKEN = "a".repeat(64);

    @Autowired MockMvc mvc;

    @MockitoBean LauncherClient launcher;
    @MockitoBean DatabaseBackupService backups;
    @MockitoBean IndexingProgressService indexing;
    // EmbeddingRebuildService 는 없다(sqlite-vec 전용 빈) — 컨트롤러는 ObjectProvider 로 받는다
    @MockitoBean AppShutdown shutdown;
    @MockitoBean AuditLogger auditLogger;
    @MockitoBean AppProperties props;
    @MockitoBean ThreadContextResolver threadContextResolver;
    @MockitoBean org.springframework.ai.chat.model.ChatModel chatModel;

    @BeforeEach
    void setUp() {
        when(launcher.endpointsEnabled()).thenReturn(true);
        when(launcher.acceptsLauncherToken(TOKEN)).thenReturn(true);
    }

    private void backupOk() {
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-update-0.5.7", Instant.now(),
                "memory-20261209-090000.db", 10, 5, null));
        when(backups.backupFile("memory-20261209-090000.db")).thenReturn(Path.of("/data/db-backups/memory-20261209-090000.db"));
    }

    @Test
    @DisplayName("prepare — 로그인·CSRF 없이 토큰만으로 백업하고 dbBackup=<경로> 를 돌려준다")
    void prepareBacksUpAndReturnsThePath() throws Exception {
        backupOk();
        mvc.perform(post("/internal/update/prepare?to=0.5.7").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.startsWith("dbBackup=")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("memory-20261209-090000.db")));
        verify(backups).run("pre-update-0.5.7");
    }

    @Test
    @DisplayName("버전 꼬리표는 버전 모양일 때만 백업 이름에 쓴다")
    void oddVersionIsNotUsedInTheTrigger() throws Exception {
        backupOk();
        mvc.perform(post("/internal/update/prepare").param("to", "../x y").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isOk());
        verify(backups).run("pre-update");
    }

    @Test
    @DisplayName("토큰이 틀리거나 없으면 403, 앱 토큰이 없으면(런처 아님) 404 — 어느 쪽도 백업하지 않는다")
    void tokenIsRequired() throws Exception {
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", "b".repeat(64))).andExpect(status().isForbidden());
        mvc.perform(post("/internal/update/prepare")).andExpect(status().isForbidden());
        mvc.perform(post("/internal/shutdown")).andExpect(status().isForbidden());
        when(launcher.endpointsEnabled()).thenReturn(false);
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", TOKEN)).andExpect(status().isNotFound());
        verify(backups, never()).run(anyString());
        verify(shutdown, never()).exitLater(anyString());
    }

    @Test
    @DisplayName("루프백이 아니거나 프록시를 거친 요청은 토큰이 맞아도 403")
    void loopbackOnly() throws Exception {
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", TOKEN)
                        .with(r -> { r.setRemoteAddr("10.0.0.5"); return r; }))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", TOKEN).header("X-Forwarded-For", "203.0.113.9"))
                .andExpect(status().isForbidden());
        verify(backups, never()).run(anyString());
    }

    @Test
    @DisplayName("인덱싱 중이면 409, 백업이 실패하면 500 — 런처가 업데이트를 시작하지 않는다")
    void prepareRefusesWhenBusyOrBackupFails() throws Exception {
        when(indexing.activeWorkerCount()).thenReturn(1);
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", TOKEN)).andExpect(status().isConflict());
        verify(backups, never()).run(anyString());

        when(indexing.activeWorkerCount()).thenReturn(0);
        when(backups.run(anyString())).thenReturn(new DatabaseBackupService.RunResult("pre-update", Instant.now(), null, 0, 1, "disk full"));
        mvc.perform(post("/internal/update/prepare").header("X-Launcher-Token", TOKEN))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("disk full")));
    }

    @Test
    @DisplayName("shutdown — 202 를 돌려주고 정상 종료를 예약한다")
    void shutdownSchedulesAGracefulExit() throws Exception {
        mvc.perform(post("/internal/shutdown").header("X-Launcher-Token", TOKEN)).andExpect(status().isAccepted());
        verify(shutdown).exitLater(anyString());
    }
}
