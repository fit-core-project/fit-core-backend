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

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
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
        when(ledger.reserve(any(), any(), any())).thenReturn(true);
        when(ledger.usage(any(), any())).thenReturn(usage(Map.of(), false));
    }

    @ParameterizedTest
    @CsvSource({
        "GENERATE_ROUTINE, ROUTINE, ROUTINE", "PARSE_LOG, DIET;WORKOUT, WORKOUT", "PARSE_DIET, DIET, DIET",
        "SUPPLEMENT_CHAT, SUPPLEMENT, SUPPLEMENT", "STT, WORKOUT, "
    })
    void approvedMemberReservesEveryFeatureOfTheRouteOnlyWhenACallIsMade(PaidAiRoute route, String features,
                                                                         PaidAiFeature costFeature) {
        PaidAiGate gate = gate(TOKEN);

        gate.requireAccess();
        verify(ledger, never()).reserve(any(), any(), any());

        assertThat(gate.reserveCall(route)).isEqualTo(TOKEN);
        Set<PaidAiFeature> expected = Arrays.stream(features.split(";")).map(PaidAiFeature::valueOf)
            .collect(Collectors.toSet());
        verify(ledger).reserve("member", List.of("trainer"), expected);
        assertThat(route.costFeature()).isEqualTo(costFeature);
    }

    @Test
    void externalRoutesStayClosedWithoutSpendingACountWhileCostProtectionIsOff() {
        PaidAiGate gate = new PaidAiGate(securityUtils, access, memberships, ledger, TOKEN, false);

        for (PaidAiRoute route : PaidAiRoute.values()) {
            if (route.external()) {
                assertThatThrownBy(() -> gate.reserveCall(route)).isInstanceOfSatisfying(PaidAiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            }
        }
        verify(ledger, never()).reserve(any(), any(), any());

        // 외부 모델을 쓰지 않는 음성 인식은 승인과 횟수만 확인한다.
        assertThat(gate.reserveCall(PaidAiRoute.STT)).isEqualTo(TOKEN);
    }

    @Test
    void costProtectionIsOffUntilConfigured() {
        var runner = new ApplicationContextRunner().withUserConfiguration(PaidAiGate.class)
            .withBean(SecurityUtils.class, () -> securityUtils)
            .withBean(TrainerAccess.class, () -> access)
            .withBean(TrainerMemberships.class, () -> memberships)
            .withBean(PaidAiLedger.class, () -> ledger)
            .withPropertyValues("FITCORE_AI_INTERNAL_TOKEN=" + TOKEN);

        runner.run(context -> assertThat(context.getBean(PaidAiGate.class).usage().enabled()).isFalse());
        runner.withPropertyValues("fit.trainer.cost.enabled=true")
            .run(context -> assertThat(context.getBean(PaidAiGate.class).usage().enabled()).isTrue());
    }

    @Test
    void usageShowsEveryFixedLimitAndNeverANegativeRemainder() {
        when(ledger.usage("member", List.of("trainer")))
            .thenReturn(usage(Map.of(PaidAiFeature.DIET, 4, PaidAiFeature.SUPPLEMENT, 12), false));

        PaidAiUsage usage = gate(TOKEN).usage();

        assertThat(usage).isEqualTo(new PaidAiUsage(true, true, "2026-12-28", List.of(
            new PaidAiUsage.Limit(PaidAiFeature.ROUTINE, 5, 0, 5),
            new PaidAiUsage.Limit(PaidAiFeature.DIET, 10, 4, 6),
            new PaidAiUsage.Limit(PaidAiFeature.WORKOUT, 15, 0, 15),
            new PaidAiUsage.Limit(PaidAiFeature.SUPPLEMENT, 10, 12, 0),
            new PaidAiUsage.Limit(PaidAiFeature.IMAGE, 3, 0, 3)), null));
        verify(ledger, never()).reserve(any(), any(), any());
    }

    @Test
    void usageNamesTheFirstReasonThatBlocksEverything() {
        when(ledger.usage(any(), any())).thenReturn(usage(Map.of(), true));
        assertThat(gate(TOKEN).usage().blockReason()).isEqualTo("AI_RATE_LIMIT");

        PaidAiUsage noToken = gate("").usage();
        assertThat(noToken.enabled()).isFalse();
        assertThat(noToken.blockReason()).isEqualTo("AI_PAID_UNAVAILABLE");

        when(memberships.approvedTrainerIds("member")).thenReturn(List.of());
        PaidAiUsage unapproved = gate(TOKEN).usage();
        assertThat(unapproved.approved()).isFalse();
        assertThat(unapproved.blockReason()).isEqualTo("AI_APPROVAL_REQUIRED");
    }

    @Test
    void usageIsForActiveMembersOnlyAndAFailedLookupIsNotShownAsZero() {
        when(ledger.usage(any(), any())).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(gate(TOKEN)::usage).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        when(access.activeMember("member")).thenReturn(false);
        assertThatThrownBy(gate(TOKEN)::usage).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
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
        when(ledger.reserve(any(), any(), any())).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void exhaustedLimitTellsWhenToRetry() {
        when(ledger.reserve(any(), any(), any())).thenReturn(false);
        when(ledger.secondsUntilReset()).thenReturn(90L);
        PaidAiGate gate = gate(TOKEN);

        assertThatCode(gate::requireAccess).doesNotThrowAnyException();
        assertThatThrownBy(() -> gate.reserveCall(PaidAiRoute.PARSE_DIET))
            .isInstanceOfSatisfying(PaidAiException.class, e -> {
                assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                assertThat(e.getRetryAfterSeconds()).isEqualTo(90);
            });
    }

    @Test
    void refusesAnInternalTokenLongerThanTheFastApiLimit() {
        assertRefused(gate("x".repeat(257)), HttpStatus.SERVICE_UNAVAILABLE);
    }

    private PaidAiGate gate(String token) {
        return new PaidAiGate(securityUtils, access, memberships, ledger, token, true);
    }

    private static PaidAiLedger.Usage usage(Map<PaidAiFeature, Integer> used, boolean sharedLimitReached) {
        return new PaidAiLedger.Usage(LocalDate.of(2026, 12, 28), used, sharedLimitReached);
    }

    private void assertRefused(PaidAiGate gate, HttpStatus status) {
        for (ThrowingCallable attempt : List.<ThrowingCallable>of(gate::requireAccess,
            () -> gate.reserveCall(PaidAiRoute.PARSE_DIET), () -> gate.reserveCall(PaidAiRoute.STT))) {
            assertThatThrownBy(attempt).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
        }
        verify(ledger, never()).reserve(any(), any(), any());
    }
}
