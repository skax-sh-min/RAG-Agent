package com.example.ragagent.editor;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.ingestion.DocumentWriteLocks;
import com.example.ragagent.ingestion.InputTooLongException;
import com.example.ragagent.ingestion.KeywordExtractor;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.ingestion.SearchTextBuilder;
import com.example.ragagent.ingestion.VectorStoreFacade;
import com.example.ragagent.model.IndexingProgressEvent;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.TextHash;
import com.example.ragagent.model.UtcTime;
import com.example.ragagent.repository.DocumentEditRepository;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.DatabaseBackupService;
import com.example.ragagent.service.IndexingProgressService;
import com.example.ragagent.service.QuestionReuseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;

/**
 * 문서 편집의 저장과 저장 취소(DOCUMENT_EDITOR_DESIGN §6) — 청크·벡터·검색 색인·레지스트리·변환 MD 를 함께 바꾼다.
 *
 * <p><b>순서가 안전의 전부다.</b> ① 문서 잠금({@link DocumentWriteLocks} — 재인덱싱·유지보수 적용과 겹치지 않는다) → ② 문서를 새로 읽어 화면이 본 것과 같은지
 * 확인하고 계획을 다시 세운다 → ③ DB 백업(하루 한 번) → ④ 맥락·키워드(LLM)와 <b>임베딩을 전부</b> 끝낸다. 여기까지는 아무것도 바뀌지 않았다. → ⑤ 새 MD 를
 * 임시 파일로 쓴다 → ⑥ 한 트랜잭션으로 청크·FTS·순번·레지스트리·이력 상태를 바꾼다 → ⑦ 임시 파일을 제자리로 옮긴다.
 *
 * <p>⑥과 ⑦ 사이에 앱이 죽으면 청크만 새 내용이다. 이력이 {@code stored} 로 남으므로 다음 기동 때 {@link #finishInterrupted} 가 ⑦을 마저 한다. ⑥ 앞에서 죽으면
 * {@code saving} 이고 바뀐 것이 없다. Chroma 는 트랜잭션이 없어 ⑥의 도중 실패를 이력에 남긴 이전 본문으로 되돌린다.
 */
@Service
public class DocumentSaveService {

    private static final Logger log = LoggerFactory.getLogger(DocumentSaveService.class);

    /** 같은 문서에 다른 쓰기 작업이 도는 중이다. */
    public static final class BusyException extends RuntimeException implements Reason.Explained {
        private static final Reason WHY = Reason.of("editor.why.busy");

        public BusyException() {
            super(WHY.korean());
        }

        @Override
        public Reason reason() {
            return WHY;
        }
    }

    /** 다시 세운 계획이 화면이 보여 준 것과 다르다(청크 크기 설정이 바뀐 때 등) — 화면은 새 계획을 보이고 다시 확인받는다. */
    public static final class PlanChangedException extends RuntimeException implements Reason.Explained {
        private static final Reason WHY = Reason.of("editor.why.plan-changed");

        public PlanChangedException() {
            super(WHY.korean());
        }

        @Override
        public Reason reason() {
            return WHY;
        }
    }

    private static final String HALF_DONE = "editor.fail.half-done";

    /** 저장 하나의 요약 — 이력과 화면이 함께 쓴다. */
    public record Summary(int edited, int added, int removed, int followed) {}

    record SavedChunk(String id, String text, Map<String, String> meta) {}

    /**
     * 저장 전의 모습 — 취소가 이대로 되돌린다.
     *
     * @param meta    본문이 안 바뀐 청크에서 바꾼 키의 옛 값
     * @param written 이 저장이 쓴 맥락·키워드의 해시(청크 id 별) — 그 뒤에 손질했는지 견준다
     * @param markdown 저장 전 MD 전체 — 줄로 나눴다가 이으면 원래 파일이 되지 않을 때만(CRLF 와 LF 가 섞인 파일). 보통은 바뀐 줄만 남긴다({@link Patch})
     */
    record Before(List<String> order, List<SavedChunk> chunks, Map<String, Map<String, String>> meta, List<String> added, Map<String, String> written, String markdown) {}

    /** 새 MD 의 {@code at} 줄부터 {@code length} 줄이 원래는 {@code lines} 였다. */
    record Patch(int at, int length, List<String> lines) {}

    /** 한 번에 쓸 변경 전부. */
    private record Change(List<Document> docs, List<float[]> vectors, List<String> removed, Map<String, Map<String, Object>> meta,
                          List<KeywordSearchRepository.Position> positions, List<String> order) {}

    private final DocumentEditService edits;
    private final DocumentEditRepository history;
    private final VectorStoreFacade vectorStore;
    private final KeywordSearchRepository keywordRepo;
    private final KeywordExtractor keywordExtractor;
    private final DocRegistry docRegistry;
    private final QuestionReuseService reuse;
    private final DocumentWriteLocks locks;
    private final DatabaseBackupService backups;
    private final IndexingProgressService progress;
    private final AppProperties props;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ZoneId zone;
    private AuditLogger audit;

    public DocumentSaveService(DocumentEditService edits, DocumentEditRepository history, VectorStoreFacade vectorStore, KeywordSearchRepository keywordRepo,
                               KeywordExtractor keywordExtractor, DocRegistry docRegistry, QuestionReuseService reuse, DocumentWriteLocks locks,
                               DatabaseBackupService backups, IndexingProgressService progress, AppProperties props, ObjectMapper json,
                               @Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc, @Value("${app.time-zone:Asia/Seoul}") String timeZone) {
        this.edits = edits;
        this.history = history;
        this.vectorStore = vectorStore;
        this.keywordRepo = keywordRepo;
        this.keywordExtractor = keywordExtractor;
        this.docRegistry = docRegistry;
        this.reuse = reuse;
        this.locks = locks;
        this.backups = backups;
        this.progress = progress;
        this.props = props;
        this.json = json;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        this.zone = ZoneId.of(timeZone);
    }

    @Autowired(required = false)
    public void setAudit(AuditLogger audit) {
        this.audit = audit;
    }

    private MessageSource messages;

    @Autowired(required = false)
    public void setMessages(MessageSource messages) {
        this.messages = messages;
    }

    // ── 저장 ────────────────────────────────────────────────────────────────

    /**
     * 저장을 시작한다. 확인(잠금·문서가 그대로인지·계획)은 이 자리에서 끝내고 나머지는 가상 스레드가 한다.
     *
     * @param digest   화면이 보여 준 계획의 지문
     * @param keywords 바뀐 청크의 맥락·키워드를 LLM 으로 다시 만들까
     * @return 진행 상황을 볼 작업 번호
     */
    public String save(String docId, DocumentEditService.Draft draft, String digest, boolean keywords, String editor) {
        Asker who = who(editor);
        return locked(docId, () -> {
            EditorDocument d = edits.open(docId);
            if (!d.token().equals(draft.token())) throw new DocumentEditService.ChangedException();
            DocumentEditService.Planned planned = edits.plan(d, draft);
            if (planned.plan().problem() != null) throw new RefusedException("editor.why.cannot-save");
            if (digest != null && !digest.equals(planned.digest())) throw new PlanChangedException();
            if (!planned.changed()) throw new RefusedException("editor.why.nothing");
            return taskId -> run(taskId, d, planned, null, keywords, who);
        });
    }

    /**
     * 청크 화면에서 부탁한 저장·삭제.
     *
     * @param taskId  시작했으면 작업 번호, 아니면 {@code null}
     * @param confirm 시작하지 않은 까닭 — 참이면 먼저 확인받아야 하고, 거짓이면 MD 로 옮길 본문 변화가 없다(빈 줄·끝 공백만 다르다)
     * @param chunks  저장한 뒤 이 문서의 청크 수
     * @param numbering 지울 때만 — 시작했으면 함께 다시 매긴 번호, 확인받아야 하면 다시 매길 수 있는 번호. 없으면 {@code null}
     */
    public record Started(String taskId, boolean confirm, int chunks, Summary summary, Numbering numbering) {}

    /**
     * 청크를 지워 어긋나는 제목 번호.
     *
     * @param headings 번호가 바뀌는 제목 수
     * @param chunks   그래서 더 다시 임베딩하는 청크 수
     * @param from     그 첫 제목({@code 1.2.3 월간})
     * @param to       다시 매긴 그 제목({@code 1.2.2 월간})
     */
    public record Numbering(int headings, int chunks, String from, String to) {}

    /** 청크 화면에서 함께 고친 맥락·키워드 — 이 청크에만 쓰고, MD 에는 담을 자리가 없으므로 손으로 고친 표식을 남긴다. */
    private record Hand(int chunk, Map<String, String> meta) {}

    /**
     * 청크 화면에서 고친 본문을 변환 MD 와 함께 저장한다 — 문서 편집과 같은 순서·백업·이력을 탄다(그래서 편집 화면의 [마지막 저장 취소]로 되돌릴 수 있다).
     *
     * @param base 화면이 열었을 때의 본문 해시({@code null} 이면 견주지 않는다)
     * @param hand 함께 고친 맥락·키워드(바뀐 것만)
     * @param confirmed 다른 청크까지 바뀌는 것을 확인받았는가 — 제목 한 줄이 수십 개를 바꿀 수 있는데 청크 화면에는 그 청크만 보인다
     * @throws IllegalArgumentException MD 로 옮길 수 없는 수정
     */
    public Started saveChunk(String docId, String chunkId, String base, String text, Map<String, String> hand, boolean confirmed, String editor) {
        return chunkWork(docId, chunkId, base, hand, editor, (d, at) -> edits.planChunk(d, at, text), s -> confirmed || s.added() == 0 && s.followed() == 0);
    }

    /**
     * 청크 화면에서 지운 청크를 변환 MD 에서도 지운다 — 확인받기 전에는 무엇이 바뀌는지만 돌려준다.
     *
     * @param renumber 이 삭제로 번호가 어긋나는 제목이 생기면 번호도 다시 매긴다. 매기지 않으면 글의 번호는 그대로인데 장 번호만 당겨진다
     */
    public Started deleteChunk(String docId, String chunkId, boolean confirmed, boolean renumber, String editor) {
        Numbering[] numbering = new Numbering[1];
        Started s = chunkWork(docId, chunkId, null, Map.of(), editor, (d, at) -> {
            DocumentEditService.Planned removal = edits.planRemoval(d, at);
            DocumentEditService.Renumbered r = confirmed && !renumber ? null : edits.planRenumbering(removal, at);
            if (r == null) return removal;
            numbering[0] = new Numbering(r.planned().renumbered(), rewritten(r.planned()) - rewritten(removal), r.from(), r.to());
            return confirmed ? r.planned() : removal;
        }, x -> confirmed);
        return new Started(s.taskId(), s.confirm(), s.chunks(), s.summary(), numbering[0]);
    }

    private static int rewritten(DocumentEditService.Planned p) {
        return (int) p.plan().items().stream().filter(i -> i.kind() != EditPlanner.Kind.SAME && i.kind() != EditPlanner.Kind.GONE).count();
    }

    private interface ChunkPlan {
        DocumentEditService.Planned of(EditorDocument d, int chunk);
    }

    private Started chunkWork(String docId, String chunkId, String base, Map<String, String> hand, String editor, ChunkPlan plan, Predicate<Summary> go) {
        Asker who = who(editor);
        DocumentEditService.Planned[] made = new DocumentEditService.Planned[1];
        boolean[] confirm = new boolean[1];
        String task = locked(docId, () -> {
            EditorDocument d = edits.open(docId);
            int at = d.chunks().stream().map(AdminService.ChunkRow::id).toList().indexOf(chunkId);
            if (at < 0 || d.state() != EditorDocument.State.OK || !d.map().entries().get(at).aligned()) throw new DocumentEditService.ChangedException();
            if (base != null && !base.equals(TextHash.sha256(d.chunks().get(at).fullText()))) throw new DocumentEditService.ChangedException();
            made[0] = plan.of(d, at);
            if (made[0].plan().items().stream().anyMatch(i -> i.from() == at && i.kind() == EditPlanner.Kind.SAME)) return null;
            confirm[0] = !go.test(summary(made[0].plan()));
            if (confirm[0]) return null;
            return taskId -> run(taskId, d, made[0], new Hand(at, hand), false, who);
        });
        return new Started(task, confirm[0], (int) (made[0].plan().items().size() - made[0].plan().count(EditPlanner.Kind.GONE)), summary(made[0].plan()), null);
    }

    private static Summary summary(EditPlanner.Plan plan) {
        return new Summary((int) plan.count(EditPlanner.Kind.EDIT), (int) plan.count(EditPlanner.Kind.NEW), (int) plan.count(EditPlanner.Kind.GONE),
                (int) plan.count(EditPlanner.Kind.FOLLOW));
    }

    private interface Work {
        void run(String taskId) throws Exception;
    }

    private interface Check {
        Work get();
    }

    /** 잠그고, 요청 스레드에서 확인하고, 통과하면 잠금을 쥔 채 백그라운드로 넘긴다. 할 일이 없으면({@code null}) 시작하지 않고 {@code null}. */
    private String locked(String docId, Check check) {
        DocumentWriteLocks.Lease lease = locks.tryAcquire(docId);
        if (lease == null) throw new BusyException();
        boolean handed = false;
        try {
            Work work = check.get();
            if (work == null) return null;
            String taskId = progress.newTaskId();
            Locale locale = LocaleContextHolder.getLocale();
            progress.startWorker(taskId, "doc-edit-", () -> {
                try {
                    work.run(taskId);
                } catch (Exception e) {
                    log.warn("[EDITOR] 실패 doc={}: {}", docId, e.toString());
                    progress.publish(taskId, IndexingProgressEvent.error(docId, message(e, locale)));
                } finally {
                    lease.close();
                }
            });
            handed = true;
            return taskId;
        } finally {
            if (!handed) lease.close();
        }
    }

    private String message(Exception e, Locale locale) {
        return e.getMessage() == null || e.getMessage().isBlank() ? Reason.of("editor.fail.save").in(messages, locale) : Reason.of(e, messages, locale);
    }

    private void stage(String taskId, String stage, int done, int total, String message) {
        progress.publish(taskId, IndexingProgressEvent.of(stage, done, total, null, message));
    }

    private static List<Patch> hunksOf(DocumentEditService.Planned p) {
        List<Patch> out = new ArrayList<>();
        int shift = 0;
        for (EditPlanner.Hunk h : p.plan().hunks()) {
            out.add(new Patch(h.start() + shift, h.lines().size(), List.copyOf(p.doc().lines().subList(h.start(), h.end()))));
            shift += h.lines().size() - (h.end() - h.start());
        }
        return out;
    }

    private void run(String taskId, EditorDocument d, DocumentEditService.Planned planned, Hand hand, boolean keywords, Asker who) throws Exception {
        EditPlanner.Plan plan = planned.plan();
        stage(taskId, "backup", 0, 0, "백업");
        String backup = ensureBackup(d.docId());

        SectionIndex was = edits.sections(d, d.lines());
        SectionIndex now = edits.sections(d, plan.lines());
        String time = Instant.now().toString();
        List<Document> docs = new ArrayList<>();
        List<EditPlanner.Kind> kinds = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> added = new ArrayList<>();
        List<String> order = new ArrayList<>();
        List<SavedChunk> saved = new ArrayList<>();
        Map<String, Map<String, Object>> meta = new LinkedHashMap<>();
        Map<String, Map<String, String>> metaBefore = new LinkedHashMap<>();
        List<KeywordSearchRepository.Position> positions = new ArrayList<>();
        AdminService.ChunkRow base = d.chunks().get(0);
        DocumentLineMap.Entry baseEntry = d.map().entries().get(0);

        for (EditPlanner.Item i : plan.items()) {
            AdminService.ChunkRow row = i.from() < 0 ? null : d.chunks().get(i.from());
            DocumentLineMap.Entry entry = i.from() < 0 ? null : d.map().entries().get(i.from());
            if (row != null) {
                base = row;
                baseEntry = entry;
            }
            if (i.kind() == EditPlanner.Kind.GONE) {
                removed.add(row.id());
                saved.add(new SavedChunk(row.id(), row.fullText(), row.metadata()));
                continue;
            }
            int index = order.size();
            Map<String, Object> here = i.start() < 0 ? null : now.meta(i.start(), i.end());
            Map<String, Object> section = here == null ? null : baseEntry.aligned() ? sectionChanges(base, baseEntry, was, here) : sectionAnew(base, here);
            // 새 청크의 제목과 장 번호는 물려받을 것이 아니라 자기 자리의 것이다
            if (row == null && here != null) for (String k : List.of(MetaKey.HEADING, MetaKey.CHAPTER_NO)) section.put(k, here.get(k));
            if (i.kind() == EditPlanner.Kind.SAME) {
                order.add(row.id());
                Map<String, Object> change = new LinkedHashMap<>(section == null ? Map.of() : section);
                if (!String.valueOf(index).equals(row.metadata().get(MetaKey.CHUNK_INDEX))) change.put(MetaKey.CHUNK_INDEX, index);
                if (change.isEmpty()) continue;
                meta.put(row.id(), change);
                Map<String, String> old = new LinkedHashMap<>();
                change.keySet().forEach(k -> old.put(k, row.metadata().get(k)));
                metaBefore.put(row.id(), old);
                positions.add(position(row.id(), merged(row.metadata(), change)));
                continue;
            }
            String id = row == null ? UUID.randomUUID().toString() : row.id();
            order.add(id);
            if (row == null) added.add(id);
            else saved.add(new SavedChunk(id, row.fullText(), row.metadata()));
            boolean byHand = hand != null && i.from() == hand.chunk() && !hand.meta().isEmpty();
            AdminService.ChunkRow own = byHand ? with(row, hand.meta()) : row;
            Map<String, Object> m = chunkMeta(byHand ? own : base, own, i.text(), section, index, time);
            if (byHand) m.put(MetaKey.EDITED_AT, time);
            // 어긋난 청크를 MD 내용으로 다시 만들었다 — 재인덱싱하면 사라질 손편집이 이제 없다
            if (entry != null && !entry.aligned()) m.remove(MetaKey.EDITED_AT);
            docs.add(new Document(id, i.text(), m));
            kinds.add(i.kind());
        }

        int failedKeywords = keywords ? enrich(taskId, d, docs, kinds) : 0;
        List<Document> ready = docs.stream().map(SearchTextBuilder::precompute).toList();
        stage(taskId, "embedding", 0, ready.size(), "임베딩");
        List<float[]> vectors = embed(d.docId(), ready, "editor.fail.embed-save");

        Summary summary = summary(plan);
        Map<String, String> written = new LinkedHashMap<>();
        ready.forEach(x -> written.put(x.getId(), notes(x.getMetadata())));
        String old = read(d.mdPath());
        Before before = new Before(d.chunks().stream().map(AdminService.ChunkRow::id).toList(), saved, metaBefore, added, written, joined(d, d.lines()).equals(old) ? null : old);
        String text = joined(d, plan.lines());
        long id = history.insert(d.docId(), who.actor().user(), d.mdPath().getFileName().toString(), TextHash.sha256(old), TextHash.sha256(text), backup,
                json.writeValueAsString(summary), json.writeValueAsString(before), json.writeValueAsString(hunksOf(planned)));
        write(taskId, d, id, text, new Change(ready, vectors, removed, meta, positions, order), before);
        audit("document.edit", d.docId(), who.actor(), id, summary);
        log.info("[EDITOR] 저장 doc={} edit={} 고침={} 새 청크={} 지움={} 따라 바뀜={} 순번·절만={}", d.docId(), id, summary.edited(), summary.added(), summary.removed(),
                summary.followed(), meta.size());
        progress.publish(taskId, IndexingProgressEvent.of("done", 1, 1, null,
                failedKeywords > 0 ? Reason.of("editor.done.keywords-failed", failedKeywords).in(messages, who.locale()) : ""));
    }

    /** @param unreachable 서버가 답하지 않았을 때의 까닭 — 글이 너무 긴 것은 다시 해도 같으므로 따로 말한다 */
    private List<float[]> embed(String docId, List<Document> docs, String unreachable) {
        try {
            return vectorStore.embed(docs);
        } catch (InputTooLongException e) {
            int longest = docs.stream().mapToInt(x -> x.getText().length()).max().orElse(0);
            throw new FailedException("editor.fail.too-long", longest);
        } catch (RuntimeException e) {
            log.warn("[EDITOR] 임베딩 실패 doc={}: {}", docId, e.toString());
            throw new FailedException(unreachable);
        }
    }

    /**
     * 임시 MD → 한 트랜잭션 → 제자리로. 트랜잭션이 실패하면 임시 파일을 지우고 아무것도 바뀌지 않은 채 예외다.
     *
     * @param before Chroma 처럼 스스로 되돌아가지 않는 저장소에서 도중에 실패했을 때의 되돌릴 모습
     */
    private void write(String taskId, EditorDocument d, long editId, String text, Change change, Before before) throws IOException {
        Path tmp = temp(d.mdPath(), editId);
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        // 이제부터는 취소로 끊지 않는다
        progress.beginUploadCommit(taskId);
        stage(taskId, "storing", 0, 0, "저장");
        try {
            tx.executeWithoutResult(s -> {
                store(d, change);
                history.setStatus(editId, DocumentEditRepository.STORED);
            });
        } catch (MeanwhileChangedException e) {
            Files.deleteIfExists(tmp);
            history.setStatus(editId, DocumentEditRepository.FAILED);
            throw e;
        } catch (RuntimeException e) {
            Files.deleteIfExists(tmp);
            history.setStatus(editId, DocumentEditRepository.FAILED);
            log.error("[EDITOR] 쓰기 실패 doc={} edit={}", d.docId(), editId, e);
            throw new FailedException(vectorStore.transactional() || putBack(d, before, change) ? "editor.fail.rolled-back" : HALF_DONE);
        }
        try {
            move(tmp, d.mdPath());
        } catch (IOException e) {
            log.error("[EDITOR] MD 를 옮기지 못했다 doc={} edit={}", d.docId(), editId, e);
            throw new FailedException("editor.fail.md-move", String.valueOf(e.getMessage()));
        }
        history.applied(editId, edits.open(d.docId()).token());
    }

    /** 저장을 준비하는 사이에 쓰려던 청크를 누가 고쳤다 — 아무것도 쓰지 않았다. */
    private static final class MeanwhileChangedException extends FailedException {
        MeanwhileChangedException() {
            super("editor.fail.meanwhile");
        }
    }

    private void store(EditorDocument d, Change c) {
        requireUnchanged(d, c);
        List<Document> docs = withDocumentTags(d.docId(), c.docs());
        Map<String, String> hashes = new HashMap<>();
        for (Document x : docs) hashes.put(x.getId(), reuse.currentChunkHash(x.getId()));
        vectorStore.write(d.version(), docs, c.vectors());
        if (!c.removed().isEmpty()) vectorStore.deleteByDocIds(DocRegistry.SHARED, d.version(), c.removed());
        vectorStore.updateMetadata(d.version(), c.meta());
        List<String> stale = new ArrayList<>(c.removed());
        docs.forEach(x -> stale.add(x.getId()));
        keywordRepo.deleteBySpringDocIds(stale);
        keywordRepo.indexChunks(docs);
        keywordRepo.updatePositions(c.positions());
        DocRegistry.DocRegistryEntry e = docRegistry.findByDocId(d.docId(), DocRegistry.SHARED)
                .orElseThrow(() -> new FailedException("editor.fail.deleted"));
        docRegistry.put(d.docId(), DocRegistry.SHARED, new DocRegistry.DocRegistryEntry(e.sha256(), e.version(), e.indexedAt(), c.order().size(), c.order(),
                e.errors(), e.chunkOverlap(), e.displayName()));
        // 고친 청크를 근거로 한 옛 답변이 그대로 재사용되지 않게 알린다. 제목의 번호만 바뀐 청크는 내용이 그대로라 해시만 옮긴다
        Map<String, String> was = new HashMap<>();
        d.chunks().forEach(r -> was.put(r.id(), r.fullText()));
        for (Document x : docs) {
            String old = was.get(x.getId());
            if (old != null && ChunkMatch.renumbered(old, x.getText())) reuse.carryChunkHash(x.getId(), hashes.get(x.getId()), reuse.currentChunkHash(x.getId()));
            else reuse.invalidateChunkIfHashChanged(x.getId(), hashes.get(x.getId()));
        }
        reuse.markChunksDeleted(c.removed());
    }

    /**
     * 쓸 청크와 지울 청크가 이 일을 시작할 때 읽은 그대로인가 — LLM·임베딩을 기다리는 사이에, 문서 잠금을 잡지 않는 작업(청크만 바꾸는 저장, 청크 하나의
     * 재인덱싱)이 고친 것을 덮지 않는다.
     */
    private void requireUnchanged(EditorDocument d, Change c) {
        Set<String> ids = new LinkedHashSet<>(c.removed());
        c.docs().forEach(x -> ids.add(x.getId()));
        List<AdminService.ChunkRow> read = d.chunks().stream().filter(r -> ids.contains(r.id())).toList();
        Map<String, Document> now = new HashMap<>();
        vectorStore.findByIds(DocRegistry.SHARED, d.version(), read.stream().map(AdminService.ChunkRow::id).toList()).forEach(x -> now.put(x.getId(), x));
        for (AdminService.ChunkRow r : read) {
            Document x = now.get(r.id());
            if (x == null || !Objects.equals(x.getText(), r.fullText()) || !notes(x.getMetadata()).equals(notes(r.metadata()))) throw new MeanwhileChangedException();
        }
    }

    /** 태그는 문서의 것이고 저장과 따로 바뀐다 — 저장을 시작할 때 읽은 청크나 되살릴 옛 청크에 적힌 값이 아니라 지금 문서의 값을 적는다. */
    private List<Document> withDocumentTags(String docId, List<Document> docs) {
        String tags = docRegistry.tagsCsv(docId);
        if (tags == null) return docs;
        return docs.stream().map(x -> {
            Map<String, Object> m = new HashMap<>(x.getMetadata());
            if (tags.isBlank()) m.remove(MetaKey.TAGS);
            else m.put(MetaKey.TAGS, tags);
            return new Document(x.getId(), x.getText(), m);
        }).toList();
    }

    /** 청크에 손으로 적을 수 있는 두 값(맥락·키워드)의 해시. */
    private static String notes(Map<String, ?> meta) {
        return TextHash.sha256(Objects.toString(meta.get(MetaKey.CHUNK_CONTEXT), "") + "\n" + Objects.toString(meta.get(MetaKey.EXCERPT_KEYWORDS), ""));
    }

    /** 트랜잭션이 없는 저장소(Chroma)의 되돌리기 — 못 하면 재인덱싱으로 맞출 수 있다고 로그에 남긴다(MD 는 바뀌지 않았다). */
    private boolean putBack(EditorDocument d, Before before, Change failed) {
        try {
            List<Document> docs = before.chunks().stream().map(c -> SearchTextBuilder.precompute(new Document(c.id(), c.text(), new HashMap<>(c.meta())))).toList();
            vectorStore.write(d.version(), docs, vectorStore.embed(docs));
            if (!before.added().isEmpty()) vectorStore.deleteByDocIds(DocRegistry.SHARED, d.version(), before.added());
            Map<String, Map<String, Object>> meta = new LinkedHashMap<>();
            before.meta().forEach((id, m) -> meta.put(id, new LinkedHashMap<>(m)));
            vectorStore.updateMetadata(d.version(), meta);
            return true;
        } catch (RuntimeException e) {
            log.error("[EDITOR] 되돌리지 못했다 doc={} — 변환 MD 는 그대로이므로 재인덱싱하면 맞춰진다 (청크 {}개)", d.docId(), failed.docs().size(), e);
            return false;
        }
    }

    // ── 청크 메타데이터 ───────────────────────────────────────────────────────

    /**
     * 절 정보 중 바뀐 것만 — 저장된 값이 지금 규칙으로 계산한 옛 값과 같을 때만 새 값으로 바꾼다. 예전 버전이 다른 규칙으로 적은 값을 편집 한 번에
     * 줄줄이 고쳐 쓰지 않기 위해서다.
     */
    private static Map<String, Object> sectionChanges(AdminService.ChunkRow base, DocumentLineMap.Entry entry, SectionIndex was, Map<String, Object> now) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!entry.aligned()) return out;
        Map<String, Object> then = was.meta(entry.start(), entry.end());
        for (String k : SectionIndex.KEYS) {
            String stored = base.metadata().get(k);
            if (Objects.equals(stored, text(then.get(k))) && !Objects.equals(stored, text(now.get(k)))) out.put(k, now.get(k));
        }
        return out;
    }

    /** 어긋나 있던 청크가 자리를 찾았다 — 견줄 옛 자리가 없으므로 지금 자리의 절 정보로 맞춘다. */
    private static Map<String, Object> sectionAnew(AdminService.ChunkRow base, Map<String, Object> now) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : SectionIndex.KEYS) if (!Objects.equals(base.metadata().get(k), text(now.get(k)))) out.put(k, now.get(k));
        return out;
    }

    private static String text(Object o) {
        return o == null ? null : o.toString();
    }

    private static Map<String, Object> chunkMeta(AdminService.ChunkRow base, AdminService.ChunkRow own, String text, Map<String, Object> section, int index, String time) {
        Map<String, Object> m = new HashMap<>(base.metadata());
        if (own == null) {
            for (String k : List.of(MetaKey.IMAGE_PATHS, MetaKey.EDITED_AT, MetaKey.EXCERPT_KEYWORDS, MetaKey.CHUNK_CONTEXT, "section")) m.remove(k);
        }
        if (section != null) {
            section.forEach((k, v) -> {
                if (v == null) m.remove(k);
                else m.put(k, v);
            });
        }
        m.put(MetaKey.CHUNK_INDEX, index);
        // 마지막으로 색인된 시각. "손으로 고친 청크"의 표식(edited_at)은 찍지 않는다 — 그 표식은 재인덱싱하면 사라질 편집을 세는 것이고, 여기서 고친 내용은
        // 변환 MD 에 있어 사라지지 않는다.
        m.put(MetaKey.COLLECTED_AT, time);
        String images = AdminService.syncImagePaths(own == null ? null : own.metadata().get(MetaKey.IMAGE_PATHS), own == null ? null : own.fullText(), text);
        if (images == null) m.remove(MetaKey.IMAGE_PATHS);
        else m.put(MetaKey.IMAGE_PATHS, images);
        m.put(MetaKey.CHUNK_CONTEXT, own == null ? KeywordExtractor.buildStructuralContext(new Document("", new HashMap<>(m)))
                : KeywordExtractor.withStructuralLine(own.metadata().getOrDefault(MetaKey.CHUNK_CONTEXT, ""), base.metadata(), m));
        return m;
    }

    private static AdminService.ChunkRow with(AdminService.ChunkRow row, Map<String, String> meta) {
        Map<String, String> m = new HashMap<>(row.metadata());
        m.putAll(meta);
        return new AdminService.ChunkRow(row.id(), row.textPreview(), row.fullText(), m);
    }

    private static Map<String, Object> merged(Map<String, String> stored, Map<String, Object> change) {
        Map<String, Object> m = new HashMap<>(stored);
        m.putAll(change);
        return m;
    }

    private static KeywordSearchRepository.Position position(String id, Map<String, Object> m) {
        return new KeywordSearchRepository.Position(id, Objects.toString(m.get(MetaKey.PAGE_OR_SLIDE), ""), Objects.toString(m.get(MetaKey.CHAPTER_NO), ""),
                Objects.toString(m.get(MetaKey.CHUNK_INDEX), ""));
    }

    /**
     * 고친 청크와 새 청크의 맥락·키워드를 다시 만든다(따라 바뀐 청크는 내용이 그대로라 만들지 않는다). 모델이 답하지 않으면 고친 청크는 옛 값을 둔다.
     *
     * @return 새로 만들지 못한 청크 수
     */
    private int enrich(String taskId, EditorDocument d, List<Document> docs, List<EditPlanner.Kind> kinds) {
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) if (kinds.get(i) != EditPlanner.Kind.FOLLOW) at.add(i);
        if (at.isEmpty()) return 0;
        stage(taskId, "enriching", 0, at.size(), "맥락·키워드");
        return ChunkNotes.make(keywordExtractor, docs, at, i -> kinds.get(i) == EditPlanner.Kind.NEW, new Semaphore(props.indexingSafe().maxConcurrentLlmCalls()),
                d.filename(), e -> progress.publish(taskId, e));
    }

    // ── 저장 취소 ─────────────────────────────────────────────────────────────

    /** 지금 취소할 수 있는 저장 — 그 뒤로 문서가 바뀌지 않았을 때만. */
    public Optional<DocumentEditRepository.Edit> undoable(EditorDocument d) {
        return d.state() == EditorDocument.State.OK ? history.undoable(d.docId(), d.token()) : Optional.empty();
    }

    /**
     * 화면이 [마지막 저장 취소] 옆에 보일 것 — 취소할 수 없으면 {@code null}.
     *
     * @param viewer 보는 사람 — 다른 사람이 저장한 것이면 그 이름을 함께 알린다. 모르고 남의 저장을 취소하지 않게
     */
    public EditorView.LastSave lastSave(EditorDocument d, String viewer) {
        return undoable(d).map(e -> {
            String by = Objects.equals(e.editor(), viewer) ? null : Objects.requireNonNullElse(history.editorName(e.editor()), "?");
            return new EditorView.LastSave(UtcTime.iso(e.createdAt()), by, summaryOf(e), retouched(d, e));
        }).orElse(null);
    }

    /** 이 저장 뒤에 맥락·키워드를 손질한 청크의 수 — 본문이 그대로라 취소할 수 있지만, 취소하면 그 손질도 저장 전으로 돌아가므로 먼저 알린다. */
    private int retouched(EditorDocument d, DocumentEditRepository.Edit e) {
        Map<String, String> written = json.readValue(e.beforeJson(), Before.class).written();
        if (written == null) return 0;
        return (int) d.chunks().stream().filter(r -> written.containsKey(r.id()) && !written.get(r.id()).equals(notes(r.metadata()))).count();
    }

    private Summary summaryOf(DocumentEditRepository.Edit e) {
        return json.readValue(e.summaryJson(), Summary.class);
    }

    public int pendingProposals(String docId) {
        return history.pendingProposals(docId);
    }

    /** 마지막 저장을 취소한다 — 이전 본문·맥락을 그대로 되살리므로 LLM 은 부르지 않고 임베딩만 다시 한다. */
    public String undo(String docId, String token, String editor) {
        Asker who = who(editor);
        return locked(docId, () -> {
            EditorDocument d = edits.open(docId);
            if (!d.token().equals(token)) throw new DocumentEditService.ChangedException();
            DocumentEditRepository.Edit e = undoable(d).orElseThrow(() -> new RefusedException("editor.why.nothing-to-undo"));
            return taskId -> undo(taskId, d, e, who);
        });
    }

    private void undo(String taskId, EditorDocument d, DocumentEditRepository.Edit e, Asker who) throws Exception {
        Before before = json.readValue(e.beforeJson(), Before.class);
        List<String> lines = new ArrayList<>(d.lines());
        Patch[] patches = json.readValue(e.mdBeforeJson(), Patch[].class);
        for (int i = patches.length - 1; i >= 0; i--) {
            lines.subList(patches[i].at(), patches[i].at() + patches[i].length()).clear();
            lines.addAll(patches[i].at(), patches[i].lines());
        }
        String text = before.markdown() != null ? before.markdown() : joined(d, lines);
        if (!TextHash.sha256(text).equals(e.mdHashBefore())) throw new FailedException("editor.fail.md-restore");

        List<Document> docs = before.chunks().stream().map(c -> SearchTextBuilder.precompute(new Document(c.id(), c.text(), new HashMap<>(c.meta())))).toList();
        stage(taskId, "embedding", 0, docs.size(), "임베딩");
        List<float[]> vectors = embed(d.docId(), docs, "editor.fail.embed-undo");
        Map<String, AdminService.ChunkRow> rows = new HashMap<>();
        d.chunks().forEach(r -> rows.put(r.id(), r));
        Map<String, Map<String, Object>> meta = new LinkedHashMap<>();
        List<KeywordSearchRepository.Position> positions = new ArrayList<>();
        before.meta().forEach((id, m) -> {
            Map<String, Object> change = new LinkedHashMap<>(m);
            meta.put(id, change);
            positions.add(position(id, merged(rows.get(id).metadata(), change)));
        });
        Path tmp = temp(d.mdPath(), e.id());
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        progress.beginUploadCommit(taskId);
        stage(taskId, "storing", 0, 0, "저장");
        try {
            tx.executeWithoutResult(s -> {
                store(d, new Change(docs, vectors, before.added(), meta, positions, before.order()));
                history.setStatus(e.id(), DocumentEditRepository.UNDOING);
            });
        } catch (MeanwhileChangedException x) {
            Files.deleteIfExists(tmp);
            throw x;
        } catch (RuntimeException x) {
            Files.deleteIfExists(tmp);
            log.error("[EDITOR] 저장 취소 실패 doc={} edit={}", d.docId(), e.id(), x);
            throw new FailedException(vectorStore.transactional() ? "editor.fail.undo-rolled-back" : HALF_DONE);
        }
        move(tmp, d.mdPath());
        history.setStatus(e.id(), DocumentEditRepository.UNDONE);
        audit("document.edit.undo", d.docId(), who.actor(), e.id(), summaryOf(e));
        log.info("[EDITOR] 저장 취소 doc={} edit={}", d.docId(), e.id());
        progress.publish(taskId, IndexingProgressEvent.of("done", 1, 1, null, ""));
    }

    // ── 백업·기동 때 이어 하기 ─────────────────────────────────────────────────

    /**
     * 그날 첫 저장 직전에 한 번만 DB 를 백업한다 — 보존이 개수라 저장마다 뜨면 매일 뜨는 백업을 밀어낸다. 가까운 되돌리기는 저장 취소가 맡는다. 고칠 문서의
     * 변환 MD 도 그 백업 옆에 함께 둔다(DB 만 되돌리면 다음 재인덱싱이 고친 내용을 되살린다).
     */
    private String ensureBackup(String docId) throws IOException {
        String name = history.lastBackupName();
        String today = LocalDate.now(zone).format(DateTimeFormatter.BASIC_ISO_DATE);
        if (name == null || !name.contains(today) || !Files.isRegularFile(backups.backupFile(name))) {
            DatabaseBackupService.RunResult r = backups.run("pre-edit");
            if (!r.ok()) throw new FailedException("editor.fail.backup", String.valueOf(r.error()));
            name = r.file();
        }
        List<Path> files = new ArrayList<>();
        for (String f : List.of(docId + ".md", docId + "_corrected.md")) {
            Path p = Path.of(props.dataDir()).resolve("converted").resolve(f);
            if (Files.isRegularFile(p)) files.add(p);
        }
        backups.copyConvertedFiles(name, files);
        return name;
    }

    /** 저장 도중 앱이 멈췄으면 — 청크까지 바뀐 저장은 MD 를 마저 옮기고, 그 앞에서 멈춘 저장은 임시 파일만 치운다. */
    @EventListener(ApplicationReadyEvent.class)
    public void finishInterrupted() {
        try {
            for (DocumentEditRepository.Edit e : history.unfinished()) {
                Path md = Path.of(props.dataDir()).resolve("converted").resolve(e.mdFile());
                Path tmp = temp(md, e.id());
                if (DocumentEditRepository.SAVING.equals(e.status())) {
                    Files.deleteIfExists(tmp);
                    history.setStatus(e.id(), DocumentEditRepository.FAILED);
                    log.warn("[EDITOR] 저장이 끝나기 전에 앱이 멈췄다 — 바뀐 것은 없다 doc={} edit={}", e.docId(), e.id());
                    continue;
                }
                boolean undoing = DocumentEditRepository.UNDOING.equals(e.status());
                String want = undoing ? e.mdHashBefore() : e.mdHashAfter();
                if (Files.isRegularFile(tmp) && TextHash.sha256(read(tmp)).equals(want) || Files.isRegularFile(md) && TextHash.sha256(read(md)).equals(want)) {
                    if (Files.isRegularFile(tmp)) move(tmp, md);
                    if (undoing) history.setStatus(e.id(), DocumentEditRepository.UNDONE);
                    else history.applied(e.id(), edits.open(e.docId()).token());
                    log.warn("[EDITOR] 저장 도중 멈춘 앱의 변환 MD 를 마저 옮겼다 doc={} edit={}", e.docId(), e.id());
                } else {
                    history.setStatus(e.id(), DocumentEditRepository.FAILED);
                    log.error("[EDITOR] 저장한 청크와 변환 MD 가 어긋났고 임시 파일도 없다 doc={} edit={} — 편집 화면이 어긋난 구간을 표시한다", e.docId(), e.id());
                }
            }
        } catch (Exception e) {
            log.warn("[EDITOR] 끝나지 않은 저장을 확인하지 못했다: {}", e.toString());
        }
    }

    private static String joined(EditorDocument d, List<String> lines) {
        return String.join(d.crlf() ? "\r\n" : "\n", lines);
    }

    private static Path temp(Path md, long editId) {
        return md.resolveSibling(md.getFileName() + ".edit-" + editId + ".tmp");
    }

    private static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 저장을 부탁한 사람 — 저장은 워커 스레드가 끝내므로 누가 어디서 어느 언어로 부탁했는지를 요청 스레드에서 떠 둔다. */
    private record Asker(AuditLogger.Actor actor, Locale locale) {}

    private Asker who(String editor) {
        return new Asker(audit == null ? new AuditLogger.Actor(editor, null) : audit.actorOf(editor), LocaleContextHolder.getLocale());
    }

    /** 감사 기록 — 본문은 남기지 않는다. 기록 실패는 저장 결과를 바꾸지 않는다. */
    private void audit(String action, String docId, AuditLogger.Actor who, long editId, Summary s) {
        if (audit == null) return;
        try {
            audit.log(who, action, docId, Map.of("edit", editId, "edited", s.edited(), "added", s.added(), "removed", s.removed(),
                    "followed", s.followed()));
        } catch (RuntimeException e) {
            log.debug("[EDITOR] 감사 기록 실패: {}", e.getMessage());
        }
    }
}
