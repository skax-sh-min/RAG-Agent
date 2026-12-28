package com.example.ragagent.config.boot;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 기동 설정마다 <b>기동 때 실제로 쓴 값과 출처</b>를 한 번 떠 두고, 지금 저장된 값과 비교한다 — FIRST_RUN_SETUP_DESIGN §5.3.
 * 화면은 이것으로 "재시작 후 반영"과 "가려짐 — 환경변수가 우선"을 가리고, 준비 상태는 "재시작 후 반영"을 셈한다.
 */
@Component
public class BootSettingSources {

    public enum Source { ENV, SCREEN, DEFAULT }

    /** 기동 때의 한 줄. {@code screenValue} 는 그때 Environment 에 들어간 화면 값(없으면 {@code null}). */
    record Startup(String effective, Source source, String screenValue) {}

    /**
     * 화면 한 줄.
     *
     * @param effective 지금 앱이 쓰는 값(기본값 포함, 비밀이면 가린 값)
     * @param stored    저장된 화면 값({@code null} = 없음, 비밀이면 가린 값)
     * @param pending   저장된 값이 기동 때와 달라 재시작하면 바뀐다
     * @param locked    환경변수·명령줄로 정해져 화면 값이 쓰이지 않는다
     */
    public record Row(BootSetting setting, String effective, Source source, String stored, boolean pending, boolean locked) {}

    private final Map<String, Startup> startup = new LinkedHashMap<>();
    private final BootConfigRepository repo;
    private final SecretBox secrets;

    public BootSettingSources(ConfigurableEnvironment env, BootConfigRepository repo) {
        this(env, repo, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BootSettingSources(ConfigurableEnvironment env, BootConfigRepository repo, SecretBox secrets) {
        this.repo = repo;
        this.secrets = secrets;
        PropertySource<?> screen = env.getPropertySources().get(BootConfigEnvironmentPostProcessor.SOURCE_NAME);
        for (BootSetting s : BootSettingCatalog.ALL) {
            String name = s.name();
            Source source = fixedOutside(env, name) ? Source.ENV
                    : (screen != null && screen.containsProperty(name) ? Source.SCREEN : Source.DEFAULT);
            String property = BootSettingCatalog.PROPERTY_OF.get(name);
            String effective = property == null ? env.getProperty(name) : env.getProperty(property);
            String screenValue = screen != null && screen.containsProperty(name) ? String.valueOf(screen.getProperty(name)) : null;
            startup.put(name, new Startup(effective, source, screenValue));
        }
    }

    /** 명령줄·시스템 속성·환경변수 중 하나가 이 이름을 정했는가. */
    private static boolean fixedOutside(ConfigurableEnvironment env, String name) {
        for (String src : List.of("commandLineArgs", StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            PropertySource<?> ps = env.getPropertySources().get(src);
            if (ps != null && ps.containsProperty(name)) return true;
        }
        return false;
    }

    public List<Row> rows() {
        Map<String, BootConfigRepository.Row> stored = safeFindAll();
        List<Row> out = new ArrayList<>();
        for (BootSetting s : BootSettingCatalog.ALL) {
            Startup st = startup.get(s.name());
            BootConfigRepository.Row row = stored.get(s.name());
            String storedValue = row == null ? null : row.value();
            boolean locked = st.source() == Source.ENV;
            String comparable = row != null && row.secret() ? decryptOrNull(storedValue) : normalizedOrRaw(s, storedValue);
            boolean pending = !locked && !Objects.equals(comparable, st.screenValue());
            out.add(new Row(s, s.secret() ? mask(st.effective()) : st.effective(), st.source(),
                    s.secret() && storedValue != null ? "•••" : storedValue, pending, locked));
        }
        return out;
    }

    public Optional<Row> row(String name) {
        return rows().stream().filter(r -> r.setting().name().equals(name)).findFirst();
    }

    /** 재시작하면 바뀌는 줄의 수 — 알림줄의 "재시작하면 반영되는 변경 N개". */
    public long pendingCount() {
        return rows().stream().filter(Row::pending).count();
    }

    /** 이 이름에 저장된 값이 있고 재시작하면 반영되는가 — 준비 상태의 "재시작 후 반영". */
    public boolean pendingValue(String name) {
        return row(name).map(r -> r.pending() && r.stored() != null).orElse(false);
    }

    /** 기동 때 쓴 값(비밀은 가리지 않은 원래 값 — 화면에 내보내지 말 것). */
    public String startupValue(String name) {
        Startup st = startup.get(name);
        return st == null ? null : st.effective();
    }

    public Source startupSource(String name) {
        Startup st = startup.get(name);
        return st == null ? Source.DEFAULT : st.source();
    }

    /** 저장된 값 — 없으면 기동 때 값. 저장 직후 "바뀐 뒤의 값"을 계산할 때 쓴다. */
    public String storedOrStartup(String name) {
        BootConfigRepository.Row row = safeFindAll().get(name);
        return row != null ? row.value() : startupValue(name);
    }

    private String decryptOrNull(String cipher) {
        if (cipher == null || secrets == null) return cipher;
        try {
            return secrets.decrypt(cipher);
        } catch (IllegalArgumentException e) {
            return cipher;   // 풀지 못하는 값은 기동 때 값과 다르다 — 재시작해도 쓰이지 않지만 "저장됨"은 보인다
        }
    }

    private Map<String, BootConfigRepository.Row> safeFindAll() {
        try {
            return repo.findAll();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String normalizedOrRaw(BootSetting s, String raw) {
        if (raw == null) return null;
        if (s.secret()) return raw;
        try {
            return s.normalize(raw);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    static String mask(String v) {
        if (v == null || v.isBlank()) return v;
        return v.length() <= 6 ? "•••" : v.substring(0, 3) + "***" + v.substring(v.length() - 3);
    }
}
