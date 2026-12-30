package com.example.ragagent.launcher;

import com.applauncher.client.LauncherConnection;
import com.applauncher.client.RegistrationSettings;
import com.applauncher.spring.AppLauncherAutoConfiguration;
import com.example.ragagent.controller.UpdateController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code application.properties} 의 {@code app-launcher.*} 줄이 스타터의 자동 등록 설정으로 바르게 풀리는가. 이 앱이 그 키를 적어 두면
 * 라이브러리가 스스로 읽는 환경변수({@code APP_LAUNCHER_*})를 <b>가린다</b> — 자리표시자가 그 이름을 다시 받아야 한다.
 */
class LauncherRegistrationPropertiesTest {

    private ApplicationContextRunner runner() throws IOException {
        Properties all = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        String[] launcher = all.stringPropertyNames().stream().filter(k -> k.startsWith("app-launcher."))
                .map(k -> k + "=" + all.getProperty(k)).toArray(String[]::new);
        assertThat(launcher).isNotEmpty();
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AppLauncherAutoConfiguration.class))
                .withPropertyValues(launcher);
    }

    @Test
    @DisplayName("기본값 — id 는 rag-agent, 런처가 다시 띄울 때 남길 환경변수는 포트와 데이터 위치뿐(키·비밀번호 없음)")
    void defaults() throws IOException {
        runner().run(ctx -> {
            RegistrationSettings s = ctx.getBean(RegistrationSettings.class);
            assertThat(s.appId()).isEqualTo("rag-agent");
            assertThat(s.envNames()).containsExactly("SERVER_PORT", "RAG_AGENT_HOME", "DATA_DIR");
            assertThat(ctx).hasSingleBean(LauncherConnection.class);
        });
    }

    @Test
    @DisplayName("APP_LAUNCHER_APP_ID · APP_LAUNCHER_REGISTER_ENV 가 기본값을 이기고, 런처가 넘긴 LAUNCHER_APP_ID 가 id 를 이긴다")
    void environmentWins() throws IOException {
        runner().withPropertyValues("APP_LAUNCHER_APP_ID=rag-agent-dev", "APP_LAUNCHER_REGISTER_ENV=SERVER_PORT, JAVA_TOOL_OPTIONS")
                .run(ctx -> {
                    RegistrationSettings s = ctx.getBean(RegistrationSettings.class);
                    assertThat(s.appId()).isEqualTo("rag-agent-dev");
                    assertThat(s.envNames()).containsExactly("SERVER_PORT", "JAVA_TOOL_OPTIONS");
                });
        runner().withPropertyValues("APP_LAUNCHER_APP_ID=rag-agent-dev", "LAUNCHER_APP_ID=rag-agent-prod")
                .run(ctx -> assertThat(ctx.getBean(RegistrationSettings.class).appId()).isEqualTo("rag-agent-prod"));
    }

    @Test
    @DisplayName("연동을 끄면(LAUNCHER_ENABLED=false) 접속 빈이 없고, 컨트롤러는 '꺼짐'을 답한다")
    void turnedOff() throws IOException {
        runner().withPropertyValues("LAUNCHER_ENABLED=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(LauncherConnection.class));

        StaticListableBeanFactory none = new StaticListableBeanFactory();
        UpdateController controller = new UpdateController(none.getBeanProvider(com.applauncher.client.LauncherClient.class),
                none.getBeanProvider(LauncherConnection.class), null);
        assertThat(controller.connection().state()).isEqualTo(LauncherConnection.State.OFF);
        assertThat(controller.connect().canConnect()).isFalse();
    }
}
