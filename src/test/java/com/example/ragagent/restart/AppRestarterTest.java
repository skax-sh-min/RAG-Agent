package com.example.ragagent.restart;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §5.4 — 런처 관리 · 감독 실행 · 그 밖(안내)의 세 경우. 등록만 된 앱(UNMANAGED)은 런처를 고르지 않는다. */
class AppRestarterTest {

    @Test
    @DisplayName("고르는 순서 — 런처 > 감독 실행 > 안내")
    void choose() {
        assertThat(AppRestarter.choose(true, true)).isEqualTo(AppRestarter.Method.LAUNCHER);
        assertThat(AppRestarter.choose(false, true)).isEqualTo(AppRestarter.Method.SUPERVISED);
        assertThat(AppRestarter.choose(false, false)).isEqualTo(AppRestarter.Method.MANUAL);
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
