package com.example.ragagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 문서 버전 {@code latest} 를 코드에 박지 못하게 한다 (DOCUMENT_VERSION_DESIGN §4.2 · §10). 기본 버전의 이름이 {@code 9.0} 으로 바뀐 배포에서
 * 고정값 하나가 남으면 <b>오류 없이 빈 결과</b>만 나온다 — 검색 0건, 언급 0건, 빈 목록. 눈으로는 못 찾는다.
 *
 * <p>버전이 필요하면 {@code DocumentVersions.resolve()}(요청에서 온 값) · {@code defaultName()}(정해지지 않은 값)을 쓴다.
 */
class DocumentVersionConventionTest {

    private static final Path JAVA = Path.of("src/main/java/com/example/ragagent");
    private static final Pattern FIXED = Pattern.compile("\"latest\"|DocumentVersion\\.LATEST\\b");

    /** 써도 되는 파일과 이유. */
    private static final Map<String, String> ALLOWED = Map.of(
            "model/DocumentVersion.java", "별명의 정의",
            "service/DocumentVersions.java", "별명을 푸는 곳",
            "model/ChatRequest.java", "버전을 보내지 않은 REST 요청에 별명을 채운다 — 진입점이 곧바로 푼다",
            "ingestion/VectorStoreFacade.java", "버전 없이 저장소에 온 호출의 물러남(정상 경로에서는 일어나지 않는다)",
            "service/VectorStoreRegistry.java", "빈 이름으로 컬렉션 이름을 만들 때의 물러남",
            "controller/UpdateController.java", "앱 업데이트의 최신 버전 — 문서 버전이 아니다");

    @Test
    @DisplayName("서비스·도구·작업 코드에 문서 버전 latest 를 박지 않는다")
    void noFixedLatestInJava() throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(JAVA)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = JAVA.relativize(f).toString().replace('\\', '/');
                if (ALLOWED.containsKey(rel)) continue;
                List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (FIXED.matcher(lines.get(i)).find()) found.add(rel + ":" + (i + 1) + "  " + lines.get(i).strip());
                }
            }
        }
        assertThat(found).as("DocumentVersions.resolve()/defaultName() 을 쓸 것").isEmpty();
    }

    @Test
    @DisplayName("화면에도 박지 않는다 — 기본 버전의 이름은 서버가 내려 준다")
    void noFixedLatestInPages() throws IOException {
        Pattern inPage = Pattern.compile("'latest'|\"latest\"|>latest<");
        List<String> found = new ArrayList<>();
        for (String root : List.of("src/main/resources/templates", "src/main/resources/static/js")) {
            try (Stream<Path> files = Files.walk(Path.of(root))) {
                for (Path f : files.filter(p -> p.toString().endsWith(".html") || p.toString().endsWith(".js"))
                        .filter(p -> !p.toString().contains("vendor")).toList()) {
                    List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        if (inPage.matcher(lines.get(i)).find()) found.add(f + ":" + (i + 1) + "  " + lines.get(i).strip());
                    }
                }
            }
        }
        assertThat(found).isEmpty();
    }

    @Test
    @DisplayName("허용 목록에 이제 쓰지 않는 파일이 남아 있지 않다")
    void allowListIsNotStale() throws IOException {
        for (String rel : ALLOWED.keySet()) {
            assertThat(FIXED.matcher(Files.readString(JAVA.resolve(rel), StandardCharsets.UTF_8)).find()).as(rel).isTrue();
        }
    }
}
