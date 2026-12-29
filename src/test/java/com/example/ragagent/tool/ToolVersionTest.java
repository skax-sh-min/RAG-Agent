package com.example.ragagent.tool;

import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.config.AppProperties;
import com.example.ragagent.ingestion.KeywordSearchRepository;
import com.example.ragagent.model.DocumentInfo;
import com.example.ragagent.repository.LlmUsageRepository;
import com.example.ragagent.service.AdminService;
import com.example.ragagent.service.CatalogQueryService;
import com.example.ragagent.service.ChunkReportService;
import com.example.ragagent.service.DocumentExportService;
import com.example.ragagent.service.DocumentVersions;
import com.example.ragagent.service.HybridSearchService;
import com.example.ragagent.service.RagService;
import com.example.ragagent.tool.catalog.CatalogQueryTool;
import com.example.ragagent.tool.change.ChunkEditTool;
import com.example.ragagent.tool.change.ImpactAnalysisTool;
import com.example.ragagent.tool.knowledge.DocumentLookupTool;
import com.example.ragagent.tool.knowledge.KnowledgeSearchTool;
import com.example.ragagent.workflow.ChangeProposalService;
import com.example.ragagent.workflow.ImpactAnalysisWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tool 이 보는 문서 버전 — 채팅은 그 대화의 버전, MCP(버전을 정하지 않은 호출자)는 기본 버전 (DOCUMENT_VERSION_DESIGN §6.5).
 * 기본 버전의 이름은 {@code 9.0} 이다: 코드 어딘가에 {@code latest} 가 박혀 있으면 여기서 드러난다.
 */
class ToolVersionTest {

    private static final ToolCaller CHAT = new ToolCaller("root", true, "chat", "10.0");
    private static final ToolCaller MCP = new ToolCaller("mcp-admin", true, "mcp");

    private ToolGuard guard;
    private AdminService admin;

    @BeforeEach
    void setUp() {
        DocumentVersions versions = mock(DocumentVersions.class);
        when(versions.resolve(any())).thenAnswer(inv -> {
            String raw = inv.getArgument(0);
            return raw == null || raw.isBlank() || raw.equalsIgnoreCase("latest") ? "9.0" : raw;
        });
        guard = new ToolGuard(mock(AuditLogger.class));
        guard.setDocumentVersions(versions);
        admin = mock(AdminService.class);
        when(admin.collectionFor(anyString())).thenAnswer(inv -> "col-" + inv.getArgument(0));
        for (String v : List.of("9.0", "10.0")) {
            // sqlite-vec 의 getChunk 는 컬렉션을 보지 않고 id 로만 찾는다 — 그래서 읽은 뒤 버전을 다시 확인해야 한다
            when(admin.getChunk(anyString(), eq("c-" + v))).thenReturn(new AdminService.ChunkRow("c-" + v, "본문 " + v, "본문 " + v,
                    Map.of("doc_id", "d-" + v, "filename", "g.md", "chunk_index", "0", "version", v)));
        }
    }

    @Test
    @DisplayName("컨텍스트가 없거나 읽을 수 없으면 기본 버전이다")
    void guestUsesTheDefault() {
        assertThat(guard.versionOf(ToolCaller.from(null))).isEqualTo("9.0");
        assertThat(guard.versionOf(ToolCaller.from(CHAT.toContext()))).isEqualTo("10.0");
    }

    @Test
    @DisplayName("searchKnowledge · findRelatedDocuments")
    void search() {
        HybridSearchService hybrid = mock(HybridSearchService.class);
        when(hybrid.search(any())).thenReturn(new HybridSearchService.SearchResult(List.of(), Map.of()));
        KnowledgeSearchTool tool = new KnowledgeSearchTool(hybrid, Optional.empty(), mock(RagService.class), mock(AppProperties.class), guard);

        tool.searchKnowledge("포트", null, null, null, CHAT.toContext());
        tool.searchKnowledge("포트", null, null, null, MCP.toContext());
        tool.findRelatedDocuments("포트", null, CHAT.toContext());

        ArgumentCaptor<HybridSearchService.SearchRequest> asked = ArgumentCaptor.forClass(HybridSearchService.SearchRequest.class);
        verify(hybrid, org.mockito.Mockito.times(3)).search(asked.capture());
        assertThat(asked.getAllValues()).extracting(HybridSearchService.SearchRequest::version).containsExactly("10.0", "9.0", "10.0");
    }

    @Test
    @DisplayName("getChunkContext · getDocument — 다른 버전의 청크는 id 로 집어도 없는 청크다")
    void lookup() {
        DocumentExportService export = mock(DocumentExportService.class);
        when(export.reassembledText("d1", "9.0")).thenReturn("전문");
        DocumentLookupTool tool = new DocumentLookupTool(admin, export, guard);

        assertThat(tool.getChunkContext("c-10.0", 0, 0, CHAT.toContext()).chunks().getFirst().text()).isEqualTo("본문 10.0");
        assertThatThrownBy(() -> tool.getChunkContext("c-9.0", 0, 0, CHAT.toContext())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tool.getChunkContext("c-10.0", 0, 0, MCP.toContext())).isInstanceOf(IllegalArgumentException.class);
        assertThat(tool.getDocument("d1", null, null, MCP.toContext()).text()).isEqualTo("전문");
    }

    @Test
    @DisplayName("queryCatalog — 문서와 태그는 그 버전의 것만")
    void catalog() {
        RagService rag = mock(RagService.class);
        when(rag.listDocuments(anyString())).thenReturn(List.of(
                new DocumentInfo("d9", "g.md", null, "9.0", 1, "t", "s", List.of(), List.of()),
                new DocumentInfo("d10", "g.md", null, "10.0", 1, "t", "s", List.of(), List.of())));
        when(rag.listTags("10.0")).thenReturn(List.of("배치"));
        CatalogQueryTool tool = new CatalogQueryTool(new CatalogQueryService(rag, mock(ChunkReportService.class), mock(LlmUsageRepository.class)), guard);

        assertThat(tool.queryCatalog("documents.list", null, CHAT.toContext()).rows()).extracting(r -> r.get("docId")).containsExactly("d10");
        assertThat(tool.queryCatalog("documents.recent", null, MCP.toContext()).rows()).extracting(r -> r.get("docId")).containsExactly("d9");
        assertThat(tool.queryCatalog("tags.list", null, CHAT.toContext()).rows()).hasSize(1);
        assertThat(tool.queryCatalog("tags.list", null, MCP.toContext()).rows()).isEmpty();
    }

    @Test
    @DisplayName("findChunks · proposeChunkEdit · analyzeImpact")
    void changeTools() {
        KeywordSearchRepository keywords = mock(KeywordSearchRepository.class);
        when(keywords.findMentions(anyString(), anyString(), anyInt())).thenReturn(new KeywordSearchRepository.Mentions(
                List.of(new org.springframework.ai.document.Document("c-9.0", "x", Map.of()),
                        new org.springframework.ai.document.Document("c-10.0", "x", Map.of())), false, false));
        ChangeProposalService proposals = mock(ChangeProposalService.class);
        ChunkEditTool edit = new ChunkEditTool(proposals, keywords, mock(KnowledgeSearchTool.class), admin, guard);

        assertThat(edit.findChunks("8080", "mentions", null, MCP.toContext()).chunks())
                .extracting(ChunkEditTool.ChunkHit::chunkId).containsExactly("c-9.0");
        verify(keywords).findMentions(eq("9.0"), eq("8080"), anyInt());
        edit.proposeChunkEdit("c-9.0", "h", "이유", null, "새 글", null, null, MCP.toContext());
        verify(proposals).proposeExternal(eq("mcp-admin"), eq("9.0"), eq("c-9.0"), eq("h"), any(), eq("새 글"), eq(false), eq("이유"), any());

        ImpactAnalysisWorkflow impact = mock(ImpactAnalysisWorkflow.class);
        when(impact.start(any(), any(), any(), any(), any())).thenReturn(new ImpactAnalysisWorkflow.Started(1, "running"));
        new ImpactAnalysisTool(impact, guard).analyzeImpact("callBatchNow", null, CHAT.toContext());
        verify(impact).start(eq("root"), eq("10.0"), eq("callBatchNow"), any(), any());
    }
}
