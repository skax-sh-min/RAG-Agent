package com.example.ragagent.config;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 설정 파일의 프로바이더가 <b>어느 이름의 키</b>를 찾는가 — {@code app.llm.providers[3].api-key=${GEMINI_API_KEY1:}} 의
 * {@code GEMINI_API_KEY1}. 풀린 값에는 이름이 남지 않아 풀기 전의 글자를 읽는다. 화면이 "이 프로바이더는 이 키를 쓴다"를 말하고,
 * 같은 이름으로 등록한 키를 찾는 데 쓴다. 자리표시자가 아니면(값을 바로 적었으면) 이름이 없다.
 */
public final class ProviderKeyNames {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9._-]+)[:}].*");

    private ProviderKeyNames() {}

    /** 프로바이더 이름 → 키 이름. */
    public static Map<String, String> of(ConfigurableEnvironment env) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; ; i++) {
            String prefix = "app.llm.providers[" + i + "].";
            String name = env.getProperty(prefix + "name");
            if (name == null) return out;
            Matcher m = PLACEHOLDER.matcher(raw(env, prefix + "api-key"));
            if (m.matches()) out.putIfAbsent(name, m.group(1));
        }
    }

    private static String raw(ConfigurableEnvironment env, String key) {
        for (PropertySource<?> ps : env.getPropertySources()) {
            Object v = ps.getProperty(key);
            if (v != null) return v.toString().strip();
        }
        return "";
    }
}
