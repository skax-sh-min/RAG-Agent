package com.example.ragagent.service;

import com.example.ragagent.config.boot.SecretBox;
import com.example.ragagent.repository.ApiKeyRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 이름을 붙여 등록한 LLM API 키의 보관함 — 저장은 암호문({@link SecretBox}), 메모리에는 푼 값을 든다(프로바이더의 클라이언트가 어차피
 * 들고 있는 값이다). <b>값을 화면·로그·감사 기록에 내보내지 말 것</b> — 화면에는 {@link #hint} 만.
 *
 * <p>어느 프로바이더가 어느 키를 쓰는지는 모른다 — 그 규칙과 "쓰는 중인 키는 지울 수 없다" 는 {@link ProviderCatalog} 에 있다.
 */
@Service
public class ApiKeyStore {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyStore.class);

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,59}");
    static final int MIN_LENGTH = 8;
    static final int MAX_LENGTH = 4_000;

    private final ApiKeyRepository repo;
    private final SecretBox secrets;
    private volatile Map<String, String> values = Map.of();
    /** 저장돼 있지만 풀지 못한 이름 — {@code secret.key} 를 잃었거나 바뀌었다. 값을 다시 넣으면 된다. */
    private volatile Set<String> broken = Set.of();

    public ApiKeyStore(ApiKeyRepository repo, SecretBox secrets) {
        this.repo = repo;
        this.secrets = secrets;
    }

    @PostConstruct
    synchronized void load() {
        Map<String, String> ok = new TreeMap<>();
        Set<String> bad = new TreeSet<>();
        repo.findAll().forEach((name, cipher) -> {
            try {
                ok.put(name, secrets.decrypt(cipher));
            } catch (IllegalArgumentException e) {
                bad.add(name);
            }
        });
        values = Collections.unmodifiableMap(ok);
        broken = Collections.unmodifiableSet(bad);
        if (!bad.isEmpty()) {
            log.warn("[API KEY] 저장된 키를 풀지 못했다(secret.key 가 없거나 바뀌었다) — /settings 에서 값을 다시 넣으세요: {}", bad);
        }
    }

    /** 이름 → 푼 값(지금 저장된 것). */
    public Map<String, String> values() {
        return values;
    }

    public Set<String> broken() {
        return broken;
    }

    public boolean contains(String name) {
        return name != null && (values.containsKey(name) || broken.contains(name));
    }

    public Optional<String> value(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(values.get(name));
    }

    synchronized void put(String name, String value, String userId) {
        repo.upsert(name, secrets.encrypt(value), userId);
        load();
    }

    synchronized void remove(String name) {
        repo.delete(name);
        load();
    }

    /** 다듬은 이름 — 틀리면 사유를 담은 {@link IllegalArgumentException}. */
    static String normalizeName(String raw) {
        String n = raw == null ? "" : raw.strip();
        if (!NAME.matcher(n).matches()) {
            throw new IllegalArgumentException("키 이름은 영문·숫자로 시작하는 60자 이하의 영문·숫자·점·밑줄·하이픈이어야 합니다.");
        }
        return n;
    }

    /** 다듬은 값 — HTTP 헤더에 그대로 실리므로 보이는 ASCII 만. 사유에 값을 싣지 않는다. */
    public static String normalizeValue(String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty()) throw new IllegalArgumentException("키 값을 넣으세요.");
        if (v.length() < MIN_LENGTH || v.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("키 값은 %d~%,d자여야 합니다.".formatted(MIN_LENGTH, MAX_LENGTH));
        }
        if (v.chars().anyMatch(c -> c <= 0x20 || c >= 0x7f)) {
            throw new IllegalArgumentException("키 값에는 공백이나 영문·숫자·기호가 아닌 글자를 넣을 수 없습니다.");
        }
        return v;
    }

    /** 키를 서로 구별할 만큼만 — 짧은 키는 전부 가린다. */
    public static String hint(String value) {
        if (value == null || value.isBlank()) return null;
        return value.length() < 16 ? "•••" : value.substring(0, 3) + "•••" + value.substring(value.length() - 4);
    }
}
