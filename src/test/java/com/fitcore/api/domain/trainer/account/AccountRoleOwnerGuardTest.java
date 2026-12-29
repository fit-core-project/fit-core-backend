package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;

import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.enums.UserStatus;

/** 역할 변경에서 소유자 계정과 ADMIN 을 막는 판단. 실제 DB 와 필터를 거치는 확인은 TrainerAccountIntegrationTest 에 있다. */
class AccountRoleOwnerGuardTest {
    private static final String OWNER = "owner";
    private static final String TARGET = "target";

    private final TrainerAccess access = mock(TrainerAccess.class);
    private final AccountAccessStore accounts = mock(AccountAccessStore.class);
    private final TrainerApplicationStore applications = mock(TrainerApplicationStore.class);
    private final AccountAuditStore audit = mock(AccountAuditStore.class);
    private final TrainerMemberships memberships = mock(TrainerMemberships.class);
    private final MasterBootstrapService masters = mock(MasterBootstrapService.class);
    private final OwnerLinkStore ownerLinks = mock(OwnerLinkStore.class);
    private final AccountAdminService service = new AccountAdminService(
        access, accounts, applications, audit, memberships, masters, ownerLinks);

    @BeforeEach
    void anActiveMember() {
        when(accounts.lock(TARGET)).thenReturn(
            Optional.of(new AccountSnapshot(TARGET, AccountRole.MEMBER, UserStatus.ACTIVE, 0, 0)));
    }

    /** 소유자로 설정됐지만 아직 로그인하지 않아 MEMBER 인 계정. */
    @ParameterizedTest
    @EnumSource(value = AccountRole.class, names = {"TRAINER", "MEMBER"})
    void aConfiguredOwnerThatIsNotAdminYetCannotBeChanged(AccountRole role) {
        when(ownerLinks.findSocials(TARGET)).thenReturn(List.of(
            new OwnerLinkStore.Social("1", TARGET, "naver", "ordinary"),
            new OwnerLinkStore.Social("2", TARGET, "google", "configured")));
        when(masters.isMasterIdentity("google", "configured")).thenReturn(true);

        assertRefused(role, "INVALID_STATE");
    }

    /** 컨트롤러의 입력 검사를 지나쳐 불러도 ADMIN 은 줄 수 없다. */
    @ParameterizedTest
    @NullSource
    @EnumSource(value = AccountRole.class, names = "ADMIN")
    void theServiceItselfNeverAssignsAdmin(AccountRole role) {
        assertRefused(role, "ACCOUNT_BAD_REQUEST");
    }

    @Test
    void anActorWhoIsNotTheOwnerLocksNothing() {
        doThrow(AccountAccessException.denied()).when(access).requireAdmin(OWNER);

        assertRefused(AccountRole.TRAINER, "ACCOUNT_ACCESS_DENIED");
        verify(accounts, never()).lock(any());
    }

    private void assertRefused(AccountRole role, String code) {
        assertThatThrownBy(() -> service.changeRole(OWNER, TARGET, role))
            .isInstanceOfSatisfying(AccountAccessException.class, e -> assertThat(e.getCode()).isEqualTo(code));
        verify(accounts, never()).change(any(), any(), any(), anyBoolean());
        verifyNoInteractions(applications, audit, memberships);
    }
}
