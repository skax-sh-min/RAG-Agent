package com.example.ragagent.config.boot;

import org.springframework.scheduling.support.CronExpression;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 화면에서 고칠 수 있는 기동 설정 하나 — FIRST_RUN_SETUP_DESIGN §5.3. 이름은 환경변수 이름 그대로이고, {@code application.properties}
 * 가 {@code ${이름:…}} 으로 받는 이름이어야 한다(아니면 저장해도 아무것도 바뀌지 않는다 — {@code BootSettingCatalogTest} 가 막는다).
 *
 * @param group  설정 화면에서 묶는 칸(번들 {@code boot.group.<group>})
 * @param secret 비밀 값 — 화면에 다시 보이지 않고 암호화해 둔다(4단계)
 */
public record BootSetting(String name, Kind kind, String group, List<String> choices, int min, int max, boolean secret) {

    /** cron 식이 언젠가는 실행되는지만 보는 기준 시각 — 어느 날이어도 답이 같다(2월 30일 같은 식을 거른다). */
    private static final LocalDateTime ANY_DAY = LocalDateTime.of(2026, 1, 1, 0, 0);

    public enum Kind { BOOL, CHOICE, INT, URL_LIST, TEXT, ZONE, CRON, SECRET }

    static BootSetting bool(String name, String group) {
        return new BootSetting(name, Kind.BOOL, group, List.of("true", "false"), 0, 0, false);
    }

    static BootSetting choice(String name, String group, String... choices) {
        return new BootSetting(name, Kind.CHOICE, group, List.of(choices), 0, 0, false);
    }

    static BootSetting integer(String name, String group, int min, int max) {
        return new BootSetting(name, Kind.INT, group, List.of(), min, max, false);
    }

    static BootSetting urls(String name, String group) {
        return new BootSetting(name, Kind.URL_LIST, group, List.of(), 0, 0, false);
    }

    static BootSetting zone(String name, String group) {
        return new BootSetting(name, Kind.ZONE, group, List.of(), 0, 0, false);
    }

    /** 스프링 cron(초 분 시 일 월 요일) — 틀린 식은 {@code @Scheduled} 가 기동을 멈추므로 저장 전·기동 전에 거른다. */
    static BootSetting cron(String name, String group) {
        return new BootSetting(name, Kind.CRON, group, List.of(), 0, 0, false);
    }

    static BootSetting text(String name, String group) {
        return new BootSetting(name, Kind.TEXT, group, List.of(), 0, 0, false);
    }

    /** 비밀 값 — {@code min} 은 최소 길이(MCP 키는 16자, 아니면 MCP 서버가 기동을 멈춘다). */
    static BootSetting secret(String name, String group, int minLength) {
        return new BootSetting(name, Kind.SECRET, group, List.of(), minLength, 500, true);
    }

    public String labelKey() {
        return "boot.item." + name;
    }

    /** 설명 문구 키 — 두 번들에 다 있어야 한다. */
    public String descKey() {
        return "boot.desc." + name;
    }

    /**
     * 저장 전(화면)과 기동 전(저장된 값) 모두에서 같은 검사를 한다. 다듬은 값을 돌려주고, 틀리면 사유를 담은
     * {@link IllegalArgumentException}. 빈 값은 "지우기"라 여기 오지 않는다.
     */
    public String normalize(String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty()) throw new IllegalArgumentException(name + ": 값이 비었습니다");
        if (v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) throw new IllegalArgumentException(name + ": 줄바꿈은 넣을 수 없습니다");
        if (v.length() > 500) throw new IllegalArgumentException(name + ": 500자를 넘을 수 없습니다");
        return switch (kind) {
            case BOOL, CHOICE -> {
                String lower = v.toLowerCase(Locale.ROOT);
                Optional<String> hit = choices.stream().filter(c -> c.equalsIgnoreCase(lower)).findFirst();
                yield hit.orElseThrow(() -> new IllegalArgumentException(name + ": " + choices + " 중 하나여야 합니다"));
            }
            case INT -> {
                int n;
                try {
                    n = Integer.parseInt(v);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(name + ": 숫자여야 합니다");
                }
                if (n < min || n > max) throw new IllegalArgumentException(name + ": " + min + "~" + max + " 사이여야 합니다");
                yield Integer.toString(n);
            }
            case URL_LIST -> {
                List<String> parts = List.of(v.split("[,;]"));
                StringBuilder b = new StringBuilder();
                for (String p : parts) {
                    String u = p.strip();
                    if (u.isEmpty()) continue;
                    if (!isHttpUrl(u)) throw new IllegalArgumentException(name + ": http(s) 주소여야 합니다 — " + u);
                    if (!b.isEmpty()) b.append(',');
                    b.append(u);
                }
                if (b.isEmpty()) throw new IllegalArgumentException(name + ": 주소가 없습니다");
                yield b.toString();
            }
            case ZONE -> {
                try {
                    yield java.time.ZoneId.of(v).getId();
                } catch (java.time.DateTimeException e) {
                    throw new IllegalArgumentException(name + ": 시간대 이름이 아닙니다(예: Asia/Seoul)");
                }
            }
            case CRON -> {
                CronExpression cron;
                try {
                    cron = CronExpression.parse(v);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(name + ": cron 식이 아닙니다 — 초 분 시 일 월 요일 여섯 칸(예: 0 30 3 * * *)");
                }
                if (cron.next(ANY_DAY) == null) throw new IllegalArgumentException(name + ": 한 번도 실행되지 않는 cron 식입니다");
                yield v;
            }
            case SECRET -> {
                if (v.length() < min) throw new IllegalArgumentException(name + ": " + min + "자 이상이어야 합니다");
                if (v.chars().anyMatch(Character::isWhitespace)) throw new IllegalArgumentException(name + ": 공백을 넣을 수 없습니다");
                yield v;
            }
            case TEXT -> v;
        };
    }

    static boolean isHttpUrl(String u) {
        try {
            URI uri = URI.create(u);
            String s = uri.getScheme();
            return ("http".equalsIgnoreCase(s) || "https".equalsIgnoreCase(s)) && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
