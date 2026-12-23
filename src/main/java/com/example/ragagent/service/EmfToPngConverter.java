package com.example.ragagent.service;

import org.apache.poi.hemf.usermodel.HemfPicture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Dimension2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Optional;

/**
 * DOCX 의 EMF 그림을 PNG 로 — POI 의 HEMF 로 그린다(추가 설치 없음).
 * {@code app.image-description.docx-emf-convert=true}(기본)일 때만 등록된다.
 *
 * <p>예전에는 Batik 의 {@code WMFTranscoder} 를 썼는데 그것은 이름 그대로 <b>WMF 만</b> 읽는다. EMF 는 형식이 달라 한 장도 변환되지 않았고,
 * 실패는 "변환불가" 마커로만 남았다.
 */
@Component
@ConditionalOnProperty(name = "app.image-description.docx-emf-convert", havingValue = "true")
public class EmfToPngConverter {

    private static final Logger log = LoggerFactory.getLogger(EmfToPngConverter.class);

    /** 벡터 그림이라 원래 크기(72 DPI)로 그리면 글자가 뭉갠다. */
    private static final double SCALE = 2.0;
    /** 크기는 문서가 정한다 — 이 넓이를 넘으면 배율을 낮춘다(한 장이 메모리를 다 쓰지 않게). */
    static final long MAX_PIXELS = 16_000_000L;

    /** @return PNG, 읽을 수 없는 그림이면 빈 값 */
    public Optional<byte[]> convert(byte[] emfBytes) {
        try {
            HemfPicture picture = new HemfPicture(new ByteArrayInputStream(emfBytes));
            Dimension2D size = picture.getSize();
            double scale = scaleFor(size.getWidth(), size.getHeight());
            if (scale <= 0) return Optional.empty();
            int width = Math.max(1, (int) Math.round(size.getWidth() * scale)), height = Math.max(1, (int) Math.round(size.getHeight() * scale));

            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            try {
                g.setColor(Color.WHITE);        // 배경이 없는 그림 — 투명하게 두면 어두운 화면에서 검은 글자가 안 보인다
                g.fillRect(0, 0, width, height);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                picture.draw(g, new Rectangle2D.Double(0, 0, width, height));
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            return ImageIO.write(image, "png", png) ? Optional.of(png.toByteArray()) : Optional.empty();
        } catch (Exception | LinkageError | InternalError e) {      // 뒤의 둘은 글꼴 환경이 없는 서버(headless 컨테이너) — 업로드까지 막지 않는다
            log.warn("EMF to PNG conversion failed: {}", e.toString());
            return Optional.empty();
        }
    }

    /** 이 크기의 그림에 쓸 배율. 크기를 알 수 없으면 0. */
    static double scaleFor(double width, double height) {
        if (!(width > 0) || !(height > 0)) return 0;
        return Math.min(SCALE, Math.sqrt(MAX_PIXELS / (width * height)));
    }
}
