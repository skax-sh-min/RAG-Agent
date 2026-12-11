package com.example.ragagent.service;

import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.repository.DocumentImageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 청크 편집의 「붙여넣기로 내용 바꾸기」 — 문서 그림 파일의 <b>이름은 그대로</b> 두고 내용만 다른 그림(Windows 클립보드에서 붙여넣은
 * 화면 캡처 등)으로 바꾼다. 행의 ↔ 「교체」(새 파일을 {@code images/chunks/} 에 올려 마커를 바꾼다)와는 다른 동작이고 그쪽은 그대로다.
 *
 * <p>링크가 바뀌지 않으므로 청크 본문·임베딩·FTS·변환 MD·재사용 해시를 다시 만들 일이 없다. 대신 그 링크를 쓰는 모든 곳이 함께 바뀐다:
 * 내용이 같은 다른 문서(같은 {@code dir}), 그 그림을 썸네일로 단 과거 답변. 그래서 {@link #info} 가 그 범위를 먼저 알려 주고 화면이
 * 확인을 받는다.
 *
 * <p>규칙:
 * <ul>
 *   <li>대상은 <b>문서 그림</b>만({@code images/{imageId}/…}, {@code images/db/{imageId}/…}) — {@code images/chunks/}·
 *       {@code images/submissions/} 는 내용 해시가 파일 이름이라 내용을 바꾸면 이름이 거짓이 된다(그쪽은 ↔ 교체로).</li>
 *   <li>들어온 그림은 <b>원래 파일의 형식으로 바꿔</b> 저장한다(png·jpg·gif) — 클립보드는 거의 늘 PNG 인데 확장자와 내용이 다르면 DOCX
 *       내보내기가 그림 종류를 확장자로 판단해 깨진다. jpg 는 투명 부분을 흰 바탕으로 채운다. webp 는 JDK 로 쓸 수 없어 거절한다.</li>
 *   <li>크기는 지식 제안 그림과 같은 5MB, 디코딩 전에 픽셀 수(4천만)를 본다 — 작은 PNG 가 거대한 그림으로 풀리는 것을 막는다.
 *       저장 공간 상한도 지난다.</li>
 *   <li>그 링크의 그림 설명 캐시({@code image_descriptions})를 지운다. 청크 본문의 {@code [이미지 설명: …]} 은 본문 편집이라 화면이
 *       고친다(다시 생성하거나 지운다 — 저장·재인덱싱은 평소처럼).</li>
 *   <li>처음 바꿀 때 원본을 한 장 떠 둔다({@link ImageStorage#overwrite}).</li>
 * </ul>
 */
@Service
public class DocumentImageOverwriteService {

    private static final Logger log = LoggerFactory.getLogger(DocumentImageOverwriteService.class);

    /** 내용을 바꿀 수 있는 원래 형식 — JDK ImageIO 가 쓸 수 있는 것만. */
    private static final Set<String> WRITABLE = Set.of("png", "jpg", "jpeg", "gif");

    /** 내용 해시가 이름인 디렉터리 — 내용을 바꾸면 안 된다. */
    private static final Set<String> HASH_NAMED_DIRS = Set.of(CuratedImageStore.CHUNK_IMAGE_DIR, CuratedImageStore.IMAGE_DIR);

    /** 디코딩 전 픽셀 상한 — 문서 파싱의 상한({@code DocumentLoaderService.MAX_OCR_RENDER_PIXELS})과 같은 크기. */
    static final long MAX_PIXELS = 40_000_000L;

    private final ImageStorage imageStorage;
    private final DocRegistry docRegistry;
    private final DocumentImageRepository imageRepo;
    private final StorageQuotaService storageQuota;

    public DocumentImageOverwriteService(ImageStorage imageStorage, DocRegistry docRegistry,
                                         DocumentImageRepository imageRepo, StorageQuotaService storageQuota) {
        this.imageStorage = imageStorage;
        this.docRegistry = docRegistry;
        this.imageRepo = imageRepo;
        this.storageQuota = storageQuota;
    }

    /**
     * 바꾸기 전에 화면이 보여 줄 범위. {@code documents} 는 이 그림을 쓰는 문서의 파일명(내용이 같은 문서가 여럿이면 모두),
     * {@code answerRefs} 는 이 그림을 썸네일로 단 과거 답변 행 수, {@code hasOriginal} 은 이미 한 번 바꿔 원본을 떠 둔 상태인가.
     */
    public record Info(String path, String format, List<String> documents, int answerRefs, boolean hasOriginal) {}

    /** 이 링크가 내용을 바꿀 수 있는 문서 그림 모양인가(파일이 있는지는 보지 않는다) — 마커 목록의 버튼 표시용. */
    public static boolean isDocumentImage(String path) {
        Optional<ImageRef> ref = ImageRef.parse(path);
        return ref.isPresent() && !HASH_NAMED_DIRS.contains(ref.get().dir()) && WRITABLE.contains(extensionOf(ref.get().file()));
    }

    public Info info(String path) {
        ImageRef ref = requireDocumentImage(path);
        List<String> docs = docRegistry.docIdsByImageId(ref.dir()).stream().map(DocRegistry::filenameFromDocId).toList();
        return new Info(ref.path(), extensionOf(ref.file()), docs, imageRepo.countTurnImageRefs(ref.path()),
                imageStorage.hasOriginal(ref));
    }

    /**
     * {@code path} 그림의 내용을 {@code upload} 로 바꾼다(원래 형식으로 변환). 돌려주는 값은 저장한 바이트 수.
     *
     * @throws IllegalArgumentException     문서 그림이 아니거나 없다, 비었거나 너무 크다(→ 400)
     * @throws UnsupportedFileTypeException 그림으로 읽을 수 없거나 원래 형식으로 쓸 수 없다(→ 422)
     */
    public int overwrite(String path, byte[] upload) throws IOException {
        ImageRef ref = requireDocumentImage(path);
        if (upload == null || upload.length == 0) throw new IllegalArgumentException("그림이 비어 있습니다.");
        if (upload.length > CuratedImageStore.MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("그림이 너무 큽니다 (최대 " + (CuratedImageStore.MAX_IMAGE_BYTES / 1024 / 1024) + "MB).");
        }
        storageQuota.checkCanAccept(upload.length, ref.file());   // §6.15 — 바이트를 받는 모든 입구
        byte[] encoded = encodeAs(decode(upload), extensionOf(ref.file()));
        imageStorage.overwrite(ref, encoded);
        imageRepo.deleteDescription(ref.path());
        log.info("[IMAGE] 그림 내용 바꿈 {} ({} → {} bytes)", ref.path(), upload.length, encoded.length);
        return encoded.length;
    }

    // ── 내부 ────────────────────────────────────────────────────────────────

    private ImageRef requireDocumentImage(String path) {
        if (!isDocumentImage(path)) {
            throw new IllegalArgumentException("문서 그림(png·jpg·gif)만 내용을 바꿀 수 있습니다: " + path);
        }
        ImageRef ref = ImageRef.parse(path).orElseThrow();
        if (!imageStorage.exists(ref)) throw new IllegalArgumentException("그림 파일이 없습니다: " + path);
        return ref;
    }

    /** 픽셀 수를 먼저 읽고(디코딩 전) 상한 안일 때만 푼다. */
    static BufferedImage decode(byte[] bytes) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) throw new UnsupportedFileTypeException("그림으로 읽을 수 없는 내용입니다.");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_PIXELS) {
                    throw new IllegalArgumentException("그림이 너무 큽니다 (" + reader.getWidth(0) + "×" + reader.getHeight(0) + ").");
                }
                BufferedImage image = reader.read(0);
                if (image == null) throw new UnsupportedFileTypeException("그림으로 읽을 수 없는 내용입니다.");
                return image;
            } finally {
                reader.dispose();
            }
        }
    }

    /** 원래 파일의 형식으로 다시 쓴다. jpg 는 알파가 없어 흰 바탕에 그린다. */
    static byte[] encodeAs(BufferedImage image, String extension) throws IOException {
        String format = switch (extension) {
            case "jpg", "jpeg" -> "jpg";
            case "png" -> "png";
            case "gif" -> "gif";
            default -> throw new UnsupportedFileTypeException("이 형식으로는 쓸 수 없습니다: " + extension);
        };
        BufferedImage out = image;
        if ("jpg".equals(format) && (image.getColorModel().hasAlpha() || image.getType() != BufferedImage.TYPE_INT_RGB)) {
            out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, image.getWidth(), image.getHeight());
                g.drawImage(image, 0, 0, null);
            } finally {
                g.dispose();
            }
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (!ImageIO.write(out, format, buf)) throw new UnsupportedFileTypeException("이 형식으로는 쓸 수 없습니다: " + extension);
        return buf.toByteArray();
    }

    private static String extensionOf(String file) {
        int dot = file.lastIndexOf('.');
        return dot < 0 ? "" : file.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
