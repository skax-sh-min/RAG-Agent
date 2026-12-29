package com.example.ragagent.ingestion;

import com.example.ragagent.model.MetaKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 검색용 글의 첫 줄({@code 문서 이름 > 제목}) — 이름이나 제목이 바뀌면 그 줄만 바뀐다 (DOCUMENT_VERSION_DESIGN §5.2 · §5.3). */
class StructuralLineTest {

    private static Map<String, Object> meta(String name, String heading) {
        Map<String, Object> m = new HashMap<>(Map.of(MetaKey.FILENAME, "a_v1.7.md", MetaKey.HEADING, heading));
        if (name != null) m.put(MetaKey.DOC_NAME, name);
        return m;
    }

    private static String line(String context, Map<String, Object> was, Map<String, Object> now, String... old) {
        return KeywordExtractor.withStructuralLine(context, was, now, old);
    }

    @Test
    @DisplayName("이름이 있으면 이름으로, 없으면 원본 파일명으로")
    void usesTheName() {
        assertThat(KeywordExtractor.buildStructuralContext(new Document("본문", meta(null, "점검")))).isEqualTo("a_v1.7.md > 점검");
        assertThat(KeywordExtractor.buildStructuralContext(new Document("본문", meta("운영 안내", "점검")))).isEqualTo("운영 안내 > 점검");
        assertThat(KeywordExtractor.buildStructuralContext(new Document("본문", meta("운영 안내", "")))).isEqualTo("운영 안내");
    }

    @Test
    @DisplayName("첫 줄만 바꾸고 모델이 쓴 설명은 그대로 둔다 — 설명에 같은 말이 있어도")
    void replacesOnlyTheFirstLine() {
        String context = "a_v1.7.md > 점검\na_v1.7.md > 점검 의 순서를 설명한다";
        assertThat(line(context, meta(null, "점검"), meta("운영 안내", "점검"))).isEqualTo("운영 안내 > 점검\na_v1.7.md > 점검 의 순서를 설명한다");
        assertThat(line("a_v1.7.md", meta(null, ""), meta("운영 안내", ""))).isEqualTo("운영 안내");
    }

    @Test
    @DisplayName("메타데이터의 이름이 먼저 바뀌어 있어도 옛 첫 줄을 알아본다")
    void recognisesOlderLines() {
        Map<String, Object> now = meta("새 이름", "점검");
        assertThat(line("a_v1.7.md > 점검\n설명", now, now)).as("원본 파일명").isEqualTo("새 이름 > 점검\n설명");
        assertThat(line("그 앞의 이름 > 점검\n설명", now, now)).as("제목이 같다").isEqualTo("새 이름 > 점검\n설명");
        assertThat(line("그 앞의 이름\n설명", meta("새 이름", ""), meta("새 이름", ""), "그 앞의 이름")).as("알려 준 이름").isEqualTo("새 이름\n설명");
    }

    @Test
    @DisplayName("제목이 바뀌면 제목도, 제목이 메타데이터와 다르게 적혀 있으면 이름만")
    void headingChanges() {
        assertThat(line("a_v1.7.md > 1.2 점검\n설명", meta(null, "1.2 점검"), meta(null, "1.3 점검"))).isEqualTo("a_v1.7.md > 1.3 점검\n설명");
        assertThat(line("a_v1.7.md > 옛 제목\n설명", meta(null, "점검"), meta("운영 안내", "점검"))).isEqualTo("운영 안내 > 옛 제목\n설명");
    }

    @Test
    @DisplayName("손으로 고쳤거나 맥락이 없으면 그대로 둔다")
    void leavesOtherTextAlone() {
        Map<String, Object> was = meta(null, "점검"), now = meta("운영 안내", "점검");
        assertThat(line("관리자가 쓴 설명", was, now)).isEqualTo("관리자가 쓴 설명");
        assertThat(line("a_v1.7.md2 는 다른 파일", was, now)).isEqualTo("a_v1.7.md2 는 다른 파일");
        assertThat(line("", was, now)).isEmpty();
        assertThat(line(null, was, now)).isNull();
    }
}
