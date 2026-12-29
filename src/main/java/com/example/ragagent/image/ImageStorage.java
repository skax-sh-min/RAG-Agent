package com.example.ragagent.image;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.config.SettingsKeys;
import com.example.ragagent.repository.DocumentImageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 문서 이미지의 저장소 — 디스크({@code {DATA_DIR}/images/})와 DB({@code document_image})를 링크 하나로 가린다.
 * <b>그림의 바이트를 읽는 모든 자리는 이 클래스를 지난다</b>: 화면에 내려주기({@code /api/v1/images/…}), 질문 시점 Vision
 * ({@code LazyVisionService}), 청크 편집의 설명 생성, 문서 내보내기, 재인덱싱 때의 "없는 그림 마커" 정리. 어느 쪽에서 읽을지는
 * 링크의 모양이 정한다({@link ImageRef}) — 그래서 한 문서 안에 두 곳의 그림이 섞여 있어도 된다.
 *
 * <p><b>새 그림을 어디에 둘지</b>는 {@link #defaultLocation()} — 관리자 설정 {@code image-storage}({@code /settings} 인덱싱 카드,
 * 핫 — 다음 업로드·재업로드부터)이고 기본은 {@code local}. 바꿔도 이미 인덱싱된 문서의 그림은 그대로다(링크가 위치를 품고 있다).
 *
 * <p><b>옮기기</b>(문서 하나의 그림 전부를 DB↔디스크로 — 문서 관리 화면의 「그림 위치」)는
 * {@code service.DocumentImageMoveService} 가 한다: ① {@link #copyDir} 로 바이트를 복사하고 ② 그 문서의 링크({@code dir} 이 같은 것)를
 * {@link ImageRef#relocateMarkers}/{@link ImageRef#relocatePathList} 로 바꿔 쓴 뒤 ③ 옛 쪽을 {@link #deleteDir(String, ImageLocation)}
 * 로 지운다 — 복사가 먼저라 중간에 실패해도 링크가 깨지지 않는다.
 */
@Service
public class ImageStorage {

    private static final Logger log = LoggerFactory.getLogger(ImageStorage.class);

    private final AppProperties props;
    /** {@code null} = DB 쪽 없음({@link #localOnly}) — DB 링크는 "없는 그림"이고 새 그림은 늘 디스크에. */
    private final DocumentImageRepository repo;
    private final String configured;

    public ImageStorage(AppProperties props, DocumentImageRepository repo,
                        @Value("${app.image-storage:local}") String configured) {
        this.props = props;
        this.repo = repo;
        this.configured = configured;
    }

    /** DB 없이 디스크만 — 이 클래스를 받지 못한 자리(단위 테스트가 직접 만든 인스턴스)의 대체. 예전 동작과 같다. */
    public static ImageStorage localOnly(AppProperties props) {
        return new ImageStorage(props, null, "local");
    }

    // ── 설정 ──────────────────────────────────────────────────────────────────

    /** 새로 인덱싱하는 문서의 그림을 둘 곳 — 화면의 값, 없으면 {@code app.image-storage}. DB 쪽이 없으면 늘 디스크. */
    public ImageLocation defaultLocation() {
        if (repo == null) return ImageLocation.LOCAL;
        return ImageLocation.parse(AppProperties.hotString(SettingsKeys.IMAGE_STORAGE, configured));
    }

    /** {@code /settings} 가 보여 줄 값({@code local}/{@code db}) — 오버라이드가 없을 때의 설정값까지 같은 규칙으로 읽는다. */
    public String effectiveSetting() {
        return ImageLocation.parse(AppProperties.hotString(SettingsKeys.IMAGE_STORAGE, configured)).value();
    }

    // ── 읽기 ──────────────────────────────────────────────────────────────────

    /** 링크가 가리키는 그림이 실제로 있는가. 읽을 수 없는 링크는 거짓. */
    public boolean exists(String path) {
        return ImageRef.parse(path).map(this::exists).orElse(false);
    }

    public boolean exists(ImageRef ref) {
        if (ref.location() == ImageLocation.DB) return repo != null && repo.exists(ref.dir(), ref.file());
        return localFile(ref).isPresent();
    }

    /** 그림의 바이트. 없거나 읽을 수 없으면 비어 있다(호출자는 "없는 그림"으로 다룬다). */
    public Optional<byte[]> read(String path) {
        return ImageRef.parse(path).flatMap(this::read);
    }

    public Optional<byte[]> read(ImageRef ref) {
        if (ref.location() == ImageLocation.DB) {
            return repo == null ? Optional.empty() : repo.find(ref.dir(), ref.file());
        }
        Optional<Path> file = localFile(ref);
        if (file.isEmpty()) return Optional.empty();
        try {
            return Optional.of(Files.readAllBytes(file.get()));
        } catch (IOException e) {
            log.warn("[IMAGE] 읽기 실패 {}: {}", ref.path(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 디스크 그림의 실제 파일 — {@code images/} 아래를 벗어나지 않고 일반 파일일 때만. DB 그림이면 비어 있다. */
    public Optional<Path> localFile(ImageRef ref) {
        if (ref.location() != ImageLocation.LOCAL) return Optional.empty();
        Path base = localRoot();
        Path p = base.resolve(ref.dir()).resolve(ref.file()).normalize();
        if (!p.startsWith(base) || !Files.isRegularFile(p)) return Optional.empty();
        return Optional.of(p);
    }

    // ── 쓰기 ──────────────────────────────────────────────────────────────────

    /**
     * 인덱싱이 임시 폴더에 뽑아 둔 그림({@code stagedDir} 의 파일들)을 {@code target} 쪽 {@code dir} 아래에 둔다. 이미 같은 이름이
     * 있으면 건너뛴다 — 내용이 같은 문서끼리 {@code dir} 을 나눠 쓰므로 남의 그림을 덮지 않는다. 같은 인덱싱에서 두 번 불려도
     * (registry 선기록 + 최종 게시) 결과가 같다.
     *
     * @return 새로 둔 파일 수
     */
    public int publish(Path stagedDir, String dir, ImageLocation target) throws IOException {
        if (stagedDir == null || !Files.isDirectory(stagedDir)) return 0;
        List<Path> files;
        try (Stream<Path> s = Files.list(stagedDir)) {
            files = s.filter(Files::isRegularFile).sorted().toList();
        }
        if (files.isEmpty()) return 0;
        int written = 0;
        if (target == ImageLocation.DB && repo != null) {
            for (Path f : files) {
                if (repo.insertIfAbsent(dir, f.getFileName().toString(), Files.readAllBytes(f))) written++;
            }
            return written;
        }
        Path destination = Files.createDirectories(localDir(dir));
        for (Path f : files) {
            try {
                Files.copy(f, destination.resolve(f.getFileName().toString()));
                written++;
            } catch (FileAlreadyExistsException ignored) {
                // 내용이 같은 원본이 같은 경로를 쓴다 — 다른 문서의 그림을 덮지 않는다.
            }
        }
        return written;
    }

    /**
     * {@code dir} 의 그림을 {@code from} 에서 {@code to} 로 <b>복사</b>한다(있으면 건너뜀, 원본은 지우지 않는다) — 문서 하나의 그림을
     * 옮기는 일의 첫 단계(클래스 설명). 같은 쪽이면 아무것도 하지 않는다.
     *
     * @return 새로 쓴 파일 수
     */
    public int copyDir(String dir, ImageLocation from, ImageLocation to) throws IOException {
        if (from == to) return 0;
        requireDb();
        List<String> names = fileNames(dir, from);
        if (to == ImageLocation.DB) {
            // 하나라도 DB 키로 받을 수 없는 이름이면 아무것도 쓰기 전에 멈춘다(IllegalArgumentException) — 반쯤 복사된 채 남지 않게.
            for (String name : names) ImageRef.db(dir, name);
        }
        int written = 0;
        if (from == ImageLocation.LOCAL) {
            Path src = localDir(dir);
            for (String name : names) {
                if (repo.insertIfAbsent(dir, name, Files.readAllBytes(src.resolve(name)))) written++;
            }
            return written;
        }
        Path destination = Files.createDirectories(localDir(dir));
        for (String name : names) {
            Path target = destination.resolve(name);
            if (Files.exists(target)) continue;
            Optional<byte[]> bytes = repo.find(dir, name);
            if (bytes.isEmpty()) continue;
            Files.write(target, bytes.get());
            written++;
        }
        return written;
    }

    /** {@code dir} 에 실제로 둔 그림 파일 이름들(이름순) — 한쪽만. 폴더·행이 없으면 빈 목록. */
    public List<String> fileNames(String dir, ImageLocation location) throws IOException {
        if (location == ImageLocation.DB) return repo == null ? List.of() : repo.fileNames(dir);
        Path src = localDir(dir);
        if (!Files.isDirectory(src)) return List.of();
        try (Stream<Path> s = Files.list(src)) {
            return s.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    /**
     * {@code dirs} 가운데 그림이 하나라도 저장된(디스크 또는 DB) 것 — 문서 목록이 「그림」 버튼을 켤지 정한다. DB 는 한 번의 조회,
     * 디스크는 폴더마다 첫 파일 하나만 본다.
     */
    public java.util.Set<String> dirsWithImages(java.util.Collection<String> dirs) {
        java.util.Set<String> out = new java.util.HashSet<>();
        java.util.Set<String> inDb = java.util.Set.of();
        if (repo != null) {
            try {
                inDb = repo.dirsWithImages();
            } catch (RuntimeException e) {
                log.warn("[IMAGE] DB 그림 폴더 조회 실패: {}", e.getMessage());
            }
        }
        for (String dir : dirs) {
            if (dir == null || dir.isBlank()) continue;
            if (inDb.contains(dir)) { out.add(dir); continue; }
            try {
                Path p = localDir(dir);
                if (!Files.isDirectory(p)) continue;
                try (Stream<Path> s = Files.list(p)) {
                    if (s.anyMatch(Files::isRegularFile)) out.add(dir);
                }
            } catch (IllegalArgumentException | IOException ignored) {
                // 읽을 수 없는 폴더 — 그림 없음으로 둔다.
            }
        }
        return out;
    }

    /** DB 쪽 저장소가 있는가 — 없으면({@link #localOnly}) DB 로 옮길 수 없다. */
    public boolean dbAvailable() {
        return repo != null;
    }

    /**
     * 있는 그림의 <b>내용만</b> 바꾼다 — 링크(이름·위치)는 그대로라 청크·임베딩·변환 MD 를 다시 만들 일이 없다(청크 편집의
     * 「붙여넣기로 내용 바꾸기」). 처음 바꿀 때 원래 내용을 {@code {DATA_DIR}/image-originals/{dir}/{file}} 에 한 번만 떠 둔다 —
     * 여러 번 바꿔도 남는 것은 문서에서 뽑은 원본이다(디스크 그림은 DB 백업에 없어 이것이 유일한 되돌릴 거리다). 디스크는 같은 폴더의
     * 임시 파일에 쓴 뒤 원자적 이동으로 덮는다.
     *
     * @throws IllegalArgumentException 그림이 없다
     */
    public void overwrite(ImageRef ref, byte[] content) throws IOException {
        Optional<byte[]> current = read(ref);
        if (current.isEmpty()) throw new IllegalArgumentException("바꿀 그림이 없습니다: " + ref.path());
        Path original = originalsRoot().resolve(ref.dir()).resolve(ref.file()).normalize();
        if (!original.startsWith(originalsRoot())) throw new IllegalArgumentException("잘못된 이미지 경로: " + ref.path());
        if (!Files.exists(original)) {
            Files.createDirectories(original.getParent());
            Files.write(original, current.get());
        }
        if (ref.location() == ImageLocation.DB) {
            requireDb();
            if (!repo.replaceContent(ref.dir(), ref.file(), content)) {
                throw new IllegalArgumentException("바꿀 그림이 없습니다: " + ref.path());
            }
            return;
        }
        Path target = localFile(ref).orElseThrow(() -> new IllegalArgumentException("바꿀 그림이 없습니다: " + ref.path()));
        Path tmp = target.resolveSibling(target.getFileName() + ".replacing");
        Files.write(tmp, content);
        try {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** {@link #overwrite} 가 떠 둔 원본이 있는가(위치와 무관 — {@code dir}·{@code file} 로만 찾는다). */
    public boolean hasOriginal(ImageRef ref) {
        return Files.isRegularFile(originalsRoot().resolve(ref.dir()).resolve(ref.file()).normalize());
    }

    /** 떠 둔 원본의 내용 — 앱에서 바꾼 적이 없으면 비어 있다. */
    public Optional<byte[]> original(ImageRef ref) {
        Path file = originalsRoot().resolve(ref.dir()).resolve(ref.file()).normalize();
        if (!file.startsWith(originalsRoot()) || !Files.isRegularFile(file)) return Optional.empty();
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (IOException e) {
            log.warn("[IMAGE] 떠 둔 원본을 읽지 못했다: {} — {}", ref.path(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 앱에서 바꾼 그림을 새 판으로 옮길 때 그 원본도 함께 — 이미 있으면 두고, 못 써도 그림은 그대로다. */
    public void saveOriginals(String dir, java.util.Map<String, byte[]> files) {
        files.forEach((file, content) -> {
            Path target = originalsRoot().resolve(dir).resolve(file).normalize();
            if (!target.startsWith(originalsRoot()) || Files.exists(target)) return;
            try {
                Files.createDirectories(target.getParent());
                Files.write(target, content);
            } catch (IOException e) {
                log.warn("[IMAGE] 원본을 떠 두지 못했다: {}/{} — {}", dir, file, e.getMessage());
            }
        });
    }

    /** {@code dir} 의 그림을 <b>양쪽 모두에서</b> 지운다 — 문서 삭제(그 {@code dir} 을 쓰는 마지막 문서일 때). 떠 둔 원본도 함께. */
    public void deleteDir(String dir) {
        deleteDir(dir, ImageLocation.LOCAL);
        deleteDir(dir, ImageLocation.DB);
        try {
            ImageRef.local(dir, "x");   // 조각 검사
            Path originals = originalsRoot().resolve(dir).normalize();
            if (originals.startsWith(originalsRoot()) && !originals.equals(originalsRoot())) deleteTree(originals);
        } catch (IllegalArgumentException ignored) {
            // 옛 배치의 이상한 dir — 원본을 떠 둔 적이 없다.
        }
    }

    /** {@code dir} 의 그림을 한쪽에서만 지운다 — 옮기기의 마지막 단계(클래스 설명). */
    public void deleteDir(String dir, ImageLocation location) {
        if (dir == null || dir.isBlank()) return;
        if (location == ImageLocation.DB) {
            if (repo == null) return;
            try {
                int n = repo.deleteDir(dir);
                if (n > 0) log.debug("[IMAGE] DB 이미지 삭제 dir={} ({}개)", dir, n);
            } catch (RuntimeException e) {
                log.warn("[IMAGE] DB 이미지 삭제 실패 dir={}: {}", dir, e.getMessage());
            }
            return;
        }
        Path target;
        try {
            target = localDir(dir);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        deleteTree(target);
    }

    private static void deleteTree(Path target) {
        if (!Files.exists(target)) return;
        try (Stream<Path> walk = Files.walk(target)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("[IMAGE] 이미지 삭제 실패 {}: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("[IMAGE] 이미지 폴더 삭제 실패 {}: {}", target, e.getMessage());
        }
    }

    /** DB 에 둔 그림 전체의 바이트 수(DB 쪽이 없으면 0) — 저장 공간 상한이 센다. */
    public long dbBytes() {
        if (repo == null) return 0L;
        try {
            return repo.totalBytes();
        } catch (RuntimeException e) {
            log.warn("[IMAGE] DB 이미지 크기 합계 실패: {}", e.getMessage());
            return 0L;
        }
    }

    /**
     * 파일 경로가 필요한 소비자(문서 내보내기의 ZIP·DOCX 렌더러)를 위한 범위 — 디스크 그림은 제 파일을, DB 그림은 임시 폴더에
     * 써 둔 사본을 돌려준다. {@code close()} 가 그 임시 폴더를 지운다.
     */
    public Materializer materializer() {
        return new Materializer();
    }

    public final class Materializer implements AutoCloseable {
        private Path tempDir;

        private Materializer() {}

        /** 링크의 그림이 든 파일, 없으면 {@code null}. DB 그림은 {@code 임시폴더/{dir}/{file}} — 파일 이름이 원래와 같다. */
        public Path resolve(String path) {
            Optional<ImageRef> ref = ImageRef.parse(path);
            if (ref.isEmpty()) return null;
            if (ref.get().location() == ImageLocation.LOCAL) return localFile(ref.get()).orElse(null);
            Optional<byte[]> bytes = read(ref.get());
            if (bytes.isEmpty()) return null;
            try {
                if (tempDir == null) tempDir = Files.createTempDirectory("rag-images-");
                Path dir = Files.createDirectories(tempDir.resolve(ref.get().dir()));
                Path file = dir.resolve(ref.get().file());
                if (!Files.exists(file)) Files.write(file, bytes.get());
                return file;
            } catch (IOException e) {
                log.warn("[IMAGE] 임시 사본 쓰기 실패 {}: {}", path, e.getMessage());
                return null;
            }
        }

        @Override
        public void close() {
            if (tempDir == null) return;
            try (Stream<Path> walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 임시 폴더 — OS 가 언젠가 치운다.
                    }
                });
            } catch (IOException ignored) {
                // 위와 같다.
            }
        }
    }

    // ── 내부 ──────────────────────────────────────────────────────────────────

    private Path originalsRoot() {
        return Path.of(props.dataDir()).toAbsolutePath().normalize().resolve("image-originals");
    }

    private Path localRoot() {
        return Path.of(props.dataDir()).toAbsolutePath().normalize().resolve("images");
    }

    /** {@code images/{dir}} — 조각이 안전하지 않거나 {@code images/} 를 벗어나면 {@link IllegalArgumentException}. */
    private Path localDir(String dir) {
        ImageRef.local(dir, "x");   // 조각 검사
        Path root = localRoot();
        Path p = root.resolve(dir).normalize();
        if (!p.startsWith(root) || p.equals(root)) throw new IllegalArgumentException("잘못된 이미지 폴더: " + dir);
        return p;
    }

    private void requireDb() {
        if (repo == null) throw new IllegalStateException("DB 이미지 저장소가 없습니다");
    }
}
