package com.fitcore.api.domain.trainer.account;

import java.time.Instant;
import java.util.List;

import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 관리자 계정 상세. owner 까지는 AdminAccountSummary 와 같은 필드다. 시각은 UTC 다.
 * 공유한 기록의 id·종류·내용과 동의 상태는 넣지 않는다.
 */
public record AccountDetailResponse(
    String accountId,
    String nickname,
    String maskedEmail,
    UserStatus status,
    AccountRole role,
    TrainerStatus trainerStatus,
    Instant createdAt,
    boolean owner,
    int activeLinkCount,
    List<LinkDetail> links) {

    /** 끝난 연결은 돌려주지 않으므로 지금은 ACTIVE 뿐이다. */
    public enum LinkStatus {
        ACTIVE
    }

    /**
     * @param counterpartNickname 상대가 직접 정한 공개 닉네임. 정하지 않았으면 null
     * @param activeShareCount 트레이너가 지금 실제로 열 수 있는 공유의 수
     * @param endedAt 유효한 연결만 돌려주므로 항상 null
     */
    public record LinkDetail(
        String linkId,
        boolean accountIsTrainer,
        String counterpartAccountId,
        String counterpartNickname,
        LinkStatus status,
        int activeShareCount,
        Instant linkedAt,
        Instant endedAt) {
    }
}
