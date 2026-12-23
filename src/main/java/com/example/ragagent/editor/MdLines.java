package com.example.ragagent.editor;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 변환 MD 를 줄 단위로 볼 때의 공통 판정(문서 편집 화면, DOCUMENT_EDITOR_DESIGN) — 제목·펜스·표 줄·페이지 표지가 무엇인지는 여기 한 곳에만 있다.
 * 기준은 {@code DocumentLoaderService}(섹션 나누기)와 {@code ChunkSplitter}(펜스·표)가 보는 모양이다.
 */
final class MdLines {

    private static final Pattern MARKER = Pattern.compile("^\\[(?:헤딩)?페이지:\\s*\\d+]$");
    private static final Pattern RULE = Pattern.compile("^\\s{0,3}(?:-\\s*){3,}$|^\\s{0,3}(?:\\*\\s*){3,}$|^\\s{0,3}(?:_\\s*){3,}$");
    private static final Pattern WS = Pattern.compile("\\s+");

    private MdLines() {}

    /** 줄 비교용 — 앞뒤 공백을 떼고 안쪽 공백을 한 칸으로. */
    static String norm(String line) {
        return WS.matcher(line.strip()).replaceAll(" ");
    }

    /** 줄 끝이 CRLF 인가 — 섞여 있으면 많은 쪽. */
    static boolean crlf(String text) {
        int all = 0, cr = 0;
        for (int i = text.indexOf('\n'); i >= 0; i = text.indexOf('\n', i + 1)) {
            all++;
            if (i > 0 && text.charAt(i - 1) == '\r') cr++;
        }
        return cr * 2 > all;
    }

    /** ATX 제목 수준(1~6), 제목이 아니면 0. 펜스 안인지는 부르는 쪽이 본다. */
    static int headingLevel(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == '#') i++;
        if (i < 1 || i > 6) return 0;
        return i < line.length() && Character.isWhitespace(line.charAt(i)) && !line.substring(i).isBlank() ? i : 0;
    }

    static boolean fence(String line) {
        String t = line.strip();
        return t.startsWith("```") || t.startsWith("~~~");
    }

    static boolean table(String line) {
        String t = line.strip();
        return t.startsWith("|") && t.length() > 1 && t.indexOf('|', 1) > 0;
    }

    /** 본문이 아니라 위치만 나르는 줄 — {@code [페이지: N]} · {@code [헤딩페이지: N]}. */
    static boolean marker(String line) {
        return MARKER.matcher(line.strip()).matches();
    }

    /** 구분선({@code ---} · {@code ***} · {@code ___}) — 글이 없어 분할기가 구분선뿐인 조각은 청크로 만들지 않는다. */
    static boolean rule(String line) {
        return RULE.matcher(line).matches();
    }

    /** 청크가 내용으로 갖지 않는 줄(빈 줄·페이지 표지). */
    static boolean empty(String line) {
        return line.isBlank() || marker(line);
    }

    /** 줄마다 그 줄을 감싼 코드 블록의 여는 줄 번호(펜스 줄 자신 포함), 밖이면 -1. */
    static int[] fenceOpen(List<String> lines) {
        int[] out = new int[lines.size()];
        int open = -1;
        for (int i = 0; i < out.length; i++) {
            boolean f = fence(lines.get(i));
            if (f && open < 0) {
                open = i;
                out[i] = i;
            } else {
                out[i] = open;
                if (f) open = -1;
            }
        }
        return out;
    }

    static List<String> split(String text) {
        return List.of((text == null ? "" : text).replace("\r\n", "\n").split("\n", -1));
    }
}
