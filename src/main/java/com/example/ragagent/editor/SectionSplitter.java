package com.example.ragagent.editor;

import com.example.ragagent.ingestion.ChunkSplitter;
import com.example.ragagent.service.DocumentLoaderService;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Locale;

/** 인덱싱이 쓰는 것과 같은 섹션 읽기·분할기로 MD 조각을 나눈다 — 편집 화면만의 분할 규칙을 만들지 않는다. */
final class SectionSplitter implements EditPlanner.Splitter {

    private final DocumentLoaderService loader;
    private final ChunkSplitter splitter;
    private final String filename;
    private final EditPlanner.Settings settings;

    SectionSplitter(DocumentLoaderService loader, ChunkSplitter splitter, String filename, EditPlanner.Settings settings) {
        this.loader = loader;
        this.splitter = splitter;
        this.filename = filename;
        this.settings = settings;
    }

    /** 제목이 장 구조가 아닌 형식 — 장 번호를 매기지 않는다({@code DocumentIndexer.reindexFromMd} 와 같은 판정). */
    static boolean pageStructured(String filename) {
        String f = filename.toLowerCase(Locale.ROOT);
        return f.endsWith(".pptx") || f.endsWith(".pdf");
    }

    @Override
    public List<String> split(String md) {
        // 겹침은 0 — 겹치는 글은 MD 의 줄과 1:1 로 대응하지 않는다
        return splitter.splitDocuments(loader.loadFromMarkdown(md, pageStructured(filename)), filename, settings.chunkSize(), 0,
                settings.minSize(), settings.maxChars(), settings.granular()).stream().map(Document::getText).toList();
    }
}
