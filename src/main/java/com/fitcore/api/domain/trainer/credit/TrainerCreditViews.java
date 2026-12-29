package com.fitcore.api.domain.trainer.credit;

import java.time.Instant;

import io.swagger.v3.oas.annotations.media.Schema;

/** /api/trainer/admin/credits 의 요청과 응답. 회원별 사용량은 어디에도 없다. */
final class TrainerCreditViews {
    private TrainerCreditViews() {
    }

    /** 이름이 그대로 응답과 V50 의 값이다. */
    enum CreditChangeKind {
        GRANT, REVOKE
    }

    /** 숫자를 문자열로 보내거나 문자열 자리에 숫자를 보내면 바꿔 읽지 않고 거절하려고 모두 Object 로 받는다. */
    record CreditChangeRequest(
        @Schema(type = "string", format = "uuid") Object requestId,
        @Schema(type = "integer", minimum = "1", maximum = "1000000") Object amount,
        @Schema(type = "string", maxLength = 200) Object reason) {
    }

    /**
     * @param active    지금 활성 트레이너인지. 아니면 지급할 수 없고 회수만 할 수 있다.
     * @param available 지금 쓸 수 있는 크레딧
     * @param held      결과를 기다리거나 확인하지 못한 호출이 묶은 크레딧
     * @param spent     쓴 크레딧
     */
    record CreditAccount(String trainerId, String nickname, boolean active, long available, long held, long spent) {
    }

    /**
     * 지급이나 회수 한 건. 나중에 바뀌지 않는다.
     *
     * @param availableAfter 바로 그때의 available
     * @param actorId        한 사람. 그 계정이 삭제됐으면 null
     */
    record CreditAdjustment(String adjustmentId, String requestId, CreditChangeKind kind, long amount,
                            long availableAfter, String reason, String actorId, Instant createdAt) {
    }

    /**
     * @param changed 같은 requestId 로 이미 처리한 요청이면 false. adjustment 는 그때의 것이고 account 는 지금의 잔액이다.
     */
    record CreditChangeResponse(boolean changed, CreditAdjustment adjustment, CreditAccount account) {
    }
}
