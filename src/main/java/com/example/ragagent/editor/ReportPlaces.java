package com.example.ragagent.editor;

import com.example.ragagent.repository.ChunkReportRepository.Report;
import com.example.ragagent.service.ChunkReportService.ReportView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 열린 신고를 문서의 어느 자리에 보일까 — 신고는 청크 id 에 매여 있고, 화면은 이어진 문서를 보인다.
 *
 * <p>문서를 재인덱싱해 청크가 이어지지 않으면({@link ChunkMatch}) 신고가 자리를 잃는다. 그때는 신고할 때 떠 둔 원문과 줄이 가장 많이 겹치는 청크에 보인다. 표시만 옮기는
 * 것이고, 신고를 닫을 때는 언제나 신고에 적힌 id 를 쓴다.
 *
 * <p>순수 클래스다.
 */
final class ReportPlaces {

    /**
     * 신고된 청크 하나.
     *
     * @param chunkId 신고에 적힌 청크 id(지금은 없을 수 있다)
     * @param index   보일 청크의 번호, 찾지 못했으면 -1
     * @param block   그 청크가 시작하는 블록 번호, 보일 블록이 없으면 -1
     * @param moved   신고한 청크는 없어졌고 원문이 비슷한 다른 청크에 보인다
     */
    record Place(String chunkId, int index, int block, boolean moved, List<ReportView> reports) {}

    /** 원문의 이만큼은 남아 있어야 같은 글로 본다. */
    private static final double SAME_TEXT = 0.5;

    private ReportPlaces() {}

    /** 문서에 나오는 순서대로, 자리를 못 찾은 것은 맨 뒤에. */
    static List<Place> of(EditorDocument d, List<ReportView> open) {
        Map<String, List<ReportView>> byChunk = new LinkedHashMap<>();
        for (ReportView v : open) byChunk.computeIfAbsent(v.report().chunkId(), k -> new ArrayList<>()).add(v);
        List<Place> out = new ArrayList<>();
        byChunk.forEach((id, reports) -> {
            int index = d.chunks().stream().map(c -> c.id()).toList().indexOf(id);
            boolean moved = index < 0;
            if (moved) {
                Report newest = reports.get(reports.size() - 1).report();
                index = similar(d.chunkTexts(), newest.chunkSnapshot());
                String now = index < 0 ? null : d.chunks().get(index).fullText();
                // 글이 그대로면 바뀐 것이 아니다 — id 만 새로 생겼다
                reports = reports.stream().map(v -> new ReportView(v.report(), now == null || !lines(now).equals(lines(v.report().chunkSnapshot())))).toList();
            }
            out.add(new Place(id, index, index < 0 || d.blocks().isEmpty() ? -1 : EditorView.blockOfChunk(d, d.chunks().get(index).id()), moved && index >= 0, List.copyOf(reports)));
        });
        out.sort(Comparator.comparingInt(p -> p.index() < 0 ? Integer.MAX_VALUE : p.index()));
        return out;
    }

    /** 원문과 줄이 가장 많이 겹치는 청크, 절반도 겹치지 않으면 -1. */
    private static int similar(List<String> chunks, String snapshot) {
        List<String> was = lines(snapshot);
        int all = was.stream().mapToInt(String::length).sum();
        int best = -1;
        int most = 0;
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Integer> left = new HashMap<>();
            for (String l : lines(chunks.get(i))) left.merge(l, 1, Integer::sum);
            int shared = 0;
            for (String l : was) if (left.merge(l, -1, Integer::sum) >= 0) shared += l.length();
            if (shared > most) {
                most = shared;
                best = i;
            }
        }
        return most >= all * SAME_TEXT ? best : -1;
    }

    private static List<String> lines(String text) {
        return MdLines.split(text).stream().filter(l -> !MdLines.empty(l)).map(MdLines::norm).toList();
    }
}
