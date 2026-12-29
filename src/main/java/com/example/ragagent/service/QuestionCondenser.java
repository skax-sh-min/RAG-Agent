package com.example.ragagent.service;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ThinkingControl;
import com.example.ragagent.llm.ThinkingSite;
import com.example.ragagent.repository.MemoryRepository;
import com.example.ragagent.security.PromptInjectionGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * §10.12 — 맥락에 기댄 <b>짧은 후속 질문</b>을 혼자서도 뜻이 통하는 질문으로 다시 쓴다(condense).
 *
 * <p><b>문제.</b> 검색 축 셋(벡터 · BM25/FTS · 큐레이션)은 전부 <b>질문 원문</b>을 본다. 이력은
 * 답변 단계에서만 쓰이므로 {@code "그 설정은 어디에 있어?"} 같은 질문은 검색어로서 의미가 없고,
 * 사용자에게는 "문서에 있는데 못 찾는다"로 보인다. 하필 그런 질문이 확장도 받지 못한다 —
 * {@code app.search-multiquery-min-length} 미만이면 MultiQuery 를 통째로 건너뛰는데
 * ({@code RetrievalService.shouldExpand()}), <b>짧은 질문이 곧 맥락 의존적인 질문</b>이라
 * 확장도 맥락도 없는 최악의 조합이 정확히 그 구간에 몰린다.
 *
 * <p><b>한 번의 재작성이 세 축을 함께 고친다.</b> 분류기·MultiQuery 에 이력을 따로 넘기는 대신
 * 질문 자체를 다시 써서 {@code AgentState.searchQuestion} 에 싣는다. MultiQuery 만 고치면 벡터
 * 축만 나아지고 BM25·큐레이션은 여전히 원문을 토크나이즈하며, 분류기에 필요한 것도 이력이 아니라
 * <b>독립화된 질문</b>이었다.
 *
 * <p><b>LLM 호출은 늘지 않는다.</b> 게이트가 {@code shouldExpand()} 의 정확한 여집합이라
 * (길이 &lt; 임계값) 한 턴에는 확장이나 독립화 중 <b>하나만</b> 돈다. 라우팅도 확장과 같은
 * {@code MICRO_TEXT} 계층이라, 소형 모델을 등록한 배포는 큰 모델을 건드리지 않는다(§6.21).
 *
 * <p><b>재료는 이전 <em>질문</em>들뿐이고 답변은 넣지 않는다.</b> 세 가지가 동시에 걸린다 —
 * ① 답변은 2~3천 자라 {@code MICRO_TEXT} 계층에 넘기기에 무겁다 ② 답변의 표현이 질문에 섞이면
 * <b>검색이 자기 답변을 다시 찾는</b> 쪽으로 기운다(§10.11 이 큐레이션에서 경계하는 순환과 같은
 * 모양) ③ Direct 턴의 답변은 문서에 근거하지 않은 텍스트인데, §10.13 이후 그것이 캡 없이 이력에
 * 들어간다 — 모델이 지어낸 용어가 검색어가 되고 그 위에 세운 답변이 다시 이력이 되어 용어를
 * 굳힌다(§10.12 열린 항목 (b)). 사용자가 직접 쓴 질문만 재료로 삼으면 그 오염 경로가
 * <b>구조적으로</b> 닫힌다 — 그래서 Direct 턴을 따로 걸러내지 않는다. 대명사의 지시 대상은
 * 대개 직전 질문에 이미 나와 있다.
 *
 * <p><b>실패하면 원문으로 검색한다.</b> 재작성이 없다고 검색을 멈출 이유는 없고, 이 앱이
 * {@code withoutVerdict()}·{@code ProviderContextWindows} 에서 지켜 온 "모르면 아무것도 하지
 * 않는다"와 같은 규칙이다.
 */
@Service
public class QuestionCondenser {

    private static final Logger log = LoggerFactory.getLogger(QuestionCondenser.class);

    /** 재료로 쓸 직전 질문 수. 대명사의 지시 대상은 거의 직전 한두 턴에 있고, 늘릴수록 주제가
     *  바뀐 옛 턴의 용어를 끌어올 위험만 커진다. */
    static final int MATERIAL_TURNS = 3;

    /** 질문 하나당 재료 상한. 이 계층에 넘기는 프롬프트를 작게 유지한다. */
    static final int MAX_MATERIAL_QUESTION_CHARS = 300;

    /**
     * 재작성 결과의 길이 상한. 넘으면 재작성을 <b>버린다</b> — 잘라 쓰지 않는다. 이 길이는 모델이
     * 질문 한 줄이 아니라 설명·목록을 내놓았다는 뜻이고, 그 앞부분만 잘라 검색어로 쓰면 원문보다
     * 나쁜 질의가 된다.
     */
    static final int MAX_CONDENSED_CHARS = 400;

    /**
     * 출력 예약. 한 줄짜리 응답에 프로바이더의 {@code app.llm.max-tokens} 전체를 예약하면, 좁은
     * 창에서 {@code n_ctx} 를 넘기는 것은 프롬프트가 아니라 그 예약이다(§6.26 — {@code
     * AnswerService.MAX_EVAL_OUTPUT_TOKENS} 와 같은 이유).
     *
     * <p><b>이 값이 성립하는 것은 생각을 끄고 부르기 때문이다</b>({@link #options()}). 추론 모델은 한 줄 앞에
     * 수백 토큰을 생각해서, 켠 채로는 이 상한에 생각만 하다 닿아 본문이 빈다 — 실측(llama.cpp + gemma-4-E2B)
     * 4건 모두 6~8초 뒤 빈 응답이었다(대화형 경로라 그만큼 검색이 늦어지고 얻는 것은 없다). 그렇다고 올리면
     * 짧은 후속 질문마다 그 생각을 기다린다. 스위치를 받지 않는 서버에서는 지금도 빈 응답 → 원문 검색이다.
     */
    static final int MAX_OUTPUT_TOKENS = 256;

    /**
     * 재작성 결과와 그 호출의 토큰 사용량.
     *
     * <p>토큰을 함께 돌려주는 이유는 이 호출이 그래프 <b>바깥</b>에서(초기 상태를 만들 때) 일어나기
     * 때문이다 — {@code AgentState} 를 아직 들고 있는 쪽이 없어 {@code accumulateTokens} 를 스스로
     * 부를 수 없다. 호출부가 초기 상태에 실어 주면 이 호출도 턴의 LLM 호출 수·토큰에 정직하게
     * 잡힌다({@code ClassifierService.classifyOnly()} 는 그 값을 버려서 호출 수가 하나 덜 세어진다 —
     * 같은 실수를 반복하지 않는다).
     */
    public record Condensed(String searchQuestion, int inputTokens, int outputTokens, String searchKeywords) {
        /** 짧은 후속 질문의 독립화 — 키워드 축은 검색 질문을 그대로 쓴다. */
        public Condensed(String searchQuestion, int inputTokens, int outputTokens) {
            this(searchQuestion, inputTokens, outputTokens, null);
        }
    }

    private final LlmRouter llmRouter;
    private final MemoryService memoryService;
    private final MessageSource messageSource;
    private final AppProperties props;

    public QuestionCondenser(LlmRouter llmRouter, MemoryService memoryService,
                             MessageSource messageSource, AppProperties props) {
        this.llmRouter = llmRouter;
        this.memoryService = memoryService;
        this.messageSource = messageSource;
        this.props = props;
    }

    /**
     * 이 질문이 독립화 대상인가 — <b>이력을 읽기 전에</b> 답할 수 있어야 한다.
     *
     * <p>호출부({@code AgentService}/{@code StreamingAgentService})가 이력 로딩과 분류를 병렬로
     * 돌리는데, 분류는 독립화된 질문을 기다려야 한다. 게이트가 순수하면 <b>긴 질문에서는 분류가
     * 즉시 출발</b>해 오늘의 병렬성이 그대로 유지되고, 실제로 직렬화되는 것은 독립화가 필요한
     * 짧은 질문뿐이다.
     *
     * <p>스위치를 {@code search-multiquery-enabled} 와 공유한다. 둘 다 "검색 전에 질의를 LLM 으로
     * 한 번 손보는" 같은 성질의 호출이고, 길이 임계값도 이미 그 쌍의 경계다 — 여기가
     * {@code shouldExpand()} 의 여집합이라 한 턴에 둘 중 하나만 돈다. 별도 키는 두지 않는다 —
     * 후속 질문 측정(2026-10-13, documents/SEARCH_EVALUATION.md §3.4)에서 게이트를 10·12·15 로 바꿔도
     * 결과가 1건 안에서 같았다(§10.12 열린 항목 (a), 닫힘).
     */
    public boolean gateOpen(String question) {
        if (question == null || question.isBlank()) return false;
        if (!props.searchMultiqueryEnabledSafe()) return false;
        return question.strip().length() < props.searchMultiqueryMinLengthSafe();
    }

    /**
     * 짧은 후속 질문 → 자립적인 질문. {@link #gateOpen} 이 열렸을 때만 부른다.
     *
     * @return 재작성된 질문. 재료가 없거나 · 모델이 원문을 그대로 돌려줬거나 · 호출/파싱이
     *         실패하면 {@link Optional#empty()} — 그 경우 호출부는 <b>원문으로</b> 검색한다
     */
    public Optional<Condensed> condense(String userId, String threadId, String version, String question, Locale locale) {
        String material = buildMaterial(userId, threadId, version);
        if (material.isBlank()) {
            // 첫 질문이다 — 기댈 맥락이 없으므로 짧다는 것이 곧 후속 질문이라는 뜻이 아니다.
            return Optional.empty();
        }
        try {
            String systemPrompt = messageSource.getMessage("prompt.retrieval.condense", null, locale)
                    .replace("{history}", material)
                    .replace("{query}", PromptInjectionGuard.wrap(question));
            LlmRouter.LlmResult result = llmRouter.executeGatedWithUsage(
                    ThinkingSite.CONDENSE.taskType(), ThinkingSite.CONDENSE.fixedRoutingMode(),
                    model -> model.call(new Prompt(
                            List.of(new SystemMessage(systemPrompt), new UserMessage(question)),
                            options())));
            String rewritten = parse(result.text());
            if (rewritten == null || rewritten.equalsIgnoreCase(question.strip())) {
                // 모델이 "이미 자립적이다"라고 판단한 정상 경로다 — 이 갈래가 실제로 자주 나와야
                // 짧지만 자립적인 질문(예: SSE 타임아웃?)이 이력에 오염되지 않는다.
                log.debug("[CONDENSE] 재작성 없음(자립적이거나 파싱 실패) thread={} question={}",
                        threadId, question);
                return Optional.empty();
            }
            if (repeatsPreviousQuestion(rewritten, material)) {
                // 주제를 바꾼 질문을 앞 질문으로 "되돌려" 쓴 실패다(측정에서 가장 흔한 오류 모드) — 이 검색어는 사용자가 지금 묻지 않은
                // 것을 찾는다. 원문으로 검색하는 편이 언제나 낫다.
                log.info("[CONDENSE] 재작성이 앞 질문과 같아 버린다 — 원문으로 검색한다 thread={} 원문=[{}] 재작성=[{}]",
                        threadId, question, rewritten);
                return Optional.empty();
            }
            log.info("[CONDENSE] 짧은 후속 질문 독립화 thread={} 원문=[{}] 검색어=[{}]",
                    threadId, question, rewritten);
            return Optional.of(new Condensed(rewritten, result.inputTokens(), result.outputTokens()));
        } catch (Exception e) {
            // 검색을 멈출 이유가 아니다 — 원문으로 검색한다.
            log.warn("[CONDENSE] 독립화 실패 — 원문으로 검색한다 thread={}: {}", threadId, e.getMessage());
            return Optional.empty();
        }
    }

    // ── 긴 질문의 검색문·키워드 (LongQuestionQuery) ──────────────────────────────────

    /**
     * 검색 전에 이 질문의 검색 질의를 손봐야 하는가 — 긴 질문(1·2단계) 또는 짧은 후속 질문(독립화). 둘은 길이로 갈려 겹치지 않는다
     * ({@link #gateOpen} 은 {@code search-multiquery-min-length} 미만, 긴 질문은 {@value LongQuestionQuery#SHORT_LIMIT}자 초과).
     * 호출부가 이력을 읽기 전에 부르므로 순수하게 길이만 본다.
     */
    public boolean needsPreparation(String question) {
        return LongQuestionQuery.isLong(question) || gateOpen(question);
    }

    /** 긴 질문이면 {@link #planLong}, 짧은 후속 질문이면 {@link #condense} — 두 호출부가 같은 한 줄로 부른다. */
    public Optional<Condensed> prepare(String userId, String threadId, String version, String question, Locale locale) {
        if (LongQuestionQuery.isLong(question)) return Optional.of(planLong(threadId, question, locale));
        return condense(userId, threadId, version, question, locale);
    }

    /**
     * 긴 질문의 검색 질의. 1단계(결정적)는 늘 만들고, 2단계(LLM)는 {@link #distillGateOpen} 이 열려 있고 호출이 성공하면 그 결과를
     * 얹는다 — 검색문은 LLM 이 만든 것으로 바꾸고, 키워드는 <b>합집합</b>(LLM 먼저, 결정적 추출이 뒤)이다.
     */
    Condensed planLong(String threadId, String question, Locale locale) {
        String vectorQuery = LongQuestionQuery.headTail(question);
        List<String> terms = LongQuestionQuery.keywordTerms(question);
        int in = 0;
        int out = 0;
        if (distillGateOpen(question)) {
            Optional<Distilled> d = distill(threadId, question, locale);
            if (d.isPresent()) {
                if (d.get().vectorQuery() != null) vectorQuery = d.get().vectorQuery();
                terms = LongQuestionQuery.mergeTerms(d.get().keywords(), terms, LongQuestionQuery.MAX_MERGED_TERMS);
                in = d.get().inputTokens();
                out = d.get().outputTokens();
            }
        }
        // 빈 문자열은 "긴 질문이라 따로 만들었지만 추릴 낱말이 없다"는 표지다(AgentState.usedLongQuestionQuery) — null 이 아니다.
        String joined = LongQuestionQuery.joinTerms(terms);
        return new Condensed(vectorQuery, in, out, joined == null ? "" : joined);
    }

    /** LLM 에 보내는 질문 상한. 넘으면 앞 {@value #DISTILL_HEAD_CHARS}자 + 뒤 {@value #DISTILL_TAIL_CHARS}자만 — 지시는 앞이나 뒤에 온다. */
    static final int MAX_DISTILL_INPUT_CHARS = 8_000;
    static final int DISTILL_HEAD_CHARS = 5_000;
    static final int DISTILL_TAIL_CHARS = 3_000;

    /** 벡터 검색문의 길이 상한. 넘으면 검색문을 <b>버린다</b>(잘라 쓰지 않는다 — {@link #MAX_CONDENSED_CHARS} 와 같은 이유). */
    static final int MAX_DISTILLED_QUERY_CHARS = 300;

    /** LLM 이 낸 키워드의 개수 상한. */
    static final int MAX_DISTILLED_TERMS = 12;

    private static final java.util.regex.Pattern QUERY_BLOCK =
            java.util.regex.Pattern.compile("(?is)검색문\\s*[:：]\\s*(.+?)(?=(?:키워드\\s*[:：])|$)");
    private static final java.util.regex.Pattern TERMS_BLOCK =
            java.util.regex.Pattern.compile("(?is)키워드\\s*[:：]\\s*(.+?)(?=(?:검색문\\s*[:：])|$)");

    /**
     * 긴 질문에서 뽑은 <b>벡터 검색문</b>과 <b>키워드</b>, 그리고 그 호출의 토큰 사용량({@link Condensed} 와 같은 이유로 돌려준다).
     * 둘 중 하나가 비어 있을 수 있다 — 호출부는 비어 있는 쪽을 1단계(결정적) 결과로 메운다.
     */
    public record Distilled(String vectorQuery, List<String> keywords, int inputTokens, int outputTokens) {}

    /**
     * 이 질문이 LLM 검색어 추출(2단계) 대상인가 — 길이가 {@value LongQuestionQuery#LLM_LIMIT}자를 넘고 질의 전처리 스위치가
     * 켜져 있다. 스위치를 {@link #gateOpen} 과 공유한다: 둘 다 "검색 전에 질의를 LLM 으로 한 번 손보는" 호출이다. 이 게이트는
     * 질의 확장({@code RetrievalService.shouldExpand})을 대신하므로(긴 질문은 확장을 건너뛴다) 한 턴의 질의 전처리 LLM 호출은
     * 여전히 최대 하나다.
     */
    public boolean distillGateOpen(String question) {
        return props.searchMultiqueryEnabledSafe() && LongQuestionQuery.needsLlm(question);
    }

    /**
     * 긴 질문 → 벡터 검색문 + 키워드. {@link #distillGateOpen} 이 열렸을 때만 부른다. 이력은 쓰지 않는다 — 긴 질문은 대개
     * 자립적이고, 이력까지 실으면 이미 큰 입력이 더 커진다.
     *
     * @return 둘 다 못 얻으면(호출·파싱 실패, 두 필드 모두 무효) {@link Optional#empty()} — 호출부는 1단계 결과로 검색한다
     */
    public Optional<Distilled> distill(String threadId, String question, Locale locale) {
        try {
            String systemPrompt = messageSource.getMessage("prompt.retrieval.distill", null, locale);
            String userMessage = PromptInjectionGuard.wrap(clipForDistill(question));
            LlmRouter.LlmResult result = llmRouter.executeGatedWithUsage(
                    ThinkingSite.CONDENSE.taskType(), ThinkingSite.CONDENSE.fixedRoutingMode(),
                    model -> model.call(new Prompt(
                            List.of(new SystemMessage(systemPrompt), new UserMessage(userMessage)),
                            options())));
            Distilled parsed = parseDistilled(result.text(), result.inputTokens(), result.outputTokens());
            if (parsed == null) {
                log.debug("[DISTILL] 검색어 추출 결과 없음(파싱 실패) thread={}", threadId);
                return Optional.empty();
            }
            log.info("[DISTILL] 긴 질문 검색어 추출 thread={} 질문={}자 검색문=[{}] 키워드={}",
                    threadId, question.length(), parsed.vectorQuery(), parsed.keywords());
            return Optional.of(parsed);
        } catch (Exception e) {
            // 검색을 멈출 이유가 아니다 — 1단계(앞+뒤, 결정적 키워드)로 검색한다.
            log.warn("[DISTILL] 검색어 추출 실패 — 결정적 질의로 검색한다 thread={}: {}", threadId, e.getMessage());
            return Optional.empty();
        }
    }

    /** LLM 에 보낼 질문 — {@link #MAX_DISTILL_INPUT_CHARS} 를 넘으면 앞·뒤만, 가운데는 표시를 남기고 뺀다. */
    static String clipForDistill(String question) {
        String q = question.strip();
        if (q.length() <= MAX_DISTILL_INPUT_CHARS) return q;
        return q.substring(0, DISTILL_HEAD_CHARS) + "\n[… 중략 …]\n" + q.substring(q.length() - DISTILL_TAIL_CHARS);
    }

    /**
     * {@code 검색문: …} / {@code 키워드: …} 두 줄을 읽는다. 검색문은 길이를 넘기면 버리고, 키워드는 쉼표·줄바꿈으로 갈라 감싼
     * 따옴표·글머리를 벗기고 3글자 미만·40자 초과를 뺀 뒤 {@value #MAX_DISTILLED_TERMS}개까지. 둘 다 비면 {@code null}.
     */
    static Distilled parseDistilled(String response, int inputTokens, int outputTokens) {
        if (response == null || response.isBlank()) return null;
        String query = null;
        var qm = QUERY_BLOCK.matcher(response);
        if (qm.find()) {
            String one = qm.group(1).strip().replaceAll("\\s+", " ");
            one = stripWrappingQuotes(one);
            if (!one.isEmpty() && one.length() <= MAX_DISTILLED_QUERY_CHARS) query = one;
        }
        List<String> terms = new ArrayList<>();
        var tm = TERMS_BLOCK.matcher(response);
        if (tm.find()) {
            for (String part : tm.group(1).split("[,，、\\n]")) {
                String term = stripWrappingQuotes(part.strip().replaceFirst("^[-*•·]\\s*", ""));
                if (term.length() < LongQuestionQuery.MIN_TERM_LEN || term.length() > LongQuestionQuery.MAX_TERM_LEN) continue;
                if (terms.stream().noneMatch(t -> t.equalsIgnoreCase(term))) terms.add(term);
                if (terms.size() >= MAX_DISTILLED_TERMS) break;
            }
        }
        if (query == null && terms.isEmpty()) return null;
        return new Distilled(query, List.copyOf(terms), inputTokens, outputTokens);
    }

    private static String stripWrappingQuotes(String s) {
        if (s.length() >= 2
                && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))
                 || (s.startsWith("“") && s.endsWith("”")) || (s.startsWith("`") && s.endsWith("`")))) {
            return s.substring(1, s.length() - 1).strip();
        }
        return s;
    }

    /**
     * 재료 = 최근 {@value #MATERIAL_TURNS} 턴의 <b>질문</b>, 오래된 것부터.
     *
     * <p>싫어요 턴을 걸러내지 않는다. 그 필터는 "이 답변을 다음 맥락에 넣지 말라"는 뜻이고
     * ({@code ConversationSummarizerService.dedupeTurns}), 여기서 쓰는 것은 답변이 아니라
     * 사용자가 직접 쓴 질문이다 — 답변이 나빴다는 것이 그 질문에 있던 대명사의 지시 대상까지
     * 없애지는 않는다. 다른 문서 버전으로 물은 턴은 빠진다(이력과 같은 규칙).
     */
    String buildMaterial(String userId, String threadId, String version) {
        List<MemoryRepository.Turn> turns;
        try {
            turns = memoryService.getRecentTurns(userId, threadId, version);
        } catch (Exception e) {
            log.debug("[CONDENSE] 이전 질문 조회 실패 thread={}: {}", threadId, e.getMessage());
            return "";
        }
        if (turns == null || turns.isEmpty()) return "";
        List<String> lines = new ArrayList<>();
        for (int i = Math.max(0, turns.size() - MATERIAL_TURNS); i < turns.size(); i++) {
            String q = turns.get(i).question();
            if (q == null || q.isBlank()) continue;
            String one = q.strip().replaceAll("\\s+", " ");
            if (one.length() > MAX_MATERIAL_QUESTION_CHARS) {
                one = one.substring(0, MAX_MATERIAL_QUESTION_CHARS) + "…";
            }
            lines.add("- " + one);
        }
        return String.join("\n", lines);
    }

    /** 프롬프트의 블록 표지({@code [PREVIOUS_QUESTIONS]} 등)를 모델이 출력 머리에 그대로 따라 쓰는 경우. */
    private static final java.util.regex.Pattern LEADING_BLOCK_LABEL =
            java.util.regex.Pattern.compile("^(?:\\[/?(?:PREVIOUS_QUESTIONS|USER_QUESTION)]\\s*)+");

    /** 질문을 다시 쓴 것이 아니라 사용자에게 말을 거는 응답("…질문하셨습니다", "구체적으로 질문해 주시겠어요?") — 검색어가 될 수 없다. */
    private static final java.util.regex.Pattern ADDRESSES_THE_USER = java.util.regex.Pattern.compile(
            "질문하셨|질문하시|질문해 ?주|말씀해 ?주|말씀하시|알려 ?주세요|알려 ?주시|(?i:could you|please (?:clarify|specify)|you asked)");

    /**
     * 재작성이 재료의 이전 질문 중 하나와 (공백·문장부호·대소문자를 무시하고) 같은가. 원문과 같은 경우는 호출부가 먼저 걸러낸다 —
     * 여기서 걸리는 것은 "원문이 아닌데 앞 질문 그대로"인 경우다.
     */
    static boolean repeatsPreviousQuestion(String rewritten, String material) {
        if (rewritten == null || material == null || material.isBlank()) return false;
        String target = comparable(rewritten);
        if (target.isEmpty()) return false;
        for (String line : material.split("\n")) {
            String prev = line.startsWith("- ") ? line.substring(2) : line;
            if (target.equals(comparable(prev))) return true;
        }
        return false;
    }

    private static String comparable(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /**
     * 한 줄만 남긴다. 모델이 머리말이나 따옴표를 붙이는 경우가 흔해서, 첫 번째 비어 있지 않은 줄을
     * 취한 뒤 감싼 따옴표를 벗긴다. 길이를 넘기면 <b>잘라 쓰지 않고 버린다</b>
     * ({@link #MAX_CONDENSED_CHARS} 참고). 프롬프트 블록 표지를 따라 쓴 머리는 벗기고, 질문이 아니라 사용자에게 말을 거는
     * 응답은 버린다.
     */
    static String parse(String response) {
        if (response == null || response.isBlank()) return null;
        String line = response.lines()
                .map(s -> LEADING_BLOCK_LABEL.matcher(s.strip()).replaceFirst("").strip())
                .filter(s -> !s.isEmpty())
                .findFirst()
                .orElse("");
        if (ADDRESSES_THE_USER.matcher(line).find()) return null;
        // 감싼 따옴표만 벗긴다 — 안쪽 따옴표는 질문의 일부일 수 있다.
        if (line.length() >= 2
                && ((line.startsWith("\"") && line.endsWith("\""))
                 || (line.startsWith("'") && line.endsWith("'"))
                 || (line.startsWith("“") && line.endsWith("”")))) {
            line = line.substring(1, line.length() - 1).strip();
        }
        if (line.isEmpty() || line.length() > MAX_CONDENSED_CHARS) return null;
        return line;
    }

    /**
     * 분류기와 같은 일반 temperature — 재작성은 창의 작업이 아니다. 핫이라 매 호출 다시 읽는다.
     * 생각 수준은 {@code app.llm.thinking.condense}(출하값 끔, {@link #MAX_OUTPUT_TOKENS}) — 실을지는 받는 프로바이더가
     * 정한다({@code ThinkingControlChatModel}).
     */
    private OpenAiChatOptions options() {
        OpenAiChatOptions.Builder builder = ThinkingControl.mark(OpenAiChatOptions.builder()
                .temperature(props.llmSafe().temperature()), ThinkingSite.CONDENSE);
        // 0 이하 = "프로바이더 기본값 유지" (AnswerService.evalOptions 와 같은 규약).
        int base = baseReservation(props.llmSafe().maxTokens());
        if (base > 0) builder.maxTokens(base);
        return builder.build();
    }

    /**
     * 이 호출의 <b>기본</b> 출력 예약 — {@link #MAX_OUTPUT_TOKENS} 를 설정 상한으로 누른 것. 0 = 싣지 않는다(프로바이더
     * 기본값). 요청 옵션과 {@code /settings} 의 생각 수준 미리보기가 같은 함수를 지난다(§6.29 ⑦-바).
     */
    public static int baseReservation(int configuredMaxTokens) {
        return configuredMaxTokens > 0 ? Math.min(configuredMaxTokens, MAX_OUTPUT_TOKENS) : 0;
    }
}
