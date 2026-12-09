package com.example.ragagent.service;

import com.example.ragagent.llm.LenientJson;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * app-launcher 의 <b>앱용 API</b>(app-launcher DESIGN §9.3)를 부르는 유일한 자리 — {@code /admin} 「새 버전」 카드와 관리 메뉴의 배지가
 * 이것을 통해 읽는다. 새 버전 확인·받기·검증·교체·롤백은 전부 런처가 하고, 앱은 그 결과를 보이고 관리자의 [업데이트] 를 넘길 뿐이다.
 *
 * <p>규칙 (DESIGN §10.1.1):
 * <ul>
 *   <li>런처 주소·토큰은 런처가 앱을 띄울 때 넘기는 환경변수({@code LAUNCHER_API_URL} · {@code LAUNCHER_APP_TOKEN} · {@code LAUNCHER_APP_ID})다.
 *       없으면 "런처로 실행되지 않음"이고 <b>밖으로 아무 요청도 나가지 않는다</b>.</li>
 *   <li>주소는 <b>루프백만</b> 받는다 — 토큰이 다른 기계로 나가지 않게. 아니면 설정 오류로 보이고 부르지 않는다.</li>
 *   <li>타임아웃은 짧게(연결·조회 3초). 런처가 응답하지 않아도 앱 동작에는 영향이 없다.</li>
 *   <li>조회 결과는 {@link #CACHE_TTL} 동안 재사용한다 — 화면 폴링(배지 60초)이 런처로 그대로 가지 않게. 확인·적용은 캐시를 버린다.</li>
 *   <li>토큰은 이 클래스 밖으로 나가지 않는다(응답 JSON·로그에 싣지 않는다).</li>
 * </ul>
 * 같은 토큰을 런처가 앱에 보내는 요청({@code POST /internal/update/prepare}, {@code /internal/shutdown})의 확인에도 쓴다 —
 * {@link #acceptsLauncherToken}.
 */
@Service
public class LauncherClient {

    private static final Logger log = LoggerFactory.getLogger(LauncherClient.class);

    static final Duration CACHE_TTL = Duration.ofSeconds(30);
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    /** 즉시 확인은 런처가 결과를 저장할 때까지(최대 30초) 기다렸다 돌려준다. */
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(35);
    private static final Pattern APP_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Pattern VERSION = Pattern.compile("v?[0-9][0-9A-Za-z.+-]{0,63}");

    /** 카드의 큰 갈래. */
    public enum Mode { OFF, UNMANAGED, CONFIG_ERROR, UNREACHABLE, OK }

    /** 런처가 돌려준 업데이트 상태 — 런처 응답의 필드를 그대로(모르는 필드는 버린다). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Update(String source, String current, String latest, boolean available, String notes, String checkedAt,
                         String checkError, Map<String, String> job, Map<String, String> lastResult,
                         boolean canCheck, boolean canApply) {}

    /** {@code GET /admin/update} 의 본문. */
    public record Status(Mode mode, String message, String appId, String launcherUrl, Instant fetchedAt, Update update) {
        public boolean updateAvailable() {
            return mode == Mode.OK && update != null && update.available();
        }
    }

    /** 확인·적용이 거절됐다 — 런처의 HTTP 상태와 사유. */
    public static final class LauncherException extends RuntimeException {
        private final int status;

        public LauncherException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private final boolean enabled;
    private final String rawUrl;
    private final String token;
    private final String appId;
    private final URI base;
    private final String configError;
    private final HttpClient http;
    private final Clock clock;
    private volatile Status cached;

    @Autowired
    public LauncherClient(@Value("${app.launcher.enabled:true}") boolean enabled,
                          @Value("${app.launcher.url:}") String url,
                          @Value("${app.launcher.token:}") String token,
                          @Value("${app.launcher.app-id:rag-agent}") String appId) {
        this(enabled, url, token, appId, Clock.systemUTC());
    }

    LauncherClient(boolean enabled, String url, String token, String appId, Clock clock) {
        this.enabled = enabled;
        this.rawUrl = url == null ? "" : url.strip();
        this.token = token == null ? "" : token.strip();
        this.appId = appId == null || appId.isBlank() ? "rag-agent" : appId.strip();
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        String error = null;
        URI parsed = null;
        if (enabled && !rawUrl.isEmpty()) {
            if (!APP_ID.matcher(this.appId).matches()) error = "app.launcher.app-id 가 앱 id 모양이 아닙니다: " + this.appId;
            try {
                parsed = URI.create(rawUrl.endsWith("/") ? rawUrl.substring(0, rawUrl.length() - 1) : rawUrl);
                if (!"http".equals(parsed.getScheme()) && !"https".equals(parsed.getScheme()) || parsed.getHost() == null) {
                    error = "런처 주소가 http(s) 주소가 아닙니다: " + rawUrl;
                } else if (!isLoopback(parsed.getHost())) {
                    error = "런처 주소는 이 기계(루프백)여야 합니다 — 앱 토큰이 다른 기계로 나가지 않게: " + rawUrl;
                }
            } catch (IllegalArgumentException e) {
                error = "런처 주소를 읽을 수 없습니다: " + rawUrl;
            }
            if (error == null && this.token.isEmpty()) error = "런처 주소는 있는데 앱 토큰(LAUNCHER_APP_TOKEN)이 없습니다.";
        }
        this.base = error == null ? parsed : null;
        this.configError = error;
        if (error != null) log.error("[LAUNCHER] {} — 「새 버전」 카드는 런처를 부르지 않는다", error);
        else if (managed()) log.info("[LAUNCHER] app-launcher 아래에서 실행 중 — 앱 id {}, 런처 {}", this.appId, base);
    }

    /** 런처 연동이 켜져 있고 주소·토큰이 다 맞다 — 런처를 부를 수 있다. */
    public boolean managed() {
        return enabled && base != null && configError == null;
    }

    public String appId() {
        return appId;
    }

    public String launcherUrl() {
        return rawUrl.isEmpty() ? null : rawUrl;
    }

    public boolean enabled() {
        return enabled;
    }

    // ── 조회 ─────────────────────────────────────────────────────────────────

    /** 카드·배지가 읽는 상태 — {@link #CACHE_TTL} 안의 결과는 다시 묻지 않는다. 예외를 던지지 않는다. */
    public Status status() {
        Status s = cached;
        if (s != null && s.fetchedAt() != null && Duration.between(s.fetchedAt(), clock.instant()).compareTo(CACHE_TTL) < 0) {
            return s;
        }
        return refresh();
    }

    /** 캐시를 버리고 다시 묻는다. */
    public synchronized Status refresh() {
        if (!enabled) return cached = new Status(Mode.OFF, "런처 연동이 꺼져 있습니다(app.launcher.enabled=false).", appId, null, null, null);
        if (configError != null) return cached = new Status(Mode.CONFIG_ERROR, configError, appId, launcherUrl(), null, null);
        if (base == null) {
            return cached = new Status(Mode.UNMANAGED, "app-launcher 로 실행되지 않았습니다 — 업데이트는 직접 교체하세요.", appId, null, null, null);
        }
        Instant now = clock.instant();
        try {
            HttpResponse<String> r = send("GET", "/apps/" + appId + "/update", TIMEOUT);
            if (r.statusCode() != 200) {
                return cached = new Status(Mode.UNREACHABLE, "런처가 " + r.statusCode() + " 을(를) 돌려줬습니다: " + reason(r), appId,
                        launcherUrl(), now, null);
            }
            Update u = LenientJson.MAPPER.readValue(r.body(), Update.class);
            return cached = new Status(Mode.OK, null, appId, launcherUrl(), now, u);
        } catch (IOException | RuntimeException e) {
            log.warn("[LAUNCHER] 업데이트 상태를 읽지 못했다: {}", e.toString());
            return cached = new Status(Mode.UNREACHABLE, "런처에 연결할 수 없습니다: " + e.getClass().getSimpleName(), appId,
                    launcherUrl(), now, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Status(Mode.UNREACHABLE, "중단됨", appId, launcherUrl(), now, null);
        }
    }

    // ── 동작 ─────────────────────────────────────────────────────────────────

    /** 지금 확인 — 런처가 결과를 저장할 때까지 기다린다. 거절(간격 제한 429 등)은 {@link LauncherException}. */
    public Status check() {
        requireManaged();
        try {
            HttpResponse<String> r = send("POST", "/apps/" + appId + "/update/check", CHECK_TIMEOUT);
            if (r.statusCode() / 100 != 2) throw new LauncherException(r.statusCode(), reason(r));
        } catch (IOException e) {
            throw new LauncherException(503, "런처에 연결할 수 없습니다: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LauncherException(503, "중단됨");
        }
        return refresh();
    }

    /**
     * 적용 요청 — 런처가 202 를 주면 진행은 런처 몫이다(곧 이 앱이 멈췄다가 새 버전으로 뜬다). {@code version} 은 관리자가 화면에서 본
     * 최신 버전을 그대로 넘긴다 — 런처가 최신과 다르면 400 으로 거절한다.
     */
    public void apply(String version) {
        requireManaged();
        if (version == null || !VERSION.matcher(version.strip()).matches()) {
            throw new LauncherException(400, "버전 모양이 아닙니다: " + version);
        }
        try {
            HttpResponse<String> r = send("POST", "/apps/" + appId + "/update/apply?version="
                    + URLEncoder.encode(version.strip(), StandardCharsets.UTF_8), Duration.ofSeconds(40));
            if (r.statusCode() / 100 != 2) throw new LauncherException(r.statusCode(), reason(r));
        } catch (IOException e) {
            throw new LauncherException(503, "런처에 연결할 수 없습니다: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LauncherException(503, "중단됨");
        } finally {
            cached = null;
        }
    }

    // ── 런처가 앱에 보내는 요청의 확인 ────────────────────────────────────────

    /** 런처가 보낸 {@code X-Launcher-Token} 이 앱 토큰과 같은가 — 토큰이 없으면(런처 아님) 언제나 거짓. 상수 시간 비교. */
    public boolean acceptsLauncherToken(String presented) {
        if (!enabled || token.isEmpty() || presented == null) return false;
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), presented.strip().getBytes(StandardCharsets.UTF_8));
    }

    /** 런처 엔드포인트가 열려 있는가 — 앱 토큰이 있을 때만. */
    public boolean endpointsEnabled() {
        return enabled && !token.isEmpty();
    }

    // ── 내부 ─────────────────────────────────────────────────────────────────

    private void requireManaged() {
        if (!managed()) {
            throw new LauncherException(409, configError != null ? configError
                    : !enabled ? "런처 연동이 꺼져 있습니다." : "app-launcher 로 실행되지 않았습니다 — 업데이트는 직접 교체하세요.");
        }
    }

    private HttpResponse<String> send(String method, String path, Duration timeout) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 런처 오류 본문의 {@code message} — 없으면 상태 코드만. 런처가 준 글자라 길이를 자른다. */
    private static String reason(HttpResponse<String> r) {
        try {
            Map<?, ?> m = LenientJson.MAPPER.readValue(r.body(), Map.class);
            Object msg = m.get("message");
            if (msg != null) {
                String s = msg.toString();
                return s.length() > 300 ? s.substring(0, 300) + "…" : s;
            }
        } catch (RuntimeException ignored) {
            // JSON 이 아니다
        }
        return "HTTP " + r.statusCode();
    }

    static boolean isLoopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost")) return true;
        if (!h.matches("[0-9.:]+")) return false;          // 이름은 해석하지 않는다(DNS 가 바깥을 가리킬 수 있다)
        try {
            return InetAddress.getByName(h).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }
}
