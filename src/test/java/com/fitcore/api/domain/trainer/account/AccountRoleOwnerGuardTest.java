package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminCapacityRequest;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 역할은 소유자만 바꾸고, 소유자 계정은 누구도 바꿀 수 없으며, 위임받은 관리자는 다른 관리자를 건드리지 못한다는 판단.
 * 실제 DB 와 필터를 거치는 확인은 TrainerAccountIntegrationTest 와 DelegatedAdminFlowTest 에 있다.
 */
class AccountRoleOwnerGuardTest {
    private static final String ACTOR = "actor";
    private static final String TARGET = "target";

    private final TrainerAccess access = mock(TrainerAccess.class);
    private final AccountAccessStore accounts = mock(AccountAccessStore.class);
    private final TrainerApplicationStore applications = mock(TrainerApplicationStore.class);
    private final AccountAuditStore audit = mock(AccountAuditStore.class);
    private final TrainerMemberships memberships = mock(TrainerMemberships.class);
    private final AccountAdminService service =
        new AccountAdminService(access, accounts, applications, audit, memberships);

    @BeforeEach
    void anActiveMember() {
        targetIs(AccountRole.MEMBER, UserStatus.ACTIVE);
        when(accounts.change(any(), any(), any(), anyBoolean())).thenAnswer(call -> {
            AccountSnapshot before = call.getArgument(0);
            long epoch = before.epoch() + 1;
            return new AccountSnapshot(before.userId(), call.getArgument(1), call.getArgument(2), epoch, epoch);
        });
    }

    // ---------------------------------------------------------------- 소유자

    /** ADMIN 을 포함한 모든 역할을 지정한다. 권한은 잠그기 전과 본인 행까지 잠근 뒤에 모두 확인한다. */
    @ParameterizedTest
    @CsvSource({
        "MEMBER, ADMIN, ADMIN_GRANTED", "TRAINER, ADMIN, ADMIN_GRANTED",
        "MEMBER, TRAINER, TRAINER_GRANTED", "ADMIN, TRAINER, TRAINER_GRANTED",
        "ADMIN, MEMBER, ADMIN_REVOKED", "TRAINER, MEMBER, TRAINER_REVOKED"
    })
    void theOwnerAssignsEveryRole(AccountRole from, AccountRole to, AccountAuditAction action) {
        AccountSnapshot before = targetIs(from, UserStatus.ACTIVE);
        when(memberships.capacity(TARGET)).thenReturn(new Capacity(10, 0, 10));

        service.changeRole(ACTOR, TARGET, to);

        InOrder order = inOrder(access, accounts, audit);
        order.verify(access).requireOwner(ACTOR);
        order.verify(accounts).lock(TARGET);
        order.verify(accounts).lock(ACTOR);
        order.verify(access).ownsMasterIdentity(TARGET);
        order.verify(access).requireOwner(ACTOR);
        order.verify(accounts).change(before, to, UserStatus.ACTIVE, true);
        order.verify(audit).record(ACTOR, TARGET, action, null, from + "/ACTIVE", to + "/ACTIVE", 1L);
    }

    /** 위임이 유효한 관리자는 그대로 두고, 근거 없이 ADMIN 값만 남은 계정은 새로 위임한다. */
    @Test
    void assigningAdminAgainOnlyChangesAnAdminWithoutAValidGrant() {
        AccountSnapshot admin = targetIs(AccountRole.ADMIN, UserStatus.ACTIVE);
        when(access.delegatedAdmin(admin)).thenReturn(true);
        service.changeRole(ACTOR, TARGET, AccountRole.ADMIN);
        assertNothingChanged();

        when(access.delegatedAdmin(admin)).thenReturn(false);
        service.changeRole(ACTOR, TARGET, AccountRole.ADMIN);
        verify(accounts).change(admin, AccountRole.ADMIN, UserStatus.ACTIVE, true);
        verify(audit).record(
            ACTOR, TARGET, AccountAuditAction.ADMIN_GRANTED, null, "ADMIN/ACTIVE", "ADMIN/ACTIVE", 1L);
    }

    /** 아직 관리자로 로그인하지 않아 MEMBER 인 소유자도 포함한다. */
    @ParameterizedTest
    @EnumSource(AccountRole.class)
    void theConfiguredOwnerCannotBeGivenAnyRole(AccountRole role) {
        when(access.ownsMasterIdentity(TARGET)).thenReturn(true);

        for (AccountRole current : AccountRole.values()) {
            targetIs(current, UserStatus.ACTIVE);
            assertRefused("INVALID_STATE", () -> service.changeRole(ACTOR, TARGET, role));
        }
    }

    /** 소유자가 아직 ADMIN 이 아니면 관리자 보호에 걸리지 않으므로, 위임받은 관리자가 소유자를 정지할 수 있으면 안 된다. */
    @Test
    void aDelegateCannotTouchTheOwnerWhoIsNotAdminYet() {
        when(access.ownsMasterIdentity(TARGET)).thenReturn(true);
        doThrow(AccountAccessException.denied()).when(access).requireOwner(ACTOR);

        for (ThrowingCallable action : ordinaryActions()) {
            assertRefused("INVALID_STATE", action);
        }
    }

    // ---------------------------------------------------------------- 위임받은 관리자와 그 밖의 사용자

    /** requireAdmin 은 통과하지만 소유자가 아니다. 대상이 누구든 잠그기 전에 거부한다. */
    @ParameterizedTest
    @EnumSource(AccountRole.class)
    void aDelegateAssignsNoRoleAndLocksNothing(AccountRole role) {
        doThrow(AccountAccessException.denied()).when(access).requireOwner(ACTOR);

        for (AccountRole current : AccountRole.values()) {
            targetIs(current, UserStatus.ACTIVE);
            assertRefused("ACCOUNT_ACCESS_DENIED", () -> service.changeRole(ACTOR, TARGET, role));
        }
        assertRefused("ACCOUNT_ACCESS_DENIED",
            () -> service.revokeTrainer(ACTOR, TARGET, AdminReasonCode.OTHER));
        verify(accounts, never()).lock(any());
    }

    @ParameterizedTest
    @EnumSource(value = UserStatus.class, names = {"ACTIVE", "BANNED"})
    void aDelegateCannotActOnAnotherAdmin(UserStatus status) {
        targetIs(AccountRole.ADMIN, status);
        doThrow(AccountAccessException.denied()).when(access).requireOwner(ACTOR);

        for (ThrowingCallable action : ordinaryActions()) {
            assertRefused("ACCOUNT_ACCESS_DENIED", action);
        }
    }

    @Test
    void anActorWhoIsNotAnAdminLocksNothing() {
        doThrow(AccountAccessException.denied()).when(access).requireAdmin(ACTOR);
        doThrow(AccountAccessException.denied()).when(access).requireOwner(ACTOR);

        assertRefused("ACCOUNT_ACCESS_DENIED", () -> service.changeRole(ACTOR, TARGET, AccountRole.TRAINER));
        for (ThrowingCallable action : ordinaryActions()) {
            assertRefused("ACCOUNT_ACCESS_DENIED", action);
        }
        verify(accounts, never()).lock(any());
    }

    /** 대상의 잠금을 기다리는 동안 소유자 자격을 잃으면 먼저 통과한 확인은 쓸모가 없다. */
    @ParameterizedTest
    @EnumSource(AccountRole.class)
    void ownershipLostWhileWaitingForTheLockStopsTheChange(AccountRole role) {
        doNothing().doThrow(AccountAccessException.denied()).when(access).requireOwner(ACTOR);

        assertRefused("ACCOUNT_ACCESS_DENIED", () -> service.changeRole(ACTOR, TARGET, role));
        verify(accounts).lock(TARGET);
    }

    /** 누락된 역할은 컨트롤러가 400 으로 막는다. 직접 불러도 예외로 끝나 트랜잭션이 되돌려지고 역할과 이력은 그대로다. */
    @Test
    void aMissingRoleNeverReachesTheAccountOrTheAuditLog() {
        assertThatThrownBy(() -> service.changeRole(ACTOR, TARGET, null)).isInstanceOf(AccountAccessException.class);

        verify(accounts, never()).change(any(), any(), any(), anyBoolean());
        verifyNoInteractions(audit, memberships);
    }

    // ---------------------------------------------------------------- helpers

    private AccountSnapshot targetIs(AccountRole role, UserStatus status) {
        AccountSnapshot target = new AccountSnapshot(TARGET, role, status, 0, 0);
        when(accounts.lock(TARGET)).thenReturn(Optional.of(target));
        return target;
    }

    /** 위임받은 관리자도 일반 계정에는 할 수 있는 작업. */
    private List<ThrowingCallable> ordinaryActions() {
        return List.of(
            () -> service.suspend(ACTOR, TARGET, AdminReasonCode.OTHER),
            () -> service.restore(ACTOR, TARGET, AdminReasonCode.OTHER, true),
            () -> service.changeCapacity(ACTOR, TARGET, new AdminCapacityRequest(5)));
    }

    private void assertRefused(String code, ThrowingCallable action) {
        assertThatThrownBy(action)
            .isInstanceOfSatisfying(AccountAccessException.class, e -> assertThat(e.getCode()).isEqualTo(code));
        assertNothingChanged();
    }

    private void assertNothingChanged() {
        verify(accounts, never()).change(any(), any(), any(), anyBoolean());
        verifyNoInteractions(applications, audit, memberships);
    }
}
