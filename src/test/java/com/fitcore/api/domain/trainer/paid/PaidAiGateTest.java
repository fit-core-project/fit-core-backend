package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import org.mockito.InOrder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.paid.PaidAiUsage.QuotaScope;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 닫힘이 기본인지 확인한다. setUp 은 유일하게 통과하는 상태이고, 각 테스트는 조건을 하나씩 깬다. */
class PaidAiGateTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";

    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final PaidAiLedger ledger = mock(PaidAiLedger.class);
    /** 기본은 선불이 아닌 서버라 준비 확인에 관여하지 않는다. */
    private final PaidAiReadiness readiness = mock(PaidAiReadiness.class);

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenReturn("user");
        when(access.epoch("user")).thenReturn(7L);
        when(access.sameEpoch("user", 7L)).thenReturn(true);
        when(ledger.configured()).thenReturn(true);
        when(ledger.reserve(any(), any())).thenReturn(true);
        when(ledger.reserveUnlimited(any(), any())).thenReturn(true);
        when(ledger.usage(any())).thenReturn(usage(Map.of(), false));
    }

    @ParameterizedTest
    @CsvSource({
        "GENERATE_ROUTINE, ROUTINE, ROUTINE", "PARSE_LOG, DIET;WORKOUT, WORKOUT", "PARSE_DIET, DIET, DIET",
        "SUPPLEMENT_CHAT, SUPPLEMENT, SUPPLEMENT", "STT, WORKOUT, "
    })
    void activeAccountReservesEveryFeatureOfTheRouteOnlyWhenACallIsMade(PaidAiRoute route, String features,
                                                                        PaidAiFeature costFeature) {
        PaidAiGate gate = gate(TOKEN);

        gate.requireAccess();
        verify(ledger, never()).reserve(any(), any());

        assertThat(gate.reserveCall(route)).isEqualTo(TOKEN);
        Set<PaidAiFeature> expected = Arrays.stream(features.split(";")).map(PaidAiFeature::valueOf)
            .collect(Collectors.toSet());
        verify(ledger).reserve("user", expected);
        assertThat(route.costFeature()).isEqualTo(costFeature);
    }

    @Test
    void theRoleIsNeverConsultedSoNoRoleCanBeAPrerequisiteOrABypass() {
        gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET);
        gate(TOKEN).usage();

        verify(access, never()).activeMember(any());
        verify(access, never()).activeTrainer(any());
        verify(access, never()).activeAdmin(any());
    }

    @Test
    void externalRoutesStayClosedWithoutSpendingACountWhileCostProtectionIsOff() {
        PaidAiGate gate = new PaidAiGate(securityUtils, access, ledger, readiness, TOKEN, false);

        for (PaidAiRoute route : PaidAiRoute.values()) {
            if (route.external()) {
                assertThatThrownBy(() -> gate.reserveCall(route)).isInstanceOfSatisfying(PaidAiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            }
        }
        verify(ledger, never()).reserve(any(), any());

        // 외부 모델을 쓰지 않는 음성 인식은 계정과 횟수만 확인한다.
        assertThat(gate.reserveCall(PaidAiRoute.STT)).isEqualTo(TOKEN);
    }

    @Test
    void costProtectionIsOffUntilConfigured() {
        var runner = new ApplicationContextRunner().withUserConfiguration(PaidAiGate.class)
            .withBean(SecurityUtils.class, () -> securityUtils)
            .withBean(TrainerAccess.class, () -> access)
            .withBean(PaidAiLedger.class, () -> ledger)
            .withBean(PaidAiReadiness.class, () -> readiness)
            .withPropertyValues("FITCORE_AI_INTERNAL_TOKEN=" + TOKEN);

        runner.run(context -> assertThat(context.getBean(PaidAiGate.class).usage().enabled()).isFalse());
        runner.withPropertyValues("fit.trainer.cost.enabled=true")
            .run(context -> assertThat(context.getBean(PaidAiGate.class).usage().enabled()).isTrue());
    }

    @Test
    void usageShowsEveryFixedLimitAndNeverANegativeRemainder() {
        when(ledger.usage("user"))
            .thenReturn(usage(Map.of(PaidAiFeature.DIET, 4, PaidAiFeature.SUPPLEMENT, 12), false));

        PaidAiUsage usage = gate(TOKEN).usage();

        assertThat(usage).isEqualTo(new PaidAiUsage(true, true, "2026-12-28", List.of(
            new PaidAiUsage.Limit(PaidAiFeature.ROUTINE, 5, 0, 5),
            new PaidAiUsage.Limit(PaidAiFeature.DIET, 10, 4, 6),
            new PaidAiUsage.Limit(PaidAiFeature.WORKOUT, 15, 0, 15),
            new PaidAiUsage.Limit(PaidAiFeature.SUPPLEMENT, 10, 12, 0),
            new PaidAiUsage.Limit(PaidAiFeature.IMAGE, 3, 0, 3)), null, false, QuotaScope.ACCOUNT));
        verify(ledger, never()).reserve(any(), any());
    }

    @Test
    void usageNamesTheFirstReasonThatBlocksEverything() {
        when(ledger.usage(any())).thenReturn(usage(Map.of(), true));
        assertThat(gate(TOKEN).usage().blockReason()).isEqualTo("AI_RATE_LIMIT");

        PaidAiUsage noToken = gate("").usage();
        assertThat(noToken.enabled()).isFalse();
        assertThat(noToken.blockReason()).isEqualTo("AI_PAID_UNAVAILABLE");
        // 서버 설정 문제를 계정 자격 문제로 보이게 하지 않는다.
        assertThat(noToken.approved()).isTrue();
    }

    @Test
    void usageIsForActiveAccountsOnlyAndAFailedLookupIsNotShownAsZero() {
        when(ledger.usage(any())).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(gate(TOKEN)::usage).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        when(access.sameEpoch("user", 7L)).thenReturn(false);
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
        when(access.sameEpoch(anyString(), anyLong())).thenReturn(true);
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
        assertThatThrownBy(gate(TOKEN)::usage).isInstanceOf(PaidAiException.class);
    }

    @Test
    void missingDeletedOrSuspendedAccountIsRefused() {
        // 없거나 탈퇴한 계정
        when(access.epoch("user")).thenReturn(TrainerAccess.NO_EPOCH);
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);

        // 정지된 계정, 또는 두 조회 사이에 상태가 바뀐 계정
        when(access.epoch("user")).thenReturn(7L);
        when(access.sameEpoch("user", 7L)).thenReturn(false);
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
        assertThat(new PaidAiLedger(null, null, 1, 1).configured()).isTrue();
        assertThat(new PaidAiLedger(null, null, missing, 1).configured()).isFalse();
        assertThat(new PaidAiLedger(null, null, 1, missing).configured()).isFalse();
    }

    @Test
    void accountLookupFailureClosesTheGate() {
        when(access.epoch("user")).thenThrow(new DataAccessResourceFailureException("db"));
        assertRefused(gate(TOKEN), HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void reservationFailureClosesTheGate() {
        when(ledger.reserve(any(), any())).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void exhaustedLimitTellsWhenToRetry() {
        when(ledger.reserve(any(), any())).thenReturn(false);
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

    // ---------------------------------------------------------------- 소유자와 샌드박스

    @Test
    void onlyAVerifiedOwnerLoginSkipsTheirOwnLimitsAndItIsCheckedForEveryCall() {
        PaidAiGate gate = gate(TOKEN);
        when(access.activeOwner(any())).thenReturn(true, false);

        gate.reserveCall(PaidAiRoute.PARSE_DIET);
        verify(ledger).reserveUnlimited("user", PaidAiRoute.PARSE_DIET.features());
        verify(ledger, never()).reserve(any(), any());

        gate.reserveCall(PaidAiRoute.PARSE_DIET);
        verify(ledger).reserve("user", PaidAiRoute.PARSE_DIET.features());
        verify(ledger, times(1)).reserveUnlimited(any(), any());
    }

    @Test
    void theOwnerStillNeedsAnActiveAccountSettingsCostProtectionReadinessAndTheGlobalCap() {
        when(access.activeOwner(any())).thenReturn(true);
        assertRefused(gate("too-short"), HttpStatus.SERVICE_UNAVAILABLE);
        assertThatThrownBy(() -> new PaidAiGate(securityUtils, access, ledger, readiness, TOKEN, false)
            .reserveCall(PaidAiRoute.PARSE_DIET)).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        when(readiness.appliesTo(PaidAiRoute.PARSE_DIET)).thenReturn(true);
        when(readiness.ask(TOKEN)).thenReturn(PaidAiReady.NO);
        assertNotReady(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET));
        when(readiness.appliesTo(PaidAiRoute.PARSE_DIET)).thenReturn(false);

        when(access.sameEpoch("user", 7L)).thenReturn(false);
        assertRefused(gate(TOKEN), HttpStatus.FORBIDDEN);
        when(access.sameEpoch("user", 7L)).thenReturn(true);
        verify(ledger, never()).reserveUnlimited(any(), any());

        // 원장이 거절하면 전체 한도에 닿은 것이다.
        when(ledger.reserveUnlimited(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    @Test
    void theOwnersUsageShowsRealCountsAndOnlyTheGlobalCapBlocksIt() {
        when(access.activeOwner(any())).thenReturn(true);
        when(ledger.usage("user")).thenReturn(usage(Map.of(PaidAiFeature.ROUTINE, 6), true));

        PaidAiUsage usage = gate(TOKEN).usage();

        assertThat(usage.unlimited()).isTrue();
        assertThat(usage.quotaScope()).isEqualTo(QuotaScope.MASTER);
        assertThat(usage.blockReason()).isNull();
        assertThat(usage.limits().getFirst()).isEqualTo(new PaidAiUsage.Limit(PaidAiFeature.ROUTINE, 5, 6, 5));

        when(ledger.usage("user"))
            .thenReturn(new PaidAiLedger.Usage(LocalDate.of(2026, 12, 28), Map.of(), true, false));
        assertThat(gate(TOKEN).usage().blockReason()).isEqualTo("AI_RATE_LIMIT");
        when(access.activeOwner(any())).thenReturn(false);
        assertThat(gate(TOKEN).usage().blockReason()).isEqualTo("AI_RATE_LIMIT");
    }

    @ParameterizedTest
    @CsvSource({"SANDBOX_TRAINER", "SANDBOX_MEMBER"})
    void aVerifiedPersonaSkipsOnlyItsOwnLimitsAndIsCheckedForEveryCall(QuotaScope scope) {
        actAsPersona();
        try {
            when(access.ownSandboxTrainer("user")).thenReturn(scope == QuotaScope.SANDBOX_TRAINER);
            when(access.ownSandboxMember("user")).thenReturn(scope == QuotaScope.SANDBOX_MEMBER);
            when(ledger.usage("user")).thenReturn(usage(Map.of(PaidAiFeature.ROUTINE, 6), true));

            assertThat(gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET)).isEqualTo(TOKEN);
            verify(ledger).reserveUnlimited("user", PaidAiRoute.PARSE_DIET.features());
            verify(ledger, never()).reserve(any(), any());
            PaidAiUsage usage = gate(TOKEN).usage();
            assertThat(usage.quotaScope()).isEqualTo(scope);
            assertThat(usage.unlimited()).isTrue();
            assertThat(usage.blockReason()).isNull();
            assertThat(usage.limits().getFirst()).isEqualTo(new PaidAiUsage.Limit(PaidAiFeature.ROUTINE, 5, 6, 5));

            // 전체 한도, 비용 보호, 준비 확인은 그대로다.
            when(ledger.usage("user"))
                .thenReturn(new PaidAiLedger.Usage(LocalDate.of(2026, 12, 28), Map.of(), true, false));
            assertThat(gate(TOKEN).usage().blockReason()).isEqualTo("AI_RATE_LIMIT");
            when(ledger.reserveUnlimited(any(), any())).thenReturn(false);
            assertThatThrownBy(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET))
                .isInstanceOfSatisfying(PaidAiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            verify(ledger, times(2)).reserveUnlimited(any(), any());
            assertThatThrownBy(() -> new PaidAiGate(securityUtils, access, ledger, readiness, TOKEN, false)
                .reserveCall(PaidAiRoute.PARSE_DIET)).isInstanceOfSatisfying(PaidAiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            when(readiness.appliesTo(PaidAiRoute.PARSE_DIET)).thenReturn(true);
            when(readiness.ask(TOKEN)).thenReturn(PaidAiReady.NO);
            assertNotReady(() -> gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET));
            when(readiness.appliesTo(PaidAiRoute.PARSE_DIET)).thenReturn(false);

            // 그 사이 초기화됐으면 다음 호출부터 보통 한도다.
            when(access.ownSandboxTrainer("user")).thenReturn(false);
            when(access.ownSandboxMember("user")).thenReturn(false);
            when(access.activeSandboxOwner()).thenReturn(true);
            gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET);
            verify(ledger).reserve("user", PaidAiRoute.PARSE_DIET.features());
            verify(ledger, times(2)).reserveUnlimited(any(), any());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void aPersonaWhoseOwnerLostTheAuthorityIsRefusedBeforeAnyCount() {
        actAsPersona();
        try {
            for (PaidAiRoute route : List.of(PaidAiRoute.PARSE_DIET, PaidAiRoute.GENERATE_ROUTINE, PaidAiRoute.STT)) {
                assertThatThrownBy(() -> gate(TOKEN).reserveCall(route)).isInstanceOfSatisfying(PaidAiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
            }
            assertThatThrownBy(gate(TOKEN)::usage).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
            verify(ledger, never()).reserve(any(), any());
            verify(ledger, never()).reserveUnlimited(any(), any());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 합성 계정과 실제 소유자가 모두 활성인 샌드박스 요청. 누구의 것인지는 아직 확인되지 않았다. */
    private void actAsPersona() {
        var persona = new SandboxPrincipal(UserProfileEntity.builder().email("persona@fitcore.test").build(), "owner");
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(persona, null, persona.getAuthorities()));
        when(access.epoch("owner")).thenReturn(3L);
        when(access.sameEpoch("owner", 3L)).thenReturn(true);
    }

    @Test
    void anUnverifiedPersonaUsesItsOwnStandardLimitsAndNeedsBothAccountsActive() {
        actAsPersona();
        try {
            when(access.activeOwner(any())).thenReturn(true); // 소유자 확인이 잘못돼도 합성 계정은 한도를 건너뛰지 못한다.
            when(access.activeSandboxOwner()).thenReturn(true);

            gate(TOKEN).reserveCall(PaidAiRoute.PARSE_DIET);
            verify(ledger).reserve("user", PaidAiRoute.PARSE_DIET.features());
            verify(ledger, never()).reserveUnlimited(any(), any());
            assertThat(gate(TOKEN).usage().quotaScope()).isEqualTo(QuotaScope.SANDBOX);
            assertThat(gate(TOKEN).usage().unlimited()).isFalse();

            when(access.sameEpoch("owner", 3L)).thenReturn(false);
            assertThatThrownBy(gate(TOKEN)::requireAccess).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // ---------------------------------------------------------------- 실제 선불의 준비 확인

    @Test
    void withoutPrepaidTheAiServerIsNeverAsked() {
        PaidAiGate gate = gate(TOKEN);

        gate.requireReady(PaidAiRoute.PARSE_DIET);
        assertThat(gate.reserveCall(PaidAiRoute.PARSE_DIET)).isEqualTo(TOKEN);

        verify(readiness, never()).ask(any());
    }

    @ParameterizedTest
    @CsvSource({"GENERATE_ROUTINE, ROUTINE", "PARSE_LOG, WORKOUT", "PARSE_DIET, DIET", "SUPPLEMENT_CHAT, SUPPLEMENT"})
    void prepaidRoutesNeedTheirOwnFeatureBeforeAnyCount(PaidAiRoute route, PaidAiFeature needed) {
        when(readiness.appliesTo(route)).thenReturn(true);
        List<PaidAiFeature> others = Arrays.stream(PaidAiFeature.values()).filter(other -> other != needed).toList();
        for (PaidAiReady answer : List.of(PaidAiReady.NO, new PaidAiReady(true, others),
            new PaidAiReady(false, List.of(needed)))) {
            when(readiness.ask(TOKEN)).thenReturn(answer);
            assertNotReady(() -> gate(TOKEN).requireReady(route));
            // 컨트롤러 앞의 확인을 거치지 않은 호출도 예약 직전에 막힌다.
            assertNotReady(() -> gate(TOKEN).reserveCall(route));
        }
        verify(ledger, never()).reserve(any(), any());

        when(readiness.ask(TOKEN)).thenReturn(new PaidAiReady(true, List.of(needed)));
        assertThat(gate(TOKEN).reserveCall(route)).isEqualTo(TOKEN);
        InOrder order = inOrder(readiness, ledger);
        order.verify(readiness, atLeastOnce()).ask(TOKEN);
        order.verify(ledger).reserve("user", route.features());
    }

    @Test
    void oneIncomingRequestAsksOnceAndTheAnswerIsNotKeptForTheNextOne() {
        when(readiness.appliesTo(any())).thenReturn(true);
        when(readiness.ask(TOKEN)).thenReturn(new PaidAiReady(true, List.of(PaidAiFeature.DIET)));
        PaidAiGate gate = gate(TOKEN);
        try {
            newIncomingRequest();
            gate.requireReady(PaidAiRoute.PARSE_DIET);
            gate.reserveCall(PaidAiRoute.PARSE_DIET);
            verify(readiness, times(1)).ask(TOKEN);
            // 다른 기능까지 허락한 것은 아니다.
            assertNotReady(() -> gate.reserveCall(PaidAiRoute.PARSE_LOG));

            when(readiness.ask(TOKEN)).thenReturn(PaidAiReady.NO);
            newIncomingRequest();
            assertNotReady(() -> gate.reserveCall(PaidAiRoute.PARSE_DIET));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        verify(ledger, times(1)).reserve(any(), any());
    }

    @Test
    void readinessViewIsForActiveAccountsAndNeverAsksWithoutLocalSettings() {
        PaidAiReady ready = new PaidAiReady(true, List.of(PaidAiFeature.DIET));
        when(readiness.ask(TOKEN)).thenReturn(ready);
        assertThat(gate(TOKEN).readiness()).isEqualTo(ready);

        assertThat(gate("too-short").readiness()).isEqualTo(PaidAiReady.NO);
        when(ledger.configured()).thenReturn(false);
        assertThat(gate(TOKEN).readiness()).isEqualTo(PaidAiReady.NO);
        when(access.sameEpoch("user", 7L)).thenReturn(false);
        assertThatThrownBy(gate(TOKEN)::readiness).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(readiness, times(1)).ask(any());
    }

    private static void newIncomingRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    private static void assertNotReady(ThrowingCallable attempt) {
        assertThatThrownBy(attempt).isInstanceOfSatisfying(PaidAiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(e.getCode()).isEqualTo("AI_NOT_READY");
            assertThat(e.getRetryAfterSeconds()).isZero();
        });
    }

    private PaidAiGate gate(String token) {
        return new PaidAiGate(securityUtils, access, ledger, readiness, token, true);
    }

    private static PaidAiLedger.Usage usage(Map<PaidAiFeature, Integer> used, boolean accountLimitReached) {
        return new PaidAiLedger.Usage(LocalDate.of(2026, 12, 28), used, false, accountLimitReached);
    }

    private void assertRefused(PaidAiGate gate, HttpStatus status) {
        for (ThrowingCallable attempt : List.<ThrowingCallable>of(gate::requireAccess,
            () -> gate.reserveCall(PaidAiRoute.PARSE_DIET), () -> gate.reserveCall(PaidAiRoute.STT))) {
            assertThatThrownBy(attempt).isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
        }
        verify(ledger, never()).reserve(any(), any());
    }
}
