package com.example.ragagent.service;

import com.example.ragagent.exception.DocumentsMovingException;
import com.example.ragagent.model.DocumentVersion;
import com.example.ragagent.repository.DocVersionRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 어떤 문서 버전이 있고 무엇이 기본인가 (DOCUMENT_VERSION_DESIGN §4). 버전을 읽는 코드는 모두 이 빈을 지난다.
 *
 * <p><b>{@code latest} 는 버전 이름이 아니라 "기본 버전"의 별명이다.</b> 요청이 들어오는 자리에서 {@link #resolve} 로 실제 이름을 얻고, 그
 * 아래로는 실제 이름만 다닌다. 처음에는 기본 버전의 이름이 {@code latest} 라 버전을 쓰지 않는 배포는 달라지는 것이 없다. 코드에
 * {@code "latest"} 를 다시 박으면 기본 버전의 이름이 바뀐 배포에서 <b>오류 없이 빈 결과</b>만 나온다 — {@code DocumentVersionConventionTest} 가
 * 막는다.
 *
 * <p>값은 메모리 사본이고 바뀔 때마다 통째로 갈아 끼운다(읽는 쪽은 잠그지 않는다).
 */
@Service
public class DocumentVersions {

    private static final Logger log = LoggerFactory.getLogger(DocumentVersions.class);

    private record Snapshot(String defaultName, List<String> names) {}

    private static final Snapshot LATEST_ONLY = new Snapshot(DocumentVersion.LATEST, List.of(DocumentVersion.LATEST));

    private final DocVersionRepository repository;
    private volatile Snapshot snapshot = LATEST_ONLY;

    @Autowired
    public DocumentVersions(DocVersionRepository repository) {
        this.repository = repository;
    }

    /**
     * 버전이 {@code latest} 하나뿐인 배포 — 이 빈을 세터로 받는 클래스가 빈이 없을 때(단위 테스트) 쓴다. 저장하지 않는다.
     */
    public static DocumentVersions latestOnly() {
        return new DocumentVersions(null);
    }

    @PostConstruct
    void load() {
        int adopted = repository.adoptFromDocuments();
        if (adopted > 0) log.info("[VERSION] 문서에만 있던 버전 {}개를 목록에 더했다", adopted);
        reload();
    }

    /** 저장된 목록을 다시 읽는다. */
    public synchronized void reload() {
        if (repository == null) return;
        List<DocVersionRepository.Row> rows = repository.findAll();
        String defaultName = rows.stream().filter(DocVersionRepository.Row::isDefault).findFirst()
                .map(DocVersionRepository.Row::name).orElse(DocumentVersion.LATEST);
        Set<String> names = new LinkedHashSet<>();
        names.add(defaultName);
        for (DocVersionRepository.Row r : rows) names.add(r.name());
        snapshot = new Snapshot(defaultName, List.copyOf(names));
    }

    /**
     * 밖에서 온 버전을 실제 이름으로 — 비었거나 {@code latest}(대소문자 무시)면 기본 버전, 아니면 다듬은 이름({@link DocumentVersion#of}).
     * 목록에 없는 이름도 그대로 돌려준다(검색은 0건이고, 업로드는 {@link #register} 로 만든다).
     *
     * @throws IllegalArgumentException 버전으로 쓸 수 없는 이름
     */
    public String resolve(String raw) {
        Snapshot now = snapshot;
        // 이미 있는 이름은 지금의 이름 규칙에 어긋나도 받는다 — 안 그러면 옛 규칙으로 만든 버전의 문서에 닿지 못한다.
        if (raw != null && !DocumentVersion.LATEST.equals(raw) && now.names().contains(raw)) return raw;
        String name = DocumentVersion.of(raw);
        return DocumentVersion.LATEST.equalsIgnoreCase(name) ? now.defaultName() : name;
    }

    /** 이 버전으로 문서를 올린다 — 목록에 없으면 더한다. 이름은 이미 {@link #resolve} 를 지난 것이어야 한다. */
    public void register(String name) {
        if (repository == null || snapshot.names().contains(name)) return;
        if (repository.addIfAbsent(name)) log.info("[VERSION] 새 문서 버전 '{}'", name);
        reload();
    }

    public String defaultName() {
        return snapshot.defaultName();
    }

    /** 기본 버전이 맨 앞이고 그다음은 이름순. 언제나 하나 이상이다. */
    public List<String> names() {
        return snapshot.names();
    }

    /** 버전이 둘 이상인가 — 출처와 프롬프트에 버전을 적는 것은 그때뿐이다(하나면 예전과 글자까지 같다). */
    public boolean multiple() {
        return snapshot.names().size() > 1;
    }

    /** 이름 뒤에 붙일 버전 — 버전이 하나뿐이거나 모르면 {@code null}. */
    public String labelOf(Object version) {
        if (version == null || !multiple()) return null;
        String v = version.toString().strip();
        return v.isEmpty() ? null : v;
    }

    // ── 대화 한 턴 동안 이름이 바뀌지 않게 ──────────────────────────────────────

    private static final int ALL_TURNS = 1_000_000;
    /** 옮기는 중이면 새 질문이 기다리는 시간 — 보통 몇 초면 끝난다. */
    static final Duration TURN_WAIT = Duration.ofSeconds(30);
    /** 공정하게 — 옮기기가 기다리기 시작하면 그 뒤에 온 질문은 뒤에 선다. 안 그러면 질문이 이어지는 동안 옮기기가 시작되지 못한다. */
    private final Semaphore turns = new Semaphore(ALL_TURNS, true);

    /** 두 번 닫아도 한 번만 푼다. */
    public final class Stay implements AutoCloseable {
        private final int permits;
        private final AtomicBoolean open = new AtomicBoolean(true);

        private Stay(int permits) {
            this.permits = permits;
        }

        @Override
        public void close() {
            if (open.compareAndSet(true, false)) turns.release(permits);
        }
    }

    /**
     * 대화 한 턴의 시작 — <b>버전을 {@link #resolve 풀기 전에}</b> 부르고 턴이 저장된 뒤에 닫는다(다른 스레드에서 닫아도 된다). 턴은 처음에 푼 이름으로
     * 검색하고 저장하므로, 그사이 이름이 바뀌면 답변은 0건이 되고 저장된 턴은 없는 버전에 남는다.
     *
     * @throws DocumentsMovingException 문서를 옮기는 중이고 {@link #TURN_WAIT} 안에 끝나지 않았다
     */
    public Stay stay() {
        Stay s = acquire(1, TURN_WAIT);
        if (s == null) throw new DocumentsMovingException("문서를 다른 버전으로 옮기는 중입니다. 잠시 뒤 다시 질문하세요.");
        return s;
    }

    /** 돌고 있는 턴이 모두 끝나기를 기다리고, 닫을 때까지 새 턴을 세워 둔다. 시간 안에 끝나지 않거나 중단되면 {@code null}. */
    Stay quiet(Duration wait) {
        return acquire(ALL_TURNS, wait);
    }

    private Stay acquire(int permits, Duration wait) {
        try {
            return turns.tryAcquire(permits, wait.toMillis(), TimeUnit.MILLISECONDS) ? new Stay(permits) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    // ── 큐레이션 Q&A 의 적용 버전 ─────────────────────────────────────────────

    /**
     * 화면·요청에서 온 적용 버전을 저장 모양으로 — 없으면 {@code null}(모든 버전). 이름은 {@link #resolve} 를 지나므로 {@code latest} 는 그 순간의
     * 기본 버전 이름으로 굳는다(나중에 기본 버전이 바뀌어도 그 항목의 버전은 그대로다).
     *
     * @throws IllegalArgumentException 목록에 없는 버전 — 받아 두면 그 항목은 어느 검색에도 나오지 않는다
     */
    public String toScope(List<String> raw) {
        if (raw == null) return null;
        Set<String> out = new LinkedHashSet<>();
        for (String v : raw) {
            if (v == null || v.isBlank()) continue;
            String name = resolve(v);
            if (!names().contains(name)) throw new IllegalArgumentException("없는 문서 버전입니다: " + name);
            out.add(name);
        }
        return out.isEmpty() ? null : String.join(DocumentVersion.SCOPE_SEPARATOR, out);
    }
}
