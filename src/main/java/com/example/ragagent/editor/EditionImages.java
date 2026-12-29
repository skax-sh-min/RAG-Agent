package com.example.ragagent.editor;

import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.service.ChunkImageEditor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 두 판의 그림을 <b>내용</b>으로 잇는다 — 경로에는 원본 파일의 해시가 들어 있어 새 파일이면 모두 달라진다. 견주고 계획을 세우는 동안은 이전 판의 경로로 쓰고
 * ({@link #toBase}), 저장할 글에서 새 문서의 경로로 바꾼다({@link #toNew}).
 */
final class EditionImages {

    private final ImageStorage storage;
    private final Path staged;
    private final String imageId;
    private final ImageLocation target;

    private final Map<String, String> content = new HashMap<>();        // 경로 → 내용의 해시
    private final Map<String, String> before = new HashMap<>();         // 새 경로 → 이전 경로
    private final Map<String, String> after = new HashMap<>();          // 이전 경로 → 새 경로
    private final Map<String, String> descriptions = new HashMap<>();   // 이전 경로 → 지금 MD 의 설명
    private final Map<String, byte[]> originals = new LinkedHashMap<>();

    /**
     * @param staged    새 원본에서 꺼낸 그림이 있는 폴더(이름이 {@code imageId})
     * @param target    새 문서의 그림을 둘 곳
     * @param extracted 견주려고 이전 원본을 다시 변환하며 꺼낸 그림의 폴더, 그러지 않았으면 {@code null}
     */
    EditionImages(ImageStorage storage, Path staged, String imageId, ImageLocation target, Path extracted, String oldRaw, String current, String newRaw) {
        this.storage = storage;
        this.staged = staged;
        this.imageId = imageId;
        this.target = target;
        Map<String, String> byContent = new HashMap<>();
        // 지금 MD 의 경로가 먼저다 — 같은 그림이면 그쪽 이름을 쓴다
        for (String text : List.of(current, oldRaw)) {
            for (ImageRef ref : ImageRef.markerRefs(text)) {
                if (content.containsKey(ref.path())) continue;
                Path again = extracted == null || text.equals(current) ? null : extracted.resolve(ref.file());
                String hash = (again != null && Files.isRegularFile(again) ? Optional.of(bytes(again)) : storage.original(ref).or(() -> storage.read(ref)))
                        .map(EditionImages::sha256).orElse(null);
                if (hash == null) continue;
                content.put(ref.path(), hash);
                byContent.putIfAbsent(hash, ref.path());
            }
        }
        for (ImageRef ref : ImageRef.markerRefs(newRaw)) {
            Path file = staged.resolve(ref.file());
            if (content.containsKey(ref.path()) || !ref.dir().equals(imageId) || !Files.isRegularFile(file)) continue;
            String hash = sha256(bytes(file));
            content.put(ref.path(), hash);
            String old = byContent.get(hash);
            if (old != null) before.put(ref.path(), old);
            for (Map.Entry<String, String> e : content.entrySet()) if (e.getValue().equals(hash)) after.putIfAbsent(e.getKey(), stored(ref.file()));
        }
        for (ChunkImageEditor.Marker m : ChunkImageEditor.markers(current)) if (m.hasDescription()) descriptions.putIfAbsent(m.path(), m.description());
    }

    /** 견줄 때 쓰는 그림의 이름 — 내용을 읽지 못한 그림은 파일 이름으로 견준다. */
    String key(String path) {
        String hash = content.get(path);
        if (hash != null) return hash;
        return ImageRef.parse(path).map(ImageRef::file).orElse(path);
    }

    /** 새 원본의 글에 이전 판이 갖고 있던 그림 설명을 붙인다 — 같은 그림을 다시 설명시키지 않는다. */
    String described(String text) {
        String out = text;
        List<ChunkImageEditor.Marker> markers = ChunkImageEditor.markers(text);
        for (int i = markers.size() - 1; i >= 0; i--) {
            String known = descriptions.get(before.getOrDefault(markers.get(i).path(), markers.get(i).path()));
            if (known != null && !markers.get(i).hasDescription()) out = ChunkImageEditor.setDescription(out, i, known);
        }
        return out;
    }

    /** 새 그림 경로를 이전 판의 같은 그림으로 — 이전 판에 없던 그림은 그대로다. */
    String toBase(String text) {
        return replaced(text, before);
    }

    /** 이전 판의 그림 경로를 새 문서의 것으로. */
    String toNew(String text) {
        return ImageRef.relocateMarkers(replaced(text, after), imageId, target);
    }

    /** {@link #toNew} 를 {@code image_paths} 메타데이터에. */
    String listToNew(String csv) {
        if (csv == null || csv.isBlank()) return csv;
        String[] items = csv.split(",");
        for (int i = 0; i < items.length; i++) items[i] = after.getOrDefault(items[i].strip(), items[i].strip());
        return ImageRef.relocatePathList(String.join(",", items), imageId, target);
    }

    /**
     * 새 문서가 쓰는데 새 원본에는 없는 이전 판의 그림을 새 문서의 것으로 옮겨 담고, 앱에서 내용을 바꾼 그림은 바꾼 내용을 담는다. 이전 판을 지워도 새 문서의
     * 그림이 남아야 한다.
     *
     * @param dir  이전 문서의 그림 폴더
     * @param text 새 문서의 글(이전 판의 경로)
     */
    void bring(String dir, String text) throws IOException {
        if (dir.equals(imageId)) return;            // 같은 원본 파일 — 그림 폴더도 같다
        for (ImageRef ref : ImageRef.markerRefs(text)) {
            if (!ref.dir().equals(dir)) continue;
            String mapped = after.get(ref.path());
            Optional<byte[]> original = storage.original(ref);
            if (mapped != null && original.isEmpty()) continue;
            Optional<byte[]> now = storage.read(ref);
            if (now.isEmpty()) continue;
            String file = mapped != null ? mapped.substring(mapped.lastIndexOf('/') + 1) : ref.file();
            if (mapped == null) {
                if (Files.exists(staged.resolve(file))) file = dir + "_" + file;
                after.put(ref.path(), stored(file));
            }
            Files.createDirectories(staged);
            Files.write(staged.resolve(file), now.get());
            if (original.isPresent()) originals.put(file, original.get());
        }
    }

    Map<String, byte[]> originals() {
        return originals;
    }

    private String stored(String file) {
        return new ImageRef(target, imageId, file).path();
    }

    private static String replaced(String text, Map<String, String> paths) {
        if (text == null || paths.isEmpty()) return text;
        StringBuilder out = new StringBuilder(text);
        List<ChunkImageEditor.Marker> markers = ChunkImageEditor.markers(text);
        for (int i = markers.size() - 1; i >= 0; i--) {
            ChunkImageEditor.Marker m = markers.get(i);
            String to = paths.get(m.path());
            if (to == null) continue;
            int at = text.indexOf(m.path(), m.start());
            out.replace(at, at + m.path().length(), to);
        }
        return out.toString();
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
