package com.example.ragagent.setup;

import com.example.ragagent.web.AutoSecureCookieProcessor;
import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;

/**
 * 마법사 요청에서 접속 사정을 읽는다 — FIRST_RUN_SETUP_DESIGN §4.2 의 4번(프록시 뒤인가)과 §5.8 의 "서버에서 본 주소" 안내.
 * 판정은 제안일 뿐이고 사용자가 화면에서 바꾼다.
 */
public final class AccessDetector {

    private AccessDetector() {}

    public record Access(boolean https, boolean behindProxy, String clientIp, boolean sameMachine, String llmCandidate) {}

    public static Access detect(HttpServletRequest req) {
        // 감싸기 전 요청 — Spring 의 ForwardedHeaderFilter 가 이미 헤더를 소비하고 주소를 바꿔 두므로(ClientIpResolver.raw)
        HttpServletRequest raw = com.example.ragagent.security.ClientIpResolver.raw(req);
        String remote = raw.getRemoteAddr();
        String xff = raw.getHeader("X-Forwarded-For");
        // 프록시 헤더가 있고 바로 앞 주소가 사설·루프백이면 프록시 뒤로 본다 — 공인 주소가 보낸 XFF 는 꾸민 것일 수 있다
        boolean proxy = xff != null && !xff.isBlank() && isPrivateOrLoopback(remote);
        String client = proxy ? xff.split(",")[0].strip() : remote;
        boolean same = isLoopback(client);
        String candidate = same || client == null ? null : "http://" + (client.contains(":") ? "[" + client + "]" : client) + ":1234/v1";
        return new Access(AutoSecureCookieProcessor.isHttps(req), proxy, client, same, candidate);
    }

    static boolean isLoopback(String ip) {
        try {
            return ip != null && InetAddress.getByName(ip).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isPrivateOrLoopback(String ip) {
        try {
            InetAddress a = InetAddress.getByName(ip);
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()
                    || (a.getAddress().length == 16 && (a.getAddress()[0] & 0xfe) == 0xfc);   // IPv6 ULA fc00::/7
        } catch (Exception e) {
            return false;
        }
    }
}
