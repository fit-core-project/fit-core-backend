package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedService.Outcome;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedService.Seeded;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Account;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Link;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Marker;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentView;
import com.fitcore.api.domain.trainer.share.TrainerShareService;

/** 순서, 가상 자료에 넘기는 값, H2 로 만들 수 없는 상황만 확인한다. 나머지는 acceptance 의 OwnerSandboxSeedTest 가 실제 요청으로 본다. */
class OwnerSandboxSeedServiceTest {
    private final OwnerSandboxService sandbox = mock(OwnerSandboxService.class);
    private final OwnerSandboxStore owners = mock(OwnerSandboxStore.class);
    private final OwnerSandboxSeedStore store = mock(OwnerSandboxSeedStore.class);
    private final TrainerLinks links = mock(TrainerLinks.class);
    private final PrivacyConsentService consents = mock(PrivacyConsentService.class);
    private final TrainerShareService shares = mock(TrainerShareService.class);
    private final CoachPtFixture pt = mock(CoachPtFixture.class);
    private final CoachWorkoutFixture workouts = mock(CoachWorkoutFixture.class);
    private final CoachNutritionFixture nutrition = mock(CoachNutritionFixture.class);
    private final Authentication login = new UsernamePasswordAuthenticationToken("owner", null);
    private final OwnerSandboxSeedService service = service(true);

    @BeforeEach
    void anUntouchedSandbox() {
        List<Account> accounts = new ArrayList<>();
        accounts.add(new Account("t", "TRAINER", "TRAINER", "ACTIVE", false, false));
        IntStream.rangeClosed(1, 10).forEach(number -> accounts.add(
            new Account("m" + number, "MEMBER_" + number, "MEMBER", "ACTIVE", false, false)));
        when(sandbox.requireOwner(login)).thenReturn("owner");
        when(store.lockAccounts("owner")).thenReturn(accounts);
        when(store.lockCapacity("t")).thenReturn(true);
        when(store.openLinks("t")).thenReturn(IntStream.rangeClosed(1, 10)
            .mapToObj(number -> new Link("l" + number, "t", "m" + number)).toList());
        when(links.active(anyString())).thenReturn(true);
        ConsentView view = new ConsentView("l", true, null, true, "notice", List.of());
        when(shares.consent(anyString(), anyString())).thenReturn(view);
        when(shares.grant(anyString(), anyString(), any())).thenReturn(view);
    }

    @Test
    void theFixturesRunAfterTheChecksAndConsentsAndTheMarkerIsWrittenLast() {
        // 15:30 UTC 는 KST 로 이미 다음 날이다.
        assertThat(service.seed(login)).isEqualTo(
            new Seeded(Outcome.CREATED, 10, LocalDate.of(2026, 12, 30), "coach-1"));

        CoachFixture data = new CoachFixture("owner", "t", LocalDate.of(2026, 12, 30), IntStream.rangeClosed(1, 10)
            .mapToObj(number -> new CoachFixture.Member(number, "m" + number, "l" + number)).toList());
        var order = inOrder(sandbox, owners, store, consents, shares, pt, workouts, nutrition);
        order.verify(sandbox).requireOwner(login);
        order.verify(owners).lockOwner("owner");
        order.verify(store).lockAccounts("owner");
        order.verify(sandbox).requireOwner(login);
        order.verify(store).conflict(any(), any(), any());
        for (int number = 1; number <= 8; number++) {
            order.verify(consents).grant("m" + number, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            order.verify(shares).grant("m" + number, "l" + number, new ConsentRequest("notice", true));
        }
        order.verify(pt).seed(data);
        order.verify(workouts).seed(data);
        order.verify(nutrition).seed(data);
        order.verify(store).mark("t", new Marker("coach-1", LocalDate.of(2026, 12, 30)),
            LocalDateTime.of(2026, 12, 29, 15, 30));
        verifyNoMoreInteractions(consents, pt, workouts, nutrition);
    }

    @Test
    void theWholeRequestIsOneReadCommittedTransaction() throws Exception {
        assertThat(OwnerSandboxSeedService.class.getMethod("seed", Authentication.class)
            .getAnnotation(Transactional.class).isolation()).isEqualTo(Isolation.READ_COMMITTED);
    }

    @Test
    void anOwnerWhoLosesTheIdentityWhileWaitingChangesNothing() {
        when(sandbox.requireOwner(login)).thenReturn("owner").thenThrow(SandboxException.ownerOnly());
        assertRefused(service, "SANDBOX_OWNER_ONLY");
    }

    /** 있는 자료를 다시 확인하지 않는다. 그 뒤에 고친 것이 충돌로 보이면 안 된다. */
    @Test
    void anExistingMarkerEndsTheRequestBeforeAnyOtherCheck() {
        when(store.marker("t")).thenReturn(Optional.of(new Marker("coach-1", LocalDate.of(2026, 1, 2))));
        assertThat(service.seed(login)).isEqualTo(new Seeded(Outcome.EXISTS, 10, LocalDate.of(2026, 1, 2), "coach-1"));
        verify(store, never()).conflict(any(), any(), any());
        assertNothingWritten();
        verifyNoInteractions(links);
    }

    @Test
    void sharingThatIsSwitchedOffRefusesBeforeAnyConsent() {
        assertRefused(service(false), "SANDBOX_SEED_CONFLICT");
    }

    @Test
    void aTrainerWithoutACapacityRowCannotHoldTheMarker() {
        when(store.lockCapacity("t")).thenReturn(false);
        assertRefused(service, "SANDBOX_SEED_CONFLICT");
    }

    @Test
    void aShareThatWasNotGrantedStopsBeforeTheFixtures() {
        when(shares.grant(anyString(), anyString(), any()))
            .thenReturn(new ConsentView("l", false, null, true, "notice", List.of()));
        assertThatThrownBy(() -> service.seed(login)).isInstanceOf(SandboxException.class)
            .hasFieldOrPropertyWithValue("code", "SANDBOX_SEED_CONFLICT");
        verifyNoInteractions(pt, workouts, nutrition);
        verify(store, never()).mark(any(), any(), any());
    }

    /** MariaDB 는 잠금 대기 시간 초과를 분류되지 않는 HY000/1205 로 알린다. 500 이 아니라 SANDBOX_BUSY 가 되어야 한다. */
    @Test
    void aMariaDbLockTimeoutIsARetryableConflict() {
        doThrow(new UncategorizedSQLException("insert", "INSERT",
            new SQLException("Lock wait timeout exceeded", "HY000", 1205))).when(workouts).seed(any());
        assertThatThrownBy(() -> service.seed(login)).isInstanceOf(CannotAcquireLockException.class);
        verifyNoInteractions(nutrition);
        verify(store, never()).mark(any(), any(), any());
    }

    /** 기준일을 정한 뒤 KST 자정을 넘긴 요청도 500 이 아니라 SANDBOX_BUSY 가 되어야 한다. */
    @Test
    void crossingMidnightInKoreaIsARetryableConflict() {
        at(service, "2026-12-29T14:59:59Z");
        doAnswer(call -> {
            at(service, "2026-12-29T15:00:00Z");
            throw new IllegalStateException("The base date is not today.");
        }).when(pt).seed(any());
        assertThatThrownBy(() -> service.seed(login)).isInstanceOf(SandboxException.class)
            .hasFieldOrPropertyWithValue("code", "SANDBOX_BUSY");
        verifyNoInteractions(workouts, nutrition);
        verify(store, never()).mark(any(), any(), any());
    }

    /** 날짜가 그대로면 다시 해도 같은 오류다. 재시도하라고 알리지 않는다. */
    @Test
    void aPtRefusalOnTheSameDayIsNotRetryable() {
        doThrow(new IllegalStateException("Open links are required.")).when(pt).seed(any());
        assertThatThrownBy(() -> service.seed(login)).isInstanceOf(IllegalStateException.class)
            .hasMessage("Open links are required.");
        verifyNoInteractions(workouts, nutrition);
        verify(store, never()).mark(any(), any(), any());
    }

    /** 중간 서버는 빈 요청도 길이 없이(chunked) 넘길 수 있다. 실제로 한 글자라도 있을 때만 본문이다. */
    @Test
    void aBodyWithoutADeclaredLengthIsRefusedOnlyWhenItHasContent() throws Exception {
        var controller = new OwnerSandboxController(sandbox, mock(OwnerSandboxEntry.class), service);
        assertThatThrownBy(() -> controller.seed(login, chunked("{}"))).isInstanceOf(SandboxException.class)
            .hasFieldOrPropertyWithValue("code", "SANDBOX_SEED_PAYLOAD");
        verifyNoInteractions(sandbox);
        assertNothingWritten();

        assertThat(controller.seed(login, chunked("")).getBody().status()).isEqualTo(Outcome.CREATED);
    }

    private static MockHttpServletRequest chunked(String content) {
        var request = new MockHttpServletRequest("POST", "/api/v1/admin/sandbox/seed") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.addHeader("Transfer-Encoding", "chunked");
        request.setContent(content.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private void assertRefused(OwnerSandboxSeedService refusing, String code) {
        assertThatThrownBy(() -> refusing.seed(login)).isInstanceOf(SandboxException.class)
            .hasFieldOrPropertyWithValue("code", code);
        assertNothingWritten();
    }

    private void assertNothingWritten() {
        verifyNoInteractions(consents, shares, pt, workouts, nutrition);
        verify(store, never()).mark(any(), any(), any());
    }

    private OwnerSandboxSeedService service(boolean sharingEnabled) {
        var created = new OwnerSandboxSeedService(
            sandbox, owners, store, links, consents, shares, pt, workouts, nutrition, sharingEnabled);
        at(created, "2026-12-29T15:30:00Z");
        return created;
    }

    private static void at(OwnerSandboxSeedService target, String instant) {
        ReflectionTestUtils.setField(target, "clock", Clock.fixed(Instant.parse(instant), ZoneId.of("Asia/Seoul")));
    }
}
