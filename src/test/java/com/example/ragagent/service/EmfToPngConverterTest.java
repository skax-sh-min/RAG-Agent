package com.example.ragagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;

class EmfToPngConverterTest {

    private final EmfToPngConverter converter = new EmfToPngConverter();

    @Test
    @DisplayName("진짜 EMF(Windows 가 만든 테두리 + 'Port 8080')를 PNG 로 — 흰 바탕에 검은 그림이 남는다")
    void convertsARealEmf() throws Exception {
        byte[] emf;
        try (InputStream in = getClass().getResourceAsStream("/emf/port-8080.emf")) {
            emf = in.readAllBytes();
        }

        BufferedImage png = ImageIO.read(new ByteArrayInputStream(converter.convert(emf).orElseThrow()));

        assertThat(png.getWidth()).isGreaterThan(300);
        long dark = 0, white = 0;
        for (int y = 0; y < png.getHeight(); y++) {
            for (int x = 0; x < png.getWidth(); x++) {
                int v = png.getRGB(x, y) & 0xFF;
                if (v < 80) dark++;
                if (v > 250) white++;
            }
        }
        assertThat(dark).as("그려진 선과 글자").isGreaterThan(500);
        assertThat(white).isGreaterThan(dark);
    }

    @Test
    @DisplayName("EMF 가 아니면 빈 값, 아주 큰 그림은 배율을 낮춰 상한 안에서 그린다")
    void refusesAndLimits() {
        assertThat(converter.convert("not an emf".getBytes())).isEmpty();
        assertThat(converter.convert(new byte[0])).isEmpty();
        assertThat(EmfToPngConverter.scaleFor(400, 200)).isEqualTo(2.0);
        double s = EmfToPngConverter.scaleFor(50_000, 40_000);
        assertThat(50_000 * s * 40_000 * s).isLessThanOrEqualTo(EmfToPngConverter.MAX_PIXELS * 1.001);
        assertThat(EmfToPngConverter.scaleFor(0, 100)).isZero();
    }
}
