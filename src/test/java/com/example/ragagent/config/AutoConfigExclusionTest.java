package com.example.ragagent.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code spring.autoconfigure.exclude} 가 Spring AI 의 OpenAI 자동설정을 <b>전부</b> 빼는지 본다.
 *
 * <p>앱은 채팅·임베딩 모델과 SDK 클라이언트를 직접 만들므로({@code LlmConfig}·{@code EmbeddingBeanConfig}·{@code OpenAiClients})
 * 그 자동설정이 만드는 빈은 하나도 쓰지 않는다. 그런데 업그레이드가 자동설정을 새로 더하면 목록 밖이라 그대로 켜진다 — Spring AI 2.1
 * 이 {@code OpenAiResponsesChat}·{@code OpenAiDecision} 둘을 더했고, 뒤의 것은 {@code spring.ai.openai.api-key} 가 없으면
 * "At least one credential source must be specified" 로 기동을 멈췄다(2026-12-28 실기동). 쓰지 않는 {@code spring.ai.openai.*} 자리표시자가
 * 그것을 가리고 있어서 단위 테스트로는 아무것도 드러나지 않았다. 반대로 이름이 바뀐 클래스는 exclude 가 조용히 무효가 되므로 그것도 본다.
 */
class AutoConfigExclusionTest {

    private static final String IMPORTS = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
    private static final String OPENAI_PACKAGE = "org.springframework.ai.model.openai.autoconfigure.";

    @Test
    @DisplayName("Spring AI 가 등록하는 OpenAI 자동설정은 전부 spring.autoconfigure.exclude 에 있다")
    void everyOpenAiAutoConfigurationIsExcluded() throws IOException {
        List<String> openAi = registeredAutoConfigurations().stream()
                .filter(name -> name.startsWith(OPENAI_PACKAGE))
                .toList();

        assertThat(openAi).as("OpenAI 자동설정 모듈이 클래스패스에 있어야 이 검사가 뜻을 갖는다").isNotEmpty();
        assertThat(excluded()).containsAll(openAi);
    }

    @Test
    @DisplayName("exclude 의 클래스는 모두 클래스패스에 있다 — 이름이 바뀌면 exclude 가 조용히 무효가 된다")
    void everyExcludedClassExists() throws IOException {
        List<String> registered = registeredAutoConfigurations();
        assertThat(excluded()).isNotEmpty().allSatisfy(name -> assertThat(registered).contains(name));
    }

    private static List<String> excluded() throws IOException {
        Properties props = new Properties();
        try (InputStream in = AutoConfigExclusionTest.class.getClassLoader().getResourceAsStream("application.properties")) {
            assertThat(in).as("application.properties").isNotNull();
            props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        String value = props.getProperty("spring.autoconfigure.exclude", "");
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static List<String> registeredAutoConfigurations() throws IOException {
        List<String> names = new ArrayList<>();
        for (URL url : Collections.list(AutoConfigExclusionTest.class.getClassLoader().getResources(IMPORTS))) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(url.openStream(), StandardCharsets.UTF_8))) {
                reader.lines().map(String::trim)
                        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .forEach(names::add);
            }
        }
        return names;
    }
}
