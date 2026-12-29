package com.fitcore.api.domain.trainer.sandbox;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import com.fitcore.api.domain.trainer.account.AccountRole;

/** 소유자 한 명의 샌드박스에 있는 합성 계정 전부. 이름은 요청 헤더 값이자 DB 값이고, 선언 순서가 응답 순서다. */
@Getter
@RequiredArgsConstructor
public enum SandboxPersona {
    TRAINER(AccountRole.TRAINER, "샌드박스 트레이너"),
    MEMBER_1(AccountRole.MEMBER, "샌드박스 회원 1"),
    MEMBER_2(AccountRole.MEMBER, "샌드박스 회원 2");

    private final AccountRole role;
    private final String nickname;
}
