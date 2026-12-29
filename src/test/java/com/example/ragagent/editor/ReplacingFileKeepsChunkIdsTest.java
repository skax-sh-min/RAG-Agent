package com.example.ragagent.editor;

import com.example.ragagent.ingestion.CarryOver.Previous;
import com.example.ragagent.ingestion.DocumentIndexer;
import org.apache.poi.sl.usermodel.PictureData;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 이어받기를 쓰지 못하는 문서(PPTX · PDF · TXT)도 새 파일로 바꿀 때 글이 이어지는 청크의 id 를 유지한다. */
class ReplacingFileKeepsChunkIdsTest extends IndexingHarness {

    private record Slide(String title, String body, Color picture) {}

    private static final Slide LOGIN = new Slide("로그인", "사번과 비밀번호를 넣고 확인을 누른다. 다섯 번 틀리면 계정이 잠긴다.", Color.RED);
    private static final Slide MENU = new Slide("메뉴", "왼쪽에서 업무를 고른다. 자주 쓰는 메뉴는 별표로 모아 둔다.", null);
    private static final Slide REPORT = new Slide("보고서", "기간을 정하고 조회한다. 결과는 엑셀로 내려받는다.", Color.BLUE);
    private static final Slide LOGOUT = new Slide("종료", "오른쪽 위의 단추로 나간다. 삼십 분 동안 쓰지 않으면 저절로 끊긴다.", null);

    private Path pptx(Slide... slides) throws IOException {
        Path file = Files.createTempFile(data, "up", ".pptx");
        try (XMLSlideShow show = new XMLSlideShow(); OutputStream out = Files.newOutputStream(file)) {
            for (Slide s : slides) {
                XSLFSlide slide = show.createSlide();
                XSLFTextBox title = slide.createTextBox();
                title.setPlaceholder(Placeholder.TITLE);
                title.setText(s.title());
                title.setAnchor(new Rectangle(20, 10, 600, 40));
                XSLFTextBox body = slide.createTextBox();
                body.setText(s.body());
                body.setAnchor(new Rectangle(20, 80, 600, 120));
                if (s.picture() == null) continue;
                BufferedImage img = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = img.createGraphics();
                g.setColor(s.picture());
                g.fillRect(0, 0, 120, 80);
                g.dispose();
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(img, "png", png);
                XSLFPictureShape shape = slide.createPicture(show.addPicture(png.toByteArray(), PictureData.PictureType.PNG));
                shape.setAnchor(new Rectangle(20, 250, 240, 160));
            }
            show.write(out);
        }
        return file;
    }

    private String upload(Path file, String filename, String replaces) throws Exception {
        return indexer.index(request(file, filename, "latest", List.of()).from(Previous.AUTO, replaces)).docId();
    }

    private String idOf(String docId, String text) {
        return jdbc.queryForObject("SELECT spring_doc_id FROM vec_document_chunks WHERE doc_id = ? AND content LIKE ?", String.class, docId, "%" + text + "%");
    }

    private String page(String chunk) {
        return jdbc.queryForObject("SELECT page FROM chunk_fts_key WHERE spring_doc_id = ?", String.class, chunk);
    }

    private void answeredFrom(String docId, String chunk) {
        jdbc.update("INSERT INTO turn_source_ref (turn_id, user_id, thread_id, chunk_id, doc_id, chunk_hash, status) VALUES (1, 'u', 't', ?, ?, 'h', 'active')", chunk, docId);
    }

    @Test
    @DisplayName("앞에 한 장을 더하고, 한 장을 고치고, 한 장을 뺀 PPTX — 그대로인 슬라이드는 쪽 번호와 그림 경로가 바뀌어도 id 가 같다")
    void editedSlides() throws Exception {
        String old = upload(pptx(LOGIN, MENU, REPORT, LOGOUT), "교육 v1.pptx", null);
        String login = idOf(old, "사번과 비밀번호"), menu = idOf(old, "왼쪽에서 업무"), report = idOf(old, "기간을 정하고"), logout = idOf(old, "오른쪽 위의 단추");
        assertThat(page(login)).isEqualTo("1");
        String picture = column("content", old).getFirst().replaceAll("(?s).*\\[이미지: ([^\\]]+)].*", "$1");
        answeredFrom(old, login);
        registry.updateEdition(old, "v1");
        forget();

        String now = upload(pptx(new Slide("처음에", "이 자료는 새로 들어온 사람을 위한 것이다.", null), LOGIN,
                new Slide("메뉴", "왼쪽에서 업무를 고른다. 자주 쓰는 메뉴는 별표로 모아 둔다. 검색으로도 찾는다.", null), REPORT), "교육 v2.pptx", old);

        assertThat(now).isNotEqualTo(old);
        assertThat(idOf(now, "사번과 비밀번호")).isEqualTo(login);
        assertThat(page(login)).isEqualTo("2");
        assertThat(jdbc.queryForObject("SELECT content FROM vec_document_chunks WHERE spring_doc_id = ?", String.class, login)).contains("[이미지: ").doesNotContain(picture);
        assertThat(idOf(now, "기간을 정하고")).isEqualTo(report);
        verify(reuse).carryChunkHash(login, "h", "h");
        verify(reuse).carryChunkHash(report, "h", "h");
        verify(reuse, never()).invalidateChunkIfHashChanged(eq(login), any());
        assertThat(idOf(now, "검색으로도 찾는다")).as("한 문장짜리 글을 고친 슬라이드").isEqualTo(menu);
        verify(reuse).invalidateChunkIfHashChanged(menu, "h");
        verify(reuse).markChunksDeleted(List.of(logout));

        assertThat(registry.docIds("shared")).containsExactly(now);
        assertThat(registry.editions()).as("판은 옛 문서의 것을 잇는다").containsEntry(now, "v1");
        assertThat(jdbc.queryForObject("SELECT doc_id FROM turn_source_ref", String.class)).as("과거 답변의 출처가 새 문서를 가리킨다").isEqualTo(now);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_document_chunks", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vec_embeddings", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chunk_fts_key", Integer.class)).isEqualTo(4);
        assertThat(snapshots.list(now)).as("바꾸기 전의 모습").singleElement().satisfies(s -> assertThat(s.snapshot().reason()).isEqualTo("replace"));
    }

    @Test
    @DisplayName("글은 같고 그림만 바뀐 슬라이드는 '수정됨'이다")
    void changedPicture() throws Exception {
        String old = upload(pptx(LOGIN, MENU), "교육.pptx", null);
        String login = idOf(old, "사번과 비밀번호"), menu = idOf(old, "왼쪽에서 업무");
        forget();

        String now = upload(pptx(new Slide(LOGIN.title(), LOGIN.body(), Color.GREEN), MENU), "교육.pptx", old);

        assertThat(idOf(now, "사번과 비밀번호")).isEqualTo(login);
        verify(reuse).invalidateChunkIfHashChanged(login, "h");
        verify(reuse).carryChunkHash(menu, "h", "h");
        verify(reuse, never()).markChunksDeleted(anyList());
    }

    @Test
    @DisplayName("이어받지 않기로 하고 바꾼 MD 도 id 는 잇는다 — 글은 전부 새로 만들고 LLM 도 다시 부른다")
    void replacedWithoutCarryingOver() throws Exception {
        String old = index("guide v1.md", V9, "latest").docId();
        List<String> ids = column("spring_doc_id", old);
        forget();

        String now = indexer.index(request("guide v2.md", V9.replace("로그를 본다.", "기록을 살핀다."), "latest", List.of()).from(Previous.NONE, old)).docId();

        assertThat(messages).isEmpty();
        assertThat(enriched).hasSameSizeAs(ids);
        assertThat(column("spring_doc_id", now)).hasSameSizeAs(ids).containsAll(ids.subList(0, ids.size() - 1)).doesNotContain(ids.getLast());
    }

    @Test
    @DisplayName("저장하다 실패하면 옛 문서가 그대로 남는다")
    void failureKeepsTheOldDocument() throws Exception {
        String old = upload(pptx(LOGIN, MENU), "교육 v1.pptx", null);
        List<String> before = everything(old);
        Path next = pptx(MENU, LOGIN, REPORT);

        doThrow(new IllegalStateException("임베딩 서버가 죽었다")).when(store).embed(anyList(), any());
        assertThatThrownBy(() -> upload(next, "교육 v2.pptx", old)).hasMessageContaining("임베딩 서버");
        assertThat(everything(old)).isEqualTo(before);

        org.mockito.Mockito.doCallRealMethod().when(store).embed(anyList(), any());
        doThrow(new IllegalStateException("FTS 실패")).when(fts).indexChunks(anyList());
        assertThatThrownBy(() -> upload(next, "교육 v2.pptx", old)).hasMessageContaining("FTS");
        assertThat(everything(old)).isEqualTo(before);
        assertThat(registry.docIds("shared")).containsExactly(old);
        verify(reuse, never()).markChunksDeleted(anyList());
        verify(reuse, never()).carryChunkHash(anyString(), any(), any());
        assertThat(data.resolve("images").resolve(DocumentIndexer.imageId(registry.findByDocId(old).orElseThrow().sha256()))).isDirectoryContaining(p -> p.toString().endsWith(".png"));
    }
}
