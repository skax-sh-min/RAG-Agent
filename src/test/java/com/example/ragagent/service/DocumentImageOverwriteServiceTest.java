package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.repository.DocumentImageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 문서 그림의 내용만 바꾸기 — 진짜 SQLite·임시 DATA_DIR. 형식 변환·원본 보관·설명 캐시·대상 제한을 본다. */
class DocumentImageOverwriteServiceTest {

    private static final String SHA = "abcd1234abcd1234ffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String DIR = "abcd1234abcd1234";

    @TempDir Path tmp;
    private Path dataDir;
    private JdbcTemplate jdbc;
    private DocRegistry registry;
    private DocumentImageRepository imageRepo;
    private ImageStorage storage;
    private StorageQuotaService quota;
    private DocumentImageOverwriteService service;

    @BeforeEach
    void setUp() throws Exception {
        dataDir = Files.createDirectories(tmp.resolve("data"));
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        jdbc = SqliteTestDatabase.open(tmp.resolve("memory.db"));
        registry = new DocRegistry(jdbc);
        imageRepo = new DocumentImageRepository(jdbc);
        storage = new ImageStorage(props, imageRepo, "local");
        quota = mock(StorageQuotaService.class);
        service = new DocumentImageOverwriteService(storage, registry, imageRepo, quota);

        Path images = Files.createDirectories(dataDir.resolve("images").resolve(DIR));
        Files.write(images.resolve("p1.png"), png(10, 10, Color.RED, false));
        Files.write(images.resolve("p2.jpg"), jpg(10, 10, Color.RED));
        registry.put("guide.docx_1111", DocRegistry.SHARED,
                new DocRegistry.DocRegistryEntry(SHA, "latest", "2026-12-01T00:00:00Z", 1, List.of("c1"), List.of(), 0, null));
    }

    private static byte[] png(int w, int h, Color color, boolean translucent) throws Exception {
        BufferedImage img = new BufferedImage(w, h, translucent ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        int argb = translucent ? (color.getRGB() & 0x00FFFFFF) | 0x80000000 : color.getRGB();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, argb);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] jpg(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, color.getRGB());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    private static Color pixel(byte[] bytes) throws Exception {
        return new Color(ImageIO.read(new ByteArrayInputStream(bytes)).getRGB(5, 5));
    }

    @Test
    @DisplayName("디스크 png: 이름 그대로 내용만 바뀌고, 원본은 한 번만 떠 두고, 설명 캐시를 지운다")
    void overwriteLocalPng() throws Exception {
        String path = "images/" + DIR + "/p1.png";
        jdbc.update("INSERT INTO image_descriptions (image_path, description) VALUES (?, '빨간 상자')", path);

        service.overwrite(path, png(20, 12, Color.BLUE, false));

        byte[] stored = Files.readAllBytes(dataDir.resolve(path));
        assertThat(pixel(stored)).isEqualTo(Color.BLUE);
        assertThat(ImageIO.read(new ByteArrayInputStream(stored)).getWidth()).isEqualTo(20);
        Path original = dataDir.resolve("image-originals").resolve(DIR).resolve("p1.png");
        assertThat(pixel(Files.readAllBytes(original))).isEqualTo(Color.RED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_descriptions", Integer.class)).isZero();
        verify(quota).checkCanAccept(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.eq("p1.png"));

        // 두 번째 바꾸기 — 떠 둔 것은 여전히 문서에서 뽑은 원본(빨강)
        service.overwrite(path, png(20, 12, Color.GREEN, false));
        assertThat(pixel(Files.readAllBytes(dataDir.resolve(path)))).isEqualTo(Color.GREEN);
        assertThat(pixel(Files.readAllBytes(original))).isEqualTo(Color.RED);
        assertThat(service.info(path).hasOriginal()).isTrue();
    }

    @Test
    @DisplayName("jpg 자리에 반투명 PNG 를 붙여넣으면 JPEG 로 바꿔(흰 바탕) 저장한다 — 확장자와 내용이 갈리지 않게")
    void convertsToOriginalFormat() throws Exception {
        String path = "images/" + DIR + "/p2.jpg";

        service.overwrite(path, png(10, 10, Color.BLUE, true));

        byte[] stored = Files.readAllBytes(dataDir.resolve(path));
        assertThat(stored[0] & 0xFF).isEqualTo(0xFF);
        assertThat(stored[1] & 0xFF).isEqualTo(0xD8);   // JPEG SOI
        Color c = pixel(stored);
        assertThat(c.getBlue()).isGreaterThan(200);
        assertThat(c.getRed()).isGreaterThan(90);         // 흰 바탕과 섞였다(검정 바탕이면 0 근처)
    }

    @Test
    @DisplayName("DB 그림: document_image 행의 내용만 바뀐다")
    void overwriteDbImage() throws Exception {
        imageRepo.insertIfAbsent(DIR, "p3.png", png(10, 10, Color.RED, false));
        String path = "images/db/" + DIR + "/p3.png";

        service.overwrite(path, png(10, 10, Color.BLUE, false));

        assertThat(pixel(storage.read(path).orElseThrow())).isEqualTo(Color.BLUE);
        assertThat(storage.hasOriginal(ImageRef.parse(path).orElseThrow())).isTrue();
    }

    @Test
    @DisplayName("info — 이 그림을 쓰는 문서(내용이 같은 문서 모두)와 썸네일로 단 답변 수")
    void info() {
        registry.put("guide-copy.docx_2222", DocRegistry.SHARED,
                new DocRegistry.DocRegistryEntry(SHA, "v2", "2026-12-01T00:00:00Z", 1, List.of("t1"), List.of(), 0, null));
        String path = "images/" + DIR + "/p1.png";
        jdbc.update("INSERT INTO turn_image_ref (turn_id, user_id, thread_id, image_ref) VALUES (1, 'u', 't', ?)", path);

        DocumentImageOverwriteService.Info info = service.info(path);

        assertThat(info.documents()).containsExactly("guide-copy.docx", "guide.docx");
        assertThat(info.answerRefs()).isEqualTo(1);
        assertThat(info.format()).isEqualTo("png");
        assertThat(info.hasOriginal()).isFalse();
    }

    @Test
    @DisplayName("대상 제한 — 내용 해시가 이름인 chunks/submissions, webp, 없는 파일은 거절")
    void rejectsNonDocumentImages() throws Exception {
        Files.createDirectories(dataDir.resolve("images/chunks"));
        Files.write(dataDir.resolve("images/chunks/aaaa.png"), png(4, 4, Color.RED, false));
        byte[] pasted = png(4, 4, Color.BLUE, false);

        assertThat(DocumentImageOverwriteService.isDocumentImage("images/chunks/aaaa.png")).isFalse();
        assertThat(DocumentImageOverwriteService.isDocumentImage("images/" + DIR + "/x.webp")).isFalse();
        assertThat(DocumentImageOverwriteService.isDocumentImage("images/db/" + DIR + "/x.gif")).isTrue();
        assertThatThrownBy(() -> service.overwrite("images/chunks/aaaa.png", pasted)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.overwrite("images/" + DIR + "/none.png", pasted)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.overwrite("images/" + DIR + "/p1.png", new byte[]{1, 2, 3}))
                .isInstanceOf(UnsupportedFileTypeException.class);
        assertThat(pixel(Files.readAllBytes(dataDir.resolve("images/" + DIR + "/p1.png")))).isEqualTo(Color.RED);
    }

    @Test
    @DisplayName("픽셀 수가 상한을 넘으면 디코딩하기 전에 거절한다(작은 파일이 거대한 그림으로 풀리는 것)")
    void rejectsHugeDimensionsBeforeDecoding() {
        byte[] bomb = pngHeaderOnly(10_000, 10_000);   // 1억 픽셀을 주장하는 수백 바이트
        assertThatThrownBy(() -> service.overwrite("images/" + DIR + "/p1.png", bomb))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10000×10000");
    }

    @Test
    @DisplayName("문서 삭제(deleteDir)는 떠 둔 원본도 지운다")
    void deleteDirRemovesOriginals() throws Exception {
        service.overwrite("images/" + DIR + "/p1.png", png(4, 4, Color.BLUE, false));
        assertThat(dataDir.resolve("image-originals").resolve(DIR)).exists();

        storage.deleteDir(DIR);

        assertThat(dataDir.resolve("image-originals").resolve(DIR)).doesNotExist();
    }

    /** IHDR 만 진짜인 PNG — 리더는 크기를 머리에서 읽는다. */
    private static byte[] pngHeaderOnly(int w, int h) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        byte[] ihdr = java.nio.ByteBuffer.allocate(13).putInt(w).putInt(h).put((byte) 8).put((byte) 2)
                .put((byte) 0).put((byte) 0).put((byte) 0).array();
        chunk(out, "IHDR", ihdr);
        chunk(out, "IDAT", new byte[]{0x78, (byte) 0x9c, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01});
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.writeBytes(t);
        out.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
