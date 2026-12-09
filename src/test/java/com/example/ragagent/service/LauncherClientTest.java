package com.example.ragagent.service;

import com.example.ragagent.service.LauncherClient.Mode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link LauncherClient} — 로컬 HTTP 서버를 런처로 흉내 낸다: 토큰 헤더, 캐시, 거절 사유, 런처 없음·설정 오류에서 요청이 나가지 않음. */
class LauncherClientTest {

    private static final String TOKEN = "t".repeat(64);
    private static final String UPDATE_JSON = """
            {"appId":"rag-agent","source":"github","current":"0.5.6","latest":"0.5.7","available":true,
             "notes":"new things","checkedAt":"2026-12-09T00:00:00Z","checkError":null,"job":null,
             "lastResult":{"status":"rolled-back","version":"0.5.5","from":"0.5.4","reason":"unhealthy-timeout",
                           "hook.rollback.restored":"true"},
             "canCheck":true,"canApply":false,"somethingNew":42}""";

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger getCalls = new AtomicInteger();
    private final AtomicReference<Integer> checkStatus = new AtomicReference<>(200);
    private final AtomicReference<Integer> applyStatus = new AtomicReference<>(202);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-09T00:00:00Z"));

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            requests.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + auth);
            if (!("Bearer " + TOKEN).equals(auth)) {
                reply(ex, 401, "{\"code\":\"unauthorized\",\"message\":\"missing or wrong bearer token\"}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if (path.equals("/apps/rag-agent/update") && ex.getRequestMethod().equals("GET")) {
                getCalls.incrementAndGet();
                reply(ex, 200, UPDATE_JSON);
            } else if (path.equals("/apps/rag-agent/update/check")) {
                int s = checkStatus.get();
                reply(ex, s, s == 429 ? "{\"code\":\"too-many-checks\",\"message\":\"wait 10s between manual checks\"}" : "{}");
            } else if (path.equals("/apps/rag-agent/update/apply")) {
                int s = applyStatus.get();
                reply(ex, s, s == 400 ? "{\"code\":\"version-mismatch\",\"message\":\"the latest version is 0.5.8, not 0.5.7\"}"
                        : "{\"code\":\"accepted\"}");
            } else {
                reply(ex, 404, "{}");
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private LauncherClient client(String url, String token) {
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        return new LauncherClient(true, url, token, "rag-agent", clock);
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Test
    @DisplayName("런처의 상태를 앱 토큰으로 읽는다 — 모르는 필드는 버리고, 롤백 결과의 hook 출력도 그대로")
    void readsTheUpdateStatus() {
        LauncherClient.Status s = client(url(), TOKEN).status();

        assertThat(s.mode()).isEqualTo(Mode.OK);
        assertThat(s.updateAvailable()).isTrue();
        assertThat(s.update().latest()).isEqualTo("0.5.7");
        assertThat(s.update().canApply()).isFalse();
        assertThat(s.update().lastResult()).containsEntry("status", "rolled-back").containsEntry("hook.rollback.restored", "true");
        assertThat(requests).containsExactly("GET /apps/rag-agent/update Bearer " + TOKEN);
    }

    @Test
    @DisplayName("30초 안의 조회는 런처로 가지 않는다 — 배지 폴링이 런처를 두드리지 않게")
    void statusIsCached() {
        LauncherClient c = client(url(), TOKEN);
        c.status();
        now.set(now.get().plus(Duration.ofSeconds(29)));
        c.status();
        assertThat(getCalls.get()).isEqualTo(1);
        now.set(now.get().plus(Duration.ofSeconds(2)));
        c.status();
        assertThat(getCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("확인은 POST check 뒤 새로 읽는다, 간격 제한(429)은 사유와 함께 예외")
    void checkAndItsRejection() {
        LauncherClient c = client(url(), TOKEN);
        assertThat(c.check().mode()).isEqualTo(Mode.OK);
        assertThat(requests.get(0)).startsWith("POST /apps/rag-agent/update/check ");

        checkStatus.set(429);
        assertThatThrownBy(c::check).isInstanceOf(LauncherClient.LauncherException.class)
                .hasMessageContaining("wait 10s")
                .satisfies(e -> assertThat(((LauncherClient.LauncherException) e).status()).isEqualTo(429));
    }

    @Test
    @DisplayName("적용은 버전을 그대로 넘긴다, 런처가 버전 불일치로 거절하면 400 과 사유, 버전 모양이 아니면 보내지도 않는다")
    void apply() {
        LauncherClient c = client(url(), TOKEN);
        c.apply("0.5.7");
        assertThat(requests).anyMatch(r -> r.startsWith("POST /apps/rag-agent/update/apply?version=0.5.7 "));

        applyStatus.set(400);
        assertThatThrownBy(() -> c.apply("0.5.7")).hasMessageContaining("the latest version is 0.5.8")
                .satisfies(e -> assertThat(((LauncherClient.LauncherException) e).status()).isEqualTo(400));

        int before = requests.size();
        assertThatThrownBy(() -> c.apply("0.5.7&x=1")).isInstanceOf(LauncherClient.LauncherException.class);
        assertThat(requests).hasSize(before);
    }

    @Test
    @DisplayName("런처 주소가 없으면 UNMANAGED 이고 아무 요청도 나가지 않는다 — 확인·적용은 409")
    void unmanagedSendsNothing() {
        LauncherClient c = client("", "");
        assertThat(c.status().mode()).isEqualTo(Mode.UNMANAGED);
        assertThatThrownBy(c::check).satisfies(e -> assertThat(((LauncherClient.LauncherException) e).status()).isEqualTo(409));
        assertThat(c.endpointsEnabled()).isFalse();
        assertThat(c.acceptsLauncherToken("")).isFalse();
        assertThat(requests).isEmpty();
    }

    @Test
    @DisplayName("루프백이 아닌 주소·토큰 없는 주소는 설정 오류 — 토큰이 다른 기계로 나가지 않는다")
    void nonLoopbackIsAConfigError() {
        assertThat(client("http://10.0.0.5:7070", TOKEN).status().mode()).isEqualTo(Mode.CONFIG_ERROR);
        assertThat(client("http://launcher.example.com:7070", TOKEN).status().mode()).isEqualTo(Mode.CONFIG_ERROR);
        assertThat(client(url(), "").status().mode()).isEqualTo(Mode.CONFIG_ERROR);
        assertThat(client("http://localhost:" + server.getAddress().getPort(), TOKEN).managed()).isTrue();
        assertThat(client("http://[::1]:7070", TOKEN).managed()).isTrue();
        assertThat(requests).isEmpty();
    }

    @Test
    @DisplayName("런처가 응답하지 않으면 UNREACHABLE — 예외 없이")
    void unreachable() {
        server.stop(0);
        assertThat(client(url(), TOKEN).status().mode()).isEqualTo(Mode.UNREACHABLE);
    }

    @Test
    @DisplayName("토큰이 틀리면 UNREACHABLE 과 런처의 사유")
    void wrongToken() {
        LauncherClient.Status s = client(url(), "x".repeat(64)).status();
        assertThat(s.mode()).isEqualTo(Mode.UNREACHABLE);
        assertThat(s.message()).contains("401").contains("wrong bearer token");
    }

    @Test
    @DisplayName("런처가 보낸 X-Launcher-Token 확인 — 같을 때만 참")
    void acceptsOnlyItsOwnToken() {
        LauncherClient c = client(url(), TOKEN);
        assertThat(c.endpointsEnabled()).isTrue();
        assertThat(c.acceptsLauncherToken(TOKEN)).isTrue();
        assertThat(c.acceptsLauncherToken("x".repeat(64))).isFalse();
        assertThat(c.acceptsLauncherToken(null)).isFalse();
    }
}
