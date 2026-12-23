package com.example.ragagent.repository;

import com.example.ragagent.SqliteTestDatabase;
import com.example.ragagent.audit.AuditLogger;
import com.example.ragagent.service.ChunkReportService;
import com.example.ragagent.service.QuestionReuseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 문서 하나의 열린 신고 — 앱과 같은 마이그레이션을 적용한 SQLite 위에서 본다. */
class ChunkReportRepositoryTest {

    @TempDir Path dir;

    @Test
    @DisplayName("그 문서의 열린 신고만 오래된 순으로 나오고, 닫으면 사라진다. 바뀌었는지는 신고할 때의 해시로 가린다")
    void openReportsOfOneDocument() {
        JdbcTemplate jdbc = SqliteTestDatabase.open(dir.resolve("memory.db"));
        ChunkReportRepository repository = new ChunkReportRepository(jdbc, jdbc);
        insert(repository, "c1", "doc-1", "t1", "h1");
        insert(repository, "c2", "doc-1", "t1", "h2");
        insert(repository, "c1", "doc-1", "t2", "h1");
        insert(repository, "c9", "doc-2", "t1", "h9");
        insert(repository, "c8", null, "t1", "");

        QuestionReuseService reuse = mock(QuestionReuseService.class);
        when(reuse.currentChunkHash("c1")).thenReturn("h1");
        when(reuse.currentChunkHash("c2")).thenReturn("고친 뒤");
        ChunkReportService service = new ChunkReportService(repository, reuse, null, mock(AuditLogger.class));

        assertThat(service.openForDocument("doc-1")).extracting(v -> v.report().chunkId(), ChunkReportService.ReportView::snapshotStale)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("c1", false), org.assertj.core.groups.Tuple.tuple("c2", true), org.assertj.core.groups.Tuple.tuple("c1", false));
        verify(reuse, times(1)).currentChunkHash("c1");

        assertThat(service.resolveChunk("c1", "root", null)).isEqualTo(2);
        assertThat(service.openForDocument("doc-1")).extracting(v -> v.report().chunkId()).containsExactly("c2");
        assertThat(service.openForDocument("none")).isEmpty();
    }

    private static void insert(ChunkReportRepository repository, String chunk, String doc, String thread, String hash) {
        repository.insert(chunk, doc, "latest", "manual.md", "u1", thread, null, null, "WRONG", "틀렸습니다", hash, "원문");
    }
}
