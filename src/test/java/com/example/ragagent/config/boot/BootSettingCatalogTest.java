package com.example.ragagent.config.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIRST_RUN_SETUP_DESIGN §8 — 목록의 이름은 모두 application.properties 가 받는 이름이어야 하고(아니면 거짓 손잡이), 문구가 두 번들에 있어야 한다. */
class BootSettingCatalogTest {

    private static Properties load(String path) throws Exception {
        Properties p = new Properties();
        try (InputStream in = BootSettingCatalogTest.class.getResourceAsStream(path)) {
            p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return p;
    }

    @Test
    @DisplayName("이름마다 속성이 있고 그 속성의 값이 ${이름 으로 그 환경변수를 받는다")
    void everyNameIsReadByApplicationProperties() throws Exception {
        Properties app = load("/application.properties");
        for (BootSetting s : BootSettingCatalog.ALL) {
            String property = BootSettingCatalog.PROPERTY_OF.get(s.name());
            assertThat(property).as(s.name()).isNotNull();
            assertThat(app.getProperty(property)).as(property).contains("${" + s.name());
        }
        assertThat(BootSettingCatalog.PROPERTY_OF).hasSameSizeAs(BootSettingCatalog.ALL);
    }

    @Test
    @DisplayName("숫자 줄의 출하 기본값은 허용 범위 안이다 — 아니면 화면이 지금 쓰는 값을 저장하지 못한다")
    void shippedIntegerDefaultsAreInRange() throws Exception {
        Properties app = load("/application.properties");
        for (BootSetting s : BootSettingCatalog.ALL) {
            if (s.kind() != BootSetting.Kind.INT) continue;
            String raw = app.getProperty(BootSettingCatalog.PROPERTY_OF.get(s.name()));
            String shipped = raw.substring(raw.indexOf("${" + s.name() + ":") + s.name().length() + 3, raw.lastIndexOf('}'));
            if (!shipped.isEmpty()) assertThat(s.normalize(shipped)).as(s.name()).isEqualTo(shipped);
        }
    }

    @Test
    @DisplayName("DB 백업 cron — 여섯 칸 식만 받는다. 틀린 식은 @Scheduled 가 기동을 멈추므로 저장도 기동 전 읽기도 거절한다")
    void cronIsValidated() throws Exception {
        BootSetting cron = BootSettingCatalog.find("DB_BACKUP_CRON").orElseThrow();
        assertThat(cron.normalize(" 0 30 3 * * * ")).isEqualTo("0 30 3 * * *");
        assertThat(cron.normalize("0 0 */6 * * MON-FRI")).isEqualTo("0 0 */6 * * MON-FRI");
        for (String bad : new String[] {"30 3 * * *", "매일 3시", "0 99 3 * * *", "0 0 0 30 2 *"}) {
            assertThatThrownBy(() -> cron.normalize(bad)).as(bad)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DB_BACKUP_CRON");
        }
        String raw = load("/application.properties").getProperty("app.backup.cron");
        String shipped = raw.substring(raw.indexOf(':') + 1, raw.lastIndexOf('}'));
        assertThat(cron.normalize(shipped)).isEqualTo(shipped);
    }

    @Test
    @DisplayName("모든 줄이 화면에 그려지는 칸에 속한다 — 모르는 칸 이름이면 저장할 수 있어도 보이지 않는다")
    void everySettingBelongsToARenderedGroup() {
        assertThat(BootSettingCatalog.ALL).extracting(BootSetting::group).allMatch(BootSettingCatalog.GROUPS::contains);
    }

    @Test
    @DisplayName("라벨·설명이 두 번들에 다 있다")
    void labelsInBothBundles() throws Exception {
        for (String bundle : new String[] {"/messages.properties", "/messages_ko.properties"}) {
            Properties m = load(bundle);
            for (BootSetting s : BootSettingCatalog.ALL) {
                assertThat(m.getProperty(s.labelKey())).as(bundle + " " + s.labelKey()).isNotBlank();
                assertThat(m.getProperty(s.descKey())).as(bundle + " " + s.descKey()).isNotBlank();
            }
            for (String g : BootSettingCatalog.GROUPS) assertThat(m.getProperty("boot.group." + g)).isNotBlank();
        }
    }

    @Test
    @DisplayName("허용 목록 밖 — 포트·데이터 위치는 없다")
    void portAndDataDirAreNotEditable() {
        assertThat(BootSettingCatalog.find("SERVER_PORT")).isEmpty();
        assertThat(BootSettingCatalog.find("DATA_DIR")).isEmpty();
    }

    @Test
    @DisplayName("검사 — 선택지 · 숫자 범위 · 주소 목록 · 시간대 · 줄바꿈")
    void normalize() {
        assertThat(BootSettingCatalog.find("AUTH_ENABLED").get().normalize(" TRUE ")).isEqualTo("true");
        assertThatThrownBy(() -> BootSettingCatalog.find("AUTH_ENABLED").get().normalize("yes"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(BootSettingCatalog.find("EMBED_DIMENSIONS").get().normalize("768")).isEqualTo("768");
        assertThatThrownBy(() -> BootSettingCatalog.find("EMBED_DIMENSIONS").get().normalize("0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(BootSettingCatalog.find("EMBED_BASE_URLS").get().normalize("http://a:1/v1 ; http://b/v1"))
                .isEqualTo("http://a:1/v1,http://b/v1");
        assertThatThrownBy(() -> BootSettingCatalog.find("EMBED_BASE_URLS").get().normalize("file:///etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(BootSettingCatalog.find("APP_TIME_ZONE").get().normalize("Asia/Seoul")).isEqualTo("Asia/Seoul");
        assertThatThrownBy(() -> BootSettingCatalog.find("APP_TIME_ZONE").get().normalize("Mars/Base"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BootSettingCatalog.find("EMBED_MODEL").get().normalize("a\nb"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
