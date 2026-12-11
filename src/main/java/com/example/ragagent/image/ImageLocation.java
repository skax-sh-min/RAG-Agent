package com.example.ragagent.image;

import java.util.Locale;

/**
 * 문서 이미지가 실제로 있는 곳. 이미지마다 다를 수 있다 — 한 문서 안에서도 어떤 그림은 디스크에, 어떤 그림은 DB 에 있을 수
 * 있고, 어느 쪽인지는 그 그림을 가리키는 링크(마커 경로)의 모양이 말한다({@link ImageRef}).
 */
public enum ImageLocation {
    /** {@code {DATA_DIR}/images/{dir}/{file}} — 링크 {@code images/{dir}/{file}}. 예전부터의 기본값. */
    LOCAL("local"),
    /** {@code document_image} 테이블의 행 — 링크 {@code images/db/{dir}/{file}}. */
    DB("db");

    private final String value;

    ImageLocation(String value) {
        this.value = value;
    }

    /** 설정 값({@code app.image-storage}, {@code /settings}) — {@code local} / {@code db}. */
    public String value() {
        return value;
    }

    /** 설정 값을 읽는다. 비었거나 모르는 값은 {@link #LOCAL} — 오타가 이미지를 엉뚱한 곳에 두게 하지 않는다. */
    public static ImageLocation parse(String raw) {
        if (raw == null) return LOCAL;
        return "db".equals(raw.strip().toLowerCase(Locale.ROOT)) ? DB : LOCAL;
    }
}
