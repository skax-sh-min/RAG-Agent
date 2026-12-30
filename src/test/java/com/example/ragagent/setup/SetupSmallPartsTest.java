package com.example.ragagent.setup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 감지 · 주소 다듬기 · 실패 분류 · 배너 · 데이터 폴더 검사. */
class SetupSmallPartsTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("접속 감지 — 사설 주소가 보낸 XFF 는 프록시, 다른 PC 면 그 PC 의 IP 로 LLM 주소 후보")
    void access() {
        MockHttpServletRequest direct = new MockHttpServletRequest();
        direct.setRemoteAddr("192.168.0.20");
        var a = AccessDetector.detect(direct);
        assertThat(a.behindProxy()).isFalse();
        assertThat(a.sameMachine()).isFalse();
        assertThat(a.llmCandidate()).isEqualTo("http://192.168.0.20:1234/v1");

        MockHttpServletRequest proxied = new MockHttpServletRequest();
        proxied.setRemoteAddr("127.0.0.1");
        proxied.addHeader("X-Forwarded-For", "10.0.0.5, 127.0.0.1");
        proxied.addHeader("X-Forwarded-Proto", "https");
        var b = AccessDetector.detect(proxied);
        assertThat(b.behindProxy()).isTrue();
        assertThat(b.https()).isTrue();
        assertThat(b.clientIp()).isEqualTo("10.0.0.5");

        MockHttpServletRequest forged = new MockHttpServletRequest();
        forged.setRemoteAddr("203.0.113.9");
        forged.addHeader("X-Forwarded-For", "127.0.0.1");
        assertThat(AccessDetector.detect(forged).behindProxy()).as("공인 주소가 보낸 XFF 는 믿지 않는다").isFalse();

        MockHttpServletRequest local = new MockHttpServletRequest();
        local.setRemoteAddr("127.0.0.1");
        assertThat(AccessDetector.detect(local).llmCandidate()).isNull();
    }

    @Test
    @DisplayName("주소 다듬기 — /v1 을 붙이고 http(s) 만 받는다")
    void normalizeBase() {
        assertThat(SetupProbe.normalizeBase("http://h:1234")).isEqualTo("http://h:1234/v1");
        assertThat(SetupProbe.normalizeBase("http://h:1234/v1/")).isEqualTo("http://h:1234/v1");
        assertThat(SetupProbe.normalizeBase("file:///etc/passwd")).isNull();
        assertThat(SetupProbe.normalizeBase("gopher://h")).isNull();
        assertThat(SetupProbe.normalizeBase("not a url")).isNull();
    }

    @Test
    @DisplayName("연결 거부 — refused 로 나눠 말한다")
    void refused() {
        var r = SetupProbe.llm("http://127.0.0.1:1", null);
        assertThat(r.ok()).isFalse();
        assertThat(r.failure()).isIn("refused", "timeout");
    }

    @Test
    @DisplayName("배너 — 열 주소마다 /setup, 확인 코드와 파일, 방화벽 안내")
    void banner() {
        String b = SetupBanner.render("8080", List.of("192.168.0.10"), "ABCD-EFGH", "/srv/data/setup-code.txt");
        assertThat(b).contains("http://localhost:8080/setup", "http://192.168.0.10:8080/setup", "ABCD-EFGH",
                "/srv/data/setup-code.txt", "8080");
    }

    @Test
    @DisplayName("데이터 폴더에 못 쓰면 DataSource 전에 분명한 문장으로 멈춘다")
    void dataDirNotWritable() throws Exception {
        Path file = Files.createFile(dir.resolve("not-a-dir"));
        assertThatThrownBy(() -> com.example.ragagent.config.DataSourceConfigAccess.verify(file.resolve("data")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("데이터 폴더에 쓸 수 없습니다").hasMessageContaining("RAG_AGENT_HOME");
    }

    @Test
    @DisplayName("LLM 시험 — 모델이 목록에 있으면 1토큰을 한 번 묻는다: 답하면 시간, 500 이면 inference 실패")
    void inferenceProbe() throws Exception {
        java.util.concurrent.atomic.AtomicInteger chatStatus = new java.util.concurrent.atomic.AtomicInteger(200);
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", ex -> {
            byte[] b = "{\"data\":[{\"id\":\"google/gemma-test\"}]}".getBytes();
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/chat/completions", ex -> {
            byte[] b = "{\"choices\":[{\"message\":{\"content\":\"\"}}]}".getBytes();
            ex.sendResponseHeaders(chatStatus.get(), b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var ok = SetupProbe.llm(base, "gemma-test");
            assertThat(ok.ok()).isTrue();
            assertThat(ok.data()).containsEntry("model", "google/gemma-test").containsKey("inferenceMs");
            chatStatus.set(500);
            var bad = SetupProbe.llm(base, "gemma-test");
            assertThat(bad.ok()).isFalse();
            assertThat(bad.failure()).isEqualTo("inference");
            assertThat(SetupProbe.llm(base, null).ok()).as("모델을 안 고르면 묻지 않는다").isTrue();
        } finally {
            server.stop(0);
        }
    }
}
