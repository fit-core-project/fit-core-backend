package com.fitcore.api.domain.trainer.privacy;

import java.util.List;

/** 본인에게만 보여 주는 동의 상태와 최근 이력. 시각은 UTC ISO 문자열. */
public record ConsentOverview(List<State> consents, List<History> history) {

    /**
     * @param available         지금 새로 동의할 수 있는지
     * @param reconsentRequired 동의했지만 안내문이나 계정 상태가 바뀌어 효력이 없는지
     * @param version           지금 안내문의 버전. 동의 요청에 그대로 보낸다.
     */
    public record State(ConsentPurpose purpose, boolean granted, boolean available, boolean reconsentRequired,
                        String version, String grantedAt, String withdrawnAt, ConsentPurpose.ConsentNotice notice) {
    }

    public record History(ConsentPurpose purpose, String action, String reason, String version, String occurredAt) {
    }
}
