package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 닫힘이 기본인지 확인한다. setUp 은 유일하게 통과하는 상태이고, 각 테스트는 조건을 하나씩 깬다. */
class PaidAiGateTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";

    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final TrainerMemberships memberships = mock(TrainerMemberships.class);
    private final PaidAiLedger ledger = mock(PaidAiLedger.class);

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenReturn("member");
        when(access.activeMember("member")).thenReturn(true);
        when(access.activeTrainer("trainer")).thenReturn(true);
        when(memberships.approvedTrainerIds("member")).thenReturn(List.of("trainer"));
        when(ledger.configured()).thenReturn(true);
        when(ledger.reserve("member", List.of("trainer"))).thenReturn(true);
    }

    @Test
    void approvedMemberReservesOnlyWhenACallIsMade() {
        PaidAiGate gate = gate(TOKEN);

        gate.requireAccess();
        verify(ledger, never()).reserve(any(), any());

        assertThat(gate.reserveCall()).isEqualTo(TOKEN);
        verify(ledger).reserve("member", List.of("trainer"));
    }

    @Test
    void missingLoginIsRefused() {
        when(securityUtils.getCurrentUserId()).thenThrow(new IllegalStateException("Authentication is missing."));
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
    }

    @Test
    void demoIsRefusedEvenIfEveryLookupSaysYes() {
        when(securityUtils.getCurrentUserId()).thenReturn(JwtFilter.DEMO_USER_ID);
        when(access.activeMember(anyString())).thenReturn(true);
        when(memberships.approvedTrainerIds(anyString())).thenReturn(List.of("trainer"));
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
    }

    @Test
    void accountsThatAreNotActiveMembersAreRefusedEvenWithAnApproval() {
        when(access.activeMember("member")).thenReturn(false);
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
    }

    @Test
    void memberWithoutAnApprovedTrainerIsRefused() {
        when(memberships.approvedTrainerIds("member")).thenReturn(List.of());
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
    }

    @Test
    void approvalFromATrainerWhoIsNoLongerActiveDoesNotCount() {
        when(access.activeTrainer("trainer")).thenReturn(false);
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "too-short", "contains spaces in a long enough token value",
        "synthetic-internal-token-0123456789\n"})
    void missingOrUnusableInternalTokenClosesTheGate(String token) {
        assertRefused(gate(token), HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void missingCapsCloseTheGate() {
        when(ledger.configured()).thenReturn(false);
        assertRefused(gate(TOKEN), HttpStatus.SERVICE_UNAVAILABLE);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void everyCapMustBePositive(int missing) {
        assertThat(new PaidAiLedger(null, null, 1, 1, 1).configured()).isTrue();
        assertThat(new PaidAiLedger(null, null, missing, 1, 1).configured()).isFalse();
        assertThat(new PaidAiLedger(null, null, 1, missing, 1).configured()).isFalse();
        assertThat(new PaidAiLedger(null, null, 1, 1, missing).configured()).isFalse();
    }

    @Test
    void approvalLookupFailureClosesTheGate() {
        when(memberships.approvedTrainerIds("member")).thenThrow(new DataAccessResourceFailureException("db"));
        assertRefused(gate(TOKEN), HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void reservationFailureClosesTheGate() {
        when(ledger.reserve(any(), any())).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(gate(TOKEN)::reserveCall).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void exhaustedLimitTellsWhenToRetry() {
        when(ledger.reserve(any(), any())).thenReturn(false);
        when(ledger.secondsUntilReset()).thenReturn(90L);
        PaidAiGate gate = gate(TOKEN);

        assertThatCode(gate::requireAccess).doesNotThrowAnyException();
        assertThatThrownBy(gate::reserveCall).isInstanceOfSatisfying(PaidAiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(e.getRetryAfterSeconds()).isEqualTo(90);
        });
    }

    private PaidAiGate gate(String token) {
        return new PaidAiGate(securityUtils, access, memberships, ledger, token);
    }

    private void assertRefused(PaidAiGate gate, HttpStatus status) {
        for (ThrowingCallable attempt : List.<ThrowingCallable>of(gate::requireAccess, gate::reserveCall)) {
            assertThatThrownBy(attempt).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
        }
        verify(ledger, never()).reserve(any(), any());
    }
}
