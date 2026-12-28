package com.example.ragagent.readiness;

/**
 * 요건 하나의 지금 상태.
 *
 * @param configured     설정이 있는가 — 메모리에서 바로 안다
 * @param reachable      닿는가 — 이미 있는 캐시에서. {@code null} = 모른다(아직 묻지 않았다): 닿는 것으로 본다(막지 않는다)
 * @param restartPending 지금은 없지만 저장된 값이 재시작하면 채운다
 * @param detail         관리자에게만 보일 사유 한 줄(없으면 {@code null})
 */
public record RequirementState(Requirement requirement, boolean configured, Boolean reachable,
                               boolean restartPending, String detail) {

    public static RequirementState ok(Requirement r) {
        return new RequirementState(r, true, null, false, null);
    }

    public static RequirementState missing(Requirement r, String detail) {
        return new RequirementState(r, false, null, false, detail);
    }

    public static RequirementState unreachable(Requirement r, String detail) {
        return new RequirementState(r, true, false, false, detail);
    }

    public boolean usable() {
        return configured && !Boolean.FALSE.equals(reachable);
    }
}
