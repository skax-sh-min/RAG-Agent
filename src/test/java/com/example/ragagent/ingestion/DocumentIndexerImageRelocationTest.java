package com.example.ragagent.ingestion;

import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.model.MetaKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 그림을 DB 에 둘 때 청크로 나뉘기 전의 원본 섹션에서 이 문서의 그림 링크만 DB 쪽으로 바뀌는가. */
class DocumentIndexerImageRelocationTest {

    @Test
    @DisplayName("relocateImageRefs — 본문 마커와 image_paths 의 이 문서 그림만, id 는 그대로")
    void relocatesOnlyThisDocument() {
        Document withImages = new Document("sec-1",
                "그림 [이미지: images/abcd/p1.png]\n다른 문서 [이미지: images/other/p9.png]",
                Map.of(MetaKey.IMAGE_PATHS, "images/abcd/p1.png,images/other/p9.png", "page", "1"));
        Document plain = new Document("sec-2", "그림 없음", Map.of("page", "2"));

        List<Document> out = DocumentIndexer.relocateImageRefs(List.of(withImages, plain), "abcd", ImageLocation.DB);

        assertThat(out.get(0).getId()).isEqualTo("sec-1");
        assertThat(out.get(0).getText())
                .isEqualTo("그림 [이미지: images/db/abcd/p1.png]\n다른 문서 [이미지: images/other/p9.png]");
        assertThat(out.get(0).getMetadata())
                .containsEntry(MetaKey.IMAGE_PATHS, "images/db/abcd/p1.png,images/other/p9.png")
                .containsEntry("page", "1");
        assertThat(out.get(1)).isSameAs(plain);
    }
}
