package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.MembershipRateLimiter.Action;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

class MembershipUnitTest {
    private final Clock clock = mock(Clock.class);
    private final MembershipRateLimiter limiter = new MembershipRateLimiter(clock);

    @Test
    void codesAreRandomAndForgiveTypingDifferences() {
        String code = MembershipCodes.generate();
        assertThat(code).matches("[0-9A-HJKMNP-TV-Z]{16}").isNotEqualTo(MembershipCodes.generate());
        assertThat(MembershipCodes.hash("oil0-1abc defg-hjkm")).isEqualTo(MembershipCodes.hash("01101ABCDEFGHJKM"));
        assertThat(MembershipCodes.hash(code)).hasSize(64).doesNotContain(code);
        for (String invalid : new String[] {null, "", " ", "A".repeat(65)}) {
            assertThatThrownBy(() -> MembershipCodes.hash(invalid)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void budgetsArePerUserAndPerActionAndRollOver() {
        IntStream.range(0, 10).forEach(i -> limiter.acquire(Action.APPLY, "a"));
        MembershipException limited =
            catchThrowableOfType(MembershipException.class, () -> limiter.acquire(Action.APPLY, "a"));
        assertThat(limited.getStatus().value()).isEqualTo(429);
        assertThat(limited.getRetryAfterSeconds()).isEqualTo(60);
        assertThatCode(() -> limiter.acquire(Action.APPLY, "b")).doesNotThrowAnyException();
        assertThatCode(() -> limiter.acquire(Action.ISSUE, "a")).doesNotThrowAnyException();

        for (int minute = 1; minute < 6; minute++) {
            when(clock.millis()).thenReturn(minute * 60_000L);
            IntStream.range(0, 10).forEach(i -> limiter.acquire(Action.APPLY, "a"));
        }
        when(clock.millis()).thenReturn(3_600_000L);
        assertThat(catchThrowableOfType(MembershipException.class, () -> limiter.acquire(Action.APPLY, "a"))
            .getRetryAfterSeconds()).isEqualTo(82_800);
    }

    @Test
    void theSharedDemoAccountIsRefusedEvenIfARoleLookupAcceptsIt() {
        SecurityUtils securityUtils = mock(SecurityUtils.class);
        when(securityUtils.getCurrentUserId()).thenReturn(JwtFilter.DEMO_USER_ID);
        MembershipService service =
            new MembershipService(securityUtils, mock(TrainerAccess.class), null, null, null, limiter, null, null);

        for (ThrowingCallable call : List.<ThrowingCallable>of(service::issueCode, service::members, service::capacity,
            service::applications, () -> service.approve("x"), () -> service.apply(new MembershipApplyRequest("x")))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
        }
    }

    @Test
    void codesAndAliasesStayOutOfLoggedObjects() {
        assertThat(new MembershipApplyRequest("SECRET").toString()).doesNotContain("SECRET");
        assertThat(new MembershipCodeResponse("SECRET", Instant.EPOCH).toString()).doesNotContain("SECRET");
        assertThat(new Membership("id", MembershipStatus.PENDING, "SECRET", null, Instant.EPOCH).toString())
            .doesNotContain("SECRET");
    }
}
