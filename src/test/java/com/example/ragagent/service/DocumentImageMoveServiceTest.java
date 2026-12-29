package com.example.ragagent.service;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.image.ImageStorage;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.DocumentImageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 문서 그림 옮기기 — 진짜 SQLite(레지스트리·document_image·링크 테이블)와 임시 DATA_DIR, 벡터·FTS·청크 조회는 목.
 * 보는 것: 복사 → 링크(청크·MD·썸네일·설명 캐시) → 옛 쪽 삭제의 순서, 실패하면 옛 쪽이 남는다는 것, 재사용 해시를 옮긴다는 것.
 */
class DocumentImageMoveServiceTest {

    private static final String SHA = "abcd1234abcd1234ffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String DIR = "abcd1234abcd1234";
    private static final String DOC = "guide.pdf_1111";

    @TempDir Path tmp;
    private Path dataDir;
    private JdbcTemplate jdbc;
    private DocRegistry registry;
    private DocumentImageRepository imageRepo;
    private ImageStorage storage;
    private AdminService admin;
    private VectorStoreFacade vectorStore;
    private KeywordSearchRepository keywordRepo;
    private QuestionReuseService reuse;
    private DocumentWriteLocks locks;
    private DocumentImageMoveService service;
    private final Map<String, List<AdminService.ChunkRow>> chunksByDoc = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        dataDir = Files.createDirectories(tmp.resolve("data"));
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        jdbc = SqliteTestDatabase.open(tmp.resolve("memory.db"));
        registry = new DocRegistry(jdbc);
        imageRepo = new DocumentImageRepository(jdbc);
        storage = new ImageStorage(props, imageRepo, "local");
        admin = mock(AdminService.class);
        when(admin.collectionFor(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(admin.getAllChunks(anyString(), anyString()))
                .thenAnswer(inv -> chunksByDoc.getOrDefault(inv.getArgument(1), List.of()));
        vectorStore = mock(VectorStoreFacade.class);
        keywordRepo = mock(KeywordSearchRepository.class);
        reuse = mock(QuestionReuseService.class);
        locks = new DocumentWriteLocks();
        service = new DocumentImageMoveService(registry, admin, vectorStore, keywordRepo, storage, imageRepo, reuse, locks, props);

        // 디스크에 둔 그림 두 장 + 이 문서
        Path images = Files.createDirectories(dataDir.resolve("images").resolve(DIR));
        Files.write(images.resolve("p1_1.png"), "one".getBytes());
        Files.write(images.resolve("p2_1.png"), "two".getBytes());
        register(DOC, "latest", List.of("c1", "c2"));
        chunksByDoc.put(DOC, List.of(
                chunk("c1", DOC, "앞 [이미지: images/" + DIR + "/p1_1.png]\n[이미지 설명: 표]", "images/" + DIR + "/p1_1.png"),
                chunk("c2", DOC, "그림 없는 청크", null)));
        Path converted = Files.createDirectories(dataDir.resolve("converted"));
        Files.writeString(converted.resolve(DOC + ".md"), "# 제목\n[이미지: images/" + DIR + "/p1_1.png]\n[이미지: images/" + DIR + "/p2_1.png]\n");
        Files.writeString(converted.resolve(DOC + "_corrected.md"), "[이미지: images/" + DIR + "/p2_1.png]\n");
    }

    private void register(String docId, String version, List<String> ids) {
        registry.put(docId, DocRegistry.SHARED,
                new DocRegistry.DocRegistryEntry(SHA, version, "2026-12-01T00:00:00Z", ids.size(), ids, List.of(), 0, null));
    }

    private static AdminService.ChunkRow chunk(String id, String docId, String text, String imagePaths) {
        Map<String, String> meta = new HashMap<>();
        meta.put(MetaKey.DOC_ID, docId);
        meta.put(MetaKey.VERSION, "latest");
        if (imagePaths != null) meta.put(MetaKey.IMAGE_PATHS, imagePaths);
        return new AdminService.ChunkRow(id, text, text, meta);
    }

    @SuppressWarnings("unchecked")
    private List<Document> addedDocs() {
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(eq(DocRegistry.SHARED), eq("latest"), captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("디스크 → DB: 복사·청크 재색인·MD·썸네일·설명 캐시를 바꾸고 디스크 폴더를 지운다")
    void moveToDb() throws Exception {
        jdbc.update("INSERT INTO turn_image_ref (turn_id, user_id, thread_id, image_ref) VALUES (1, 'u', 't', ?)",
                "images/" + DIR + "/p1_1.png");
        jdbc.update("INSERT INTO turn_image_ref (turn_id, user_id, thread_id, image_ref) VALUES (1, 'u', 't', ?)",
                "images/other00000000000/p1_1.png");
        jdbc.update("INSERT INTO image_descriptions (image_path, description) VALUES (?, '표')", "images/" + DIR + "/p1_1.png");
        when(reuse.currentChunkHash("c1")).thenReturn("h-old", "h-new");

        DocumentImageMoveService.Result result = service.move(DOC, ImageLocation.DB);

        assertThat(result.completed()).isTrue();
        assertThat(result.copiedFiles()).isEqualTo(2);
        assertThat(result.chunks()).isEqualTo(1);
        assertThat(result.mdFiles()).isEqualTo(2);
        assertThat(result.oldRemoved()).isTrue();

        assertThat(storage.read("images/db/" + DIR + "/p2_1.png")).hasValue("two".getBytes());
        assertThat(dataDir.resolve("images").resolve(DIR)).doesNotExist();

        List<Document> added = addedDocs();
        assertThat(added).extracting(Document::getId).containsExactly("c1");   // 그림 없는 청크는 다시 색인하지 않는다
        assertThat(added.get(0).getText()).contains("[이미지: images/db/" + DIR + "/p1_1.png]").contains("[이미지 설명: 표]");
        assertThat(added.get(0).getMetadata()).containsEntry(MetaKey.IMAGE_PATHS, "images/db/" + DIR + "/p1_1.png");
        assertThat(added.get(0).getMetadata()).doesNotContainKey(MetaKey.EDITED_AT);
        verify(keywordRepo).deleteBySpringDocIds(List.of("c1"));
        verify(keywordRepo).indexChunks(added);
        verify(reuse).carryChunkHash("c1", "h-old", "h-new");
        verify(reuse, never()).invalidateChunk(anyString());

        assertThat(Files.readString(dataDir.resolve("converted").resolve(DOC + ".md")))
                .contains("images/db/" + DIR + "/p1_1.png").contains("images/db/" + DIR + "/p2_1.png")
                .doesNotContain("[이미지: images/" + DIR + "/");
        assertThat(jdbc.queryForList("SELECT image_ref FROM turn_image_ref ORDER BY id", String.class))
                .containsExactly("images/db/" + DIR + "/p1_1.png", "images/other00000000000/p1_1.png");
        assertThat(jdbc.queryForList("SELECT image_path FROM image_descriptions", String.class))
                .containsExactly("images/db/" + DIR + "/p1_1.png");
    }

    @Test
    @DisplayName("DB → 디스크로 되돌리면 원래 링크·파일로 돌아오고 DB 행이 지워진다")
    void roundTrip() throws Exception {
        service.move(DOC, ImageLocation.DB);
        // 청크 조회가 옮긴 뒤의 본문을 돌려주게
        chunksByDoc.put(DOC, List.of(
                chunk("c1", DOC, "앞 [이미지: images/db/" + DIR + "/p1_1.png]", "images/db/" + DIR + "/p1_1.png"),
                chunk("c2", DOC, "그림 없는 청크", null)));

        DocumentImageMoveService.Result back = service.move(DOC, ImageLocation.LOCAL);

        assertThat(back.completed()).isTrue();
        assertThat(dataDir.resolve("images").resolve(DIR).resolve("p2_1.png")).hasContent("two");
        assertThat(imageRepo.fileNames(DIR)).isEmpty();
        assertThat(Files.readString(dataDir.resolve("converted").resolve(DOC + "_corrected.md")))
                .isEqualTo("[이미지: images/" + DIR + "/p2_1.png]\n");
    }

    @Test
    @DisplayName("임베딩이 실패하면 멈추고 옛 쪽(디스크)·MD 는 그대로 — 링크가 깨지지 않는다")
    void embedFailureKeepsOldSide() throws Exception {
        doThrow(new RuntimeException("embedding server down")).when(vectorStore).add(anyString(), anyString(), anyList());

        DocumentImageMoveService.Result result = service.move(DOC, ImageLocation.DB);

        assertThat(result.completed()).isFalse();
        assertThat(result.error()).contains("embedding server down");
        assertThat(dataDir.resolve("images").resolve(DIR).resolve("p1_1.png")).exists();
        assertThat(Files.readString(dataDir.resolve("converted").resolve(DOC + ".md"))).doesNotContain("images/db/");
        verify(keywordRepo, never()).indexChunks(anyList());
    }

    @Test
    @DisplayName("청크가 레지스트리 수보다 적게 읽히면(조회 실패) 멈추고 아무 링크도 바꾸지 않는다")
    void shortChunkReadAborts() throws Exception {
        chunksByDoc.put(DOC, List.of());   // getAllChunks 는 실패를 빈 목록으로 돌려준다

        DocumentImageMoveService.Result result = service.move(DOC, ImageLocation.DB);

        assertThat(result.completed()).isFalse();
        assertThat(result.error()).contains("0/2");
        assertThat(dataDir.resolve("images").resolve(DIR).resolve("p1_1.png")).exists();
        verify(vectorStore, never()).add(anyString(), anyString(), anyList());
    }

    @Test
    @DisplayName("큐레이션 Q&A 가 옛 링크를 품고 있으면 옛 쪽 그림을 남긴다")
    void curatedReferenceKeepsOldSide() throws Exception {
        jdbc.update("INSERT INTO curated_qa (source_user_id, source_thread_id, question, answer, created_at, updated_at) "
                + "VALUES ('u', 't', 'q', ?, '2026-12-01 00:00:00', '2026-12-01 00:00:00')",
                "답 [이미지: images/" + DIR + "/p1_1.png]");

        DocumentImageMoveService.Result result = service.move(DOC, ImageLocation.DB);

        assertThat(result.completed()).isTrue();
        assertThat(result.oldRemoved()).isFalse();
        assertThat(result.curatedReferences()).isEqualTo(1);
        assertThat(dataDir.resolve("images").resolve(DIR).resolve("p1_1.png")).exists();
        assertThat(imageRepo.fileNames(DIR)).containsExactly("p1_1.png", "p2_1.png");
    }

    @Test
    @DisplayName("같은 문서에 다른 쓰기 작업이 진행 중이면 아무것도 복사하지 않고 거절한다")
    void busyDocumentRejected() {
        try (DocumentWriteLocks.Lease held = locks.tryAcquire(DOC)) {
            assertThat(held).isNotNull();
            assertThatThrownBy(() -> service.move(DOC, ImageLocation.DB)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(imageRepo.fileNames(DIR)).isEmpty();
    }

    @Test
    @DisplayName("내용이 같은 문서(같은 sha256)는 그림 dir 을 나눠 쓰므로 함께 옮긴다")
    void sharedDocumentsMoveTogether() throws Exception {
        String twin = "guide-copy.pdf_2222";
        register(twin, "v2", List.of("t1"));
        chunksByDoc.put(twin, List.of(chunk("t1", twin, "[이미지: images/" + DIR + "/p2_1.png]", null)));

        assertThat(service.status(DOC).sharedWith()).containsExactly("guide-copy.pdf");
        DocumentImageMoveService.Result result = service.move(DOC, ImageLocation.DB);

        assertThat(result.completed()).isTrue();
        assertThat(result.documents()).isEqualTo(2);
        assertThat(result.chunks()).isEqualTo(2);
        verify(vectorStore).add(eq(DocRegistry.SHARED), eq("v2"), any());
    }

    @Test
    @DisplayName("status — 각 쪽의 파일 수와 이 문서 링크가 가리키는 그림 수")
    void status() throws Exception {
        DocumentImageMoveService.Status s = service.status(DOC);
        assertThat(s.localFiles()).isEqualTo(2);
        assertThat(s.dbFiles()).isZero();
        assertThat(s.localLinks()).isEqualTo(1);
        assertThat(s.dbLinks()).isZero();
        assertThat(s.canMoveToDb()).isTrue();
        assertThat(s.canMoveToLocal()).isFalse();
        assertThat(new ArrayList<>(s.sharedWith())).isEmpty();
    }

    @Test
    @DisplayName("DB 쪽이 없는 저장소(localOnly)로는 DB 로 옮길 수 없다")
    void noDbStore() {
        AppProperties props = mock(AppProperties.class);
        when(props.dataDir()).thenReturn(dataDir.toString());
        DocumentImageMoveService noDb = new DocumentImageMoveService(registry, admin, vectorStore, keywordRepo,
                ImageStorage.localOnly(props), imageRepo, reuse, locks, props);
        assertThatThrownBy(() -> noDb.move(DOC, ImageLocation.DB)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("docIdsWithImages — 디스크나 DB 에 그림이 저장된 문서만(없는 문서는 버튼을 끈다)")
    void docIdsWithImages() {
        String noImageSha = "1111222233334444ffffffffffffffffffffffffffffffffffffffffffffffff";
        String dbSha = "5555666677778888ffffffffffffffffffffffffffffffffffffffffffffffff";
        imageRepo.insertIfAbsent("5555666677778888", "p1.png", new byte[]{1});
        List<com.example.ragagent.model.DocumentInfo> docs = List.of(
                new com.example.ragagent.model.DocumentInfo(DOC, "guide.pdf", "latest", 2, "t", SHA, List.of(), List.of()),
                new com.example.ragagent.model.DocumentInfo("plain.md_2", "plain.md", "latest", 1, "t", noImageSha, List.of(), List.of()),
                new com.example.ragagent.model.DocumentInfo("db.docx_3", "db.docx", "latest", 1, "t", dbSha, List.of(), List.of()));

        assertThat(service.docIdsWithImages(docs)).containsExactlyInAnyOrder(DOC, "db.docx_3");
    }

    @Test
    @DisplayName("옮기는 동안 '도는 작업'으로 적히고(런처의 정지 확인), 임베딩이 실패해도 지워진다")
    void moveIsMarkedAsRunningWork() {
        RunningWork work = new RunningWork();
        service.setRunningWork(work);
        List<String> seen = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            seen.add(work.describe().orElse("-"));
            throw new IllegalStateException("embedding down");
        }).when(vectorStore).add(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList());

        try {
            service.move(DOC, ImageLocation.DB);
        } catch (RuntimeException ignored) {
            // 실패를 예외로 알리든 결과로 알리든 상관없다 — 보는 것은 표시가 지워지는가다
        }
        assertThat(seen).containsExactly("문서 그림 옮기는 중 (1개)");
        assertThat(work.describe()).isEmpty();
    }
}
