package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageRef;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentIndexer;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.DocumentImageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 문서 하나의 그림 <b>전부</b>를 디스크↔DB 로 옮긴다 — 문서 관리 화면의 「그림 위치」 다이얼로그.
 *
 * <p>그림의 위치는 링크의 모양이 말하므로({@link ImageRef}) 옮기기는 "바이트 복사 + 링크의 {@code db/} 조각 넣기·빼기"다. 순서가
 * 안전의 전부다:
 * <ol>
 *   <li>{@link ImageStorage#copyDir} — 새 쪽에 복사(있으면 건너뜀). 옛 쪽은 그대로라 이 뒤 어디서 실패해도 링크가 깨지지 않는다.</li>
 *   <li>문서마다: 청크를 <b>전부</b> 읽고(레지스트리의 청크 수보다 적게 읽히면 멈춘다 — 읽기 실패를 "그림 없음"으로 착각하지 않게) 본문
 *       마커·{@code image_paths}·{@code chunk_context} 의 링크를 바꿔 <b>같은 id 로 다시 색인</b>(임베딩·FTS — 마커 경로는
 *       {@code MarkdownNoiseNormalizer.normalize()} 를 지나도 남아 검색 텍스트의 일부다). 내용은 그대로이므로 재사용 스냅샷의 해시를
 *       새 해시로 옮긴다({@link QuestionReuseService#carryChunkHash}) — "수정됨"으로 막지 않는다. {@code edited_at} 도 찍지 않는다.
 *       그다음 변환 MD 둘(재인덱싱이 읽는다)을 같은 규칙으로 고친다.</li>
 *   <li>링크를 키·값으로 든 행 — 답변 썸네일({@code turn_image_ref})·그림 설명 캐시({@code image_descriptions}).</li>
 *   <li>옛 쪽을 지운다. 단 큐레이션 Q&A 본문이 옛 링크를 품고 있으면(따로 임베딩되는 축이라 여기서 고치지 않는다) 남긴다.</li>
 * </ol>
 * 실패하면 거기서 멈추고 옛 쪽을 지우지 않는다 — 다시 누르면 남은 것만 이어서 한다(이미 바뀐 링크는 그대로, 복사는 건너뜀).
 *
 * <p><b>내용이 같은 문서</b>(sha256 이 같다)는 그림 {@code dir} 하나를 나눠 쓰므로 함께 옮긴다. 그 문서들 모두의 쓰기 잠금
 * ({@link DocumentWriteLocks} — 재인덱싱·수정안 적용·재업로드와 같은 것)을 기다리지 않고 잡고, 하나라도 못 잡으면 시작하지 않는다.
 * 옮기는 대상은 이 문서의 {@code dir}({@link DocumentIndexer#imageIdOf}) 하나다 — 다른 {@code dir} 의 링크(옛 {@code images/{docId}/}
 * 배치, 지식 제안 그림)는 건드리지 않는다.
 */
@Service
public class DocumentImageMoveService {

    private static final Logger log = LoggerFactory.getLogger(DocumentImageMoveService.class);

    private final DocRegistry docRegistry;
    private final AdminService adminService;
    private final VectorStoreFacade vectorStore;
    private final KeywordSearchRepository keywordRepo;
    private final ImageStorage imageStorage;
    private final DocumentImageRepository imageRepo;
    private final QuestionReuseService questionReuseService;
    private final DocumentWriteLocks writeLocks;
    private final Path dataDir;

    @Autowired
    public DocumentImageMoveService(DocRegistry docRegistry, AdminService adminService, VectorStoreFacade vectorStore,
                                    KeywordSearchRepository keywordRepo, ImageStorage imageStorage,
                                    DocumentImageRepository imageRepo, QuestionReuseService questionReuseService,
                                    DocumentWriteLocks writeLocks, AppProperties props) {
        this.docRegistry = docRegistry;
        this.adminService = adminService;
        this.vectorStore = vectorStore;
        this.keywordRepo = keywordRepo;
        this.imageStorage = imageStorage;
        this.imageRepo = imageRepo;
        this.questionReuseService = questionReuseService;
        this.writeLocks = writeLocks;
        this.dataDir = Path.of(props.dataDir());
    }

    /** 앱을 멈추기 전에 런처가 묻는 "도는 작업" 장부 — 세터 주입(없으면 자기만의 빈 장부라 아무도 읽지 않는다). */
    private RunningWork runningWork = new RunningWork();

    @Autowired(required = false)
    public void setRunningWork(RunningWork runningWork) {
        this.runningWork = runningWork;
    }

    /**
     * 다이얼로그가 보여 줄 현재 상태. {@code localFiles}·{@code dbFiles} 는 각 쪽에 실제로 둔 그림 파일 수, {@code localLinks}·
     * {@code dbLinks} 는 이 문서 청크의 링크(본문 마커 + {@code image_paths})가 가리키는 서로 다른 그림 수, {@code sharedWith} 는 같은
     * 그림을 나눠 쓰는 다른 문서(함께 옮겨진다)의 파일명이다.
     */
    public record Status(String docId, String filename, String imageId, int localFiles, int dbFiles,
                         int localLinks, int dbLinks, List<String> sharedWith, boolean dbAvailable) {
        public boolean canMoveToDb()    { return dbAvailable && (localFiles > 0 || localLinks > 0); }
        public boolean canMoveToLocal() { return dbFiles > 0 || dbLinks > 0; }
        public boolean hasImages()      { return localFiles + dbFiles + localLinks + dbLinks > 0; }
    }

    /**
     * 옮기기의 결과.
     *
     * @param error      {@code null} 이면 끝까지 갔다. 아니면 그 단계에서 멈췄고 옛 쪽은 지우지 않았다(다시 누르면 이어서 한다)
     * @param oldRemoved 옛 쪽 그림을 지웠는가 — 거짓이고 {@code error} 가 없으면 {@code curatedReferences} 때문에 남겼다
     */
    public record Result(ImageLocation target, int copiedFiles, int documents, int chunks, int mdFiles,
                         boolean oldRemoved, int curatedReferences, String error) {
        public boolean completed() { return error == null; }
    }

    /**
     * 목록의 문서 가운데 그림이 저장된 것의 doc_id — 문서 관리 화면이 그 밖의 행의 「그림」 버튼을 끈다. 그림 {@code dir} 은
     * sha256 앞부분이라 내용이 같은 문서끼리 같은 답을 받는다.
     */
    public Set<String> docIdsWithImages(List<com.example.ragagent.model.DocumentInfo> docs) {
        if (docs == null || docs.isEmpty()) return Set.of();
        Map<String, String> dirByDoc = new HashMap<>();
        for (var d : docs) {
            if (d.sha256() != null && !d.sha256().isBlank()) dirByDoc.put(d.docId(), DocumentIndexer.imageIdOf(d.sha256()));
        }
        Set<String> withImages = imageStorage.dirsWithImages(dirByDoc.values());
        Set<String> out = new java.util.HashSet<>();
        dirByDoc.forEach((docId, dir) -> { if (withImages.contains(dir)) out.add(docId); });
        return out;
    }

    public Status status(String docId) throws IOException {
        DocRegistry.DocRegistryEntry entry = entryOf(docId);
        String imageId = DocumentIndexer.imageIdOf(entry.sha256());
        Set<String> local = new LinkedHashSet<>();
        Set<String> db = new LinkedHashSet<>();
        for (AdminService.ChunkRow row : adminService.getAllChunks(adminService.collectionFor(entry.version()), docId)) {
            List<ImageRef> refs = new ArrayList<>(ImageRef.markerRefs(row.fullText()));
            String paths = row.metadata().get(MetaKey.IMAGE_PATHS);
            if (paths != null) for (String p : paths.split(",")) ImageRef.parse(p).ifPresent(refs::add);
            for (ImageRef ref : refs) {
                if (!ref.dir().equals(imageId)) continue;
                (ref.location() == ImageLocation.DB ? db : local).add(ref.file());
            }
        }
        List<String> shared = docRegistry.docIdsBySha256(entry.sha256()).stream()
                .filter(id -> !id.equals(docId))
                .map(DocRegistry::filenameFromDocId)
                .toList();
        return new Status(docId, DocRegistry.filenameFromDocId(docId), imageId,
                imageStorage.fileNames(imageId, ImageLocation.LOCAL).size(),
                imageStorage.fileNames(imageId, ImageLocation.DB).size(),
                local.size(), db.size(), shared, imageStorage.dbAvailable());
    }

    /**
     * 이 문서(와 내용이 같은 문서들)의 그림 전부를 {@code target} 쪽으로. 끝까지 가지 못하면 {@link Result#error()} 에 사유가 있고
     * 옛 쪽은 그대로다.
     *
     * @throws IllegalArgumentException 문서가 없다
     * @throws IllegalStateException    DB 쪽이 없는데 DB 로, 또는 같은 문서에 다른 쓰기 작업이 진행 중이다(아무것도 바꾸지 않았다)
     */
    public Result move(String docId, ImageLocation target) {
        DocRegistry.DocRegistryEntry entry = entryOf(docId);
        if (target == ImageLocation.DB && !imageStorage.dbAvailable()) {
            throw new IllegalStateException("DB 그림 저장소가 없어 DB 로 옮길 수 없습니다");
        }
        ImageLocation from = target == ImageLocation.DB ? ImageLocation.LOCAL : ImageLocation.DB;
        String imageId = DocumentIndexer.imageIdOf(entry.sha256());
        List<String> docIds = new ArrayList<>(docRegistry.docIdsBySha256(entry.sha256()));
        if (!docIds.contains(docId)) docIds.add(docId);

        List<DocumentWriteLocks.Lease> leases = new ArrayList<>();
        try (RunningWork.Token ignored = runningWork.begin(RunningWork.Kind.IMAGE_MOVE)) {
            for (String id : docIds) {
                DocumentWriteLocks.Lease lease = writeLocks.tryAcquire(id);
                if (lease == null) {
                    throw new IllegalStateException("이 문서에 재인덱싱이나 수정안 적용 같은 다른 쓰기 작업이 진행 중입니다. 끝난 뒤 다시 시도해 주세요: "
                            + DocRegistry.filenameFromDocId(id));
                }
                leases.add(lease);
            }
            return moveLocked(docIds, imageId, from, target);
        } finally {
            for (DocumentWriteLocks.Lease lease : leases) lease.close();
        }
    }

    private Result moveLocked(List<String> docIds, String imageId, ImageLocation from, ImageLocation target) {
        int copied = 0;
        int documents = 0;
        int chunks = 0;
        int mdFiles = 0;
        try {
            copied = imageStorage.copyDir(imageId, from, target);
            for (String id : docIds) {
                DocRegistry.DocRegistryEntry e = entryOf(id);
                chunks += relocateChunks(id, e, imageId, target);
                mdFiles += relocateMarkdown(id, imageId, target);
                documents++;
            }
            String oldPrefix = prefix(imageId, from);
            String newPrefix = prefix(imageId, target);
            imageRepo.relinkTurnImageRefs(oldPrefix, newPrefix);
            imageRepo.relinkDescriptions(oldPrefix, newPrefix);

            int curated = imageRepo.countCuratedReferences(oldPrefix);
            boolean removed = false;
            if (curated == 0) {
                imageStorage.deleteDir(imageId, from);
                removed = true;
            } else {
                log.warn("[IMAGE-MOVE] 큐레이션 Q&A {}건이 옛 링크({})를 품고 있어 옛 쪽 그림을 남긴다", curated, oldPrefix);
            }
            log.info("[IMAGE-MOVE] dir={} {}→{}: 복사 {}개, 문서 {}개, 청크 {}개, MD {}개, 옛 쪽 삭제={}",
                    imageId, from.value(), target.value(), copied, documents, chunks, mdFiles, removed);
            return new Result(target, copied, documents, chunks, mdFiles, removed, curated, null);
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            log.warn("[IMAGE-MOVE] dir={} {}→{} 중단: {}", imageId, from.value(), target.value(), e.getMessage());
            return new Result(target, copied, documents, chunks, mdFiles, false, 0, e.getMessage());
        } catch (RuntimeException e) {
            log.error("[IMAGE-MOVE] dir={} {}→{} 실패", imageId, from.value(), target.value(), e);
            return new Result(target, copied, documents, chunks, mdFiles, false, 0,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** 이 문서 청크의 링크를 바꿔 같은 id 로 다시 색인한다. 바꾼 청크 수. */
    private int relocateChunks(String docId, DocRegistry.DocRegistryEntry entry, String imageId, ImageLocation target) {
        String version = entry.version();
        List<AdminService.ChunkRow> rows = adminService.getAllChunks(adminService.collectionFor(version), docId);
        int expected = entry.springDocIds() == null || entry.springDocIds().isEmpty()
                ? entry.chunks() : entry.springDocIds().size();
        if (rows.size() < expected) {
            // getAllChunks 는 실패를 빈 목록으로 돌려준다 — 여기서 넘어가면 바꾸지 못한 링크가 남은 채 옛 쪽을 지운다.
            throw new IllegalStateException("청크를 다 읽지 못했습니다(" + rows.size() + "/" + expected + "개): "
                    + DocRegistry.filenameFromDocId(docId));
        }
        List<Document> changed = new ArrayList<>();
        for (AdminService.ChunkRow row : rows) {
            if (row.isCurated()) continue;
            String text = row.fullText() == null ? "" : row.fullText();
            String newText = ImageRef.relocateMarkers(text, imageId, target);
            Map<String, Object> meta = new HashMap<>(row.metadata());
            boolean metaChanged = false;
            String paths = row.metadata().get(MetaKey.IMAGE_PATHS);
            if (paths != null) {
                String moved = ImageRef.relocatePathList(paths, imageId, target);
                if (!moved.equals(paths)) { meta.put(MetaKey.IMAGE_PATHS, moved); metaChanged = true; }
            }
            String context = row.metadata().get(MetaKey.CHUNK_CONTEXT);
            if (context != null) {
                String moved = ImageRef.relocateMarkers(context, imageId, target);
                if (!moved.equals(context)) { meta.put(MetaKey.CHUNK_CONTEXT, moved); metaChanged = true; }
            }
            if (newText.equals(text) && !metaChanged) continue;
            changed.add(SearchTextBuilder.precompute(new Document(row.id(), newText, meta)));
        }
        if (changed.isEmpty()) return 0;

        List<String> ids = changed.stream().map(Document::getId).toList();
        Map<String, String> previous = new LinkedHashMap<>();
        if (questionReuseService != null) {
            for (String id : ids) previous.put(id, questionReuseService.currentChunkHash(id));
        }
        // 임베딩이 먼저다 — 실패하면 옛 행이 그대로고(두 백엔드의 add 가 같은 id 를 덮어쓴다) 예외가 올라가 옛 쪽 그림도 남는다.
        vectorStore.add(DocRegistry.SHARED, version, changed);
        keywordRepo.deleteBySpringDocIds(ids);
        keywordRepo.indexChunks(changed);
        if (questionReuseService != null) {
            for (String id : ids) {
                questionReuseService.carryChunkHash(id, previous.get(id), questionReuseService.currentChunkHash(id));
            }
        }
        return changed.size();
    }

    /** 변환 MD 둘({@code {docId}.md}, {@code {docId}_corrected.md})의 마커를 바꾼다 — 재인덱싱이 이 파일에서 청크를 다시 만든다. */
    private int relocateMarkdown(String docId, String imageId, ImageLocation target) throws IOException {
        int n = 0;
        for (String suffix : List.of(".md", "_corrected.md", "_imported.md")) {
            Path md = dataDir.resolve("converted").resolve(docId + suffix);
            if (!Files.isRegularFile(md)) continue;
            String text = Files.readString(md, StandardCharsets.UTF_8);
            String moved = ImageRef.relocateMarkers(text, imageId, target);
            if (moved.equals(text)) continue;
            Path tmp = md.resolveSibling(md.getFileName() + ".moving");
            Files.writeString(tmp, moved, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, md, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, md, StandardCopyOption.REPLACE_EXISTING);
            }
            n++;
        }
        return n;
    }

    /** 이 {@code dir} 의 링크 앞부분 — {@code images/{dir}/} 또는 {@code images/db/{dir}/}. */
    static String prefix(String dir, ImageLocation location) {
        return (location == ImageLocation.DB ? ImageRef.DB_PREFIX : ImageRef.LOCAL_PREFIX) + dir + "/";
    }

    private DocRegistry.DocRegistryEntry entryOf(String docId) {
        return docRegistry.findByDocId(docId)
                .orElseThrow(() -> new IllegalArgumentException("문서를 찾을 수 없습니다: " + docId));
    }
}
