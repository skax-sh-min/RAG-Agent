package com.example.ragagent.readiness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 준비 상태 카드·알림줄을 실제 템플릿과 실제 번들로 그린다 — 키가 빠지거나 식이 틀리면 여기서 드러난다. */
class ReadinessFragmentTest {

    private static String render(String selector, Locale locale, Map<String, Object> vars) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        messages.setFallbackToSystemLocale(false);
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        engine.setTemplateEngineMessageSource(messages);
        Context ctx = new Context(locale);
        vars.forEach(ctx::setVariable);
        return engine.process("fragments/readiness", Set.of(selector), ctx);
    }

    /** 아무것도 설정하지 않은 배포의 판정. */
    private static FeatureReadinessService.Snapshot nothingConfigured() {
        Map<Requirement, RequirementState> req = new EnumMap<>(Requirement.class);
        for (Requirement r : Requirement.values()) req.put(r, RequirementState.missing(r, "없다: " + r.id()));
        Map<Feature, FeatureReadiness> f = new LinkedHashMap<>();
        for (Feature x : Feature.values()) f.put(x, ReadinessRules.evaluate(x, req));
        return new FeatureReadinessService.Snapshot(Instant.EPOCH, req, f);
    }

    @Test
    @DisplayName("카드 — 핵심 0/3, 기능마다 설정 필요와 [설정하기], 키가 모두 풀린다(한·영)")
    void card() {
        for (Locale l : List.of(Locale.KOREAN, Locale.ENGLISH)) {
            String html = render("card", l, Map.of("readiness", nothingConfigured()));
            assertThat(html).doesNotContain("??").contains("id=\"readiness-card\"");
            assertThat(html).contains(l == Locale.KOREAN ? "핵심 0/3" : "Core 0/3");
            assertThat(html).contains(l == Locale.KOREAN ? "설정 필요" : "Needs setup");
            assertThat(html).contains("href=\"/settings#llm-providers\"");
        }
    }

    @Test
    @DisplayName("알림줄 — 관리자는 문제 목록, 일반 사용자는 안쪽 사정 없이 한 문장")
    void banner() {
        var snap = nothingConfigured();
        String admin = render("banner", Locale.KOREAN, Map.of("b", ReadinessBanner.of(snap, true)));
        assertThat(admin).doesNotContain("??").contains("설정이 끝나지 않았습니다").contains("일반 답변").contains("설정 마무리");

        String user = render("banner", Locale.KOREAN, Map.of("b", ReadinessBanner.of(snap, false)));
        assertThat(user).contains("지금은 답변할 수 없습니다").doesNotContain("설정 마무리").doesNotContain("없다:");
    }

    @Test
    @DisplayName("다 갖춘 배포 — 알림줄을 그리지 않는다")
    void noBannerWhenReady() {
        Map<Requirement, RequirementState> req = new EnumMap<>(Requirement.class);
        for (Requirement r : Requirement.values()) req.put(r, RequirementState.ok(r));
        Map<Feature, FeatureReadiness> f = new LinkedHashMap<>();
        for (Feature x : Feature.values()) f.put(x, ReadinessRules.evaluate(x, req));
        var snap = new FeatureReadinessService.Snapshot(Instant.EPOCH, req, f);
        assertThat(ReadinessBanner.of(snap, true).visible()).isFalse();
        assertThat(render("banner", Locale.KOREAN, Map.of("b", ReadinessBanner.of(snap, true)))).doesNotContain("readiness-banner");
    }

    @Test
    @DisplayName("문서만 없음 — 일반 사용자에게는 알리지 않고 RAG 도 막지 않는다")
    void documentsOnly() {
        Map<Requirement, RequirementState> req = new EnumMap<>(Requirement.class);
        for (Requirement r : Requirement.values()) req.put(r, RequirementState.ok(r));
        req.put(Requirement.DOCUMENTS, RequirementState.missing(Requirement.DOCUMENTS, "none"));
        Map<Feature, FeatureReadiness> f = new LinkedHashMap<>();
        for (Feature x : Feature.values()) f.put(x, ReadinessRules.evaluate(x, req));
        var b = ReadinessBanner.of(new FeatureReadinessService.Snapshot(Instant.EPOCH, req, f), false);
        assertThat(b.visible()).isFalse();
        assertThat(b.searchBlocked()).isFalse();
    }

    @Test
    @DisplayName("카드 — 쓸 수 없는 줄에는 [쓰지 않음], 쓰지 않음으로 둔 줄은 흐리게·[다시 쓰기]")
    void cardMuteButtons() {
        var base = nothingConfigured();
        var snap = new FeatureReadinessService.Snapshot(base.computedAt(), base.requirements(), base.features(), 0,
                java.util.Set.of(Feature.OCR_SCAN));
        String html = render("card", Locale.KOREAN, Map.of("readiness", snap));
        assertThat(html).doesNotContain("??").contains("hx-post=\"/admin/readiness/mute\"")
                .contains("쓰지 않음").contains("다시 쓰기").contains("opacity-50");
    }

    @Test
    @DisplayName("알림줄 다시 그리기 문 — 모델의 readinessBanner 로 그린다")
    void bannerFromModel() {
        String html = render("bannerFromModel", Locale.KOREAN, Map.of("readinessBanner", ReadinessBanner.of(nothingConfigured(), true)));
        assertThat(html).contains("id=\"readiness-banner\"").contains("설정이 끝나지 않았습니다");
    }
}
