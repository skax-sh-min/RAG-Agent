package com.example.ragagent.ingestion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

/**
 * 벡터를 문서의 버전 자리로 돌려놓는다(sqlite-vec, 기동 때 한 번).
 *
 * <p>예전에는 버전 이름에 한글·공백 등이 있으면 <b>벡터만</b> {@code latest} 파티션에 저장했다. 레지스트리와 키워드 색인은 원래 이름이라,
 * {@code latest} 질문에 다른 버전의 내용이 섞이고 관리 화면의 그 문서는 청크가 0개였다. 이름을 그대로 쓰게 고친 뒤에는 그 벡터를 옮겨 줘야
 * 그 버전의 질문이 문서를 찾는다. 임베딩은 그대로라 다시 만들지 않는다 — vec0 의 파티션 키는 UPDATE 할 수 없어 읽어서 다시 넣는다.
 *
 * <p>레지스트리에서 {@code latest} 가 아닌 문서만 보므로 옮길 것이 없으면 거의 비용이 없다. 실패해도 기동을 막지 않는다.
 */
@Component
@ConditionalOnProperty(name = "app.vectorstore.type", havingValue = "sqlite-vec")
public class VersionPartitionRepair {

    private static final Logger log = LoggerFactory.getLogger(VersionPartitionRepair.class);

    private final JdbcTemplate jdbc;

    public VersionPartitionRepair(@Qualifier("vectorJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void repair() {
        try {
            for (Map<String, Object> doc : jdbc.queryForList("SELECT DISTINCT doc_id, version FROM doc_registry WHERE version <> 'latest'")) {
                String docId = (String) doc.get("doc_id"), version = (String) doc.get("version");
                List<String> misplaced = jdbc.queryForList(
                        "SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ? AND version <> ?", String.class, docId, version);
                if (misplaced.isEmpty()) continue;
                new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                        .executeWithoutResult(tx -> misplaced.forEach(id -> move(id, version)));
                log.info("[SQLITE-VEC] {} 의 벡터 {}개를 버전 '{}' 자리로 옮겼다", docId, misplaced.size(), version);
            }
        } catch (Exception e) {
            log.warn("[SQLITE-VEC] 벡터의 버전 자리 맞추기 실패 (무시하고 계속): {}", e.getMessage());
        }
    }

    private void move(String id, String version) {
        jdbc.update("UPDATE vec_document_chunks SET version = ? WHERE spring_doc_id = ?", version, id);
        List<byte[]> vector = jdbc.query("SELECT embedding FROM vec_embeddings WHERE spring_doc_id = ?", (rs, n) -> rs.getBytes(1), id);
        if (vector.isEmpty()) return;      // 벡터가 없던 청크 — 임베딩 재생성이 새 자리에 만든다
        jdbc.update("DELETE FROM vec_embeddings WHERE spring_doc_id = ?", id);
        jdbc.update("INSERT INTO vec_embeddings(spring_doc_id, version, embedding) VALUES (?, ?, ?)", id, version, vector.get(0));
    }
}
