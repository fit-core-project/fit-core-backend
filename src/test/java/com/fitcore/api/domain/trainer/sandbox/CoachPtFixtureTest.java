package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.inquiry.CoachRosterTools;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.membership.SandboxMemberships;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.CreateRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.DecisionRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentView;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.AppointmentView;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.OutcomeRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.Summary;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

/**
 * 소유자의 실제 샌드박스에 넣고 운영 서비스가 계산한 값을 읽는다. 시계는 KST 2026-12-29(화) 15:00 이다.
 *
 * <p>합성 회원을 열 명으로 늘리는 V36 이 아직 없으면 모자란 회원을 여기서 채운다. 아직 없는 종류는 엔티티로 읽을 수 없어 모두
 * MEMBER_2 로 표시하고, 그때만 이 테스트 전용 메모리 DB 에서 종류의 유일 제약을 지운다. V36 뒤에는 소유자의 만들기가 열 명을
 * 만들므로 아무것도 채우지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachPtFixtureTest.SUBJECT})
@ActiveProfiles("test")
@DirtiesContext
class CoachPtFixtureTest {
    static final String SUBJECT = "synthetic-coach-pt-owner";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 29);

    @Autowired private CoachPtFixture fixture;
    @Autowired private OwnerSandboxService sandbox;
    @Autowired private SandboxMemberships memberships;
    @Autowired private MasterBootstrapService bootstrap;
    @Autowired private PrivacyConsentService consents;
    @Autowired private TrainerShareService shares;
    @Autowired private PtSessionService sessions;
    @Autowired private PtAppointmentService calendar;
    @Autowired private CoachRosterTools roster;
    @Autowired private UserRepository users;
    @Autowired private SocialAccountRepository socialAccounts;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private String ownerId;
    private String trainerId;
    private CoachFixture data;

    @BeforeEach
    void setUp() {
        at(Clock.fixed(TODAY.atTime(15, 0).atZone(KST).toInstant(), ZoneOffset.UTC));
        Authentication owner = signInOwner();
        sandbox.create(owner);
        trainerId = users.findBySandboxOwnerIdAndSandboxPersona(ownerId, SandboxPersona.TRAINER).orElseThrow().getUserId();
        data = new CoachFixture(ownerId, trainerId, TODAY, tenMembers().entrySet().stream().map(member ->
            new CoachFixture.Member(member.getKey(), member.getValue(), jdbc.queryForObject("SELECT link_id FROM trainer_links"
                + " WHERE trainer_id = ? AND member_id = ? AND active_marker = 1", String.class, trainerId, member.getValue())))
            .toList());
        assertThat(data.members()).hasSize(10);
    }

    @AfterEach
    void restore() {
        SecurityContextHolder.clearContext();
        at(Clock.system(KST));
    }

    // ---------------------------------------------------------------- 넣은 값

    @Test
    void theSummaryOfEveryMemberIsWhatTheTableSays() {
        seed(data);
        asTrainer();
        // 버전, 등록, 완료, 차감, 잔여, 앞으로 확정, 이번 주 확정, 이번 주 대기, 다음 예약, 미기록
        assertThat(data.members().stream().sorted((a, b) -> a.number() - b.number()).map(member -> {
            Summary s = sessions.summary(member.linkId());
            AppointmentView next = s.nextAppointment();
            return "%d: %d %d %d %d %d %d %d %d %s %d".formatted(member.number(), s.version(), s.registered(), s.completed(),
                s.deducted(), s.remaining(), s.futureConfirmed(), s.weekConfirmed(), s.weekPending(),
                next == null ? "-" : next.date() + "T" + next.startTime() + "~" + next.endTime(), s.unprocessedCount());
        })).containsExactly(
            "1: 24 30 21 21 9 1 1 0 2027-01-04T10:00~10:50 0",
            "2: 21 20 18 18 2 1 0 0 2027-01-04T11:00~11:50 0",
            "3: 10 10 6 6 4 0 1 0 - 1",
            "4: 9 20 7 7 13 0 0 0 - 0",
            "5: 11 10 9 9 1 0 0 0 - 0",
            "6: 11 10 10 10 0 0 0 0 - 0",
            "7: 11 20 10 10 10 1 1 0 2027-01-07T18:00~18:50 2",
            "8: 11 30 9 8 22 2 0 0 2027-01-05T19:00~19:50 0",
            "9: 16 20 14 14 6 1 0 0 2027-01-08T20:00~20:50 0",
            "10: 5 10 3 3 7 0 0 0 - 0");
    }

    /** 완료/불참/미기록 출석률. 기록하지 않은 수업은 불참으로 세지 않는다. */
    @Test
    void attendanceSeparatesNoShowsFromMissingOutcomes() {
        seed(data);
        asTrainer();
        assertThat(data.members().stream().sorted((a, b) -> a.number() - b.number()).map(member -> member.number() + ": "
            + attendance(member, "THIS_MONTH") + " | " + attendance(member, "LAST_MONTH") + " | "
            + attendance(member, "LAST_3_MONTHS"))).containsExactly(
            "1: 7/0/0 100% | 7/1/0 88% | 21/1/0 95%",
            "2: 7/0/0 100% | 6/2/0 75% | 18/2/0 90%",
            "3: 1/3/1 25% | 5/0/0 100% | 6/3/1 67%",
            "4: 2/0/0 100% | 4/1/0 80% | 7/1/0 88%",
            "5: 3/0/0 100% | 5/1/0 83% | 9/1/0 90%",
            "6: 4/0/0 100% | 4/0/0 100% | 10/0/0 100%",
            "7: 4/0/2 100% | 6/0/0 100% | 10/0/2 100%",
            "8: 5/0/0 100% | 4/1/0 80% | 9/1/0 90%",
            "9: 9/0/0 100% | 5/1/0 83% | 14/1/0 93%",
            "10: 2/0/0 100% | 1/1/0 50% | 3/1/0 75%");
    }

    @Test
    void theTrainersRosterAnswersNameTheIntendedMembers() {
        data.members().stream().filter(CoachFixture.Member::shared).forEach(member -> {
            consents.grant(member.userId(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            shares.grant(member.userId(), member.linkId(),
                new ConsentRequest(shares.consent(member.userId(), member.linkId()).noticeVersion(), true));
        });
        seed(data);
        asTrainer();

        CoachToolResult unscheduled = roster.answer(trainerId, null, "PT_UNSCHEDULED", "NEXT_WEEK");
        assertThat(unscheduled.answer()).contains("회원 10명 가운데", "회원은 2명");
        assertThat(labels(unscheduled)).containsExactlyInAnyOrder(name(5), name(6));

        CoachToolResult inactive = roster.answer(trainerId, null, "INACTIVE", "LAST_14_DAYS");
        assertThat(inactive.answer()).contains("회원은 2명", "확인할 수 없는 회원 1명");
        assertThat(labels(inactive)).containsExactlyInAnyOrder(name(4), name(5));

        CoachToolResult agenda = roster.answer(trainerId, null, "AGENDA", "NEXT_WEEK");
        assertThat(agenda.answer()).contains("확정 5건, 수락 대기 3건");
        assertThat(agenda.rows().stream().skip(1).map(row -> row.label() + " " + row.value())).containsExactly(
            "2027-01-04 (월) 10:00~10:50 " + name(1) + " · 확정", "2027-01-04 (월) 11:00~11:50 " + name(2) + " · 확정",
            "2027-01-05 (화) 14:00~14:50 " + name(3) + " · 수락 대기", "2027-01-05 (화) 19:00~19:50 " + name(8) + " · 확정",
            "2027-01-06 (수) 15:00~15:50 " + name(4) + " · 수락 대기", "2027-01-07 (목) 18:00~18:50 " + name(7) + " · 확정",
            "2027-01-08 (금) 20:00~20:50 " + name(9) + " · 확정", "2027-01-09 (토) 13:00~13:50 " + name(10) + " · 수락 대기");
    }

    // ---------------------------------------------------------------- 접근과 이어 쓰기

    @Test
    void onlyThePartiesOfALinkSeeTheSeededRecords() {
        seed(data);
        String link = member(1).linkId();
        String realTrainer = realUser();
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", realTrainer);

        for (String outsider : List.of(ownerId, realTrainer)) {
            signIn(new PrincipalDetails(users.findById(outsider).orElseThrow()));
            assertStatus(HttpStatus.NOT_FOUND, () -> sessions.summary(link));
            assertStatus(HttpStatus.NOT_FOUND, () -> calendar.list(link, TODAY, TODAY.plusDays(13)));
        }
        asMember(2);
        assertStatus(HttpStatus.NOT_FOUND, () -> sessions.summary(link));

        asMember(1);
        assertThat(sessions.summary(link).remaining()).isEqualTo(9);
        assertThat(sessions.history(link, 0, 50).items()).hasSize(24);
        assertThat(calendar.list(link, TODAY, TODAY.plusDays(13))).singleElement()
            .extracting(PtAppointmentView::date, PtAppointmentView::startTime, PtAppointmentView::status)
            .containsExactly("2027-01-04", "10:00", "CONFIRMED");
        consents.withdraw(member(1).userId(), ConsentPurpose.SERVICE);
        asTrainer();
        assertStatus(HttpStatus.NOT_FOUND, () -> sessions.summary(link));
    }

    @Test
    void theServicesContinueFromTheSeededRecords() {
        seed(data);
        asTrainer();
        String seventh = member(7).linkId();
        Summary before = sessions.summary(seventh);
        AppointmentView unrecorded = before.unprocessed().getFirst();
        Summary after = sessions.recordOutcome(seventh, unrecorded.id(), new OutcomeRequest(
            BigDecimal.valueOf(before.version()), UUID.randomUUID().toString(), BigDecimal.valueOf(unrecorded.version()),
            "COMPLETED"));
        assertThat(after.remaining()).isEqualTo(9);
        assertThat(after.unprocessedCount()).isEqualTo(1);
        // 5번에게 1번과 같은 시간을 제안할 수 없다.
        assertStatus(HttpStatus.CONFLICT, () -> calendar.create(member(5).linkId(),
            new CreateRequest("2027-01-04", "10:30", "11:20")));

        asMember(3);
        PtAppointmentView pending = calendar.list(member(3).linkId(), TODAY, TODAY.plusDays(13)).getFirst();
        assertThat(calendar.accept(member(3).linkId(), pending.id(), new DecisionRequest(pending.version())).status())
            .isEqualTo("CONFIRMED");
        assertThat(sessions.summary(member(3).linkId()).futureConfirmed()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 거절

    @Test
    void nothingIsWrittenUnlessEveryAccountAndLinkIsAnEmptySyntheticOneOfThisOwner() {
        String real = realUser();
        String foreign = realUser();
        CoachFixture.Member first = member(1);
        List<CoachFixture> refused = List.of(
            new CoachFixture(ownerId, trainerId, TODAY.minusDays(1), data.members()),
            new CoachFixture(ownerId, trainerId, TODAY, data.members().stream().filter(m -> m.number() <= 2).toList()),
            new CoachFixture(foreign, trainerId, TODAY, data.members()),
            new CoachFixture(ownerId, real, TODAY, data.members()),
            new CoachFixture(ownerId, ownerId, TODAY, data.members()),
            replaceFirst(m -> new CoachFixture.Member(1, real, m.linkId())),
            replaceFirst(m -> new CoachFixture.Member(1, ownerId, m.linkId())),
            replaceFirst(m -> new CoachFixture.Member(1, member(2).userId(), m.linkId())),
            replaceFirst(m -> new CoachFixture.Member(1, m.userId(), member(2).linkId())),
            replaceFirst(m -> new CoachFixture.Member(1, m.userId(), UUID.randomUUID().toString())),
            replaceFirst(m -> new CoachFixture.Member(2, m.userId(), m.linkId())),
            replaceFirst(m -> new CoachFixture.Member(11, m.userId(), m.linkId())));
        for (CoachFixture wrong : refused) {
            assertRefused(wrong);
        }
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            UUID.randomUUID().toString(), first.userId(), UUID.randomUUID().toString());
        assertRefused(data);
        jdbc.update("DELETE FROM social_accounts WHERE user_id = ?", first.userId());
        jdbc.update("UPDATE trainer_links SET active_marker = NULL, revoked_at = created_at WHERE link_id = ?", first.linkId());
        assertRefused(data);
        assertThat(ptRows()).isZero();
    }

    @Test
    void aSecondSeedChangesNothingAndACallOutsideATransactionIsRefused() {
        assertThatThrownBy(() -> fixture.seed(data)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(ptRows()).isZero();
        seed(data);
        List<String> before = contents();
        assertRefused(data);
        assertThat(contents()).isEqualTo(before);
    }

    @Test
    void aSingleEarlierAppointmentStopsTheWholeSeed() {
        asTrainer();
        calendar.create(member(9).linkId(), new CreateRequest("2027-01-20", "09:00", "09:30"));
        assertRefused(data);
        assertThat(ptRows()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 준비

    private void seed(CoachFixture fixtureData) {
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> fixture.seed(fixtureData));
    }

    private void assertRefused(CoachFixture wrong) {
        long before = ptRows();
        assertThatThrownBy(() -> seed(wrong)).isInstanceOf(IllegalStateException.class);
        assertThat(ptRows()).isEqualTo(before);
    }

    private static void assertStatus(HttpStatus status, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(status));
    }

    /** 이 소유자의 행만 센다. 앞 테스트의 샌드박스는 같은 DB 에 남아 있다. */
    private long ptRows() {
        return contents().size();
    }

    private List<String> contents() {
        List<String> rows = new ArrayList<>();
        for (String table : List.of("trainer_pt_appointments", "trainer_pt_session_events")) {
            jdbc.queryForList("SELECT * FROM " + table + " WHERE trainer_id = ?", trainerId)
                .forEach(row -> rows.add(row.toString()));
        }
        return rows.stream().sorted().toList();
    }

    private CoachFixture.Member member(int number) {
        return data.members().stream().filter(member -> member.number() == number).findFirst().orElseThrow();
    }

    private CoachFixture replaceFirst(UnaryOperator<CoachFixture.Member> change) {
        return new CoachFixture(ownerId, trainerId, TODAY,
            data.members().stream().map(member -> member.number() == 1 ? change.apply(member) : member).toList());
    }

    private String attendance(CoachFixture.Member member, String period) {
        CoachToolResult answer = roster.answer(trainerId, member.linkId(), "ATTENDANCE", period);
        return (value(answer, "완료") + "/" + value(answer, "불참") + "/" + value(answer, "결과 미기록")).replace("회", "")
            + " " + value(answer, "출석률 (기록한 수업 기준)");
    }

    private static String value(CoachToolResult answer, String label) {
        return answer.rows().stream().filter(row -> row.label().equals(label)).findFirst().orElseThrow().value();
    }

    /** 첫 행은 기간이다. */
    private static List<String> labels(CoachToolResult answer) {
        return answer.rows().stream().skip(1).map(Row::label).toList();
    }

    private void at(Clock clock) {
        for (Object service : List.of(fixture, sessions, calendar, roster)) {
            ReflectionTestUtils.setField(service, "clock", clock);
        }
    }

    private void asTrainer() {
        signIn(new SandboxPrincipal(
            users.findBySandboxOwnerIdAndSandboxPersona(ownerId, SandboxPersona.TRAINER).orElseThrow(), ownerId));
    }

    private void asMember(int number) {
        signIn(new SandboxPrincipal(users.findById(member(number).userId()).orElseThrow(), ownerId));
    }

    private String name(int number) {
        return jdbc.queryForObject("SELECT nickname FROM user_profiles WHERE user_id = ?", String.class,
            member(number).userId());
    }

    private static Authentication signIn(PrincipalDetails principal) {
        Authentication login = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(login);
        return login;
    }

    /** 테스트마다 새 소유자다. 앞 소유자의 소셜 계정만 지워 같은 기준 계정을 다시 쓴다. */
    private Authentication signInOwner() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", SUBJECT);
        ownerId = realUser();
        SocialAccountEntity login = socialAccounts.saveAndFlush(SocialAccountEntity.builder()
            .user(users.findById(ownerId).orElseThrow()).provider("kakao").providerId(SUBJECT).build());
        bootstrap.onVerifiedLogin(login);
        return signIn(new PrincipalDetails(users.findById(ownerId).orElseThrow(), null, login.getId()));
    }

    private String realUser() {
        return users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build()).getUserId();
    }

    /** 번호별 회원 ID. 모자라면 채우고, 동의와 연결은 실제 서비스로 만든다. */
    private Map<Integer, String> tenMembers() {
        Map<Integer, String> ids = new TreeMap<>();
        jdbc.queryForList("SELECT sandbox_persona, user_id FROM user_profiles WHERE sandbox_owner_id = ?"
            + " AND account_role = 'MEMBER'", ownerId).forEach(row -> ids.put(
            Integer.parseInt(row.get("sandbox_persona").toString().substring("MEMBER_".length())),
            row.get("user_id").toString()));
        List<String> added = new ArrayList<>();
        for (int number = ids.size() + 1; number <= 10; number++) {
            jdbc.execute("ALTER TABLE user_profiles DROP CONSTRAINT IF EXISTS uq_user_sandbox_persona");
            String userId = realUser();
            jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'MEMBER_2', nickname = ?"
                + " WHERE user_id = ?", ownerId, "샌드박스 회원 " + number, userId);
            consents.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
            ids.put(number, userId);
            added.add(userId);
        }
        if (!added.isEmpty()) {
            new TransactionTemplate(transactions).executeWithoutResult(
                status -> memberships.connect(ownerId, trainerId, added));
        }
        return ids;
    }
}
