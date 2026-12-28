package com.example.ragagent.launcher;

import com.applauncher.client.StopGuard;
import com.applauncher.spring.LauncherShutdownRequestedEvent;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.service.EmbeddingRebuildService;
import com.example.ragagent.service.IndexingProgressService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

import java.util.Map;
import java.util.Optional;

/**
 * 이 앱이 app-launcher 연동 라이브러리(app-launcher-integration)에 알려 주는 것 — 엔드포인트·보안 체인·토큰 확인·런처 클라이언트는
 * 라이브러리가 한다(app-launcher DESIGN §9.5).
 * <ul>
 *   <li>{@link StopGuard} 둘 — 업데이트·재시작·중지 전 정지 확인({@code GET /internal/launcher/stop-check})에 "지금 멈추면 안 되는
 *       작업"을 답한다: 문서 인덱싱 · 임베딩 재생성. 그 작업 중에는 런처가 10초마다 다시 묻고 끝나면 진행한다(앱은 아무것도 막지 않는다).
 *       재시작·중지까지 묻는 것은 런처 0.3.0 부터다 — 그 전에는 업데이트만 물었다.</li>
 *   <li>종료 요청({@code POST /internal/launcher/shutdown})의 감사 기록.</li>
 * </ul>
 * 런처 밖에서 뜬 앱의 자동 등록, 스스로 끝날 때의 종료 예고, 5분마다의 생존 알림도 라이브러리가 한다 — 앱 쪽 코드는 없고 설정만
 * {@code application.properties} 의 {@code app-launcher.register.*} 에 있다(화면의 [런처 접속]은 {@code UpdateController}).
 */
@Configuration(proxyBeanMethods = false)
public class LauncherIntegration {

    private static final Logger log = LoggerFactory.getLogger(LauncherIntegration.class);

    @Bean
    StopGuard indexingStopGuard(IndexingProgressService indexing) {
        return () -> {
            int workers = indexing.activeWorkerCount();
            return workers > 0 ? Optional.of("문서 인덱싱 중 (작업 " + workers + "개)") : Optional.empty();
        };
    }

    /** 임베딩 재생성은 sqlite-vec 백엔드에만 있다 — 빈이 없으면 언제나 "괜찮음". */
    @Bean
    StopGuard embeddingRebuildStopGuard(ObjectProvider<EmbeddingRebuildService> rebuild) {
        return () -> {
            EmbeddingRebuildService r = rebuild.getIfAvailable();
            if (r == null) return Optional.empty();
            EmbeddingRebuildService.Status st = r.status();
            if (!st.running()) return Optional.empty();
            EmbeddingRebuildService.Job job = st.job();
            return Optional.of(job == null ? "임베딩 재생성 중" : "임베딩 재생성 중 (" + job.done() + "/" + job.total() + ")");
        };
    }

    @Bean
    ShutdownAudit launcherShutdownAudit(AuditLogger audit) {
        return new ShutdownAudit(audit);
    }

    /** 런처가 정상 종료를 요청했다 — 누가 앱을 내렸는지 감사 로그에 남긴다. */
    public static final class ShutdownAudit {
        private final AuditLogger audit;

        ShutdownAudit(AuditLogger audit) {
            this.audit = audit;
        }

        @EventListener
        public void onShutdown(LauncherShutdownRequestedEvent e) {
            log.warn("[LAUNCHER] app-launcher 가 정상 종료를 요청했다 — 곧 종료한다");
            audit.log("launcher.shutdown", "-", Map.of("remote", String.valueOf(e.remoteAddress())));
        }
    }
}
