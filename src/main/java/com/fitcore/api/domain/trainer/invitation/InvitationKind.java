package com.fitcore.api.domain.trainer.invitation;

/** 관리자 초대는 다른 모듈이다. 어떤 종류로도 ADMIN 이 되지 않는다. */
public enum InvitationKind {
    /** 소유자가 만든다. 쓰면 바로 트레이너가 된다. */
    TRAINER,
    /** 트레이너가 만든다. 쓰면 바로 그 트레이너와 연결된다. */
    MEMBER,
    /** 트레이너의 QR. 여러 번 쓸 수 있고, 승인 대기 신청만 만든다. */
    APPLICATION
}
