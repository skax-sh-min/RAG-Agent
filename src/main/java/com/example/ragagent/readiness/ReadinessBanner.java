package com.example.ragagent.readiness;

import java.util.List;

/**
 * 화면 위 알림줄과 기능 자리가 읽는 값 — FIRST_RUN_SETUP_DESIGN §6.5 ②·③. 모든 화면에 실리므로 판정만 담는다.
 *
 * @param adminView     관리자에게 보이는가 — 아니면 사정(서버 주소·모델)을 싣지 않는다
 * @param problems      관리자용: 핵심 기능 중 쓸 수 없는 것
 * @param chatBlocked   일반 답변이 설정 필요 — 채팅 입력을 끈다
 * @param searchBlocked 문서 검색(임베딩·벡터 저장소)이 설정 필요 — RAG 를 끄고 Direct 로 둔다. 문서만 없는 것은 막지 않는다
 * @param uploadBlocked 문서 올리기가 설정 필요 — [올리기]·동기화를 끈다
 */
public record ReadinessBanner(boolean adminView, List<FeatureReadiness> problems,
                              boolean chatBlocked, boolean searchBlocked, boolean uploadBlocked, long pendingRestart) {

    public ReadinessBanner(boolean adminView, List<FeatureReadiness> problems,
                           boolean chatBlocked, boolean searchBlocked, boolean uploadBlocked) {
        this(adminView, problems, chatBlocked, searchBlocked, uploadBlocked, 0);
    }

    /** 알림줄을 그릴 것이 있는가 — 관리자는 핵심 문제나 재시작 대기가 있을 때, 그 밖의 사람은 자기가 쓰는 기능이 막혔을 때만. */
    public boolean visible() {
        return adminView ? (!problems.isEmpty() || pendingRestart > 0) : (chatBlocked || searchBlocked);
    }

    /** 알림줄을 닫았을 때의 열쇠 — 상태가 바뀌면 다시 뜨도록 내용으로 만든다(sessionStorage). */
    public String dismissKey() {
        StringBuilder b = new StringBuilder(adminView ? "a" : "u");
        problems.forEach(p -> b.append(':').append(p.feature().id()).append('=').append(p.status().name()));
        if (chatBlocked) b.append(":chat");
        if (searchBlocked) b.append(":search");
        if (adminView && pendingRestart > 0) b.append(":pending=").append(pendingRestart);
        return b.toString();
    }

    public static ReadinessBanner of(FeatureReadinessService.Snapshot s, boolean admin) {
        boolean chat = s.of(Feature.CHAT).status() == ReadinessStatus.NOT_CONFIGURED;
        boolean search = !s.requirements().get(Requirement.EMBEDDING).configured()
                || !s.requirements().get(Requirement.VECTOR_STORE).configured();
        boolean upload = s.of(Feature.UPLOAD).status() == ReadinessStatus.NOT_CONFIGURED
                || s.of(Feature.UPLOAD).status() == ReadinessStatus.RESTART_PENDING;
        return new ReadinessBanner(admin, admin ? s.coreProblems() : List.of(), chat, search, upload,
                admin ? s.pendingRestart() : 0);
    }
}
