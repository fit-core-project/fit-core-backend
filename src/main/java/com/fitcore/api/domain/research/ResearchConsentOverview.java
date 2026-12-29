package com.fitcore.api.domain.research;

import java.util.List;

/** 본인에게만 보여 주는 동의 상태와 최근 이력. 시각은 UTC ISO 문자열, 날짜는 KST. */
public record ResearchConsentOverview(List<State> consents, List<History> history) {

    /**
     * @param granted           지금 효력이 있는지
     * @param available         이 계정이 지금 새로 동의할 수 있는지
     * @param reconsentRequired 동의했지만 안내문이나 계정 상태가 바뀌어 효력이 없는지
     * @param version           지금 안내문의 버전. 동의 요청에 그대로 보낸다.
     * @param countedFrom       이 날부터의 기록만 쓴다. 철회하지 않은 동의가 없으면 null
     */
    public record State(ResearchPurpose purpose, boolean granted, boolean available, boolean reconsentRequired,
                        String version, String grantedAt, String countedFrom, ResearchPurpose.Notice notice) {
    }

    /** @param endReason USER(본인 철회), LAPSED(효력을 잃은 뒤 새 동의로 바뀜). 끝나지 않았으면 null */
    public record History(ResearchPurpose purpose, String version, String grantedAt, String countedFrom,
                          String endedAt, String endReason) {
    }
}
