package com.example.ragagent.config.boot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/** 데이터 폴더의 {@link SecretBox} — 키 파일은 처음 암호화할 때 만든다. */
@Configuration
public class SecretBoxConfig {

    @Bean
    public SecretBox secretBox(@Value("${app.data-dir:./data}") String dataDir) {
        return SecretBox.forDataDir(Path.of(dataDir));
    }
}
