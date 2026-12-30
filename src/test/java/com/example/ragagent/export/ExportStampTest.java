package com.example.ragagent.export;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class ExportStampTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    @Test
    @DisplayName("이름 · 버전 · 판 · 날짜 — 버전이 하나뿐이거나 판을 적지 않았으면 그 자리를 비운다")
    void of() {
        assertThat(ExportStamp.of("개발가이드", "9.0", "v1.7", DAY)).isEqualTo("개발가이드 (9.0) · v1.7 · 2026-12-29 내보냄");
        assertThat(ExportStamp.of("개발가이드", null, null, DAY)).isEqualTo("개발가이드 · 2026-12-29 내보냄");
        assertThat(ExportStamp.of(" 줄이\n바뀐 이름 ", null, " ", DAY)).isEqualTo("줄이 바뀐 이름 · 2026-12-29 내보냄");
    }

    @Test
    @DisplayName("다시 올린 파일에서는 첫 줄만 걷는다 — MD 의 인용 표시, 윈도우 줄바꿈, BOM 이 있어도")
    void strip() {
        String stamp = ExportStamp.of("개발 · 가이드", "9.0", "v1.7", DAY);
        assertThat(ExportStamp.strip("> " + stamp + "\n\n# 제목\n본문")).isEqualTo("# 제목\n본문");
        assertThat(ExportStamp.strip(stamp + "\r\n\r\n제목\r\n본문")).isEqualTo("제목\r\n본문");
        assertThat(ExportStamp.strip("\uFEFF" + stamp)).isEmpty();
        assertThat(ExportStamp.strip("> " + stamp + "\n\n> " + stamp + "\n본문")).as("한 줄만").isEqualTo("> " + stamp + "\n본문");
    }

    @ParameterizedTest
    @ValueSource(strings = {"# 제목\n본문", "> 인용한 글\n본문", "", "머리말\n가이드 · 2026-12-29 내보냄\n본문", "2026-12-29 내보냄 목록\n본문", "가이드 · 2026-12-29 내보냄 기록을 본다\n본문"})
    @DisplayName("우리가 적은 줄이 아니면 그대로 둔다")
    void leavesOtherTextAlone(String text) {
        assertThat(ExportStamp.strip(text)).isEqualTo(text);
    }
}
