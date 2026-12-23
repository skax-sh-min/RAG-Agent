package com.example.ragagent.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentVersionTest {

    @Test
    @DisplayName("한글·공백이 든 이름도 그대로 쓰고, 비면 latest, 앞뒤 공백과 유니코드 표기만 맞춘다")
    void keepsTheName() {
        for (String v : List.of("latest", "1.0", "개발", "v1.0 (초안)", "2026-12 배포본")) assertThat(DocumentVersion.of(v)).isEqualTo(v);
        assertThat(DocumentVersion.of(null)).isEqualTo("latest");
        assertThat(DocumentVersion.of("  ")).isEqualTo("latest");
        assertThat(DocumentVersion.of(" 1.0 ")).isEqualTo("1.0");
        assertThat(DocumentVersion.of(Normalizer.normalize("개발", Normalizer.Form.NFD))).isEqualTo("개발");
    }

    @Test
    @DisplayName("앱이 쓰는 이름·너무 긴 이름·따옴표나 경로 글자가 든 이름은 거절한다")
    void refuses() {
        for (String v : List.of("curated", "Curated", "가".repeat(51), "a\"b", "a'b", "<b>", "../x", "a/b", "a\nb")) {
            assertThatThrownBy(() -> DocumentVersion.of(v)).as(v).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
