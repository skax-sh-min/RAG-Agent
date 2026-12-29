package com.example.ragagent.service;

import com.example.ragagent.agent.AgentState;
import com.example.ragagent.llm.RoutingMode;
import com.example.ragagent.model.MetaKey;
import com.example.ragagent.model.SourceRef;
import com.example.ragagent.model.UsedSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QA — FinalizeService no-op passthrough (EDIT.md #1)
 *
 * Turn persistence lives in AgentService/StreamingAgentService now (needs elapsed time
 * unavailable at this node) — this node is a deliberate identity function.
 */
class FinalizeServiceTest {

    private final FinalizeService service = new FinalizeService();

    @Test
    @DisplayName("execute() 는 입력 state 를 그대로 반환한다 (no-op)")
    void execute_returnsStateUnchanged() {
        AgentState state = AgentState.of("질문", "v1", "t1", "", RoutingMode.COST_FIRST)
                .toBuilder().answer("답변").build();

        AgentState result = service.execute(state);

        assertThat(result).isSameAs(state);
    }

    @Test
    @DisplayName("출처 이름의 장 번호를 답변이 쓴 절로 바꾼다 — 답변에 쓰이지 않은 청크와 장 번호가 없는 문서(PPTX)는 그대로다")
    void sourcesNameTheSectionsTheAnswerUsed() {
        Document api = new Document("c1", "### 26.20 메서드: `toURLs`\n파일 배열을 URL 배열로 변환한다.\n### 26.21 메서드: `copyFileToDirectory`\n원본 파일을 지정한 디렉토리에 복사한다.",
                Map.of(MetaKey.CHAPTER_NO, "26.20"));
        Document slide = new Document("c2", "## 캐시\n자주 읽는 값은 메모리에 두고 다시 쓴다.", Map.of(MetaKey.CHAPTER_NO, "0"));
        Document unused = new Document("c3", "### 4.1 배포\n스크립트를 돌린다.\n### 4.2 점검\n로그를 본다.", Map.of(MetaKey.CHAPTER_NO, "4.1"));
        AgentState state = AgentState.of("파일 복사는?", "v1", "t1", "", RoutingMode.COST_FIRST).toBuilder()
                .answer("## 요약\n원본 파일을 지정한 디렉토리에 복사합니다.\n자주 읽는 값은 메모리에 두고 다시 씁니다.")
                .retrievedDocs(List.of(api, slide, unused))
                .sources(List.of(new SourceRef("util.md | ch 26.20", "", "c1", "d1", null), new SourceRef("교육.pptx | p.3", "", "c2", "d2", 3), new SourceRef("guide.md | ch 4.1", "", "c3", "d3", null)))
                .build();

        Map<String, SourceRef> out = service.execute(state).sources().stream().collect(java.util.stream.Collectors.toMap(SourceRef::chunkId, s -> s));

        assertThat(out.get("c1").label()).isEqualTo("util.md | ch 26.21");
        assertThat(out.get("c1").sections()).containsExactly(new UsedSection("26.21", "메서드: copyFileToDirectory"));
        assertThat(out.get("c1").answerShare()).isPositive();
        assertThat(out.get("c2").label()).isEqualTo("교육.pptx | p.3");
        assertThat(out.get("c2").sectionTitles()).isNull();
        assertThat(out.get("c3").label()).isEqualTo("guide.md | ch 4.1");
    }
}
