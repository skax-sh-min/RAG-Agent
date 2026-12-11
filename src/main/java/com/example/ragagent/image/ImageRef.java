package com.example.ragagent.image;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 문서 이미지 링크 하나 — 본문 마커 {@code [이미지: …]} 와 {@code image_paths} 메타데이터에 실리는 경로 문자열의 해석.
 *
 * <p><b>위치는 링크의 모양이 말한다</b>(별도 컬럼·메타데이터가 없다):
 * <ul>
 *   <li>{@code images/{dir}/{file}} — 디스크({@code {DATA_DIR}/images/{dir}/{file}}). 예전부터 쓰던 모양 그대로다.</li>
 *   <li>{@code images/db/{dir}/{file}} — DB({@code document_image} 의 ({@code dir}, {@code file}) 행).</li>
 * </ul>
 * 둘은 <b>조각 수</b>로 갈린다(2 대 3) — 디스크 쪽에 {@code db} 라는 폴더가 있어도 {@code images/db/x.png} 는 조각이 둘이라
 * 디스크다. 두 모양이 같은 {@code dir}·{@code file} 을 쓰므로 위치를 옮기는 일은 바이트 복사 + 링크의 {@code db/} 한 조각을
 * 넣거나 빼는 것이다({@link #withLocation}, {@link #relocateMarkers}, {@link #relocatePathList}). 화면은 링크 앞에
 * {@code /api/v1/} 을 붙여 부르므로 클라이언트는 위치를 몰라도 된다({@code /api/v1/images/db/…} 는 DB 에서 내려준다).
 *
 * <p>순수 클래스 — 파일·DB 를 보지 않는다. 실제로 있는지는 {@link ImageStorage} 가 본다.
 */
public record ImageRef(ImageLocation location, String dir, String file) {

    public static final String LOCAL_PREFIX = "images/";
    public static final String DB_PREFIX = "images/db/";

    /** DB 쪽 키는 우리가 만든 것뿐이라 좁게 받는다(imageId·추출 파일 이름). */
    private static final Pattern STRICT_SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}");

    /** 본문 마커 — {@code DocumentIndexer.IMAGE_MARKER} 와 같은 두 모양({@code [이미지: …]}, {@code [이미지(변환불가): …]}). */
    private static final Pattern MARKER = Pattern.compile("\\[이미지(?:\\([^)]*\\))?:[ \\t]*([^\\]]+?)[ \\t]*]");

    public ImageRef {
        if (location == null) throw new IllegalArgumentException("location");
        if (!validSegment(dir, location) || !validSegment(file, location)) {
            throw new IllegalArgumentException("잘못된 이미지 경로 조각: " + dir + "/" + file);
        }
    }

    public static ImageRef local(String dir, String file) {
        return new ImageRef(ImageLocation.LOCAL, dir, file);
    }

    public static ImageRef db(String dir, String file) {
        return new ImageRef(ImageLocation.DB, dir, file);
    }

    /**
     * 링크 문자열을 읽는다. 위의 두 모양이 아니거나 조각이 안전하지 않으면 비어 있다 — 호출자는 그 링크를 "없는 그림"으로
     * 다룬다(경로 탈출을 여기서 막는다: {@code ..}·역슬래시·빈 조각은 받지 않는다).
     */
    public static Optional<ImageRef> parse(String path) {
        if (path == null) return Optional.empty();
        String p = path.strip();
        if (!p.startsWith(LOCAL_PREFIX)) return Optional.empty();
        String[] parts = p.substring(LOCAL_PREFIX.length()).split("/", -1);
        try {
            if (parts.length == 3 && "db".equals(parts[0])) return Optional.of(db(parts[1], parts[2]));
            if (parts.length == 2) return Optional.of(local(parts[0], parts[1]));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** 링크 문자열 — 마커와 {@code image_paths} 에 쓰는 모양. */
    public String path() {
        return prefixOf(location) + dir + "/" + file;
    }

    /** 같은 그림을 다른 곳에 둘 때의 링크(같은 {@code dir}·{@code file}). */
    public ImageRef withLocation(ImageLocation target) {
        return target == location ? this : new ImageRef(target, dir, file);
    }

    /** 이 그림을 내려주는 주소 — 화면들이 쓰는 규칙({@code "/api/v1/" + path})과 같다. */
    public String url() {
        return "/api/v1/" + path();
    }

    /** 본문 속 마커가 가리키는 그림들(읽을 수 없는 경로는 뺀다, 나온 순서). */
    public static List<ImageRef> markerRefs(String text) {
        List<ImageRef> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        Matcher m = MARKER.matcher(text);
        while (m.find()) parse(m.group(1)).ifPresent(out::add);
        return out;
    }

    /**
     * 본문 마커 가운데 {@code dir} 의 그림을 가리키는 것만 {@code target} 쪽 링크로 바꾼다 — 그 밖의 글자(설명·다른 문서의
     * 그림·마커 밖의 같은 문자열)는 그대로다. 이미 그쪽이면 바뀌지 않는다.
     */
    public static String relocateMarkers(String text, String dir, ImageLocation target) {
        if (text == null || text.isEmpty() || dir == null) return text;
        Matcher m = MARKER.matcher(text);
        StringBuilder out = null;
        int last = 0;
        while (m.find()) {
            Optional<ImageRef> ref = parse(m.group(1));
            if (ref.isEmpty() || !ref.get().dir().equals(dir) || ref.get().location() == target) continue;
            if (out == null) out = new StringBuilder(text.length() + 16);
            out.append(text, last, m.start(1)).append(ref.get().withLocation(target).path());
            last = m.end(1);
        }
        if (out == null) return text;
        return out.append(text, last, text.length()).toString();
    }

    /** {@code image_paths} 메타데이터(쉼표로 이은 링크)에서 {@code dir} 의 그림만 {@code target} 쪽으로. */
    public static String relocatePathList(String csv, String dir, ImageLocation target) {
        if (csv == null || csv.isBlank() || dir == null) return csv;
        String[] items = csv.split(",", -1);
        boolean changed = false;
        for (int i = 0; i < items.length; i++) {
            Optional<ImageRef> ref = parse(items[i]);
            if (ref.isPresent() && ref.get().dir().equals(dir) && ref.get().location() != target) {
                items[i] = ref.get().withLocation(target).path();
                changed = true;
            }
        }
        return changed ? String.join(",", items) : csv;
    }

    private static String prefixOf(ImageLocation location) {
        return location == ImageLocation.DB ? DB_PREFIX : LOCAL_PREFIX;
    }

    private static boolean validSegment(String s, ImageLocation location) {
        if (s == null || s.isEmpty() || s.length() > 255) return false;
        if (location == ImageLocation.DB) return STRICT_SEGMENT.matcher(s).matches();
        // 디스크 쪽은 옛 배치(images/{docId}/ — 파일 이름이 들어간다)를 위해 넓게 받되 탈출만 막는다.
        if (s.equals(".") || s.equals("..")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c < 0x20) return false;
        }
        return true;
    }
}
