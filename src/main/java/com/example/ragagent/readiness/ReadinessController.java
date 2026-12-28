package com.example.ragagent.readiness;

import com.example.ragagent.controller.GlobalModelAdvice;
import com.example.ragagent.service.SettingsService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 준비 상태의 API 와 설정 화면 카드 — FIRST_RUN_SETUP_DESIGN §6.5 ①·④.
 *
 * <ul>
 *   <li>{@code GET /api/v1/readiness} — 관리자에게는 요건·사유까지, 그 밖에는 기능 id 와 상태만(서버 주소·모델 이름을 싣지 않는다)</li>
 *   <li>{@code GET /admin/readiness} — 설정 화면 카드 조각(관리자 전용 — {@code /admin/**})</li>
 *   <li>{@code POST /admin/readiness/refresh} — [다시 확인]: 연결 상태를 실제로 다시 묻고 카드를 다시 그린다</li>
 * </ul>
 * {@code /api/v1/health} 에는 섞지 않는다 — 컨테이너 상태 검사가 "설정 안 됨"을 "죽었음"으로 읽고 재시작을 되풀이하지 않게.
 */
@Controller
public class ReadinessController {

    private final FeatureReadinessService readiness;
    private final GlobalModelAdvice advice;
    private final ObjectProvider<SettingsService> settings;

    public ReadinessController(FeatureReadinessService readiness, GlobalModelAdvice advice,
                               ObjectProvider<SettingsService> settings) {
        this.readiness = readiness;
        this.advice = advice;
        this.settings = settings;
    }

    @GetMapping("/api/v1/readiness")
    @ResponseBody
    public Map<String, Object> api() {
        boolean admin = advice.viewerIsAdmin();
        FeatureReadinessService.Snapshot s = readiness.snapshot();
        List<Map<String, Object>> features = s.features().values().stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.feature().id());
            m.put("core", r.feature().core());
            m.put("status", r.status().name());
            if (admin) {
                m.put("blocking", r.blocking().stream().map(b -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("requirement", b.requirement().id());
                    x.put("configured", b.configured());
                    x.put("reachable", b.reachable());
                    x.put("detail", b.detail());
                    return x;
                }).toList());
                m.put("missingOptional", r.missingOptional().stream().map(Requirement::id).toList());
            }
            return m;
        }).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("computedAt", s.computedAt().toString());
        body.put("features", features);
        return body;
    }

    @GetMapping("/admin/readiness")
    public String card(Model model) {
        model.addAttribute("readiness", readiness.snapshot());
        return "fragments/readiness :: card";
    }

    @PostMapping("/admin/readiness/refresh")
    public String refresh(Model model) {
        SettingsService svc = settings.getIfAvailable();
        if (svc != null) {
            try {
                svc.refreshProviderConnections();   // LLM · 임베딩 · 리랭커 서버에 실제로 묻는다(관리자의 명시적 요청)
            } catch (RuntimeException ignored) {
                // 묻지 못했으면 지난 결과로 그린다
            }
        }
        readiness.invalidate();
        return card(model);
    }
}
