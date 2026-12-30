package com.example.ragagent.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.ResourcePropertySource;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderKeyNamesTest {

    @Test
    @DisplayName("출하 설정의 프로바이더마다 찾는 키 이름을 읽는다")
    void shippedNames() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource(new FileSystemResource("src/main/resources/application.properties")));
        assertThat(ProviderKeyNames.of(env))
                .containsEntry("gemini-flash-lite", "GEMINI_API_KEY1").containsEntry("gemma-4-31b-2", "GEMINI_API_KEY2")
                .containsEntry("openai", "OPENAI_API_KEY").containsEntry("local", "LOCAL_LLM_KEY");
    }
}
