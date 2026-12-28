package com.example.ragagent.setup;

import com.example.ragagent.security.SqliteUserDetailsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 새 설치의 기동 배너 — FIRST_RUN_SETUP_DESIGN §5.8. SSH 로 띄운 사람이 다음에 할 일을 한 화면에서 알게: 열 주소(이 서버의 IP × 실제
 * 포트), 확인 코드와 그 파일, 다른 PC 에서 안 열릴 때의 방화벽 안내. 관리자가 생기면 찍지 않는다.
 */
@Component
public class SetupBanner {

    private static final Logger log = LoggerFactory.getLogger(SetupBanner.class);

    private final SqliteUserDetailsService users;
    private final SetupCode code;
    private final Environment env;

    public SetupBanner(SqliteUserDetailsService users, SetupCode code, Environment env) {
        this.users = users;
        this.code = code;
        this.env = env;
    }

    @EventListener(ApplicationReadyEvent.class)
    void print() {
        boolean fresh;
        try {
            fresh = !users.adminExists();
        } catch (RuntimeException e) {
            return;
        }
        if (!fresh) return;
        String port = env.getProperty("local.server.port", env.getProperty("server.port", "8080"));
        log.warn(render(port, serverAddresses(), code.displayCode().orElse(null),
                code.file().map(Object::toString).orElse(null)));
    }

    static String render(String port, List<String> addresses, String displayCode, String codeFile) {
        StringBuilder b = new StringBuilder("\n");
        b.append("============================================================\n");
        b.append("  첫 실행 설정이 필요합니다 — 브라우저로 여세요\n");
        b.append("    http://localhost:").append(port).append("/setup\n");
        for (String a : addresses) b.append("    http://").append(a).append(':').append(port).append("/setup\n");
        if (displayCode != null) {
            b.append("  확인 코드: ").append(displayCode).append('\n');
            if (codeFile != null) b.append("  (같은 코드가 이 파일에도 있습니다: ").append(codeFile).append(")\n");
        } else {
            b.append("  확인 코드: 환경변수 AUTH_SETUP_TOKEN 의 값\n");
        }
        b.append("  다른 PC 에서 안 열리면 방화벽(ufw · firewalld · 클라우드 보안 그룹)에서 포트 ").append(port).append(" 을 여세요.\n");
        b.append("============================================================");
        return b.toString();
    }

    /** 켜져 있는 루프백 아닌 IPv4 주소들 — 실패하면 빈 목록. */
    static List<String> serverAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {
            // 주소를 못 얻어도 localhost 줄은 남는다
        }
        return out;
    }
}
