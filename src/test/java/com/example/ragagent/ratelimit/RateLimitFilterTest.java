package com.example.ragagent.ratelimit;

import com.example.ragagent.config.AppProperties;
import com.example.ragagent.security.ClientIpResolver;
import com.example.ragagent.security.CurrentUser;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {

    private AppProperties appProperties;
    private CurrentUser currentUser;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        appProperties = mock(AppProperties.class);
        currentUser = mock(CurrentUser.class);
        when(currentUser.isAuthenticated()).thenReturn(false);
        filter = new RateLimitFilter(appProperties, currentUser, new ClientIpResolver(false));
    }

    private AppProperties.RateLimitConfig cfg(boolean enabled, int chat, int upload, int sync, int image, int def) {
        return new AppProperties.RateLimitConfig(enabled, chat, upload, sync, image, def);
    }

    @Test
    @DisplayName("disabled 시 모든 요청 통과")
    void disabled_passes_all_requests() throws Exception {
        when(appProperties.rateLimitSafe()).thenReturn(cfg(false, 60, 10, 2, 300, 120));
        MockHttpServletRequest req = chatRequest("127.0.0.1");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilterInternal(req, res, chain);

        verify(chain).doFilter(req, res);
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("MCP 엔드포인트(/api/v1/mcp 와 하위 경로)는 전용 mcp 버킷이다 — chat 도 default 도 아니다")
    void mcpHasItsOwnBucket() {
        assertThat(filter.policyFor(reqFor("POST", "/api/v1/mcp"))).isEqualTo("mcp");
        assertThat(filter.policyFor(reqFor("GET", "/api/v1/mcp"))).isEqualTo("mcp");
        assertThat(filter.policyFor(reqFor("POST", "/api/v1/mcp/sub"))).isEqualTo("mcp");
        // 이름만 비슷한 경로는 아니다
        assertThat(filter.policyFor(reqFor("GET", "/api/v1/mcpx"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("GET", "/api/v1/documents"))).isEqualTo("default");
    }

    @Test
    @DisplayName("mcp 한도는 mcpPerMinute — 미설정·0 이하면 60, chat 한도를 따라가지 않는다")
    void mcpLimitIsIndependent() {
        AppProperties.RateLimitConfig unset = cfg(true, 5, 10, 2, 300, 120);
        assertThat(filter.limitFor(unset, "mcp")).isEqualTo(60);
        assertThat(filter.limitFor(unset, "chat")).isEqualTo(5);
        assertThat(filter.limitFor(new AppProperties.RateLimitConfig(true, 5, 10, 2, 300, 120, 0), "mcp")).isEqualTo(60);
        assertThat(filter.limitFor(new AppProperties.RateLimitConfig(true, 5, 10, 2, 300, 120, -3), "mcp")).isEqualTo(60);
        assertThat(filter.limitFor(new AppProperties.RateLimitConfig(true, 5, 10, 2, 300, 120, 7), "mcp")).isEqualTo(7);
    }

    @Test
    @DisplayName("mcp 버킷이 소진돼도 chat 버킷은 그대로다 — 같은 IP 의 키 추측이 채팅을 막지 않는다")
    void mcpBucketDoesNotSpendTheChatBudget() throws Exception {
        when(appProperties.rateLimitSafe()).thenReturn(new AppProperties.RateLimitConfig(true, 60, 10, 2, 300, 120, 2));
        for (int i = 0; i < 2; i++) {
            MockHttpServletResponse ok = new MockHttpServletResponse();
            filter.doFilterInternal(reqFor("POST", "/api/v1/mcp"), ok, mock(FilterChain.class));
            assertThat(ok.getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse limited = new MockHttpServletResponse();
        filter.doFilterInternal(reqFor("POST", "/api/v1/mcp"), limited, mock(FilterChain.class));
        assertThat(limited.getStatus()).isEqualTo(429);

        MockHttpServletResponse chat = new MockHttpServletResponse();
        filter.doFilterInternal(chatRequest("127.0.0.1"), chat, mock(FilterChain.class));
        assertThat(chat.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("한도를 바꾸면 이미 버킷을 가진 사용자에게도 다음 요청부터 새 한도가 걸린다(/settings 핫 편집)")
    void changedLimitAppliesToAnExistingBucket() throws Exception {
        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, 60, 10, 2, 300, 120));
        assertThat(chatStatus()).isEqualTo(200);   // 60 짜리 버킷이 만들어진다

        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, 2, 10, 2, 300, 120));
        assertThat(chatStatus()).isEqualTo(200);
        assertThat(chatStatus()).isEqualTo(200);
        assertThat(chatStatus()).as("조인 한도가 기존 사용자에게 걸린다").isEqualTo(429);

        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, 5, 10, 2, 300, 120));
        assertThat(chatStatus()).as("늘리면 막혀 있던 사용자가 바로 풀린다").isEqualTo(200);
    }

    private int chatStatus() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilterInternal(chatRequest("127.0.0.1"), res, mock(FilterChain.class));
        return res.getStatus();
    }

    @Test
    @DisplayName("policyFor — 경로별 정책 분류")
    void policyFor_routes_correctly() {
        assertThat(filter.policyFor(reqFor("/ui/chat"))).isEqualTo("chat");
        assertThat(filter.policyFor(reqFor("/api/v1/chat"))).isEqualTo("chat");
        assertThat(filter.policyFor(reqFor("/ui/chat/stream"))).isEqualTo("chat");
        assertThat(filter.policyFor(reqFor("POST", "/ui/documents/sync"))).isEqualTo("sync");
        assertThat(filter.policyFor(reqFor("POST", "/api/v1/documents/sync"))).isEqualTo("sync");
        assertThat(filter.policyFor(reqFor("POST", "/ui/documents/upload"))).isEqualTo("upload");
        assertThat(filter.policyFor(reqFor("POST", "/api/v1/documents"))).isEqualTo("upload");
        // 지식 제안 본문 이미지 — 문서는 아니지만 바이트를 받는 업로드이고, 인증 없이 부를 수 있는
        // 유일한 바이너리 쓰기 경로다. default(분당 120)에 있으면 5MB × 120 을 게스트가 밀어 넣는다.
        assertThat(filter.policyFor(reqFor("POST", "/curated/submissions/images"))).isEqualTo("upload");
        // 읽기는 같은 경로라도 업로드 버킷이 아니다
        assertThat(filter.policyFor(reqFor("GET", "/api/v1/documents"))).isEqualTo("default");
        // 이미지 조회는 그대로 image 버킷 — 업로드 규칙이 조회를 삼키면 안 된다
        assertThat(filter.policyFor(reqFor("GET", "/api/v1/images/doc-1/s1_img1.png"))).isEqualTo("image");
        // 제안 게시판의 나머지 쓰기(글 등록·수정·철회)는 업로드가 아니다
        assertThat(filter.policyFor(reqFor("POST", "/curated/submissions"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("/api/v1/images/foo.png"))).isEqualTo("image");
        assertThat(filter.policyFor(reqFor("/actuator/health"))).isEqualTo("default");

        // 업로드 버킷은 분당 10 이라, 업로드가 아닌 문서 화면 요청까지 여기서 토큰을 먹으면
        // 파일 10개를 한 번에 올리는 정상 사용이 마지막 파일에서 429 로 죽는다.
        assertThat(filter.policyFor(reqFor("GET", "/documents"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("GET", "/ui/documents/list"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("GET", "/ui/documents/doc_a/export"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("GET", "/ui/documents/doc_a/tags/edit"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("DELETE", "/ui/documents/doc_a"))).isEqualTo("default");
    }

    @Test
    @DisplayName("policyFor — 문서 이름이 정책을 고르지 못한다: sync·chat·images 로 시작하는 문서의 편집도 default")
    void policyFor_ignoresNamesInsideThePath() {
        for (String doc : java.util.List.of("sync-job.md_ab12cd34", "chatbot-guide.docx_ab12cd34", "images_ab12cd34", "sync", "chat", "images")) {
            assertThat(filter.policyFor(reqFor("POST", "/admin/documents/" + doc + "/edit/plan"))).as(doc).isEqualTo("default");
            assertThat(filter.policyFor(reqFor("GET", "/admin/documents/" + doc + "/edit/blocks"))).as(doc).isEqualTo("default");
            assertThat(filter.policyFor(reqFor("PATCH", "/ui/documents/" + doc + "/tags"))).as(doc).isEqualTo("default");
        }
        assertThat(filter.policyFor(reqFor("POST", "/ui/documents/doc_a/images/move"))).isEqualTo("default");
        assertThat(filter.policyFor(reqFor("GET", "/chat/thread-1"))).isEqualTo("chat");
        assertThat(filter.policyFor(reqFor("GET", "/ui/chatter"))).isEqualTo("default");
        // 앱을 하위 경로에 올려도 같다
        MockHttpServletRequest sub = reqFor("POST", "/rag/ui/chat/stream");
        sub.setContextPath("/rag");
        assertThat(filter.policyFor(sub)).isEqualTo("chat");
    }

    @Test
    @DisplayName("한도 초과 시 429 + Retry-After 헤더")
    void blocks_after_limit_with_429_and_retry_after() throws Exception {
        int limit = 3;
        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, limit, 10, 2, 300, 120));

        for (int i = 0; i < limit; i++) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilterInternal(chatRequest("10.0.0.1"), res, mock(FilterChain.class));
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("X-RateLimit-Remaining")).isNotNull();
        }

        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilterInternal(chatRequest("10.0.0.1"), res, chain);

        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isNotNull();
        assertThat(res.getHeader("X-RateLimit-Remaining")).isNull();
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("다른 IP는 독립적인 버킷 사용")
    void different_ips_have_separate_buckets() throws Exception {
        int limit = 2;
        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, limit, 10, 2, 300, 120));

        for (String ip : new String[]{"1.2.3.4", "5.6.7.8"}) {
            for (int i = 0; i < limit; i++) {
                MockHttpServletResponse res = new MockHttpServletResponse();
                filter.doFilterInternal(chatRequest(ip), res, mock(FilterChain.class));
                assertThat(res.getStatus()).withFailMessage("ip=%s i=%d expected 200", ip, i).isEqualTo(200);
            }
        }
    }

    @Test
    @DisplayName("인증 사용자는 userId 기준으로 버킷 공유")
    void authenticated_user_keyed_by_userId() throws Exception {
        when(currentUser.isAuthenticated()).thenReturn(true);
        when(currentUser.userId()).thenReturn("user-abc");
        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, 1, 10, 2, 300, 120));

        // 첫 요청: 다른 IP에서도 같은 사용자 → 통과
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilterInternal(chatRequest("192.168.0.1"), res1, mock(FilterChain.class));
        assertThat(res1.getStatus()).isEqualTo(200);

        // 두 번째 요청: IP 달라도 동일 userId → 차단
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        FilterChain chain2 = mock(FilterChain.class);
        filter.doFilterInternal(chatRequest("10.0.0.99"), res2, chain2);
        assertThat(res2.getStatus()).isEqualTo(429);
        verify(chain2, never()).doFilter(any(), any());
    }

    /**
     * no-auth 기본 전략({@code guest-identity=shared})에서는 모든 방문자가 같은 게스트 principal 을
     * 받고 그것이 {@code isAuthenticated()==true} 다. 이걸 사용자 하나로 세면 배포 전체가 버킷을
     * 공유해, 방문자 한 명이 한도를 쓰면 나머지 전원이 429 를 받는다 — 남용을 막는 장치가 그 자체로
     * 서비스 거부의 지렛대가 된다.
     */
    @Test
    @DisplayName("공유 게스트(shared)는 사용자로 세지 않고 IP로 버킷을 가른다")
    void sharedGuest_isKeyedByIpNotUser() {
        when(currentUser.isAuthenticated()).thenReturn(true);
        when(currentUser.userId())
                .thenReturn(com.example.ragagent.security.GuestIdentityResolver.SHARED_ID);

        MockHttpServletRequest a = reqFor("/api/v1/chat");
        a.setRemoteAddr("10.0.0.1");
        MockHttpServletRequest b = reqFor("/api/v1/chat");
        b.setRemoteAddr("10.0.0.2");

        assertThat(filter.clientKey(a)).isEqualTo("ip:10.0.0.1");
        assertThat(filter.clientKey(b)).isEqualTo("ip:10.0.0.2");
    }

    @Test
    @DisplayName("방문자별 게스트 id(hybrid/ip/cookie)는 그대로 사용자 키를 쓴다")
    void perVisitorGuest_keepsUserKey() {
        when(currentUser.isAuthenticated()).thenReturn(true);
        when(currentUser.userId()).thenReturn("guest-a1b2c3d4e5f6");

        MockHttpServletRequest req = reqFor("/api/v1/chat");
        req.setRemoteAddr("10.0.0.1");

        assertThat(filter.clientKey(req)).isEqualTo("user:guest-a1b2c3d4e5f6");
    }

    @Test
    @DisplayName("공유 게스트 배포에서 한 방문자가 한도를 써도 다른 방문자는 막히지 않는다")
    void sharedGuest_oneVisitorCannotBlockEveryoneElse() throws Exception {
        when(currentUser.isAuthenticated()).thenReturn(true);
        when(currentUser.userId())
                .thenReturn(com.example.ragagent.security.GuestIdentityResolver.SHARED_ID);
        int limit = 2;
        when(appProperties.rateLimitSafe()).thenReturn(cfg(true, limit, 10, 2, 300, 120));

        for (int i = 0; i < limit; i++) {
            filter.doFilterInternal(chatRequest("10.9.9.1"), new MockHttpServletResponse(), mock(FilterChain.class));
        }
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        filter.doFilterInternal(chatRequest("10.9.9.1"), blocked, mock(FilterChain.class));
        assertThat(blocked.getStatus()).as("한도를 쓴 방문자 본인은 막힌다").isEqualTo(429);

        MockHttpServletResponse other = new MockHttpServletResponse();
        filter.doFilterInternal(chatRequest("10.9.9.2"), other, mock(FilterChain.class));
        assertThat(other.getStatus()).as("다른 방문자는 영향받지 않아야 한다").isEqualTo(200);
    }

    @Test
    @DisplayName("PLAN §6.19.3 — 기본값(trust-forwarded-for=false)에서는 XFF를 무시하고 remoteAddr 사용")
    void x_forwarded_for_ignored_by_default() {
        MockHttpServletRequest req = reqFor("/api/v1/chat");
        req.addHeader("X-Forwarded-For", "203.0.113.1, 10.0.0.1");
        req.setRemoteAddr("10.0.0.1");
        when(currentUser.isAuthenticated()).thenReturn(false);

        // 프록시 없는 배포에서 XFF는 클라이언트가 마음대로 바꿀 수 있으므로, 이를 신뢰하면
        // 매 요청 헤더만 바꿔 per-IP 한도를 무한히 리필할 수 있다.
        assertThat(filter.clientKey(req)).isEqualTo("ip:10.0.0.1");
    }

    @Test
    @DisplayName("trust-forwarded-for=true(프록시 뒤)로 옵트인하면 XFF 첫 번째 IP를 사용")
    void x_forwarded_for_used_when_trusted() {
        RateLimitFilter trusting = new RateLimitFilter(appProperties, currentUser, new ClientIpResolver(true));
        MockHttpServletRequest req = reqFor("/api/v1/chat");
        req.addHeader("X-Forwarded-For", "203.0.113.1, 10.0.0.1");
        req.setRemoteAddr("10.0.0.1");
        when(currentUser.isAuthenticated()).thenReturn(false);

        assertThat(trusting.clientKey(req)).isEqualTo("ip:203.0.113.1");
    }

    @Test
    @DisplayName("sync와 upload는 별도 한도 적용")
    void sync_and_upload_use_separate_limits() {
        AppProperties.RateLimitConfig cfg = cfg(true, 60, 10, 2, 300, 120);
        assertThat(filter.limitFor(cfg, "chat")).isEqualTo(60);
        assertThat(filter.limitFor(cfg, "upload")).isEqualTo(10);
        assertThat(filter.limitFor(cfg, "sync")).isEqualTo(2);
        assertThat(filter.limitFor(cfg, "image")).isEqualTo(300);
        assertThat(filter.limitFor(cfg, "default")).isEqualTo(120);
    }

    private MockHttpServletRequest chatRequest(String remoteAddr) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/chat");
        req.setRemoteAddr(remoteAddr);
        return req;
    }

    private MockHttpServletRequest reqFor(String path) {
        return new MockHttpServletRequest("GET", path);
    }

    private MockHttpServletRequest reqFor(String method, String path) {
        return new MockHttpServletRequest(method, path);
    }
}
