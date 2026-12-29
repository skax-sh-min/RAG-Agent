package com.example.ragagent.editor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 문서마다의 소제목 경로({@link HeadingPaths}) — 같은 문서의 다른 버전을 찾는 재료. 변환 MD 가 바뀌면 다시 읽는다. */
public final class DocumentHeadings {

    private static final Logger log = LoggerFactory.getLogger(DocumentHeadings.class);

    private record Read(long modified, long size, Set<String> paths) {}

    private final Path converted;
    private final Map<String, Read> known = new ConcurrentHashMap<>();

    public DocumentHeadings(Path dataDir) {
        this.converted = dataDir.resolve("converted");
    }

    /** 변환 MD 가 없거나(스캔 PDF) 읽지 못하면 빈 집합. */
    public Set<String> of(String docId) {
        for (String suffix : List.of("_corrected.md", ".md")) {
            Path md = converted.resolve(docId + suffix);
            try {
                if (!Files.isRegularFile(md)) continue;
                long modified = Files.getLastModifiedTime(md).toMillis(), size = Files.size(md);
                Read r = known.get(docId);
                if (r == null || r.modified() != modified || r.size() != size) {
                    r = new Read(modified, size, HeadingPaths.of(Files.readString(md)));
                    known.put(docId, r);
                }
                return r.paths();
            } catch (IOException e) {
                log.warn("[FAMILY] 변환 MD 를 읽지 못했다: {} — {}", md.getFileName(), e.getMessage());
            }
        }
        return Set.of();
    }

    /** 두 문서의 소제목 경로가 겹치는 정도(0~1). */
    public static double overlap(Set<String> a, Set<String> b) {
        Set<String> small = a.size() < b.size() ? a : b;
        Set<String> big = small == a ? b : a;
        long shared = small.stream().filter(big::contains).count();
        return shared == 0 ? 0 : (double) shared / (a.size() + b.size() - shared);
    }
}
