package com.example.ragagent.setup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** FIRST_RUN_SETUP_DESIGN §5.2 — 새 설치의 화면은 302 · API 는 503 · 통과 목록은 통과 · 사용자가 있으면 게이트 없음. */
class SetupGateFilterTest {

    private static MockHttpServletResponse run(SetupGateFilter f, String method, String path) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    @DisplayName("새 설치 — 화면 302, API·쓰기 503 RAG-CFG-002")
    void newInstall() throws Exception {
        SetupGateFilter f = new SetupGateFilter(() -> false);
        assertThat(run(f, "GET", "/").getRedirectedUrl()).isEqualTo("/setup");
        assertThat(run(f, "GET", "/settings").getRedirectedUrl()).isEqualTo("/setup");
        MockHttpServletResponse api = run(f, "GET", "/api/v1/readiness");
        assertThat(api.getStatus()).isEqualTo(503);
        assertThat(api.getContentAsString()).contains("RAG-CFG-002");
        assertThat(run(f, "POST", "/ui/chat").getStatus()).isEqualTo(503);
    }

    @Test
    @DisplayName("통과 목록 — 마법사·정적 자산·상태 확인·런처")
    void passList() throws Exception {
        SetupGateFilter f = new SetupGateFilter(() -> false);
        for (String p : new String[] {"/setup", "/setup/verify", "/css/app.css", "/webjars/x.js", "/api/v1/health",
                "/actuator/health", "/internal/launcher/health", "/favicon.ico", "/sw.js", "/error"}) {
            MockHttpServletResponse r = run(f, "GET", p);
            assertThat(r.getStatus()).as(p).isEqualTo(200);
            assertThat(r.getRedirectedUrl()).as(p).isNull();
        }
    }

    @Test
    @DisplayName("사용자가 생기면 게이트가 열리고 다시 묻지 않는다")
    void opensOnceInstalled() throws Exception {
        AtomicBoolean users = new AtomicBoolean(true);
        SetupGateFilter f = new SetupGateFilter(users::get);
        assertThat(run(f, "GET", "/").getRedirectedUrl()).isNull();
        users.set(false);
        assertThat(run(f, "GET", "/").getRedirectedUrl()).as("한 번 열리면 닫히지 않는다").isNull();
    }

    @Test
    @DisplayName("묻지 못하면 막지 않는다")
    void failOpen() throws Exception {
        SetupGateFilter f = new SetupGateFilter(() -> { throw new IllegalStateException("db"); });
        assertThat(run(f, "GET", "/").getRedirectedUrl()).isNull();
    }
}
