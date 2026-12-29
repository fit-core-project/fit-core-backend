package com.fitcore.api.domain.trainer.sandbox;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import com.fitcore.api.domain.trainer.account.AccountRole;

/**
 * 소유자 한 명의 샌드박스에 있는 합성 계정 전부. 이름은 요청 헤더 값이자 DB 값이고, 선언 순서가 응답 순서다.
 * 종류를 바꾸면 user_profiles 의 CHECK(V36)와 OwnerSandboxController.EnterRequest 도 함께 바꿔야 한다.
 */
@Getter
@RequiredArgsConstructor
public enum SandboxPersona {
    TRAINER(AccountRole.TRAINER, "샌드박스 트레이너"),
    MEMBER_1(AccountRole.MEMBER, "샌드박스 회원 1"),
    MEMBER_2(AccountRole.MEMBER, "샌드박스 회원 2"),
    MEMBER_3(AccountRole.MEMBER, "샌드박스 회원 3"),
    MEMBER_4(AccountRole.MEMBER, "샌드박스 회원 4"),
    MEMBER_5(AccountRole.MEMBER, "샌드박스 회원 5"),
    MEMBER_6(AccountRole.MEMBER, "샌드박스 회원 6"),
    MEMBER_7(AccountRole.MEMBER, "샌드박스 회원 7"),
    MEMBER_8(AccountRole.MEMBER, "샌드박스 회원 8"),
    MEMBER_9(AccountRole.MEMBER, "샌드박스 회원 9"),
    MEMBER_10(AccountRole.MEMBER, "샌드박스 회원 10");

    /** 회원이 둘이던 때(V28)에 만든 샌드박스의 구성. 정확히 이 구성일 때만 나머지 회원을 더한다. */
    static final Set<SandboxPersona> ORIGINAL =
        Collections.unmodifiableSet(EnumSet.of(TRAINER, MEMBER_1, MEMBER_2));

    private final AccountRole role;
    private final String nickname;
}
