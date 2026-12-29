package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 승인, 연결, 동의, 공유, PT 는 모두 실제 빈과 H2 를 쓴다. 시계는 KST 2026-12-30(수) 12:00 으로 고정한다. 모두 합성 자료다.
 * <br>H2 는 MariaDB 의 콜레이션 차이를 재현하지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    // 정리 작업이 닫은 것을 조회가 막은 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000"})
@ActiveProfiles("test")
class CoachRosterToolsTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String SECRET = "SECRET-무릎통증";
    private static final List<String> TOPICS =
        List.of("PT_BALANCE", "PT_UNSCHEDULED", "INACTIVE", "AGENDA", "ATTENDANCE", "WORKOUT_DATES");
    private static final List<String> LINK_TOPICS = List.of("PT_BALANCE", "AGENDA", "ATTENDANCE", "WORKOUT_DATES");
    private static final List<String> PERIODS = List.of(
        "TODAY", "THIS_WEEK", "NEXT_WEEK", "THIS_MONTH", "LAST_MONTH", "LAST_14_DAYS", "LAST_3_MONTHS");

    @Autowired
    private CoachRosterTools tools;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private NamedParameterJdbcTemplate named;
    @Autowired
    private UserRepository users;
    @Autowired
    private SecurityUtils securityUtils;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerConsent consent;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private MembershipService memberships;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private WorkoutSessionService workouts;
    @Autowired
    private PtAppointmentService calendar;
    @Autowired
    private PtSessionService sessions;

    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() {
        at("2026-12-30T12:00");
        trainer = user("TRAINER", "코치");
        member = member("김하나");
        link = connect(trainer, member);
        login(trainer);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 기간

    @ParameterizedTest
    @CsvSource({
        "2026-12-30T12:00,TODAY,2026-12-30,2026-12-30", "2026-12-30T12:00,THIS_WEEK,2026-12-28,2027-01-03",
        "2026-12-30T12:00,NEXT_WEEK,2027-01-04,2027-01-10", "2026-12-30T12:00,THIS_MONTH,2026-12-01,2026-12-31",
        "2026-12-30T12:00,LAST_MONTH,2026-11-01,2026-11-30", "2026-12-30T12:00,LAST_14_DAYS,2026-12-17,2026-12-30",
        "2026-12-30T12:00,LAST_3_MONTHS,2026-10-01,2026-12-30",
        // 일요일과 월요일 사이, 해가 바뀌는 자정. UTC 로는 아직 전날이다.
        "2027-01-03T23:59,THIS_WEEK,2026-12-28,2027-01-03", "2027-01-04T00:00,THIS_WEEK,2027-01-04,2027-01-10",
        "2026-12-31T23:59,THIS_MONTH,2026-12-01,2026-12-31", "2027-01-01T00:00,THIS_MONTH,2027-01-01,2027-01-31",
        "2027-01-01T00:00,LAST_MONTH,2026-12-01,2026-12-31", "2028-02-29T00:00,THIS_MONTH,2028-02-01,2028-02-29",
        "2027-02-28T09:00,LAST_3_MONTHS,2026-11-29,2027-02-28"})
    void periodsAreInclusiveKoreanDates(String now, String period, String from, String to) {
        at(now);
        LocalDate first = LocalDate.parse(from);
        LocalDate last = LocalDate.parse(to);
        lesson(link, first.minusDays(1), "22:00", "23:59", "CONFIRMED");
        lesson(link, first, "00:00", "00:30", "CONFIRMED");
        lesson(link, last, "23:00", "23:59", "CONFIRMED");
        lesson(link, last.plusDays(1), "00:00", "00:30", "CONFIRMED");

        CoachToolResult answer = ask(null, "AGENDA", period);

        assertThat(row(answer, "기간")).isEqualTo(from + " ~ " + to);
        assertThat(answer.answer()).contains("확정 2건");
        assertThat(answer.rows()).hasSize(3);
        assertThat(answer.rows().get(1).label()).startsWith(from).endsWith("00:00~00:30");
        assertThat(answer.rows().get(2).label()).startsWith(to).endsWith("23:00~23:59");
    }

    /** 이미 일어난 일만 세는 질문은 오늘까지만 보고, 시작하지 않은 기간을 0 으로 답하지 않는다. */
    @Test
    void pastFactsStopAtTodayAndNeverCountAFutureWeek() {
        completeShare(workout(member, "2026-12-29", 5));
        for (String topic : List.of("ATTENDANCE", "WORKOUT_DATES", "INACTIVE")) {
            assertThat(row(ask(link, topic, "THIS_MONTH"), "기간")).isEqualTo("2026-12-01 ~ 2026-12-30");
            CoachToolResult next = ask(link, topic, "NEXT_WEEK");
            assertThat(next.answer()).contains("아직 시작하지 않아");
            assertThat(next.rows()).containsExactly(new Row("기간", "2027-01-04 ~ 2027-01-10"));
        }
    }

    // ---------------------------------------------------------------- 일정

    @Test
    void theAgendaShowsOnlyLiveLessonsOfTheTrainersCurrentMembers() {
        String other = connect(trainer, member("박두리"));
        String foreignTrainer = user("TRAINER", "다른코치");
        String foreign = connect(foreignTrainer, member("남의회원"));
        String ended = connect(trainer, member("끝난회원"));
        LocalDate today = LocalDate.of(2026, 12, 30);
        lesson(link, today, "18:00", "19:00", "CONFIRMED");
        lesson(other, today, "13:00", "14:00", "PENDING");
        lesson(link, today, "09:00", "10:00", "CONFIRMED");
        // 시작 시각이 지난 제안은 더 이상 확정될 수 없다.
        lesson(other, today, "11:00", "12:30", "PENDING");
        lesson(link, today, "15:00", "16:00", "DECLINED");
        lesson(link, today, "16:00", "17:00", "CANCELLED");
        lesson(foreign, today, "18:00", "19:00", "CONFIRMED");
        lesson(ended, today, "20:00", "21:00", "CONFIRMED");
        disconnect(ended);

        CoachToolResult all = ask(null, "AGENDA", "TODAY");
        assertThat(all.rows()).containsExactly(new Row("기간", "2026-12-30 ~ 2026-12-30"),
            new Row("2026-12-30 (수) 09:00~10:00", "김하나 · 확정"),
            new Row("2026-12-30 (수) 13:00~14:00", "박두리 · 수락 대기"),
            new Row("2026-12-30 (수) 18:00~19:00", "김하나 · 확정"));
        assertThat(all.answer()).contains("확정 2건", "수락 대기 1건").doesNotContain("김하나", "박두리");

        CoachToolResult one = ask(link, "AGENDA", "TODAY");
        assertThat(one.rows()).extracting(Row::value).containsExactly("2026-12-30 ~ 2026-12-30", "확정", "확정");
        assertThat(one.toString()).doesNotContain("김하나", "박두리");
    }

    @Test
    void aLongAgendaSaysHowManyThereAre() {
        for (int day = 1; day <= 31; day++) lesson(link, LocalDate.of(2026, 12, day), "06:00", "07:00", "CONFIRMED");
        CoachToolResult answer = ask(null, "AGENDA", "THIS_MONTH");
        assertThat(answer.answer()).contains("확정 31건", "30개만");
        assertThat(answer.rows()).hasSize(CoachRosterTools.MAX_ROWS + 1);
    }

    @Test
    void unscheduledMembersHaveNeitherAConfirmedNorAWaitingLesson() {
        String waiting = connect(trainer, member("대기중"));
        String lapsed = connect(trainer, member("지난제안"));
        String nextWeek = connect(trainer, member("다음주"));
        String ended = connect(trainer, member("끝난회원"));
        connect(user("TRAINER", "다른코치"), member("남의회원"));
        lesson(link, LocalDate.of(2026, 12, 28), "10:00", "11:00", "CONFIRMED");
        lesson(waiting, LocalDate.of(2027, 1, 3), "10:00", "11:00", "PENDING");
        lesson(lapsed, LocalDate.of(2026, 12, 30), "11:00", "13:00", "PENDING");
        lesson(lapsed, LocalDate.of(2026, 12, 31), "11:00", "13:00", "CANCELLED");
        lesson(nextWeek, LocalDate.of(2027, 1, 4), "10:00", "11:00", "CONFIRMED");
        disconnect(ended);

        CoachToolResult answer = ask(null, "PT_UNSCHEDULED", "THIS_WEEK");

        assertThat(names(answer)).containsExactlyInAnyOrder("지난제안", "다음주");
        assertThat(answer.answer()).contains("회원 4명", "없는 회원은 2명").doesNotContain("지난제안", "다음주");
        assertThat(names(ask(null, "PT_UNSCHEDULED", "NEXT_WEEK"))).containsExactlyInAnyOrder("김하나", "대기중", "지난제안");
        // 명단 질문은 고른 회원과 무관하다.
        assertThat(ask(link, "PT_UNSCHEDULED", "THIS_WEEK")).isEqualTo(answer);
    }

    // ---------------------------------------------------------------- 횟수와 출석

    @Test
    void anUnregisteredBalanceIsNotZero() {
        CoachToolResult none = ask(link, "PT_BALANCE", "TODAY");
        assertThat(row(none, "잔여")).isEqualTo("미등록");
        assertThat(none.answer()).contains("계산할 수 없어요");

        grant(1);
        String lesson = lesson(link, LocalDate.of(2026, 12, 28), "10:00", "11:00", "CONFIRMED");
        CoachToolResult one = ask(link, "PT_BALANCE", "TODAY");
        assertThat(row(one, "잔여")).isEqualTo("1회");
        assertThat(row(one, "결과 미기록 수업")).isEqualTo("1건");

        outcome(2, "COMPLETED", lesson, "2026-12-28T11:00");
        CoachToolResult used = ask(link, "PT_BALANCE", "TODAY");
        assertThat(row(used, "잔여")).isEqualTo("0회");
        assertThat(used.answer()).contains("남은 PT는 0회");
    }

    @Test
    void attendanceCountsUncorrectedOutcomesByTheDayTheLessonEnded() {
        String done = lesson(link, LocalDate.of(2026, 12, 1), "00:00", "00:30", "CONFIRMED");
        String absent = lesson(link, LocalDate.of(2026, 12, 20), "10:00", "11:00", "CONFIRMED");
        String corrected = lesson(link, LocalDate.of(2026, 12, 21), "10:00", "11:00", "CONFIRMED");
        lesson(link, LocalDate.of(2026, 12, 30), "11:00", "12:00", "CONFIRMED");
        // 아직 끝나지 않은 수업과 확정되지 않은 제안은 미기록이 아니다.
        lesson(link, LocalDate.of(2026, 12, 30), "11:30", "12:01", "CONFIRMED");
        lesson(link, LocalDate.of(2026, 12, 22), "10:00", "11:00", "PENDING");
        // KST 로는 11월 30일 수업이지만 12월에 기록했다.
        String november = lesson(link, LocalDate.of(2026, 11, 30), "23:00", "23:59", "CONFIRMED");
        outcome(1, "COMPLETED", done, "2026-12-01T00:30");
        outcome(2, "NO_SHOW", absent, "2026-12-20T11:00");
        reverse(4, outcome(3, "NO_SHOW", corrected, "2026-12-21T11:00"), corrected);
        outcome(5, "COMPLETED", november, "2026-11-30T23:59");

        CoachToolResult december = ask(link, "ATTENDANCE", "THIS_MONTH");
        assertThat(december.rows()).containsExactly(new Row("기간", "2026-12-01 ~ 2026-12-30"), new Row("완료", "1회"),
            new Row("불참", "1회"), new Row("결과 미기록", "2회"), new Row("출석률 (기록한 수업 기준)", "50%"));
        CoachToolResult lastMonth = ask(link, "ATTENDANCE", "LAST_MONTH");
        assertThat(row(lastMonth, "완료")).isEqualTo("1회");
        assertThat(row(lastMonth, "출석률 (기록한 수업 기준)")).isEqualTo("100%");
    }

    /** 개인 운동은 PT 출석이 아니고, 기록이 없으면 비율을 추정하지 않는다. */
    @Test
    void attendanceWithoutOutcomesGivesNoRateAndIgnoresPrivateWorkouts() {
        completeShare(workout(member, "2026-12-29", 5));
        lesson(link, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED");
        CoachToolResult answer = ask(link, "ATTENDANCE", "THIS_WEEK");
        assertThat(answer.answer()).contains("계산할 수 없어요", "1회 있어요");
        assertThat(row(answer, "완료")).isEqualTo("0회");
        assertThat(answer.rows()).noneMatch(row -> row.label().contains("출석률"));
    }

    // ---------------------------------------------------------------- 운동한 날

    @Test
    void workoutDatesAreDistinctCompletedDatesTheMemberSharedWithThisTrainer() {
        completeShare(workout(member, "2026-12-05", 5));
        completeShare(workout(member, "2026-12-05", 8));
        completeShare(workout(member, "2026-12-30", 8));
        completeShare(workout(member, "2026-12-07", 0));
        completeShare(workout(member, "2026-12-31", 8));
        completeShare(workout(member, "2026-11-30", 8));
        workout(member, "2026-12-10", 8);
        String stopped = completeShare(workout(member, "2026-12-11", 8));
        shares.revoke(member, stopped);
        String expired = completeShare(workout(member, "2026-12-12", 8));
        jdbc.update("UPDATE trainer_shares SET expires_at = '2026-12-30 03:00:00' WHERE share_id = ?", expired);
        String deleted = workout(member, "2026-12-13", 8);
        completeShare(deleted);
        login(member);
        workouts.deleteWorkoutSession(deleted);
        login(trainer);

        CoachToolResult answer = ask(link, "WORKOUT_DATES", "THIS_MONTH");

        assertThat(answer.rows()).containsExactly(new Row("기간", "2026-12-01 ~ 2026-12-30"), new Row("운동한 날", "2일"),
            new Row("2026-12-05 (토)", "완료한 운동"), new Row("2026-12-30 (수)", "완료한 운동"));
        assertThat(answer.answer()).contains("공유한 기록만");
        // 읽기만 한다. 만료된 공유를 정리하는 것도 이 질문의 일이 아니다.
        assertThat(jdbc.queryForObject("SELECT ended_at FROM trainer_shares WHERE share_id = ?", LocalDateTime.class,
            expired)).isNull();
    }

    /** 공유하지 않은 운동이 있는지 알 수 없어야 한다. */
    @Test
    void anUnsharedWorkoutNeverChangesAnyAnswer() {
        grantSharing(member, link);
        List<CoachToolResult> before = everyAnswer();
        workout(member, "2026-12-29", 5);
        workout(member, "2026-11-15", 5);
        assertThat(everyAnswer()).isEqualTo(before);
        assertThat(ask(link, "WORKOUT_DATES", "THIS_MONTH").answer()).contains("하지 않았다는 뜻은 아니에요");
    }

    @Test
    void renewingTheSensitiveConsentRevivesNothing() {
        completeShare(workout(member, "2026-12-29", 5));
        assertThat(row(ask(link, "WORKOUT_DATES", "THIS_WEEK"), "운동한 날")).isEqualTo("1일");
        // 공유 동의를 끝내는 이벤트까지 놓쳤더라도 세대로 막는지 보려고, 공유 행은 그대로 두고 세대만 올린다.
        jdbc.update("UPDATE trainer_privacy_consents SET generation = generation + 1"
            + " WHERE user_id = ? AND purpose = 'SENSITIVE'", member);
        assertThat(ask(link, "WORKOUT_DATES", "THIS_WEEK").rows()).hasSize(1);
        assertThat(ask(null, "INACTIVE", "THIS_WEEK").answer()).contains("0명", "확인할 수 없는 회원 1명");

        privacy.withdraw(member, ConsentPurpose.SENSITIVE);
        assertDenied(() -> ask(link, "WORKOUT_DATES", "THIS_WEEK"), ErrorCode.NOT_FOUND);
        // PT 는 건강정보가 아니므로 민감정보 동의와 무관하다.
        assertThat(ask(link, "PT_BALANCE", "TODAY").rows()).isNotEmpty();
    }

    @Test
    void theShareNoticeVersionMatchesTheShareModule() {
        assertThat(CoachRosterTools.SHARE_NOTICE).isEqualTo(shares.consent(member, link).noticeVersion());
        completeShare(workout(member, "2026-12-29", 5));
        jdbc.update("UPDATE trainer_share_consents SET notice_version = 'old' WHERE link_id = ?", link);
        assertThat(ask(link, "WORKOUT_DATES", "THIS_WEEK").rows()).hasSize(1);
    }

    // ---------------------------------------------------------------- 활동이 없는 회원

    @Test
    void onlyMembersWhoShareRecordsAreCalledInactive() {
        completeShare(workout(member, "2026-12-16", 5));
        String active = member("운동한회원");
        String activeLink = connect(trainer, active);
        completeShare(active, activeLink, workout(active, "2026-12-17", 5));
        String attending = connect(trainer, member("PT한회원"));
        lesson(attending, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED");
        String absent = member("불참회원");
        String absentLink = connect(trainer, absent);
        grantSharing(absent, absentLink);
        String missed = lesson(absentLink, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED");
        outcome(absentLink, 1, "NO_SHOW", missed, "2026-12-29T11:00");
        // 공유하지 않은 회원은 운동했더라도 알 수 없으므로 이름 없이 수만 알린다.
        String closed = member("비공유회원");
        connect(trainer, closed);
        workout(closed, "2026-12-29", 5);

        CoachToolResult answer = ask(null, "INACTIVE", "LAST_14_DAYS");

        assertThat(names(answer)).containsExactlyInAnyOrder("김하나", "불참회원");
        assertThat(answer.answer()).contains("모두 없는 회원은 2명", "확인할 수 없는 회원 1명", "뜻은 아니에요");
        assertThat(answer.toString()).doesNotContain("비공유회원", "운동한회원", "PT한회원");
    }

    /** 읽지 않은 PT 를 근거로 말하지 않는다. 끝난 수업이 있어도 PT 기능이 꺼져 있으면 판단에 쓰지 않는다. */
    @Test
    void inactiveDoesNotClaimPtEvidenceWhilePtIsOff() {
        grantSharing(member, link);
        lesson(link, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED");
        CoachRosterTools withoutPt = new CoachRosterTools(securityUtils, access, links, consent, memberships,
            provider(PtAppointmentService.class), provider(PtSessionService.class), named, true);
        ReflectionTestUtils.setField(withoutPt, "clock", clock("2026-12-30T12:00"));

        CoachToolResult off = withoutPt.answer(trainer, null, "INACTIVE", "LAST_14_DAYS");
        assertThat(names(off)).containsExactly("김하나");
        assertThat(off.answer()).contains("공유한 완료 운동이 없는 회원은 1명").doesNotContain("PT");
        assertThat(off.sources()).extracting(Source::path).containsExactly("/trainer/shares");

        CoachToolResult on = ask(null, "INACTIVE", "LAST_14_DAYS");
        assertThat(names(on)).isEmpty();
        assertThat(on.answer()).contains("끝난 확정 PT(불참 기록 제외)");
        assertThat(on.sources()).extracting(Source::path).containsExactly("/trainer/shares", "/pt-calendar");
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheLoggedInTrainerOfTheLinkIsAnswered() {
        String stranger = user("TRAINER", "다른코치");
        for (String topic : TOPICS) {
            login(stranger);
            assertDenied(() -> tools.answer(trainer, link, topic, "TODAY"), ErrorCode.ACCESS_DENIED);
            if (LINK_TOPICS.contains(topic)) {
                assertDenied(() -> tools.answer(stranger, link, topic, "TODAY"), ErrorCode.NOT_FOUND);
            } else {
                assertThat(tools.answer(stranger, link, topic, "TODAY").toString()).doesNotContain("김하나");
            }
            login(member);
            assertThatThrownBy(() -> tools.answer(member, link, topic, "TODAY")).isInstanceOf(AccountAccessException.class);
            login(new SandboxPrincipal(users.findById(trainer).orElseThrow(), "owner"));
            assertDenied(() -> ask(link, topic, "TODAY"), ErrorCode.ACCESS_DENIED);
            SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
            assertDenied(() -> tools.answer(JwtFilter.DEMO_USER_ID, link, topic, "TODAY"), ErrorCode.ACCESS_DENIED);
            SecurityContextHolder.clearContext();
            assertDenied(() -> ask(link, topic, "TODAY"), ErrorCode.ACCESS_DENIED);
            assertDenied(() -> tools.answer(null, link, topic, "TODAY"), ErrorCode.ACCESS_DENIED);
        }
    }

    @Test
    void unknownMalformedAndEndedLinksLookTheSame() {
        String ended = connect(trainer, member("끝난회원"));
        disconnect(ended);
        for (String topic : LINK_TOPICS) {
            for (String unknown : List.of(UUID.randomUUID().toString(), link.toUpperCase(), "not-a-link", "", ended)) {
                assertDenied(() -> ask(unknown, topic, "TODAY"), ErrorCode.NOT_FOUND);
            }
        }
    }

    @Test
    void inputOutsideTheAllowlistIsRefusedWithoutEchoingIt() {
        for (String[] bad : new String[][] {{SECRET, "TODAY"}, {"agenda", "TODAY"}, {null, "TODAY"}, {"BENCH_TREND", "TODAY"},
            {"AGENDA", SECRET}, {"AGENDA", null}, {"AGENDA", "0"}}) {
            assertThatThrownBy(() -> ask(link, bad[0], bad[1])).isInstanceOfSatisfying(BusinessException.class, e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
                assertThat(String.valueOf(e.getMessage())).doesNotContain("SECRET");
            });
        }
        for (String topic : List.of("PT_BALANCE", "ATTENDANCE", "WORKOUT_DATES")) {
            assertDenied(() -> ask(null, topic, "TODAY"), ErrorCode.INVALID_INPUT_VALUE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SERVICE_WITHDRAWN", "SERVICE_RENEWED", "MEMBER_SUSPENDED", "MEMBER_RESTORED"})
    void everyRevocationRemovesTheMemberFromEveryAnswer(String change) {
        completeShare(workout(member, "2026-12-29", 5));
        lesson(link, LocalDate.of(2026, 12, 30), "18:00", "19:00", "CONFIRMED");
        String kept = connect(trainer, member("남은회원"));

        revoke(change);

        assertThat(links.activeLinkIds(trainer)).containsExactly(kept);
        for (String topic : LINK_TOPICS) assertDenied(() -> ask(link, topic, "TODAY"), ErrorCode.NOT_FOUND);
        assertThat(names(ask(null, "PT_UNSCHEDULED", "TODAY"))).containsExactly("남은회원");
        assertThat(ask(null, "AGENDA", "TODAY").rows()).hasSize(1);
        assertThat(ask(null, "INACTIVE", "LAST_14_DAYS").answer()).contains("확인할 수 없는 회원 1명");
        for (String topic : TOPICS.subList(1, 4)) {
            assertThat(ask(null, topic, "THIS_MONTH").toString()).doesNotContain("김하나");
        }
    }

    /** 첫 확인 뒤에 끝난 연결과 역할은 답하기 직전의 확인이 막는다. */
    @Test
    void accessLostWhileReadingIsNotAnswered() {
        lesson(link, LocalDate.of(2026, 12, 30), "18:00", "19:00", "CONFIRMED");
        connect(trainer, member("남은회원"));
        PtSessionService slow = mock(PtSessionService.class, delegatesTo(sessions));
        doAnswer(call -> {
            Object summary = sessions.summary(call.getArgument(0));
            disconnect(link);
            return summary;
        }).when(slow).summary(anyString());
        String second = link;
        assertDenied(() -> build(memberships, links, provider(PtSessionService.class, slow), named, true)
            .answer(trainer, second, "PT_BALANCE", "TODAY"), ErrorCode.NOT_FOUND);

        for (String topic : List.of("AGENDA", "PT_UNSCHEDULED", "INACTIVE")) {
            String leaving = member("떠난회원");
            String leavingLink = connect(trainer, leaving);
            grantSharing(leaving, leavingLink);
            lesson(leavingLink, LocalDate.of(2026, 12, 30), "20:00", "21:00", "CONFIRMED");
            // 두 번째 명단을 읽기 직전에 끊긴다.
            MembershipService racing = racing(() -> disconnect(leavingLink));
            CoachToolResult answer = build(racing, links, provider(PtSessionService.class, sessions), named, true)
                .answer(trainer, null, topic, "TODAY");
            assertThat(answer.toString()).as(topic).doesNotContain("떠난회원");
            verify(racing, times(2)).members();
        }

        MembershipService demoting = racing(() -> jdbc.update(
            "UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", trainer));
        assertDenied(() -> build(demoting, links, provider(PtSessionService.class, sessions), named, true)
            .answer(trainer, null, "PT_UNSCHEDULED", "TODAY"), ErrorCode.NOT_FOUND);
    }

    // ---------------------------------------------------------------- 쿼리 수, 플래그, 출력

    @Test
    void rosterQueriesDoNotGrowWithTheRoster() {
        completeShare(workout(member, "2026-12-29", 5));
        lesson(link, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED");
        List<Integer> one = rosterQueries();
        for (int i = 0; i < 4; i++) {
            String more = member("회원" + i);
            String moreLink = connect(trainer, more);
            completeShare(more, moreLink, workout(more, "2026-12-29", 5));
            lesson(moreLink, LocalDate.of(2026, 12, 29), 12 + i + ":00", 12 + i + ":30", "CONFIRMED");
        }
        assertThat(rosterQueries()).isEqualTo(one);
    }

    private List<Integer> rosterQueries() {
        List<Integer> counts = new ArrayList<>();
        for (String topic : List.of("AGENDA", "PT_UNSCHEDULED", "INACTIVE")) {
            NamedParameterJdbcTemplate counted = spy(new NamedParameterJdbcTemplate(jdbc));
            MembershipService roster = mock(MembershipService.class, delegatesTo(memberships));
            TrainerLinks perLink = mock(TrainerLinks.class);
            build(roster, perLink, provider(PtSessionService.class, sessions), counted, true)
                .answer(trainer, null, topic, "THIS_WEEK");
            verify(roster, times(2)).members();
            // 연결마다 여러 번 읽는 경로를 명단에 쓰지 않는다.
            verifyNoInteractions(perLink);
            counts.add(mockingDetails(counted).getInvocations().size());
        }
        return counts;
    }

    /** 테이블은 기능이 꺼져도 있다. 꺼졌거나 읽지 못하면 0 이나 "없음"이 아니라 확인할 수 없다고 답한다. */
    @Test
    void aDisabledOrFailingSourceIsUnavailableInsteadOfZero() {
        completeShare(workout(member, "2026-12-29", 5));
        lesson(link, LocalDate.of(2026, 12, 30), "10:00", "11:00", "CONFIRMED");
        CoachRosterTools off = new CoachRosterTools(securityUtils, access, links, consent, memberships,
            provider(PtAppointmentService.class), provider(PtSessionService.class), named, false);
        NamedParameterJdbcTemplate broken = mock(NamedParameterJdbcTemplate.class, call -> {
            throw new IllegalStateException(SECRET);
        });
        PtSessionService failing = mock(PtSessionService.class);
        doThrow(new IllegalStateException(SECRET)).when(failing).summary(anyString());
        CoachRosterTools failed = build(memberships, links, provider(PtSessionService.class, failing), broken, true);
        for (CoachRosterTools target : List.of(off, failed)) {
            ReflectionTestUtils.setField(target, "clock", clock("2026-12-30T12:00"));
            for (String topic : TOPICS) {
                CoachToolResult answer = target.answer(trainer, link, topic, "TODAY");
                assertThat(answer.answer()).as(topic).contains("확인할 수 없어요").doesNotContain("SECRET");
                assertThat(answer.rows()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void isNotRegisteredUnlessBothFlagsAreOn(boolean trainerEnabled, boolean helpEnabled) {
        new ApplicationContextRunner().withUserConfiguration(CoachRosterTools.class)
            .withPropertyValues("fit.trainer.enabled=" + trainerEnabled, "fit.trainer.help.enabled=" + helpEnabled)
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachRosterTools.class));
    }

    @Test
    void noAnswerCarriesIdentifiersPrivateTextOrExternalPaths() {
        completeShare(workout(member, "2026-12-29", 5));
        grant(3);
        outcome(2, "COMPLETED", lesson(link, LocalDate.of(2026, 12, 29), "10:00", "11:00", "CONFIRMED"), "2026-12-29T11:00");
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", "김\u202E하\n나", member);

        for (CoachToolResult answer : everyAnswer()) {
            assertThat(answer.toString()).doesNotContain("SECRET", trainer, member, link, "\u202E", "\n")
                .doesNotContainPattern("[0-9a-f]{8}-[0-9a-f]{4}-");
            assertThat(answer.answer()).isNotBlank().doesNotContain("김");
            assertThat(answer.sources()).extracting(Source::path)
                .allMatch(List.of("/pt-calendar", "/trainer/members", "/trainer/shares")::contains);
            assertThat(answer.suggestions()).isNotEmpty();
        }
    }

    // ---------------------------------------------------------------- 묻기

    private CoachToolResult ask(String linkId, String topic, String period) {
        return tools.answer(trainer, linkId, topic, period);
    }

    private List<CoachToolResult> everyAnswer() {
        List<CoachToolResult> answers = new ArrayList<>();
        for (String topic : TOPICS) {
            for (String period : PERIODS) answers.add(ask(link, topic, period));
        }
        for (String period : PERIODS) answers.add(ask(null, "AGENDA", period));
        return answers;
    }

    private static String row(CoachToolResult answer, String label) {
        return answer.rows().stream().filter(row -> row.label().equals(label)).findFirst().orElseThrow().value();
    }

    /** 첫 행은 기간이다. */
    private static List<String> names(CoachToolResult answer) {
        return answer.rows().stream().skip(1).map(Row::label).toList();
    }

    private static void assertDenied(Runnable question, ErrorCode code) {
        assertThatThrownBy(question::run).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    private CoachRosterTools build(MembershipService roster, TrainerLinks linkSource,
                                   ObjectProvider<PtSessionService> ledger, NamedParameterJdbcTemplate reader,
                                   boolean sharing) {
        CoachRosterTools built = new CoachRosterTools(securityUtils, access, linkSource, consent, roster,
            provider(PtAppointmentService.class, calendar), ledger, reader, sharing);
        ReflectionTestUtils.setField(built, "clock", clock("2026-12-30T12:00"));
        return built;
    }

    private MembershipService racing(Runnable beforeSecondRead) {
        MembershipService racing = mock(MembershipService.class, delegatesTo(memberships));
        int[] reads = {0};
        doAnswer(call -> {
            if (++reads[0] == 2) beforeSecondRead.run();
            return memberships.members();
        }).when(racing).members();
        return racing;
    }

    @SafeVarargs
    private static <T> ObjectProvider<T> provider(Class<T> type, T... beans) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        for (int i = 0; i < beans.length; i++) factory.addBean("bean" + i, beans[i]);
        return factory.getBeanProvider(type);
    }

    /** 시계의 시간대는 일부러 UTC 다. 서비스가 KST 로 바꿔야 한다. */
    private static Clock clock(String koreanTime) {
        return Clock.fixed(LocalDateTime.parse(koreanTime).atZone(KST).toInstant(), ZoneOffset.UTC);
    }

    private void at(String koreanTime) {
        ReflectionTestUtils.setField(tools, "clock", clock(koreanTime));
        ReflectionTestUtils.setField(sessions, "clock", clock(koreanTime));
    }

    // ---------------------------------------------------------------- 준비

    private void login(String userId) {
        login(new PrincipalDetails(users.findById(userId).orElseThrow()));
    }

    private static void login(PrincipalDetails principal) {
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, nickname, userId);
        return userId;
    }

    private String member(String nickname) {
        String userId = user("MEMBER", nickname);
        privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        privacy.grant(userId, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        return userId;
    }

    private String connect(String trainerId, String memberId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, active_marker,"
                + " created_at) VALUES (?, ?, ?, ?, ?, 1, '2026-10-01 00:00:00')",
            id, trainerId, memberId, access.epoch(trainerId), access.epoch(memberId));
        ApprovedLinkFixture.approve(jdbc, id);
        return id;
    }

    private void disconnect(String linkId) {
        jdbc.update("UPDATE trainer_links SET revoked_at = '2026-12-30 03:00:00', active_marker = NULL WHERE link_id = ?",
            linkId);
    }

    private void revoke(String change) {
        switch (change) {
            case "DISCONNECTED" -> disconnect(link);
            case "SERVICE_WITHDRAWN" -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case "SERVICE_RENEWED" -> {
                privacy.withdraw(member, ConsentPurpose.SERVICE);
                privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
                privacy.grant(member, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            }
            default -> {
                // 정지와 복구는 모두 epoch 를 올린다.
                jdbc.update("UPDATE user_profiles SET status = 'BANNED', access_epoch = access_epoch + 1"
                    + " WHERE user_id = ?", member);
                if (change.equals("MEMBER_RESTORED")) {
                    jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', access_epoch = access_epoch + 1"
                        + " WHERE user_id = ?", member);
                }
            }
        }
    }

    private String lesson(String linkId, LocalDate date, String start, String end, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id, appointment_date,"
                + " start_time, end_time, status, version, created_at, updated_at) SELECT ?, link_id, trainer_id, member_id,"
                + " ?, ?, ?, ?, 1, '2026-10-01 00:00:00', '2026-10-01 00:00:00' FROM trainer_links WHERE link_id = ?",
            id, date, LocalTime.parse(start), LocalTime.parse(end), status, linkId);
        return id;
    }

    private void grant(int quantity) {
        event(link, 1, "GRANT", quantity, 0, null, null, null);
    }

    private String outcome(long version, String kind, String lessonId, String endedAt) {
        return outcome(link, version, kind, lessonId, endedAt);
    }

    private String outcome(String linkId, long version, String kind, String lessonId, String endedAt) {
        return event(linkId, version, kind, 1, kind.equals("COMPLETED") ? 1 : 0, lessonId, endedAt, null);
    }

    private void reverse(long version, String eventId, String lessonId) {
        event(link, version, "REVERSAL", -1, 0, lessonId, null, eventId);
    }

    /** 기록한 시각은 늘 12월 30일이다. 출석은 수업이 끝난 날로 세어야 한다. */
    private String event(String linkId, long version, String kind, int quantity, int deducted, String lessonId,
                         String endedAt, String reverses) {
        String id = UUID.randomUUID().toString();
        LocalDateTime ended = endedAt == null ? null : LocalDateTime.ofInstant(
            LocalDateTime.parse(endedAt).atZone(KST).toInstant(), ZoneOffset.UTC);
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at, reverses_id,"
                + " reason, created_at) SELECT ?, link_id, ?, ?, member_id, trainer_id, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " '2026-12-30 02:00:00' FROM trainer_links WHERE link_id = ?",
            id, version, UUID.randomUUID().toString(), kind, quantity, deducted, lessonId, ended == null ? null : 1L,
            ended, reverses, reverses == null ? null : "ENTRY_ERROR", linkId);
        return id;
    }

    private String workout(String userId, String date, int reps) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, userId, LocalDate.parse(date), SECRET, SECRET);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
                + " VALUES (?, ?, 1, '47', ?, 1, 'working', 70.00, ?, 90, ?)",
            UUID.randomUUID().toString(), id, SECRET, reps, SECRET);
        return id;
    }

    private void grantSharing(String memberId, String linkId) {
        shares.grant(memberId, linkId, new ConsentRequest(shares.consent(memberId, linkId).noticeVersion(), true));
    }

    private String completeShare(String workoutId) {
        return completeShare(member, link, workoutId);
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인을 실제 서비스로 거친다. 기한만 고정한 시계에 맞춘다. */
    private String completeShare(String memberId, String linkId, String workoutId) {
        grantSharing(memberId, linkId);
        var preview = shares.preview(memberId, new PreviewRequest(linkId, ShareItemType.WORKOUT, workoutId));
        String shareId = shares.create(memberId, new CreateRequest(linkId, ShareItemType.WORKOUT, workoutId,
            preview.previewHash(), preview.noticeVersion(), true)).shareId();
        jdbc.update("UPDATE trainer_shares SET expires_at = '2027-01-20 00:00:00' WHERE share_id = ?", shareId);
        return shareId;
    }
}
