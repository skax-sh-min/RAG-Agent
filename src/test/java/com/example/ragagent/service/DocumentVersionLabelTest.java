package com.example.ragagent.service;

import com.example.ragagent.agent.AgentState;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.DocRegistry;
import com.example.ragagent.llm.LlmRouter;
import com.example.ragagent.llm.ProviderContextWindows;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.llm.TaskType;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.repository.QuestionReuseRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 버전이 둘 이상일 때만 출처와 프롬프트의 문서 이름에 버전이 붙는다 (DOCUMENT_VERSION_DESIGN §6.4). */
@ResourceLock("global-state")
class DocumentVersionLabelTest {

    private static final Document GUIDE = new Document("c1", "서버 포트는 8080 입니다.",
            Map.of(MetaKey.DOC_ID, "guide.md_1", MetaKey.FILENAME, "guide.md", MetaKey.PAGE_OR_SLIDE, "1", MetaKey.VERSION, "9.0"));

    private static DocumentVersions versions(boolean multiple) {
        DocumentVersions v = mock(DocumentVersions.class);
        when(v.multiple()).thenReturn(multiple);
        when(v.labelOf(any())).thenAnswer(inv -> multiple && inv.getArgument(0) != null ? inv.getArgument(0).toString() : null);
        return v;
    }

    private static AnswerService answerService(List<String> prompts, DocumentVersions versions) {
        LlmRouter router = mock(LlmRouter.class);
        when(router.findProviderName(any(), any())).thenReturn("lm");
        AppProperties props = mock(AppProperties.class);
        when(props.maxRetryCountSafe()).thenReturn(0);
        when(props.searchTopKSafe()).thenReturn(10);
        when(props.llmSafe()).thenReturn(new AppProperties.LlmConfig(
                List.of(), 2, 10, 180, "COST_FIRST", 3, 20, 0.0, 0.1, 0.0, 0.7, true, 8000, 1));
        when(router.executeGatedWithUsage(eq(TaskType.TEXT), any(), any())).thenAnswer(inv -> {
            Function<ChatModel, ChatResponse> fn = inv.getArgument(2);
            ChatModel probe = mock(ChatModel.class);
            when(probe.call(any(Prompt.class))).thenAnswer(call -> {
                prompts.add(((Prompt) call.getArgument(0)).getContents());
                return new ChatResponse(List.of(new Generation(new AssistantMessage("답변"))));
            });
            fn.apply(probe);
            return new LlmRouter.LlmResult("{\"sufficient\":true,\"grounded\":true}", 0, 0);
        });
        ResourceBundleMessageSource bundle = new ResourceBundleMessageSource();
        bundle.setBasename("messages");
        bundle.setDefaultEncoding("UTF-8");
        bundle.setFallbackToSystemLocale(false);
        AnswerService service = new AnswerService(router, props, bundle, new ProviderContextWindows());
        service.setDocumentVersions(versions);
        return service;
    }

    private static AgentState ask(List<Document> docs) {
        return AgentState.of("포트는?", "9.0", "t1", "u1", "", RoutingMode.COST_FIRST, false, Locale.KOREAN)
                .toBuilder().retrievedDocs(docs).build();
    }

    @Test
    @DisplayName("프롬프트의 문서 이름 — 버전이 여럿이면 (9.0) 이 붙고, 하나면 이름만이고, 문서가 아닌 것(Tool 결과)에는 붙지 않는다. 쪽은 원본에 쪽이 있는 형식에만")
    void promptLabel() {
        List<String> prompts = new ArrayList<>();
        answerService(prompts, versions(true)).execute(ask(List.of(GUIDE,
                new Document("c2", "스레드는 50 개입니다.", Map.of(MetaKey.DOC_ID, "slides.pptx_1", MetaKey.FILENAME, "slides.pptx", MetaKey.PAGE_OR_SLIDE, 7, MetaKey.VERSION, "9.0")),
                new Document("tool-queryCatalog", "[]", Map.of(MetaKey.FILENAME, "Tool: queryCatalog", MetaKey.PAGE_OR_SLIDE, "-")))));
        assertThat(prompts.getFirst()).contains("[guide.md (9.0)]\n").contains("[slides.pptx (9.0) | p.7]\n").contains("[Tool: queryCatalog]\n");

        prompts.clear();
        answerService(prompts, versions(false)).execute(ask(List.of(GUIDE)));
        assertThat(prompts.getFirst()).contains("[guide.md]\n");
    }

    @Test
    @DisplayName("프롬프트의 소제목에는 번호가 없다 — 답변에 옮겨 적힌 번호는 문서가 고쳐져도 그대로 남는다. 번호로 물은 질문에만 남긴다")
    void promptHeadingsHaveNoNumbers() {
        Document d = new Document("c1", "### 2.1 포트 설정\n기본은 8080 입니다.", Map.of(MetaKey.DOC_ID, "guide.md_1", MetaKey.FILENAME, "guide.md",
                MetaKey.HEADING, "2.1 포트 설정", MetaKey.CHAPTER_NO, "2.1"));
        List<String> prompts = new ArrayList<>();
        AnswerService service = answerService(prompts, versions(false));

        service.execute(ask(List.of(d)));
        assertThat(prompts).as("답변과 검증이 같은 글을 본다").hasSize(2).allSatisfy(p -> assertThat(p).contains("### 포트 설정\n").doesNotContain("2.1"));

        prompts.clear();
        service.execute(ask(List.of(d)).toBuilder().question("2.1절을 설명해줘").build());
        assertThat(prompts).hasSize(2).allSatisfy(p -> assertThat(p).contains("### 2.1 포트 설정\n"));

        prompts.clear();
        service.execute(ask(List.of(d)).toBuilder().question("그 절은?").searchQuestion("2.1절의 포트 설정은?").build());
        assertThat(prompts.getFirst()).as("후속 질문은 다시 쓴 질문도 본다").contains("### 2.1 포트 설정\n");
    }

    @Test
    @DisplayName("관리자가 정한 이름이 있으면 프롬프트에는 그 이름만 — 원본 파일명은 나오지 않는다")
    void promptUsesTheDocumentName() {
        Map<String, Object> meta = new java.util.HashMap<>(GUIDE.getMetadata());
        meta.put(MetaKey.DOC_NAME, "개발가이드");
        List<String> prompts = new ArrayList<>();
        answerService(prompts, versions(true)).execute(ask(List.of(new Document("c1", GUIDE.getText(), meta))));
        assertThat(prompts).isNotEmpty().allSatisfy(p -> assertThat(p).doesNotContain("guide.md"));
        assertThat(prompts.getFirst()).contains("[개발가이드 (9.0)]\n");
    }

    @Test
    @DisplayName("검색 0건 — 버전에 문서가 하나도 없으면 그렇게 말한다. 문서가 있거나 버전이 하나면 예전 문구")
    void emptyVersionSaysSo() {
        DocRegistry docs = mock(DocRegistry.class);
        AnswerService many = answerService(new ArrayList<>(), versions(true));
        many.setDocRegistry(docs);
        assertThat(many.execute(ask(List.of())).answer()).contains("\"9.0\" 버전에는 아직 문서가 없습니다").startsWith("## 요약\n");

        when(docs.hasDocuments("9.0")).thenReturn(true);
        assertThat(many.execute(ask(List.of())).answer()).contains("문서에 관련 정보가 확인되지 않습니다");

        AnswerService one = answerService(new ArrayList<>(), versions(false));
        one.setDocRegistry(mock(DocRegistry.class));
        assertThat(one.execute(ask(List.of())).answer()).contains("문서에 관련 정보가 확인되지 않습니다");
    }

    @Test
    @DisplayName("출처 이름 — 표시 이름 뒤, 위치 앞에 붙는다. 큐레이션에는 붙지 않는다")
    void sourceLabel() {
        Map<String, String> names = Map.of("guide.md_1", "개발가이드");
        assertThat(RetrievalService.formatSource(new Document("x", Map.of(MetaKey.DOC_ID, "guide.md_1",
                MetaKey.FILENAME, "guide.md", MetaKey.CHAPTER_NO, "2.1.3")), names, "9.0")).isEqualTo("개발가이드 (9.0) | ch 2.1.3");
        assertThat(RetrievalService.formatSource(new Document("x", Map.of(MetaKey.FILENAME, "a.pptx", MetaKey.PAGE_OR_SLIDE, 3)),
                Map.of(), "9.0")).isEqualTo("a.pptx (9.0) | p.3");
        assertThat(RetrievalService.formatSource(new Document("x", Map.of(MetaKey.DOC_TYPE, "curated_qa")), Map.of(), "9.0"))
                .doesNotContain("9.0");
    }

    @Test
    @DisplayName("다시 연 대화의 출처도 같은 이름이다 — 버전이 여럿일 때만")
    void reopenedConversationUsesTheSameLabel() {
        QuestionReuseRepository repo = mock(QuestionReuseRepository.class);
        when(repo.findSourcePreviewRows(7L)).thenReturn(List.of(new QuestionReuseRepository.SourcePreviewRow(
                "c1", "guide.md_1", "guide.md", "1", "1.2", "본문", "active", "9.0")));
        when(repo.findReusedFromTurnId(7L)).thenReturn(null);
        QuestionReuseService service = new QuestionReuseService(repo, mock(DocRegistry.class));
        assertThat(service.sourceRefsForTurn(7L).getFirst().label()).isEqualTo("guide.md | ch 1.2");
        service.setDocumentVersions(versions(true));
        assertThat(service.sourceRefsForTurn(7L).getFirst().label()).isEqualTo("guide.md (9.0) | ch 1.2");
    }
}
