package com.example.ragagent.model;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 업로드할 때 붙이는 문서 버전의 이름. 이름은 어디서나 <b>준 그대로</b> 쓰인다(레지스트리·벡터 저장소의 파티션·키워드 색인·폴더 이름의
 * 재료) — 한 곳이라도 다른 이름으로 바꿔 쓰면 그곳만 다른 버전과 섞인다. 그래서 다듬기와 검사는 들어올 때 여기서 한 번만 한다.
 */
public final class DocumentVersion {

    /** 기본 버전의 별명이자 처음 이름 — 실제 이름은 {@code DocumentVersions.resolve} 가 푼다. */
    public static final String LATEST = "latest";
    /** 큐레이션 Q&A 의 자리({@code CuratedQaService.CURATED_VERSION}) — 문서가 이 이름을 쓰면 그 축에 섞이고 기동 청소가 색인을 지운다. */
    static final String RESERVED = "curated";
    static final int MAX_LENGTH = 50;
    /** 저장된 적용 버전 목록의 구분자 — 이름에는 쉼표가 들어갈 수 있고 줄바꿈은 들어갈 수 없다. */
    public static final String SCOPE_SEPARATOR = "\n";
    private static final Pattern ALLOWED = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._\\-()+,#@:]+");

    private DocumentVersion() {}

    /**
     * 원본 파일이 {@code versions/<해시>/} 가 아니라 문서 폴더 바로 아래에 있고 문서 id 에 버전이 들어가지 않는 버전인가 — 버전이 생기기 전부터 있던
     * {@code latest} 만 그렇다. 기본 버전인지와는 다른 물음이다(이름이 {@code 9.0} 인 기본 버전의 파일은 9.0 폴더에 있다).
     */
    public static boolean usesRootFolder(String version) {
        return LATEST.equals(version);
    }

    /** 저장된 적용 버전(큐레이션 항목 · 제안) — 빈 목록이면 모든 버전. */
    public static List<String> parseScope(String stored) {
        if (stored == null || stored.isBlank()) return List.of();
        return stored.lines().map(String::strip).filter(v -> !v.isEmpty()).toList();
    }

    /** 이 적용 버전의 항목을 {@code version} 의 검색에 쓰는가. */
    public static boolean scopeCovers(String stored, String version) {
        List<String> scope = parseScope(stored);
        return scope.isEmpty() || scope.contains(version);
    }

    /** 버전에 붙일 새 이름 — {@link #of} 와 같고, 별명은 대소문자를 어떻게 쳤든 {@code latest} 로 맞춘다({@code Latest} 라는 버전은 풀리지 않는다). */
    public static String ofNew(String raw) {
        String v = of(raw);
        return LATEST.equalsIgnoreCase(v) ? LATEST : v;
    }

    /**
     * @return 앞뒤 공백을 떼고 유니코드 표기를 맞춘 이름(비었으면 {@link #LATEST}) — 같아 보이는 두 이름이 두 버전이 되지 않게
     * @throws IllegalArgumentException 쓸 수 없는 이름
     */
    public static String of(String raw) {
        String v = raw == null ? "" : Normalizer.normalize(raw, Normalizer.Form.NFC).strip();
        if (v.isEmpty()) return LATEST;
        if (v.length() > MAX_LENGTH) throw new IllegalArgumentException("버전 이름은 " + MAX_LENGTH + "자까지 쓸 수 있습니다.");
        if (!ALLOWED.matcher(v).matches()) {
            throw new IllegalArgumentException("버전 이름에는 글자·숫자·공백과 . _ - ( ) + , # @ : 만 쓸 수 있습니다: " + v);
        }
        if (RESERVED.equalsIgnoreCase(v)) throw new IllegalArgumentException("'" + v + "' 은(는) 앱이 쓰는 이름이라 버전으로 쓸 수 없습니다.");
        return v;
    }
}
