package com.example.ragagent.ingestion;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.repository.DocVersionRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 버전을 옮길 때의 원본 파일 (DOCUMENT_VERSION_DESIGN §4.3). 버전마다 원본 폴더가 다르고 파일은 DB 트랜잭션에 들어갈 수 없어, 셋으로 나눈다.
 *
 * <ol>
 *   <li>{@link #stage} — 새 폴더 안의 {@code .moving/} 에 사본을 둔다. 동기화는 폴더 바로 아래의 파일만 보므로 문서로 알지 않는다.</li>
 *   <li>(호출자가 DB 를 한 트랜잭션으로 바꾼다)</li>
 *   <li>{@link #finish} — 사본을 제자리로 옮기고 옛 파일을 지운다.</li>
 * </ol>
 *
 * 도중에 앱이 멈추면 기동할 때 {@link #recover} 가 {@code .moving/} 의 기록과 DB 를 견주어 마저 하거나 되돌린다 — DB 가 이미 새 버전이면 마저 하고,
 * 아니면 사본을 지운다.
 */
@Component
public class VersionFolderMover {

    private static final Logger log = LoggerFactory.getLogger(VersionFolderMover.class);
    static final String STAGING = ".moving";
    static final String MANIFEST = "manifest.json";
    private static final List<String> CONVERTED = List.of(".md", "_corrected.md", "_imported.md");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * @param whole     버전 전체의 이름 바꾸기인가 — DB 가 바뀌었는지를 문서가 아니라 버전 목록으로 가린다(문서 없이 파일만 있는 버전도 있다)
     * @param copy      버전 복사인가 — 옛 파일을 지우지 않는다. 이 칸이 없던 때의 기록은 {@code null}. {@code docIds} 는 사본의 문서 id 다
     * @param rootFiles {@code files} 가운데 원본이 이 버전의 폴더가 아니라 문서 폴더 바로 아래에 있던 것({@link #sourceOf}) — 지울 옛 파일이 거기 있다
     */
    public record Manifest(String from, String to, boolean whole, List<String> docIds, List<String> files, List<String> rootFiles, Boolean copy) {
        boolean copies() {
            return Boolean.TRUE.equals(copy);
        }
    }

    /** @param leftover 지우지 못한 옛 파일 — 다음 기동에 다시 시도한다 */
    public record Finished(int files, List<String> leftover) {}

    private final Path documents;
    private final Path converted;
    private final DocRegistry docRegistry;
    private final DocVersionRepository versions;

    public VersionFolderMover(AppProperties props, DocRegistry docRegistry, DocVersionRepository versions) {
        this.documents = Path.of(props.dataDir()).resolve("documents");
        this.converted = Path.of(props.dataDir()).resolve("converted");
        this.docRegistry = docRegistry;
        this.versions = versions;
    }

    /** 이 버전의 원본 폴더 — {@code RagService.userDocumentsDir} 와 같은 규칙. */
    public Path folder(String version) {
        return DocumentIndexer.sourceFolder(documents, version);
    }

    /** 폴더 바로 아래의 파일, 이름(NFC) → 자리 — 숨김 파일과 폴더({@code backup/}·{@code versions/}·{@code .moving/})는 뺀다. */
    public Map<String, Path> filesIn(String version) {
        Path dir = folder(version);
        Map<String, Path> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && !nameOf(p).startsWith("."))
                    .forEach(p -> out.put(nameOf(p), p));
            return out;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * 이 문서의 원본이 실제로 있는 곳. 버전마다 폴더를 나누기 전에 올린 문서는 원본이 아직 문서 폴더 바로 아래에 있을 수 있다
     * ({@code DocumentIndexer.isLegacyDocumentId}).
     */
    public Optional<Path> sourceOf(String docId, DocRegistry.DocRegistryEntry entry) {
        String filename = DocRegistry.filenameFromDocId(docId);
        Optional<Path> own = find(folder(entry.version()), filename);
        if (own.isPresent() || !DocumentIndexer.isLegacyDocumentId(docId, entry.sha256())) return own;
        return find(documents, filename).filter(p -> entry.sha256().equals(DocumentIndexer.computeSha256(p)));
    }

    /** 이 버전의 폴더에 있지만 <b>다른 버전의 문서</b>가 원본으로 쓰는 파일인가 — 폴더를 나누기 전에 올린 문서. 버전 이름을 바꿀 때 데려가지 않는다. */
    public boolean belongsToAnotherVersion(String version, String filename) {
        if (!folder(version).equals(documents) || isUsedBy(documents, filename)) return false;
        return docRegistry.entries(DocRegistry.SHARED).stream().anyMatch(e -> DocRegistry.filenameFromDocId(e.getKey()).equals(filename)
                && DocumentIndexer.isLegacyDocumentId(e.getKey(), e.getValue().sha256())
                && find(folder(e.getValue().version()), filename).isEmpty());
    }

    /**
     * 옮길 파일의 사본을 새 폴더의 {@code .moving/} 에 둔다. 원본은 그대로다.
     *
     * @param sources 파일 이름(NFC) → 지금 있는 곳
     */
    public Manifest stage(String from, String to, boolean whole, List<String> docIds, Map<String, Path> sources) throws IOException {
        return stage(from, to, whole, docIds, sources, false);
    }

    /**
     * 버전 복사 — 원본의 사본을 {@code .moving/} 에 두고, 변환 MD 는 사본의 문서 id 로 바로 제자리에 둔다. 링크를 쓰지 않는다: 폴더의 원본을 그 자리에서 고치면
     * 두 버전이 함께 바뀐다.
     *
     * @param docIds 원래 문서 id → 사본의 문서 id
     */
    public Manifest stageCopy(String from, String to, Map<String, String> docIds, Map<String, Path> sources) throws IOException {
        Manifest m = stage(from, to, false, List.copyOf(docIds.values()), sources, true);
        for (Map.Entry<String, String> e : docIds.entrySet()) {
            for (String suffix : CONVERTED) {
                Path md = converted.resolve(e.getKey() + suffix);
                if (Files.isRegularFile(md)) Files.copy(md, converted.resolve(e.getValue() + suffix), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return m;
    }

    /** 복사하면 디스크에 더 드는 크기 — 원본과 변환 MD. 그림은 두 버전이 함께 쓴다. */
    public long sizeOf(java.util.Collection<String> docIds, java.util.Collection<Path> sources) {
        long sum = 0;
        for (Path p : sources) sum += sizeOf(p);
        for (String id : docIds) for (String suffix : CONVERTED) sum += sizeOf(converted.resolve(id + suffix));
        return sum;
    }

    private static long sizeOf(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.size(p) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    private Manifest stage(String from, String to, boolean whole, List<String> docIds, Map<String, Path> sources, boolean copies) throws IOException {
        Path staging = folder(to).resolve(STAGING);
        if (Files.exists(staging)) {                      // 앞선 옮기기가 옛 파일을 지우지 못하고 남긴 것
            recover(staging);
            if (Files.exists(staging)) throw new IOException("앞서 옮긴 문서의 옛 원본을 아직 지우지 못했습니다: " + folder(from));
        }
        Files.createDirectories(staging);
        Path fromFolder = folder(from);
        Manifest m = new Manifest(from, to, whole, List.copyOf(docIds), List.copyOf(sources.keySet()),
                sources.entrySet().stream().filter(e -> !e.getValue().getParent().equals(fromFolder)).map(Map.Entry::getKey).toList(), copies);
        // 기록을 사본보다 먼저 쓴다 — 기록이 없는 .moving/ 은 DB 를 건드리기 전에 멈춘 것이다.
        Files.writeString(staging.resolve(MANIFEST), MAPPER.writeValueAsString(m));
        for (Map.Entry<String, Path> e : sources.entrySet()) {
            Path copy = staging.resolve(e.getKey());
            if (copies) {
                Files.copy(e.getValue(), copy, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
                continue;
            }
            try {
                Files.createLink(copy, e.getValue());    // 같은 디스크면 자리도 시간도 들지 않는다
            } catch (IOException | UnsupportedOperationException noLink) {
                Files.copy(e.getValue(), copy, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return m;
    }

    /** 실패한 옮기기를 정리한다 — DB 가 바뀌었는지는 예외가 아니라 DB 에 물어 정한다(커밋한 뒤에 실패했을 수도 있다). */
    public void settle(String to) {
        Path staging = folder(to).resolve(STAGING);
        if (!Files.isDirectory(staging)) return;
        try {
            recover(staging);
        } catch (IOException | RuntimeException e) {
            log.warn("[VERSION] 옮기려던 사본을 정리하지 못했다(다음 기동에 다시 한다): {}", e.getMessage());
        }
    }

    /** 빈 버전을 지운 뒤 남은 빈 폴더. */
    public void removeFolderIfEmpty(String version) {
        deleteIfEmpty(folder(version));
    }

    /**
     * DB 가 바뀐 뒤 — 사본을 제자리로 옮기고 옛 파일을 지운다. 어느 파일에서 멈췄다 다시 불러도 이어진다. 지우지 못한 파일이 있으면 {@code .moving/} 의
     * 기록을 남겨 다음 기동이 다시 시도한다.
     */
    public Finished finish(Manifest m) throws IOException {
        Path to = folder(m.to()), from = folder(m.from()), staging = to.resolve(STAGING);
        List<String> leftover = new ArrayList<>();
        for (String name : m.files()) {
            Path staged = staging.resolve(name), target = to.resolve(name);
            if (Files.exists(staged)) Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
            if (m.copies() || !Files.exists(target)) continue;         // 사본도 제자리의 파일도 없다 — 옛 파일을 지우면 원본이 사라진다
            Path old = m.rootFiles().contains(name) ? documents : from;
            Path file = find(old, name).orElse(null);
            if (file == null || old.equals(to) || !sameContent(file, target) || isUsedBy(old, name)) continue;
            try {
                if (old.equals(documents)) giveCopiesToLegacyOwners(name, file);
                Files.delete(file);
            } catch (IOException e) {
                log.warn("[VERSION] 옛 원본을 지우지 못했다: {} — {}", file, e.getMessage());
                leftover.add(name);
            }
        }
        if (leftover.isEmpty()) {
            deleteTree(staging);
            deleteIfEmpty(from);
        }
        return new Finished(m.files().size(), List.copyOf(leftover));
    }

    /** 기동할 때 — 도중에 멈춘 옮기기를 마무리한다. 실패해도 기동을 막지 않는다. */
    @PostConstruct
    void recoverAll() {
        List<Path> folders = new ArrayList<>(List.of(documents));
        Path perVersion = documents.resolve("versions");
        if (Files.isDirectory(perVersion)) {
            try (Stream<Path> s = Files.list(perVersion)) {
                s.filter(Files::isDirectory).forEach(folders::add);
            } catch (IOException e) {
                log.warn("[VERSION] 버전 폴더를 읽지 못했다: {}", e.getMessage());
            }
        }
        for (Path dir : folders) {
            Path staging = dir.resolve(STAGING);
            if (!Files.isDirectory(staging)) continue;
            try {
                recover(staging);
            } catch (Exception e) {
                log.warn("[VERSION] 멈춘 옮기기를 마무리하지 못했다({}): {}", staging, e.getMessage());
            }
        }
    }

    private void recover(Path staging) throws IOException {
        Manifest m = null;
        try {
            m = MAPPER.readValue(Files.readString(staging.resolve(MANIFEST)), Manifest.class);
        } catch (IOException | RuntimeException e) {
            log.info("[VERSION] 기록이 없는 {} — DB 를 바꾸기 전에 멈췄다", staging);
        }
        if (m != null && folder(m.to()).resolve(STAGING).equals(staging) && committed(m)) {
            Finished f = finish(m);
            log.info("[VERSION] 멈췄던 옮기기를 마저 했다: '{}' → '{}' 파일 {}개, 남은 옛 파일 {}개", m.from(), m.to(), f.files(), f.leftover().size());
        } else {
            if (m != null && m.copies()) deleteConverted(m.docIds());
            deleteTree(staging);
            deleteIfEmpty(staging.getParent());
            log.info("[VERSION] 시작만 하고 멈춘 옮기기의 사본을 지웠다: {}", staging);
        }
    }

    /** 만들다 만 복사의 변환 MD — 등록된 문서의 것은 건드리지 않는다. */
    private void deleteConverted(List<String> docIds) throws IOException {
        for (String id : docIds) {
            if (docRegistry.findByDocId(id, DocRegistry.SHARED).isPresent()) continue;
            for (String suffix : CONVERTED) Files.deleteIfExists(converted.resolve(id + suffix));
        }
    }

    private boolean committed(Manifest m) {
        if (m.whole()) {
            Set<String> names = new HashSet<>();
            versions.findAll().forEach(r -> names.add(r.name()));
            return names.contains(m.to()) && !names.contains(m.from());
        }
        return m.docIds().stream().anyMatch(id -> docRegistry.findByDocId(id, DocRegistry.SHARED)
                .filter(e -> e.version().equals(m.to())).isPresent());
    }

    /** 이 폴더를 쓰는 버전에 아직 같은 이름의 문서가 있는가. */
    private boolean isUsedBy(Path dir, String filename) {
        return docRegistry.entries(DocRegistry.SHARED).stream().anyMatch(e ->
                DocRegistry.filenameFromDocId(e.getKey()).equals(filename) && folder(e.getValue().version()).equals(dir));
    }

    /**
     * 문서 폴더 바로 아래의 파일을 지우기 전에 — 폴더를 나누기 전에 올린 다른 버전의 문서가 이 파일을 원본으로 쓰고 있으면 그 버전의 폴더에 사본을 준다
     * ({@code RagService.deleteDocument} 와 같은 규칙). 안 그러면 그 버전의 다음 동기화가 문서를 지운다.
     */
    private void giveCopiesToLegacyOwners(String filename, Path file) throws IOException {
        for (Map.Entry<String, DocRegistry.DocRegistryEntry> e : docRegistry.entries(DocRegistry.SHARED)) {
            if (!DocRegistry.filenameFromDocId(e.getKey()).equals(filename)
                    || !DocumentIndexer.isLegacyDocumentId(e.getKey(), e.getValue().sha256())
                    || !e.getValue().sha256().equals(DocumentIndexer.computeSha256(file))) continue;
            Path own = folder(e.getValue().version()).resolve(filename);
            if (Files.exists(own)) continue;
            Files.createDirectories(own.getParent());
            Files.copy(file, own);
        }
    }

    private static boolean sameContent(Path a, Path b) {
        try {
            return Files.isSameFile(a, b) || Files.mismatch(a, b) < 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** 이름으로 파일을 찾는다 — macOS 는 한글 이름을 풀어 쓴 모양(NFD)으로 돌려준다. */
    private static Optional<Path> find(Path dir, String filename) {
        Path direct = dir.resolve(filename);
        if (Files.isRegularFile(direct, LinkOption.NOFOLLOW_LINKS)) return Optional.of(direct);
        if (!Files.isDirectory(dir)) return Optional.empty();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && nameOf(p).equals(filename)).findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String nameOf(Path p) {
        return Normalizer.normalize(p.getFileName().toString(), Normalizer.Form.NFC);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    /** 비워진 버전 폴더를 지운다 — 문서 폴더 자체는 두고, 무엇이든 남아 있으면 그대로 둔다. 빈 폴더가 남는 것은 해가 없어 실패해도 넘어간다. */
    private void deleteIfEmpty(Path dir) {
        if (dir.equals(documents) || !Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            if (s.findAny().isPresent()) return;
        } catch (IOException e) {
            return;
        }
        try {
            Files.delete(dir);
        } catch (IOException e) {
            log.debug("[VERSION] 빈 버전 폴더를 지우지 못했다: {}", e.getMessage());
        }
    }
}
