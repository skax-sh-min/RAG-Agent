package com.example.ragagent.service;

import com.example.ragagent.model.AboutInfo;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

/**
 * {@code /settings} 의 「정보」 카드가 읽는 값 — 버전·빌드 시각은 빌드가 만든 {@code META-INF/build-info.properties}
 * ({@link BuildProperties}, pom 의 {@code spring-boot-maven-plugin} {@code build-info} 목표)에서, 라이선스와 소스 주소는
 * 코드 상수로 둔다(라이선스가 바뀌면 {@code LICENSE}·{@code NOTICE} 와 여기를 함께 고친다). 저작권 표시는 화면이 아니라 그 두 파일에 있다.
 *
 * <p>빌드 정보는 <b>없을 수 있다</b> — IDE 에서 {@code main()} 을 바로 돌리거나 {@code build-info} 를 거치지 않은 클래스 디렉터리에서는
 * 파일이 없고, 그때 {@link BuildProperties} 빈이 만들어지지 않는다. 그래서 {@link ObjectProvider} 로 받고, 없으면
 * {@link AboutInfo#devBuild()} 가 참이다 — 화면이 비는 대신 "개발 빌드"라고 말한다.
 */
@Service
public class AboutService {

    static final String APP_NAME = "RAG Agent";
    static final String LICENSE_NAME = "Apache License 2.0";
    static final String LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0";
    static final String SOURCE_URL = "https://github.com/skax-sh-min/RAG-Agent";

    private final ObjectProvider<BuildProperties> buildProperties;

    public AboutService(ObjectProvider<BuildProperties> buildProperties) {
        this.buildProperties = buildProperties;
    }

    public AboutInfo info() {
        BuildProperties build = buildProperties.getIfAvailable();
        return new AboutInfo(APP_NAME,
                build == null ? null : build.getVersion(),
                build == null ? null : build.getTime(),
                LICENSE_NAME, LICENSE_URL, SOURCE_URL,
                System.getProperty("java.version"), SpringBootVersion.getVersion());
    }
}
