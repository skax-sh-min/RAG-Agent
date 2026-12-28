package com.example.ragagent.controller;

import com.example.ragagent.config.boot.BootSettingSources;
import com.example.ragagent.security.AppUserDetails;
import com.example.ragagent.security.SqliteUserDetailsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** D2 — 로그인 없음으로 갈 때 확인, 로그인 없음에서 로그인 방식으로 갈 때 관리자 비밀번호. */
class BootSettingsAuthRuleTest {

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T v) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(v);
        return p;
    }

    private static BootSettingsController controller(String startupEnabled, String startupMgmt, String passwordHash) {
        BootSettingSources src = mock(BootSettingSources.class);
        when(src.startupValue("AUTH_ENABLED")).thenReturn(startupEnabled);
        when(src.startupValue("AUTH_MANAGEMENT_ONLY")).thenReturn(startupMgmt);
        when(src.storedOrStartup("AUTH_ENABLED")).thenReturn(startupEnabled);
        when(src.storedOrStartup("AUTH_MANAGEMENT_ONLY")).thenReturn(startupMgmt);
        SqliteUserDetailsService users = mock(SqliteUserDetailsService.class);
        AppUserDetails admin = mock(AppUserDetails.class);
        when(admin.getPassword()).thenReturn(passwordHash);
        when(users.findFirstAdmin()).thenReturn(Optional.of(admin));
        PasswordEncoder pe = new BCryptPasswordEncoder(4);
        return new BootSettingsController(null, src, null, null, provider(null), provider(users), provider(pe));
    }

    @Test
    @DisplayName("로그인 필수 → 로그인 없음 — 확인이 없으면 거절, 있으면 통과")
    void toNoLogin() {
        var c = controller("true", "false", "x");
        assertThat(c.checkAuthChange("AUTH_ENABLED", "false", false, "")).isEqualTo("boot.error.confirm-no-login");
        assertThat(c.checkAuthChange("AUTH_ENABLED", "false", true, "")).isNull();
    }

    @Test
    @DisplayName("로그인 없음 → 로그인 필수 — 관리자 비밀번호가 맞아야 한다")
    void fromNoLogin() {
        String hash = new BCryptPasswordEncoder(4).encode("Correct#Pass1");
        var c = controller("false", "false", hash);
        assertThat(c.checkAuthChange("AUTH_ENABLED", "true", false, "")).isEqualTo("boot.error.admin-password");
        assertThat(c.checkAuthChange("AUTH_ENABLED", "true", false, "wrong")).isEqualTo("boot.error.admin-password");
        assertThat(c.checkAuthChange("AUTH_ENABLED", "true", false, "Correct#Pass1")).isNull();
    }

    @Test
    @DisplayName("다른 이름은 검사하지 않는다")
    void otherNames() {
        assertThat(controller("true", "false", "x").checkAuthChange("EMBED_MODEL", "m", false, "")).isNull();
    }
}
