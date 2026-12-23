package com.example.ragagent.service;

import com.example.ragagent.model.MetaKey;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 글자 없는 쪽이 든 PDF — 진짜 PDF 를 만들어 쪽 번호와 스캔 판정을 본다. */
class DocumentLoaderPdfPagesTest {

    private static final String LINE = "The server port is 8080 and the backup runs every night at three.";

    @TempDir Path dir;

    /** {@code texts} 의 쪽을 가진 PDF. 빈 글자는 글자 없는 쪽이다. */
    private Path pdf(String... texts) throws IOException {
        Path file = dir.resolve("doc.pdf");
        try (PDDocument doc = new PDDocument()) {
            for (String text : texts) {
                PDPage page = new PDPage(PDRectangle.A6);
                doc.addPage(page);
                if (text.isEmpty()) continue;
                try (PDPageContentStream out = new PDPageContentStream(doc, page)) {
                    out.beginText();
                    out.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 6);
                    out.newLineAtOffset(20, 300);
                    out.showText(text);
                    out.endText();
                }
            }
            doc.save(file.toFile());
        }
        return file;
    }

    private static DocumentLoaderService loader(OcrService ocr) {
        return new DocumentLoaderService(null, Optional.ofNullable(ocr));
    }

    @Test
    @DisplayName("글자 없는 쪽도 자리를 지킨다 — 뒤쪽 번호가 당겨지지 않는다")
    void blankPagesKeepTheirPlace() throws IOException {
        List<Document> pages = loader(null).loadPdfPagesForConversion(pdf("one " + LINE, "", "three " + LINE, "", "five " + LINE)).pages();

        assertThat(pages).hasSize(5);
        assertThat(pages.get(1).getText()).isBlank();
        assertThat(pages.get(2).getText()).contains("three");
        assertThat(pages.get(3).getText()).isBlank();
        assertThat(pages.get(4).getText()).contains("five");
    }

    @Test
    @DisplayName("표지만 글자이고 나머지가 그림뿐인 PDF 는 스캔으로 본다. OCR 이 꺼져 있으면 MD 변환으로 보낸다")
    void imageOnlyPagesCountTowardsTheScanCheck() throws IOException {
        Path cover = pdf("cover " + LINE, "", "", "");

        assertThat(loader(mock(OcrService.class)).loadPdfPagesForConversion(cover).scanned()).isTrue();
        assertThat(loader(null).loadPdfPagesForConversion(cover).scanned()).isFalse();
        assertThat(loader(mock(OcrService.class)).loadPdfPagesForConversion(pdf("", "", "")).scanned()).isTrue();
        assertThat(loader(mock(OcrService.class)).loadPdfPagesForConversion(pdf(LINE, LINE, "")).scanned()).isFalse();
    }

    @Test
    @DisplayName("OCR — 읽은 쪽마다 진짜 쪽 번호를 싣고, 못 읽은 쪽은 원래 글자가 있으면 그것을 남긴다")
    void ocrKeepsRealPageNumbers() throws IOException {
        OcrService ocr = mock(OcrService.class);
        when(ocr.extractText(any())).thenReturn("", "두 번째 쪽", "", "네 번째 쪽");

        List<Document> docs = loader(ocr).load(pdf("cover " + LINE, "", "", ""));

        assertThat(docs).extracting(d -> d.getMetadata().get(MetaKey.PAGE_OR_SLIDE)).containsExactly(1, 2, 4);
        assertThat(docs.get(0).getText()).startsWith("cover");
        assertThat(docs.get(2).getText()).isEqualTo("네 번째 쪽");
        assertThat(docs).allMatch(d -> "ocr".equals(d.getMetadata().get(MetaKey.SOURCE_TYPE)));
    }
}
