package com.example.ragagent.ingestion;

import com.example.ragagent.security.FileTypeDetector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TextFilesTest {

    private static final String TEXT = "# 설치 안내\n서버 포트는 8080 입니다. 똠방각하";

    @TempDir
    Path dir;

    private Path file(String mark, Charset charset) throws Exception {
        Path f = dir.resolve("a.md");
        Files.write(f, (mark + TEXT).getBytes(charset));
        return f;
    }

    @Test
    @DisplayName("UTF-8 · MS949 · UTF-16 어느 쪽으로 저장했든 같은 글로 읽고, 앞의 BOM 은 뗀다")
    void readsTheEncodingsPeopleActuallyUse() throws Exception {
        assertThat(TextFiles.read(file("", StandardCharsets.UTF_8))).isEqualTo(TEXT);
        assertThat(TextFiles.read(file("\uFEFF", StandardCharsets.UTF_8))).isEqualTo(TEXT);
        assertThat(TextFiles.read(file("", Charset.forName("MS949")))).isEqualTo(TEXT);
        Path utf16 = file("\uFEFF", StandardCharsets.UTF_16LE);
        assertThat(TextFiles.read(utf16)).isEqualTo(TEXT);
        assertThat(FileTypeDetector.matches(utf16, ".md")).isTrue();
    }

    @Test
    @DisplayName("어느 것도 아니면 무엇을 해야 하는지 말하며 거절한다")
    void refusesWhatItCannotRead() throws Exception {
        Path f = dir.resolve("깨짐.txt");
        Files.write(f, new byte[]{'a', (byte) 0xFF, (byte) 0xFF, 'b'});
        assertThatThrownBy(() -> TextFiles.read(f)).hasMessageContaining("UTF-8 로 저장").hasMessageContaining("깨짐.txt");
    }
}
