package com.example.ragagent.ingestion;

import com.example.ragagent.image.ImageLocation;
import com.example.ragagent.model.IndexingProgressEvent;
import org.springframework.ai.document.Document;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/**
 * 같은 문서의 이전 판에서 이어받아 색인한다(DOCUMENT_VERSION_DESIGN §7.3) — 바뀌지 않은 절은 이전 판의 글 · 맥락 · 키워드 · 벡터를 가져오고 바뀐 곳만 새로
 * 만든다. 구현은 문서 편집의 줄 대응과 계획을 쓰는 {@code editor/CarryOverService} 다.
 */
public interface CarryOver {

    /**
     * 어느 문서에서 이어받을까.
     *
     * @param docId 정한 문서, {@code null} 이면 다른 버전에서 가장 닮은 문서를 찾는다
     * @param off   이어받지 않고 전체를 새로 색인한다
     * @param keep  앱에서 고쳤고 원본도 바뀐 절 가운데 앱에서 고친 글을 남길 것({@link Section#key}) — 나머지는 새 원본을 쓴다
     */
    record Previous(String docId, boolean off, Set<Integer> keep) {
        public static final Previous AUTO = new Previous(null, false, Set.of());
        public static final Previous NONE = new Previous(null, true, Set.of());

        public Previous {
            keep = keep == null ? Set.of() : Set.copyOf(keep);
        }

        /** @param choice 요청의 값 — 비었거나 {@code auto} 면 찾아서, {@code none} 이면 이어받지 않고, 그 밖에는 그 문서에서 */
        public static Previous parse(String choice, List<Integer> keep) {
            if ("none".equals(choice)) return NONE;
            boolean auto = choice == null || choice.isBlank() || "auto".equals(choice);
            return new Previous(auto ? null : choice, false, keep == null ? Set.of() : Set.copyOf(keep));
        }
    }

    /**
     * @param name     관리자가 정한 이름, 없으면 {@code null}(이전 판의 이름을 따른다)
     * @param tags     검색 범위 태그, 비었으면 이전 판의 태그를 따른다
     * @param meta     모든 청크에 적을 문서 정보
     * @param stage    작업 폴더 — 새 원본에서 꺼낸 그림이 {@code images/{imageId}} 에 있다
     * @param images   그림을 둘 곳
     * @param rawMd    새 원본의 변환 결과(LLM 교정 전)
     * @param replaces 이 문서가 대신할 같은 버전의 문서, 새로 더하는 문서면 {@code null}. 있으면 그 문서에서 이어받고 청크 id 를 잇는다
     */
    record Request(String docId, String filename, String version, String name, List<String> tags, Map<String, Object> meta, Path stage, String imageId,
                   ImageLocation images, String rawMd, boolean describeImages, boolean numberHeadings, boolean skipLlm, String replaces, Previous previous,
                   Semaphore gate, Consumer<IndexingProgressEvent> progress) {}

    /**
     * @param from      이어받은 문서
     * @param markdown  새 문서의 변환 MD
     * @param imported  앱에서 고친 것을 뺀, 가져온 그대로의 변환 MD
     * @param chunks    저장할 청크 — 검색용 글까지 만들어 두었다
     * @param kept      id 를 이은 청크(같은 버전의 문서를 바꿀 때만)
     * @param changed   {@code kept} 가운데 내용이 바뀐 것
     * @param overlap   이어받은 청크의 겹침 크기
     * @param originals 앱에서 내용을 바꾼 그림의 원본(파일 이름 → 내용)
     */
    record Carried(String from, String name, List<String> tags, String markdown, String imported, List<Document> chunks, List<float[]> vectors,
                   Set<String> kept, Set<String> changed, Integer overlap, Map<String, byte[]> originals, Report report) {}

    /** 비어 있으면 이어받지 못한 것이다 — 전체를 새로 색인한다. */
    Optional<Carried> carry(Request request);

    /** 화면에 보일 절 하나. */
    record Section(int key, String heading) {}

    /**
     * 이어받은 결과 — 올리기 전에 견줄 때는 어림이다(LLM 교정 전의 글로 계획을 세운다).
     *
     * @param same       그대로 가져온 청크
     * @param numbered   제목 번호만 바뀐 청크
     * @param remade     내용이 바뀌어 맥락 · 키워드를 새로 만든 청크
     * @param removed    가져오지 않은 청크
     * @param edited     앱에서 고친 절인데 원본도 바뀐 것
     * @param unsure     원본이 바뀐 절 가운데 앱에서 고쳤는지 알 수 없는 것(가져온 때의 글이 없는 옛 문서)
     * @param dropped    앱에서 고친 절인데 새 원본에서 없어진 것
     */
    record Report(String docId, String name, String version, int percent, int same, int numbered, int remade, int removed, int sameSections,
                  List<Section> changed, List<Section> added, List<Section> removedSections, List<Section> edited, List<Section> unsure, List<Section> dropped) {}
}
