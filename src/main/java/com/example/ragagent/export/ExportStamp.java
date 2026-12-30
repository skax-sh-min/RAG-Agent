package com.example.ragagent.export;

import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * 내보낸 파일에 적는 한 줄 — {@code 개발가이드 (9.0) · v1.7 · 2026-12-29 내보냄}. 문서는 계속 고쳐지고 소제목 번호와 쪽도 바뀐다. 누가 예전에 받은 파일의
 * 번호를 말할 때 어느 시점의 문서인지 알게 하려는 것이다.
 *
 * <p>DOCX 는 머리글에, MD · TXT 는 첫 줄에 적는다. 그 파일을 다시 올리면 이 줄은 본문이 아니므로 읽을 때 걷는다({@link #strip}) — 머리글은 변환기가 읽지 않는다.
 */
public final class ExportStamp {

    /** 첫 줄이 {@link #of} 가 만든 모양일 때만. 인용 표시는 MD 에 붙는다. */
    private static final Pattern LINE = Pattern.compile("\\A\\uFEFF?\\s*(?:> ?)?[^\\n]{1,400} · \\d{4}-\\d{2}-\\d{2} 내보냄[ \\t]*(?:\\r?\\n|\\z)\\s*");

    private ExportStamp() {}

    /**
     * @param version 문서 버전 — 버전이 하나뿐이면 {@code null}
     * @param edition 관리자가 적은 판, 없으면 {@code null}
     */
    public static String of(String name, String version, String edition, LocalDate date) {
        StringBuilder sb = new StringBuilder(name.replaceAll("\\s+", " ").strip());
        if (version != null) sb.append(" (").append(version).append(')');
        if (edition != null && !edition.isBlank()) sb.append(" · ").append(edition.strip());
        return sb.append(" · ").append(date).append(" 내보냄").toString();
    }

    public static String strip(String text) {
        return LINE.matcher(text).replaceFirst("");
    }
}
