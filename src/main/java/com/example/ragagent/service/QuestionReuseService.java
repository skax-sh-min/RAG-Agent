package com.example.ragagent.service;

import com.example.ragagent.ingestion.CuratedTextUtils;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.SourcePage;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.model.UsedSection;
import com.example.ragagent.model.UtcTime;
import com.example.ragagent.repository.CuratedQaRepository;
import com.example.ragagent.repository.QuestionReuseRepository;
import com.example.ragagent.security.GuestIdentityResolver;
import com.fasterxml.jackson.annotation.JsonValue;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class QuestionReuseService {

    private static final Logger log = LoggerFactory.getLogger(QuestionReuseService.class);

    /**
     * 추천 목록에 띄울 질문의 길이 상한 — 표시되는 문장(다듬은 질문이 있으면 그것) 기준이다. 50자에서 100자로
     * 올린 것은 다듬은 질문 때문이다: 지시어를 구체 이름으로 풀면 문장이 길어지는 것이 정상이고, 50자에서는
     * 바로 그 질문들이 다시 추천에서 빠졌다. 다듬기(PostAnswerService)도 같은 상한으로 만든다.
     */
    static final int MAX_SUGGESTION_QUESTION_LENGTH = 100;
    /**
     * 추천 검색에 쓰는 입력의 앞부분 길이. 화면은 입력창 내용을 {@code GET ?q=} 로 보내므로, 통째로 실으면 긴 붙여넣기 하나가
     * Tomcat 의 요청 줄 한도(8KB)를 넘겨 {@code Request header is too large} 가 된다 — 화면도 이 값으로 잘라 보낸다
     * ({@code chat.html} 의 {@code SUGGEST_MAX_QUERY_CHARS}). 키워드는 최대 6개라 앞부분이면 충분하다.
     */
    public static final int SUGGEST_MAX_QUERY_CHARS = 200;
    private static final String DELETED_REFERENCE_LABEL = "참조 원문 삭제됨";
    private static final String DELETED_REFERENCE_PREVIEW = "원본 대화가 삭제되어 출처 미리보기를 표시할 수 없습니다.";
    private static final String DELETED_CHUNK_PREVIEW = "이 출처 청크는 삭제되어 원문을 표시할 수 없습니다.";

    private static final Pattern DIRECTIVE_WORD = Pattern.compile(
            "(?:^|\\s)(이거|그거|저거|이것|그것|저것|여기|거기|저기|얘|걔|쟤|요거|저거요)(?:\\s|$)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern HAS_CONCRETE_SIGNAL = Pattern.compile(
            "(?:\\d|[A-Za-z]{3,}|\\.[A-Za-z]{2,4}|[/#:_-]|오류코드|에러코드|클래스|메서드|함수|설정|포트|버전|로그|파일|문서|테이블|컬럼|endpoint|api)",
            Pattern.CASE_INSENSITIVE);

    /**
     * 검증에 떨어진 턴의 부정 캐시 — {@code turnId} 만 기억한다.
     *
     * <p>{@link #suggest} 는 키 입력마다(클라이언트 디바운스 220ms) 후보 최대 {@code limit×4} 행에
     * {@link #validateTurn} 을 돌리는데, 그 판정은 행당 쿼리 둘({@code findAllSourceRefs} +
     * {@code currentChunkHashes})이고 결과는 거의 언제나 영구다 — 출처가 없는 턴에 출처가 생기지
     * 않고, 바뀐 청크의 해시가 스냅샷과 다시 같아지는 일은 없다. 저장된 사실(출처 0건, 통지로
     * 찍힌 {@code status})은 SQL 이 먼저 거르고({@code QuestionReuseRepository.HAS_ACTIVE_SOURCE_PREDICATE}),
     * 해시 대조에서만 드러나는 실패(통지 없이 바뀐 청크 — 큐레이션 편집·비활성화)가 여기 남는다.
     *
     * <p>영구 표시(write-back)가 아니라 TTL 캐시인 이유: "부재"는 되돌아올 수 있다. 큐레이션 청크
     * id 는 결정적({@code curated-{id}[-n]})이라 비활성화 → 재승인이면 같은 id 로 같은 해시가
     * 돌아오고, 벡터 DB 파일 교체·복구도 마찬가지다. 그걸 {@code status=deleted} 로 굳히면 되돌아온
     * 뒤에도 영영 재사용되지 않는다. 영구 표시는 지금처럼 통지 경로의 몫이고, 이 캐시는 그 사이의
     * 반복 확인만 줄인다 — 캐시가 낡아서 생기는 최악은 "되살아난 답변이 TTL 동안 추천에 안 뜬다" 다.
     *
     * <p>{@link #reuseLookup} 은 이 캐시를 <b>읽지 않는다</b>(클릭은 최종 관문이라 늘 신선하게
     * 판정한다) — 실패하면 채우고, 성공하면 지운다. 통지 이벤트로 비울 필요는 없다: 통지는 무효
     * 쪽으로만 움직인다. 현재 대화 항목은 검증 자체를 안 하므로 캐시도 보지 않는다.
     */
    static final Duration INVALID_TURN_TTL = Duration.ofMinutes(10);
    private static final int INVALID_TURN_CACHE_MAX = 10_000;

    private final QuestionReuseRepository repository;
    private final DocRegistry docRegistry;
    private final Cache<Long, Boolean> recentlyInvalidTurns;

    @Autowired
    public QuestionReuseService(QuestionReuseRepository repository, DocRegistry docRegistry) {
        this(repository, docRegistry, Ticker.systemTicker());
    }

    /** 테스트용 — 부정 캐시의 시계를 바꿔 TTL 만료를 재현한다. */
    QuestionReuseService(QuestionReuseRepository repository, DocRegistry docRegistry, Ticker ticker) {
        this.repository = repository;
        this.docRegistry = docRegistry;
        this.recentlyInvalidTurns = Caffeine.newBuilder()
                .expireAfterWrite(INVALID_TURN_TTL)
                .maximumSize(INVALID_TURN_CACHE_MAX)
                .ticker(ticker)
                .build();
    }

    /** 큐레이션 항목의 적용 버전 — 세터 주입(생성자를 테스트가 직접 부른다). 없으면 모든 버전에 쓰는 것으로 본다. */
    private CuratedQaRepository curatedRepository;

    @Autowired(required = false)
    public void setCuratedRepository(CuratedQaRepository curatedRepository) {
        this.curatedRepository = curatedRepository;
    }

    /** 버전이 둘 이상인 배포에서만 출처 이름에 버전을 붙인다 — 세터 주입(없으면 {@code latest} 하나뿐인 배포로 본다). */
    private DocumentVersions versions = DocumentVersions.latestOnly();

    @Autowired(required = false)
    public void setDocumentVersions(DocumentVersions versions) {
        this.versions = versions;
    }

    /** 최근 검증에 떨어져 다음 추천에서 검증 없이 건너뛰는 턴인가 (테스트 관찰용). */
    boolean isRecentlyInvalid(long turnId) {
        return recentlyInvalidTurns.getIfPresent(turnId) != null;
    }

    public void recordTurnSources(long turnId, String userId, String threadId, List<Document> retrievedDocs) {
        recordTurnSources(turnId, userId, threadId, retrievedDocs, List.of());
    }

    /**
     * 턴의 출처 스냅샷 저장. {@code sources}는 FINALIZE에서 응답 참여도가 붙은 뒤의
     * {@link SourceRef} 목록으로, 여기서는 청크별 {@code answerShare}를 함께 기록하기 위해서만
     * 쓴다 — 행 자체는 검색된 청크 <em>전부</em>에 대해 남는다(대화 복원 시 출처 배지가 그대로
     * 나와야 하므로). 참여도는 {@link #validateTurn}의 검증 <em>범위</em>만 좁힌다.
     */
    public void recordTurnSources(long turnId, String userId, String threadId,
                                  List<Document> retrievedDocs, List<SourceRef> sources) {
        if (turnId <= 0 || retrievedDocs == null || retrievedDocs.isEmpty()) return;
        Map<String, Double> sharesByChunkId = sharesByChunkId(sources);
        Map<String, String> hashes = repository.currentChunkHashesByDocs(retrievedDocs);
        List<QuestionReuseRepository.SourceSnapshot> rows = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Document doc : retrievedDocs) {
            String chunkId = doc.getId();
            if (chunkId == null || chunkId.isBlank()) continue;
            if (!seen.add(chunkId)) continue;
            String docId = String.valueOf(doc.getMetadata().getOrDefault(MetaKey.DOC_ID, ""));
            String hash = hashes.getOrDefault(chunkId, "");
            if (hash.isBlank()) continue;
            // 위치 스냅샷 — 청크가 지워지면 chunk_fts_key/vec_document_chunks 조인이 비어 이
            // 값들을 다시 알아낼 방법이 없다. 해시를 "그때 그 청크였나"를 위해 떠 두는 것과
            // 같은 이유이고, 재료는 이미 손에 있는 이 Document 의 메타데이터가 전부다.
            rows.add(new QuestionReuseRepository.SourceSnapshot(
                    chunkId, docId, hash, sharesByChunkId.get(chunkId), "active",
                    metaString(doc, MetaKey.FILENAME),
                    metaString(doc, MetaKey.PAGE_OR_SLIDE),
                    metaString(doc, MetaKey.CHAPTER_NO)));
        }
        repository.saveTurnSourceRefs(turnId, userId, threadId, rows);
    }

    /**
     * 메타데이터 값을 스냅샷용 문자열로. 비었거나 문자열 {@code "null"} 이면 {@code null} —
     * 그래야 조회 쪽 {@code COALESCE} 가 그 자리를 "모름"으로 보고 다음 폴백으로 넘어간다.
     * (벡터 스토어를 왕복한 메타데이터에는 문자열 {@code "null"} 이 실제로 섞여 들어온다.)
     */
    private static String metaString(Document doc, String key) {
        Object raw = doc.getMetadata().get(key);
        if (raw == null) return null;
        String s = raw.toString().trim();
        return (s.isEmpty() || "null".equalsIgnoreCase(s)) ? null : s;
    }

    private static Map<String, Double> sharesByChunkId(List<SourceRef> sources) {
        if (sources == null || sources.isEmpty()) return Map.of();
        Map<String, Double> out = new java.util.HashMap<>();
        for (SourceRef ref : sources) {
            if (ref == null || ref.chunkId() == null || ref.chunkId().isBlank()) continue;
            if (ref.answerShare() == null) continue;
            // 같은 청크가 두 번 실릴 일은 없지만, 실리더라도 큰 쪽이 남는 편이 안전하다.
            out.merge(ref.chunkId(), ref.answerShare(), Math::max);
        }
        return out;
    }

    public void cloneTurnSources(long fromTurnId, long toTurnId, String userId, String threadId) {
        if (fromTurnId <= 0 || toTurnId <= 0) return;
        repository.cloneTurnSourceRefs(fromTurnId, toTurnId, userId, threadId);
    }

    public void markChunkDeleted(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) return;
        repository.markSourceRefsStaleByChunkIds(List.of(chunkId), SourceRef.STALE_DELETED);
    }

    /** 문서를 되돌려 옛 글이 다시 생긴 청크들 — 그 글로 답한 턴의 출처를 다시 살린다. */
    public void reviveChunks(List<String> chunkIds) {
        if (chunkIds != null && !chunkIds.isEmpty()) repository.reviveSourceRefs(chunkIds);
    }

    /**
     * 청크 텍스트만 편집된 경우(재임베딩 없이 {@code AdminService.updateChunk})의 재사용 차단.
     *
     * <p>{@link #invalidateChunkIfHashChanged}로는 잡히지 않는다 — 그 해시는 {@code chunk_fts}에서
     * 계산되는데 텍스트 전용 편집은 FTS 인덱스를 건드리지 않으므로, 저장된 원문이 바뀌었는데도 해시는
     * 그대로다. 즉 편집 직후부터 재인덱싱 전까지 옛 원문 기준의 답변이 계속 재사용될 수 있다.
     */
    public void invalidateChunk(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) return;
        repository.markSourceRefsStaleByChunkIds(List.of(chunkId), SourceRef.STALE_MODIFIED);
    }

    public void markChunksDeleted(List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) return;
        List<String> normalized = chunkIds.stream()
                .filter(v -> v != null && !v.isBlank())
                .distinct()
                .toList();
        if (normalized.isEmpty()) return;
        repository.markSourceRefsStaleByChunkIds(normalized, SourceRef.STALE_DELETED);
    }

    public String currentChunkHash(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) return "";
        return repository.currentChunkHashes(Set.of(chunkId)).getOrDefault(chunkId, "");
    }

    /**
     * 내용이 그대로인 재색인(그림을 DB↔디스크로 옮겨 마커 경로만 바뀐 청크) 뒤에 부른다 — 옛 해시로 떠 둔 재사용 스냅샷을 새 해시로
     * 옮겨 그 답변이 "수정됨"으로 막히지 않게 한다. 해시가 같거나 모르면 아무것도 하지 않는다.
     */
    public void carryChunkHash(String chunkId, String previousHash, String newHash) {
        if (chunkId == null || chunkId.isBlank()) return;
        if (previousHash == null || previousHash.isBlank() || newHash == null || newHash.isBlank()) return;
        if (previousHash.equals(newHash)) return;
        repository.replaceChunkHash(chunkId, previousHash, newHash);
    }

    public void invalidateChunkIfHashChanged(String chunkId, String previousHash) {
        if (chunkId == null || chunkId.isBlank()) return;
        if (previousHash == null || previousHash.isBlank()) return;
        String current = currentChunkHash(chunkId);
        if (current.isBlank()) {
            // 재인덱싱 후 FTS에서 사라졌다 = 이 청크는 더 이상 없다.
            repository.markSourceRefsStaleByChunkIds(List.of(chunkId), SourceRef.STALE_DELETED);
        } else if (!current.equals(previousHash)) {
            repository.markSourceRefsStaleByChunkIds(List.of(chunkId), SourceRef.STALE_MODIFIED);
        }
    }

    /**
     * 입력 중인 질문에 대한 추천 목록.
     *
     * <p>항목마다 {@link Origin}(어디서 온 질문인가)을 함께 돌려준다. <b>현재 대화의 항목은
     * 재사용 검증({@link #validateTurn})을 거치지 않는다</b> — 그 항목의 클릭은 답변 재사용이
     * 아니라 그 질문이 있는 자리로의 이동이라, 근거 청크가 그 뒤 바뀌었든 말든 그 자리는
     * 거기 있다. 같은 이유로 리포지토리도 그 행에는 재사용 술어를 걸지 않는다
     * ({@link QuestionReuseRepository#findSuggestionCandidates}).
     *
     * <p>중복 제거는 후보 순서(현재 대화 → 내 대화 → 그 외 → 최신순)대로 첫 항목을 남기므로,
     * 같은 질문이 이 대화와 남의 대화에 다 있으면 <em>이동</em> 항목이 남는다.
     *
     * <p>검증에 떨어진 후보는 {@link #INVALID_TURN_TTL} 동안 기억해 두고 다음 호출에서는 검증
     * 없이 건너뛴다({@code recentlyInvalidTurns}) — 같은 행을 키 입력마다 다시 확인하지 않기
     * 위해서다.
     *
     * <p>질문 매칭은 입력 문장 통째가 아니라 {@link QuestionKeywords#extract} 가 뽑은 내용어
     * 전부의 부분 일치다 — 어순·조사·의문 표현이 달라도 같은 질문을 찾는다.
     *
     * <p>범위는 언제나 공유(모든 사용자의 턴)다 — "내 질문만" 범위는 화면에서 고를 수 없었고, 기본 배포의 공유 게스트 id
     * 에서는 그 필터가 아무것도 거르지 못해 2026-10-12 에 걷어냈다(PLAN §10.15). 출처 구분은 필터가 아니라 항목마다 붙는
     * {@link Origin} 이 한다.
     *
     * @param threadId 지금 열려 있는 대화. {@code null}/공백이면 어떤 항목도 현재 대화로 분류되지
     *                 않는다(REST 호출)
     * @param version  지금 대화의 문서 버전 — 같은 버전으로 답한 턴만 재사용 후보가 된다
     */
    public List<Suggestion> suggest(String userId, String threadId, String version, String q, int limit) {
        String query = q == null ? "" : q.strip();
        if (query.length() > SUGGEST_MAX_QUERY_CHARS) query = query.substring(0, SUGGEST_MAX_QUERY_CHARS).strip();
        if (query.length() < 2) return List.of();

        // 의문·기능어와 조사·어미를 걷어낸 내용어로 맞춘다. 아무것도 안 남으면(예: "이거 왜 안 돼요")
        // 입력 전체를 키워드 하나로 — 예전의 통째 부분 일치라 어떤 입력도 이전보다 나빠지지 않는다.
        List<String> keywords = QuestionKeywords.extract(query);
        if (keywords.isEmpty()) keywords = List.of(query);

        int fetch = Math.max(limit * 4, 20);
        List<QuestionReuseRepository.CandidateTurn> candidates =
                repository.findSuggestionCandidates(keywords, userId, threadId, version, fetch);

        List<Suggestion> out = new ArrayList<>();
        Set<String> seenQuestions = new LinkedHashSet<>();
        for (QuestionReuseRepository.CandidateTurn c : candidates) {
            // 판정과 표시는 전부 "보여줄 문장" 기준 — 다듬은 질문이 있으면 그것이다. 지시어뿐이라 빠지던
            // 원문도 다듬은 질문으로는 추천에 뜬다.
            String shown = c.displayQuestion();
            if (isTooLongForSuggestion(shown)) continue;
            if (isDirectiveOnlyQuestion(shown)) continue;
            Origin origin = originOf(c, userId, threadId);
            if (origin != Origin.THREAD) {
                if (isRecentlyInvalid(c.turnId())) continue;
                ValidationResult valid = validateTurn(c.turnId(), version);
                if (!valid.reusable()) {
                    recentlyInvalidTurns.put(c.turnId(), Boolean.TRUE);
                    continue;
                }
            }
            String key = normalizeQuestionKey(shown);
            if (!seenQuestions.add(key)) continue;
            out.add(new Suggestion(c.turnId(), shown, summarize(c.answer()), origin, UtcTime.iso(c.createdAt())));
            if (out.size() >= limit) break;
        }
        return out;
    }

    /**
     * 후보 턴이 지금 사용자·대화 기준으로 어디서 온 것인가.
     *
     * <p>사용자 비교는 <b>구별이 가능할 때만</b> 한다. no-auth 의 공유 전략({@code guest-identity=shared})
     * 에서는 모든 방문자가 {@link GuestIdentityResolver#SHARED_ID} 하나를 쓰므로 "내 것"과
     * "남의 것"이 같은 id 다 — 그대로 비교하면 남이 물은 질문까지 전부 "내 질문"으로 뜬다.
     * 그래서 그 경우는 {@link Origin#ELSEWHERE}(다른 대화, 누구 것인지는 모름)로 접는다.
     * 현재 대화 판정은 그 안에서도 성립한다 — 대화 id 는 방문자마다 새로 만들어지기 때문.
     */
    static Origin originOf(QuestionReuseRepository.CandidateTurn c, String userId, String threadId) {
        boolean sameUser = userId != null && userId.equals(c.userId());
        boolean sameThread = threadId != null && !threadId.isBlank() && threadId.equals(c.threadId());
        if (sameUser && sameThread) return Origin.THREAD;
        boolean userDistinguishable = userId != null && !GuestIdentityResolver.SHARED_ID.equals(userId);
        if (!userDistinguishable) return Origin.ELSEWHERE;
        return sameUser ? Origin.MINE : Origin.OTHERS;
    }

    /**
     * 추천 항목 하나를 재사용할 수 있는가 — 범위는 {@link #suggest} 와 같이 언제나 공유다(누구의 턴이든).
     *
     * @param version 재사용하려는 대화의 문서 버전 — 목록을 본 뒤 버전이 바뀌었을 수 있어 누를 때 한 번 더 본다
     */
    public ReuseLookup reuseLookup(long turnId, String version) {
        QuestionReuseRepository.CandidateTurn turn = repository.findTurnForReuse(turnId);
        if (turn == null) {
            return ReuseLookup.notReusable("선택한 항목을 찾을 수 없거나 접근 권한이 없습니다.", null);
        }
        // 새 턴의 질문은 추천 목록에 보였던 문장(다듬은 질문이 있으면 그것)이다. 원문을 복사하면 "그거 어떻게
        // 설정해?"가 새 대화에 그대로 박혀 그 대화의 기록이 의미를 잃는다 — 다른 대화에서는 지시 대상이 없다.
        // 재사용이 안 돼 일반 질의로 떨어질 때도 같은 문장을 보낸다(사용자가 고른 것이 그 문장이다).
        String question = turn.displayQuestion();
        if (turn.docVersion() != null && !turn.docVersion().equals(version)) {
            return ReuseLookup.notReusable(OTHER_VERSION, question);
        }
        ValidationResult valid = validateTurn(turn.turnId(), version);
        if (!valid.reusable()) {
            recentlyInvalidTurns.put(turn.turnId(), Boolean.TRUE);
            return ReuseLookup.notReusable(valid.reason(), question);
        }
        recentlyInvalidTurns.invalidate(turn.turnId());
        List<String> chunkIds = repository.findSourceRefs(turn.turnId()).stream()
            .map(QuestionReuseRepository.SourceSnapshot::chunkId)
            .filter(v -> v != null && !v.isBlank())
            .distinct()
            .toList();
        return ReuseLookup.reusable(turn.turnId(), question, turn.answer(), turn.threadId(), chunkIds,
                turn.responseMode(), turn.directMode(), turn.selectedTags(), turn.excludeHistory());
    }

    public List<SourceRef> sourceRefsForTurn(long turnId) {
        if (turnId <= 0) return List.of();
        Long sourceTurnId = repository.findReusedFromTurnId(turnId);
        long previewTurnId = sourceTurnId != null ? sourceTurnId : turnId;
        List<QuestionReuseRepository.SourcePreviewRow> rows = repository.findSourcePreviewRows(previewTurnId);
        // § 표시 이름 — one batch lookup for the whole turn instead of one per row; toSourceRef()
        // falls back to the real filename for any docId absent from the map.
        List<String> docIds = rows.stream()
                .map(QuestionReuseRepository.SourcePreviewRow::docId)
                .filter(id -> id != null && !id.isBlank())
                .toList();
        Map<String, String> displayNames = docRegistry.findDisplayNames(docIds);
        Map<String, List<UsedSection>> sections = usedSections(previewTurnId, rows);
        List<SourceRef> refs = rows.stream()
                .map(row -> toSourceRef(row, displayNames, sections.getOrDefault(row.chunkId(), List.of())))
                .toList();
        if (!refs.isEmpty()) return refs;
        if (sourceTurnId != null && !repository.existsTurn(sourceTurnId)) {
            return List.of(new SourceRef(
                    DELETED_REFERENCE_LABEL,
                    DELETED_REFERENCE_PREVIEW,
                    null,
                    null,
                    "?"));
        }
        return List.of();
    }

    /**
     * 대화 기록의 한 턴에서 출처 청크 하나를 숨긴다 (채팅 원문 보기 모달의 "현재 대화에서 이 청크
     * 제거"). 표시에서만 사라질 뿐 답변 재사용 검증은 그대로 이 청크를 본다 —
     * {@link QuestionReuseRepository#hideSourceRef} 참고.
     *
     * @return 실제로 숨겨졌으면 {@code true} (이미 숨겨졌거나 그 턴의 출처가 아니면 {@code false})
     */
    public boolean hideSourceForTurn(long turnId, String userId, String threadId, String chunkId) {
        return repository.hideSourceRef(turnId, userId, threadId, chunkId) > 0;
    }

    /**
     * Full untruncated text for one source chunk, for the chat 출처 badge's click-to-expand "원문
     * 보기" modal — unlike {@link #sourceRefsForTurn}'s {@code preview}, which is always capped
     * (§UI 출처 hover 미리보기 길이) for the lightweight hover popover. {@code null} when the chunk
     * no longer exists (deleted/re-indexed since the turn was recorded); callers show a fallback
     * message rather than an empty modal.
     */
    public String chunkFullText(String chunkId) {
        return repository.findChunkFullText(chunkId);
    }

    /**
     * 이 턴의 답변을 지금 다시 내놓아도 되는가.
     *
     * <p><b>검증 대상은 검색된 청크 전부가 아니라 답변에 실제 지분이 있었던 청크</b>다
     * (§2단계 응답 참여도, {@code AnswerAttribution}). topK개가 검색돼도 답변을 실제로 떠받친 건
     * 보통 그중 두세 개이고, 나머지는 한 글자도 답변에 반영되지 않는다 — 그런 청크가 수정됐다는
     * 이유로 멀쩡한 답변을 폐기하면 문서를 손볼 때마다 재사용이 통째로 무력화된다.
     *
     * <p>참여도를 아는 행이 하나도 없으면(컬럼 추가 이전 기록, 귀속이 {@code Method.NONE}으로
     * 끝난 턴) 예전처럼 전체 출처를 검증한다 — 모르는 상태에서 좁히면 조용히 느슨해지므로,
     * 폴백은 항상 엄격한 쪽이어야 한다.
     *
     * <p>근거 청크가 지금 {@code version} 의 검색 범위에 없어도(문서를 다른 버전으로 옮겼거나 큐레이션 항목의 적용 버전을 바꿨을 때)
     * 재사용하지 않는다 — 같은 질문을 지금 다시 하면 그 근거를 쓰지 않는다.
     */
    public ValidationResult validateTurn(long turnId, String version) {
        List<QuestionReuseRepository.SourceSnapshot> all = repository.findAllSourceRefs(turnId);
        if (all.isEmpty()) {
            return ValidationResult.invalid("출처 청크가 없어 재사용할 수 없습니다.");
        }
        List<QuestionReuseRepository.SourceSnapshot> scope = all.stream()
                .filter(QuestionReuseRepository.SourceSnapshot::contributed)
                .toList();
        if (scope.isEmpty()) {
            scope = all.stream()
                    .filter(ref -> ref.answerShare() == null)
                    .toList();
        }
        if (scope.isEmpty()) {
            // 모든 출처의 참여도가 0으로 측정된 턴 — 검증할 근거가 없으니 재사용도 못 한다.
            return ValidationResult.invalid("답변에 반영된 출처가 없어 재사용할 수 없습니다.");
        }
        for (QuestionReuseRepository.SourceSnapshot ref : scope) {
            if (ref.stale()) {
                return ValidationResult.invalid("문서/청크가 삭제 또는 재인덱싱되어 기존 답변을 재사용할 수 없습니다.");
            }
        }
        Set<String> ids = scope.stream().map(QuestionReuseRepository.SourceSnapshot::chunkId).collect(java.util.stream.Collectors.toSet());
        Map<String, String> current = repository.currentChunkHashes(ids);
        for (QuestionReuseRepository.SourceSnapshot ref : scope) {
            String now = current.get(ref.chunkId());
            if (now == null || now.isBlank()) {
                return ValidationResult.invalid("문서/청크가 삭제 또는 재인덱싱되어 기존 답변을 재사용할 수 없습니다.");
            }
            if (!now.equals(ref.chunkHash())) {
                return ValidationResult.invalid("청크 내용이 변경되어 기존 답변을 재사용할 수 없습니다.");
            }
        }
        return outsideVersion(scope, ids, version) ? ValidationResult.invalid(OTHER_VERSION) : ValidationResult.ok();
    }

    private static final String OTHER_VERSION = "다른 버전의 문서로 만든 답변이라 재사용할 수 없습니다.";

    /** 근거 가운데 지금 {@code version} 의 검색에 나오지 않는 청크가 있는가. */
    private boolean outsideVersion(List<QuestionReuseRepository.SourceSnapshot> scope, Set<String> chunkIds, String version) {
        Map<String, String> byChunk = repository.currentChunkVersions(chunkIds);
        Set<Long> curatedRows = new LinkedHashSet<>();
        for (QuestionReuseRepository.SourceSnapshot ref : scope) {
            String at = byChunk.get(ref.chunkId());
            if (at == null || at.isBlank()) continue;   // 위치를 모른다 — 해시가 맞았으므로 여기서 막지 않는다
            if (CuratedQaService.CURATED_VERSION.equals(at)) {
                CuratedQaService.rowIdOf(ref.docId()).ifPresent(curatedRows::add);
            } else if (!at.equals(version)) {
                return true;
            }
        }
        if (curatedRows.isEmpty() || curatedRepository == null) return false;
        return curatedRepository.scopesOf(curatedRows).values().stream()
                .anyMatch(stored -> !com.example.ragagent.model.DocumentVersion.scopeCovers(stored, version));
    }

    static boolean isDirectiveOnlyQuestion(String q) {
        if (q == null) return true;
        String s = q.strip().toLowerCase(Locale.ROOT);
        if (s.isBlank()) return true;
        boolean hasDirective = DIRECTIVE_WORD.matcher(s).find();
        if (!hasDirective) return false;
        boolean hasConcrete = HAS_CONCRETE_SIGNAL.matcher(s).find();
        return !hasConcrete;
    }

    private static String summarize(String answer) {
        if (answer == null || answer.isBlank()) return "";
        String flat = answer.replaceAll("\\s+", " ").trim();
        return flat.length() > 120 ? flat.substring(0, 120) + "..." : flat;
    }

    private static String normalizeQuestionKey(String question) {
        if (question == null) return "";
        return question
                .replaceAll("\\s+", " ")
                .strip()
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 청크마다 답변이 쓴 절 — 저장하지 않고 답변과 <b>지금</b> 청크의 글로 다시 가린다. 그래서 문서가 고쳐져 번호가 밀려도 지금 번호가 나온다. 답변에 몫이
     * 있던 출처만 본다. 진단값이라 실패해도 대화는 열려야 한다.
     */
    private Map<String, List<UsedSection>> usedSections(long turnId, List<QuestionReuseRepository.SourcePreviewRow> rows) {
        List<Document> docs = rows.stream().filter(r -> r.contributed() && !isBlank(r.content())).map(r -> new Document(r.chunkId(), r.content(), Map.of())).toList();
        if (docs.isEmpty() || rows.stream().noneMatch(r -> r.contributed() && !isBlank(r.chapterNo()))) return Map.of();
        try {
            Map<String, List<String>> sentences = AnswerAttribution.sentencesByChunk(repository.findAnswer(turnId), docs, null);
            Map<String, List<UsedSection>> out = new java.util.HashMap<>();
            for (QuestionReuseRepository.SourcePreviewRow r : rows) out.put(r.chunkId(), ChunkSections.used(r.content(), r.chapterNo(), sentences.get(r.chunkId())));
            return out;
        } catch (RuntimeException e) {
            log.warn("[SECTIONS] 답변이 쓴 절을 가리지 못했습니다 turnId={}: {}", turnId, e.toString());
            return Map.of();
        }
    }

    /**
     * 이름에 적은 절들의 답변 당시 번호, 지금과 같거나 알 수 없으면 {@code null}. 저장해 둔 것은 청크의 첫 절의 번호뿐이라 나머지는 같은 만큼 밀린 것으로 센다 —
     * 청크의 글이 바뀌었으면 그 안에서도 밀렸을 수 있어 첫 절만 말한다.
     */
    private static String chapterThen(String now, String then, List<UsedSection> used, boolean unchanged) {
        if (isBlank(then) || then.equals(now)) return null;
        List<String> shown = used.isEmpty() ? List.of(now) : used.stream().map(UsedSection::no).toList();
        if (shown.equals(List.of(now))) return then;
        List<String> before = shown.stream().map(no -> ChunkSections.before(no, now, then)).toList();
        return !unchanged || before.contains(null) || before.equals(shown) ? null : String.join(", ", before);
    }

    private SourceRef toSourceRef(QuestionReuseRepository.SourcePreviewRow row,
                                  Map<String, String> displayNames, List<UsedSection> used) {
        // CuratedQaService.buildDocument() always sets MetaKey.DOC_ID to "curated:<id>", regardless
        // of chunk index — the one stable signal this SQL-sourced row has for "this chunk came from
        // a curated Q&A entry, not a document" (no DOC_TYPE column here, unlike the live Document
        // metadata RetrievalService reads from).
        boolean curated = row.docId() != null && row.docId().startsWith("curated:");
        // 파일명 폴백 순서: 라이브 조인 → 턴 저장 시점 스냅샷(여기까지가 row.filename(), 리포지토리의
        // COALESCE) → docId 의 파일명 부분 → "source". 셋째는 스냅샷 컬럼이 생기기 전에 저장된 턴이
        // 청크를 잃었을 때다. docId 는 `파일명_sha256앞8자리`(DocumentIndexer)라 파일명이 거기 있고,
        // 문서 목록(RagService)도 같은 규칙으로 파일명을 얻는다. doc_registry 를 읽지 않는 이유: 그
        // 테이블에는 파일명 컬럼이 없다 — 예전 DocRegistry.findFilenames() 가 없는 컬럼을 조회해 이
        // 경로를 타는 대화는 열리지 않았다(서비스 테스트가 그 메서드를 목으로 대신해 SQL 이 한 번도
        // 실행되지 않았다). 레지스트리를 거치지 않으니 문서까지 지워진 출처도 같은 이름을 얻는다.
        String filename = isBlank(row.filename())
                ? (isBlank(row.docId()) ? "source" : DocRegistry.filenameFromDocId(row.docId()))
                : row.filename();
        // 페이지를 모르면 넣지 않는다 — "?" 를 채우면 formatSource 가 "p.?" 를 찍는다.
        // 그 자리표시자가 가리키는 페이지는 (청크가 지워졌으므로) 더는 존재하지 않는다.
        String page = isBlank(row.pageOrSlide()) ? null : row.pageOrSlide();
        Map<String, Object> meta = new java.util.HashMap<>();
        meta.put(MetaKey.FILENAME, filename);
        if (page != null) {
            meta.put(MetaKey.PAGE_OR_SLIDE, page);
        }
        if (row.docId() != null) {
            meta.put(MetaKey.DOC_ID, row.docId());
        }
        if (curated) {
            meta.put(MetaKey.DOC_TYPE, "curated_qa");
        }
        String chapter = row.chapterNo();
        if (chapter != null && !chapter.isBlank() && !"null".equalsIgnoreCase(chapter)) {
            meta.put(MetaKey.CHAPTER_NO, chapter);
        }
        String label = RetrievalService.formatSource(new Document("", meta), displayNames, versions.labelOf(row.docVersion()));
        // Same 요약/참고 stripping as the live-session preview (RetrievalService.previewSource) —
        // otherwise a curated hit's preview flips a "## 요약" section in and out depending only on
        // whether that answer was short enough to embed as a single vector.
        String content = curated ? CuratedTextUtils.stripStructuralSections(row.content()) : row.content();
        String preview = truncate(content, 700);
        String stale = row.status() == null || "active".equals(row.status()) ? null : row.status();
        if (SourceRef.STALE_DELETED.equals(stale) && preview.isBlank()) {
            // 삭제된 청크는 chunk_fts/vec_document_chunks 조인이 비므로 미리보기가 없다. 빈 팝오버
            // 대신 왜 비었는지를 보여준다.
            preview = DELETED_CHUNK_PREVIEW;
        }
        // 이름에 적은 자리(장 번호, 없으면 쪽)가 답변 당시와 다른가. 청크가 지워졌으면 두 값이 같은 스냅샷이라 말할 것이 없다
        String then = null;
        if (!isBlank(chapter)) {
            then = chapterThen(chapter, row.chapterThen(), used, stale == null);
        } else if (SourcePage.of(meta) != null && !isBlank(row.pageThen()) && !row.pageThen().equals(SourcePage.of(meta))) {
            then = "p." + row.pageThen();
        }
        return new SourceRef(label, preview, row.chunkId(), row.docId(), SourcePage.raw(meta),
                null, null, null, null, stale, false, then, null).withSections(used);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + " ……";
    }

    private static boolean isTooLongForSuggestion(String question) {
        if (question == null) return true;
        return question.strip().length() > MAX_SUGGESTION_QUESTION_LENGTH;
    }

    /**
     * 추천 항목이 어디서 온 질문인가. JSON 으로는 소문자 코드({@code thread}/{@code mine}/
     * {@code others}/{@code elsewhere})로 나가고, 화면은 이 값으로 배지와 클릭 동작을 가른다 —
     * {@code thread} 만 이동이고 나머지는 재사용이다.
     */
    public enum Origin {
        /** 지금 열려 있는 대화에서 이미 물었던 질문 — 클릭은 그 자리로 이동. */
        THREAD("thread"),
        /** 내 다른 대화의 질문. */
        MINE("mine"),
        /** 다른 사용자의 질문. */
        OTHERS("others"),
        /** 다른 대화의 질문인데 누구 것인지 구별할 수 없다(공유 게스트 id). */
        ELSEWHERE("elsewhere");

        private final String code;

        Origin(String code) { this.code = code; }

        @JsonValue
        public String code() { return code; }
    }

    /**
     * 추천 항목 하나. {@code askedAt} 은 그 질문이 저장된 시각을 <b>UTC 순간</b>(ISO-8601, {@code Z})으로 — 화면이 보는 사람의
     * 시간대로 날짜를 낸다. {@code conversation_turns.created_at} 은 SQLite {@code datetime('now')} 라 시간대 표시가 없는 UTC
     * 문자열인데, 그대로 넘기면 브라우저가 로컬 시각으로 읽어 KST 에서는 오전 9시 이전에 물은 질문이 하루 늦은 날짜로 뜬다.
     * 읽을 수 없는 값이면 {@code null}(날짜를 그리지 않는다).
     */
    public record Suggestion(long turnId, String question, String answerPreview, Origin origin, String askedAt) {}

    /**
     * 재사용 판정 결과. {@code responseMode}·{@code directMode}·{@code selectedTags}·{@code excludeHistory}(§6.31) 는 재사용되는
     * <b>답변이 만들어진 모양</b>(원본 턴의 값, 원본이 다시 재사용 턴이면 그 원본의 값 —
     * {@code QuestionReuseRepository.ANSWER_SHAPE_COLUMNS})이다. 컨트롤러는 새 턴을 저장할 때 이 셋을
     * 그대로 복사한다 — 요청 쪽 폼 값이나 자리표시자를 쓰면 새로고침 전후로 두 글자 표기가 달라지고,
     * 좋아요→지식 제안 프리필의 태그 스코프와 다음 턴의 이력 렌더(Direct 여부)도 원본과 어긋난다.
     * 재사용 불가면 셋은 기본값(null·false·빈 문자열)이다.
     */
    public record ReuseLookup(boolean reusable, String reason, Long sourceTurnId,
                              String question, String answer, String sourceThreadId,
                              List<String> sourceChunkIds,
                              String responseMode, boolean directMode, String selectedTags,
                              boolean excludeHistory) {
        /** §6.31 이전의 모양 — 원본 턴이 이력 제외로 답하지 않았다. */
        public ReuseLookup(boolean reusable, String reason, Long sourceTurnId,
                           String question, String answer, String sourceThreadId,
                           List<String> sourceChunkIds,
                           String responseMode, boolean directMode, String selectedTags) {
            this(reusable, reason, sourceTurnId, question, answer, sourceThreadId, sourceChunkIds,
                    responseMode, directMode, selectedTags, false);
        }

        static ReuseLookup reusable(long sourceTurnId, String question, String answer, String sourceThreadId,
                                    List<String> sourceChunkIds,
                                    String responseMode, boolean directMode, String selectedTags,
                                    boolean excludeHistory) {
            return new ReuseLookup(true, null, sourceTurnId, question, answer, sourceThreadId, sourceChunkIds,
                    responseMode, directMode, selectedTags == null ? "" : selectedTags, excludeHistory);
        }

        static ReuseLookup notReusable(String reason, String question) {
            return new ReuseLookup(false, reason, null, question, null, null, List.of(), null, false, "", false);
        }
    }

    public record ValidationResult(boolean reusable, String reason) {
        static ValidationResult ok() { return new ValidationResult(true, null); }
        static ValidationResult invalid(String reason) { return new ValidationResult(false, reason); }
    }
}
