package com.example.ragagent.ingestion;

import com.example.ragagent.exception.UnsupportedFileTypeException;
import com.example.ragagent.export.ExportStamp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 사람이 올린 TXT·MD 를 읽는 자리. 앱이 스스로 쓴 파일(변환 MD)은 늘 UTF-8 이라 {@code Files.readString} 을 그대로 쓴다.
 *
 * <p>한국어 Windows 의 메모장·업무 프로그램은 아직 MS949(CP949)로 저장하는 일이 많다. {@code Files.readString} 은 그런 파일에서
 * {@code MalformedInputException: Input length = 1} 을 던져, 화면에는 그 뜻 모를 문구만 남았다.
 */
public final class TextFiles {

    private static final Charset KOREAN = Charset.forName("MS949");

    /** 색인할 글 — 이 앱에서 내보낸 파일이면 첫 줄({@link ExportStamp})을 뗀다. 줄 번호를 사람에게 보이는 자리는 파일과 어긋나지 않게 {@link #read} 를 쓴다. */
    public static String content(Path path) throws IOException {
        return ExportStamp.strip(read(path));
    }

    /** BOM 이 있으면 그 인코딩으로(BOM 은 뗀다 — 남기면 첫 줄의 {@code #} 이 제목이 아니게 된다), 없으면 UTF-8, 아니면 MS949. */
    public static String read(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) return decode(bytes, 3, StandardCharsets.UTF_8, path);
        if (startsWith(bytes, 0xFF, 0xFE)) return decode(bytes, 2, StandardCharsets.UTF_16LE, path);
        if (startsWith(bytes, 0xFE, 0xFF)) return decode(bytes, 2, StandardCharsets.UTF_16BE, path);
        return decode(bytes, 0, null, path);
    }

    /** UTF-16 파일의 표지(BOM)로 시작하는가 — 0 바이트가 섞여 있어도 글이다. */
    public static boolean hasUtf16Mark(byte[] head) {
        return startsWith(head, 0xFF, 0xFE) || startsWith(head, 0xFE, 0xFF);
    }

    private static String decode(byte[] bytes, int from, Charset marked, Path path) {
        for (Charset charset : marked != null ? List.of(marked) : List.of(StandardCharsets.UTF_8, KOREAN)) {
            try {
                // 틀린 바이트를 '?' 로 바꾸며 넘어가지 않는다 — 깨진 글이 조용히 색인되는 것보다 거절이 낫다.
                return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, from, bytes.length - from)).toString();
            } catch (CharacterCodingException ignored) {
                // 다음 인코딩으로
            }
        }
        throw new UnsupportedFileTypeException("글자 인코딩을 알 수 없습니다: " + path.getFileName() + " — UTF-8 로 저장한 뒤 다시 올려 주세요");
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if ((bytes[i] & 0xFF) != prefix[i]) return false;
        return true;
    }

    private TextFiles() {}
}
