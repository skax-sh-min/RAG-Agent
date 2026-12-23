package com.example.ragagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 화면 스크립트가 만드는 HTML 에서 {@code onclick="f('${값}')"} 처럼 <b>값을 코드 안에 끼워 넣지 않는다</b> — HTML 과 JS 두 겹을 함께
 * 막아야 하는데, 한 겹만 막은 함수({@code '} 를 {@code \'} 로만 바꾸던 것)가 실제로 문서 제목의 따옴표를 통과시켜 제목을 망가뜨리고
 * 스크립트까지 실행하게 했다. 값은 {@code data-*} 에 {@code escHtml} 로 싣고 핸들러는 {@code this.dataset} 을 읽는다.
 */
class TemplateHandlerConventionTest {

    private static final Pattern HANDLER = Pattern.compile("\\bon[a-z]+=\"[^\"]*\\$\\{([^}]*)}");
    /** 숫자뿐인 것 — {@code Number(…)} 로 감쌌거나 반복문의 순번. */
    private static final Pattern NUMERIC = Pattern.compile("Number\\([^)]*\\)|i");

    @Test
    @DisplayName("인라인 이벤트 핸들러 안에 값을 끼워 넣지 않는다")
    void noInterpolationInsideHandlers() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path root : List.of(Path.of("src/main/resources/templates"), Path.of("src/main/resources/static/js"))) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path f : files.filter(p -> p.toString().matches(".*\\.(html|js)") && !p.toString().contains("vendor")).toList()) {
                    Matcher m = HANDLER.matcher(Files.readString(f));
                    while (m.find()) if (!NUMERIC.matcher(m.group(1)).matches()) found.add(f.getFileName() + ": " + m.group());
                }
            }
        }
        assertThat(found).isEmpty();
    }
}
