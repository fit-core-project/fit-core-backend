package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.SandboxMemberships;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/** H2 로는 만들 수 없는 상황만 확인한다. 나머지는 acceptance 의 OwnerSandbox 테스트가 실제 요청으로 본다. */
class OwnerSandboxServiceTest {
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final OwnerSandboxStore store = mock(OwnerSandboxStore.class);
    private final UserRepository users = mock(UserRepository.class);
    private final WithdrawnUserDataPurger records = mock(WithdrawnUserDataPurger.class);
    private final PrivacyConsentService consents = mock(PrivacyConsentService.class);
    private final SandboxMemberships memberships = mock(SandboxMemberships.class);
    private final OwnerSandboxService service =
        new OwnerSandboxService(access, store, users, records, consents, memberships);
    private Authentication owner;

    @BeforeEach
    void signInOwner() {
        UserProfileEntity user = UserProfileEntity.builder().email("owner@fitcore.test").build();
        ReflectionTestUtils.setField(user, "userId", "owner");
        owner = new UsernamePasswordAuthenticationToken(new PrincipalDetails(user), null);
        when(access.activeOwner(owner)).thenReturn(true);
    }

    /** MariaDB 는 잠금 대기 시간 초과를 분류되지 않는 HY000/1205 로 알린다. 500 이 아니라 SANDBOX_BUSY 가 되어야 한다. */
    @Test
    void aMariaDbLockTimeoutWhileDeletingIsARetryableConflict() {
        when(store.lockAccounts("owner")).thenReturn(Arrays.stream(SandboxPersona.values())
            .collect(Collectors.toMap(Function.identity(), SandboxPersona::name)));
        when(records.deleteRecords(anyString())).thenThrow(new UncategorizedSQLException("delete", "DELETE",
            new SQLException("Lock wait timeout exceeded", "HY000", 1205)));

        assertThatThrownBy(() -> service.reset(owner)).isInstanceOf(CannotAcquireLockException.class);
        verifyNoInteractions(users, consents, memberships);
    }

    /** 다 있지 않으면 아무것도 지우지 않는다. 회원이 둘이던 때의 샌드박스도 먼저 만들기로 채워야 한다. */
    @Test
    void anIncompleteSandboxIsNeverReset() {
        when(store.lockAccounts("owner")).thenReturn(Map.of(
            SandboxPersona.TRAINER, "t", SandboxPersona.MEMBER_1, "m1", SandboxPersona.MEMBER_2, "m2"));

        assertThatThrownBy(() -> service.reset(owner)).isInstanceOf(SandboxException.class)
            .hasFieldOrPropertyWithValue("code", "SANDBOX_NOT_READY");
        verify(store, never()).deleteCascadingRecords(any());
        verifyNoInteractions(records, users, consents, memberships);
    }

    @Test
    void aRealAccountCanNeverBeRestoredToTheSandboxProfile() {
        UserProfileEntity real = ((PrincipalDetails) owner.getPrincipal()).getUser();
        assertThatThrownBy(() -> real.restoreSandboxProfile("x")).isInstanceOf(IllegalStateException.class);
    }
}
