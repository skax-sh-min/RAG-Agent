package com.example.ragagent.restart;

import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** FIRST_RUN_SETUP_DESIGN §5.4 — 런처 관리 · 감독 실행 · 그 밖(안내)의 세 경우. 등록만 된 앱(UNMANAGED)은 런처를 고르지 않는다. */
class AppRestarterTest {

    @Test
    @DisplayName("고르는 순서 — 런처 > 감독 실행 > 안내")
    void choose() {
        assertThat(AppRestarter.choose(true, true)).isEqualTo(AppRestarter.Method.LAUNCHER);
        assertThat(AppRestarter.choose(false, true)).isEqualTo(AppRestarter.Method.SUPERVISED);
        assertThat(AppRestarter.choose(false, false)).isEqualTo(AppRestarter.Method.MANUAL);
    }

    /** 런처가 관리하고 감독 실행이기도 한 앱 — 런처의 거절을 잘못 읽으면 종료 코드 3 으로 끝나는 조합. */
    private static AppRestarter supervisedUnderLauncher(LauncherClient client, CountDownLatch exited) {
        when(client.managed()).thenReturn(true);
        when(client.status()).thenReturn(new LauncherClient.Status(LauncherClient.Mode.OK, null, "rag-agent", null, null, null));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("launcherClient", client);
        return new AppRestarter(beans.getBeanProvider(LauncherClient.class), null, () -> "1") {
            @Override
            void exit() {
                exited.countDown();
            }
        };
    }

    private static LauncherClient.Status update(LauncherClient.Job job, LauncherClient.LifecycleOperation op) {
        return new LauncherClient.Status(LauncherClient.Mode.OK, null, "rag-agent", null, null, new LauncherClient.Update("github",
                "1.0.0", "1.0.0", false, null, null, null, job, null, op, null, true, true, true));
    }

    @Test
    @DisplayName("런처가 이미 재시작·업데이트를 처리 중이라 거절하면(409·429) 런처에 맡긴다 — 감독 종료로 내려가면 기다려 주던 작업이 끊긴다")
    void launcherAlreadyWorkingIsNotAReasonToExit() throws Exception {
        CountDownLatch exited = new CountDownLatch(1);
        LauncherClient client = mock(LauncherClient.class);
        AppRestarter restarter = supervisedUnderLauncher(client, exited);

        doThrow(new LauncherException(409, "rag-agent has an operation in progress")).when(client).restart();
        when(client.refresh()).thenReturn(update(null, new LauncherClient.LifecycleOperation("restart", "waiting-stop", null, "문서 인덱싱 중", null)));
        assertThat(restarter.restart()).isEqualTo(AppRestarter.Method.LAUNCHER);
        when(client.refresh()).thenReturn(update(new LauncherClient.Job("1.1.0", "waiting-stop", null, "문서 인덱싱 중", null), null));
        assertThat(restarter.restart()).isEqualTo(AppRestarter.Method.LAUNCHER);

        doThrow(new LauncherException(429, "too many restarts")).when(client).restart();
        assertThat(restarter.restart()).isEqualTo(AppRestarter.Method.LAUNCHER);

        assertThat(exited.await(1_300, TimeUnit.MILLISECONDS)).as("감독 종료는 1초 뒤에 일어난다").isFalse();
    }

    @Test
    @DisplayName("런처가 재시작을 허용하지 않거나(403) 진행 중인 작업이 없는 409(승인 전 등)면 다음 방법으로 내려간다")
    void launcherRefusalFallsBack() throws Exception {
        CountDownLatch exited = new CountDownLatch(2);
        LauncherClient client = mock(LauncherClient.class);
        AppRestarter restarter = supervisedUnderLauncher(client, exited);

        doThrow(new LauncherException(403, "app-api.allow-restart is off")).when(client).restart();
        assertThat(restarter.restart()).isEqualTo(AppRestarter.Method.SUPERVISED);

        doThrow(new LauncherException(409, "not approved")).when(client).restart();
        when(client.refresh()).thenReturn(update(null, null));
        assertThat(restarter.restart()).isEqualTo(AppRestarter.Method.SUPERVISED);
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("감독 표시 — 1·true 만, 런처 빈이 없으면(UNMANAGED 와 같다) 런처를 고르지 않는다")
    void supervisedFlag() {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<com.applauncher.client.LauncherClient> none =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        assertThat(new AppRestarter(none, null, () -> "1").available()).isEqualTo(AppRestarter.Method.SUPERVISED);
        assertThat(new AppRestarter(none, null, () -> "true").available()).isEqualTo(AppRestarter.Method.SUPERVISED);
        assertThat(new AppRestarter(none, null, () -> null).available()).isEqualTo(AppRestarter.Method.MANUAL);
        assertThat(new AppRestarter(none, null, () -> "0").available()).isEqualTo(AppRestarter.Method.MANUAL);
    }
}
