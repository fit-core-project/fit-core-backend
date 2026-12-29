package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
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
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 승인, 연결, 동의, 소유자 샌드박스, PT 는 모두 실제 빈과 H2 를 쓴다. 시계는 KST 2026-12-30(수) 12:00 이고 모두 합성
 * 자료다. 다음 주 월요일은 2027-01-04 다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachDayToolsTest.OWNER_SUBJECT})
@ActiveProfiles("test")
class CoachDayToolsTest {
    static final String OWNER_SUBJECT = "synthetic-owner-coach-day";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String SECRET = "SECRET-무릎통증";
    private static final String NEXT_MONDAY = "NEXT_WEEK_MON";
    private static final LocalDate MONDAY = LocalDate.of(2027, 1, 4);
    private static final List<String> SUFFIXES = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final List<String> WEEKDAYS = List.of("월", "화", "수", "목", "금", "토", "일");

    @Autowired
    private CoachDayTools tools;
    @Autowired
    private CoachRosterTools rosterTools;
    @Autowired
    private JdbcTemplate jdbc;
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
    private PtAppointmentService calendar;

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

    // ---------------------------------------------------------------- 날짜

    /** 열네 요일이 저마다 하루만 답한다. 앞뒤 날의 23:59 와 00:00 수업은 섞이지 않는다. */
    @ParameterizedTest
    @CsvSource({
        "2026-12-30T12:00,2026-12-28",
        // 일요일과 월요일 사이, 해가 바뀌는 자정. 00:00 은 UTC 로 아직 전날이다.
        "2027-01-03T23:59,2026-12-28", "2027-01-04T00:00,2027-01-04",
        "2026-12-31T23:59,2026-12-28", "2027-01-01T00:00,2026-12-28",
        // 윤일이 든 주. UTC 로는 일요일이다.
        "2028-02-28T08:59,2028-02-28"})
    void everyWeekdayIsExactlyOneKoreanDate(String now, LocalDate monday) {
        at(now);
        for (int day = -1; day <= 14; day++) {
            lesson(link, monday.plusDays(day), "00:00", "00:30", "CONFIRMED");
            lesson(link, monday.plusDays(day), "23:29", "23:59", "CONFIRMED");
        }
        for (int day = 0; day < 14; day++) {
            LocalDate date = monday.plusDays(day);
            String weekday = WEEKDAYS.get(day % 7);
            for (String linkId : Arrays.asList(null, link)) {
                String status = linkId == null ? "김하나 · 확정" : "확정";
                CoachToolResult answer = ask(linkId, periods().get(day));
                assertThat(answer.rows()).as("%s %s", now, date).containsExactly(new Row("기간", date + " ~ " + date),
                    new Row(date + " (" + weekday + ") 00:00~00:30", status),
                    new Row(date + " (" + weekday + ") 23:29~23:59", status));
                assertThat(answer.answer()).isEqualTo((day < 7 ? "이번 주 " : "다음 주 ") + weekday
                    + "요일 PT는 확정 2건, 수락 대기 0건이에요.");
            }
        }
    }

    /** 읽는 사이 일요일이 월요일로 바뀌어도 처음 읽은 오늘을 기준으로 한 주를 정한다. */
    @Test
    void crossingMidnightWhileReadingDoesNotMoveTheWeek() {
        lesson(link, MONDAY, "10:00", "11:00", "PENDING");
        ReflectionTestUtils.setField(rosterTools, "clock", new Clock() {
            private Instant next = LocalDateTime.parse("2027-01-03T23:59:59").atZone(KST).toInstant();

            @Override
            public Instant instant() {
                Instant now = next;
                next = now.plusSeconds(1);
                return now;
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        });

        assertThat(ask(null, NEXT_MONDAY).rows()).containsExactly(new Row("기간", "2027-01-04 ~ 2027-01-04"),
            new Row("2027-01-04 (월) 10:00~11:00", "김하나 · 수락 대기"));
        assertThat(ask(null, NEXT_MONDAY).rows()).containsExactly(new Row("기간", "2027-01-11 ~ 2027-01-11"));
    }

    // ---------------------------------------------------------------- 일정

    @Test
    void oneDayShowsOnlyLiveLessonsOfTheTrainersCurrentMembers() {
        String other = connect(trainer, member("박두리"));
        String foreign = connect(user("TRAINER", "다른코치"), member("남의회원"));
        String ended = connect(trainer, member("끝난회원"));
        lesson(link, MONDAY, "18:00", "19:00", "CONFIRMED");
        lesson(other, MONDAY, "09:00", "10:00", "PENDING");
        lesson(link, MONDAY, "11:00", "12:00", "CANCELLED");
        lesson(other, MONDAY, "13:00", "14:00", "DECLINED");
        lesson(foreign, MONDAY, "15:00", "16:00", "CONFIRMED");
        lesson(ended, MONDAY, "20:00", "21:00", "CONFIRMED");
        disconnect(ended);

        CoachToolResult all = ask(null, NEXT_MONDAY);
        assertThat(all.answer()).isEqualTo("다음 주 월요일 PT는 확정 1건, 수락 대기 1건이에요.");
        assertThat(all.rows()).containsExactly(new Row("기간", "2027-01-04 ~ 2027-01-04"),
            new Row("2027-01-04 (월) 09:00~10:00", "박두리 · 수락 대기"),
            new Row("2027-01-04 (월) 18:00~19:00", "김하나 · 확정"));

        CoachToolResult one = ask(link, NEXT_MONDAY);
        assertThat(one.answer()).isEqualTo("다음 주 월요일 PT는 확정 1건, 수락 대기 0건이에요.");
        assertThat(one.rows()).containsExactly(new Row("기간", "2027-01-04 ~ 2027-01-04"),
            new Row("2027-01-04 (월) 18:00~19:00", "확정"));

        assertThat(ask(null, "NEXT_WEEK_TUE").answer())
            .isEqualTo("다음 주 화요일 확정되거나 수락을 기다리는 PT 일정이 없어요.");
    }

    /** 요일별 답을 이으면 그 주의 AGENDA 이고, 오늘의 요일은 오늘의 AGENDA 다. 지난 제안과 취소를 다르게 보지 않는다. */
    @Test
    void theDaysOfAWeekAddUpToTheNormalAgenda() {
        String other = connect(trainer, member("박두리"));
        for (int day = -7; day < 7; day++) {
            LocalDate date = MONDAY.plusDays(day);
            lesson(link, date, "09:00", "10:00", "CONFIRMED");
            lesson(other, date, "10:30", "11:30", "PENDING");
            lesson(other, date, "15:00", "16:00", "PENDING");
            lesson(link, date, "17:00", "18:00", "CANCELLED");
            lesson(link, date, "19:00", "20:00", "DECLINED");
        }
        for (String linkId : Arrays.asList(null, link, other)) {
            for (String week : List.of("THIS_WEEK", "NEXT_WEEK")) {
                List<Row> days = periods().stream().filter(period -> period.startsWith(week))
                    .flatMap(period -> ask(linkId, period).rows().stream().skip(1)).toList();
                assertThat(days).isNotEmpty()
                    .isEqualTo(agenda(linkId, week).rows().stream().skip(1).toList());
            }
            CoachToolResult today = agenda(linkId, "TODAY");
            assertThat(ask(linkId, "THIS_WEEK_WED")).isEqualTo(new CoachToolResult(
                today.answer().replaceFirst("^오늘", "이번 주 수요일"), today.sources(), today.rows(), today.suggestions()));
        }
        // 시작 시각이 지난 제안은 확정될 수 없으므로 잡힌 일정이 아니다.
        assertThat(ask(null, "THIS_WEEK_WED").rows()).extracting(Row::value)
            .containsExactly("2026-12-30 ~ 2026-12-30", "김하나 · 확정", "박두리 · 수락 대기");
    }

    // ---------------------------------------------------------------- 입력과 권한

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "TODAY", "NEXT_WEEK", "NEXT_WEEK_", "NEXT_WEEK_MONDAY", "next_week_mon", " NEXT_WEEK_MON",
        "LAST_WEEK_MON", "MON", "NEXT_WEEK_MON,NEXT_WEEK_TUE", SECRET})
    void periodsOutsideTheAllowlistAreRefusedWithoutEchoingThem(String period) {
        assertThatThrownBy(() -> ask(link, period)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
            assertThat(String.valueOf(e.getMessage())).doesNotContain("SECRET", "NEXT_WEEK");
        });
    }

    @Test
    void onlyTheLoggedInTrainerOfTheLinkIsAnswered() {
        lesson(link, MONDAY, "10:00", "11:00", "CONFIRMED");
        String stranger = user("TRAINER", "다른코치");
        login(stranger);
        assertThat(tools.answer(stranger, null, NEXT_MONDAY).rows()).hasSize(1);
        assertDenied(() -> tools.answer(stranger, link, NEXT_MONDAY), ErrorCode.NOT_FOUND);
        assertBothDenied(tools, trainer, link, ErrorCode.ACCESS_DENIED);

        login(member);
        for (String linkId : Arrays.asList(null, link)) {
            assertThatThrownBy(() -> tools.answer(member, linkId, NEXT_MONDAY)).isInstanceOf(AccountAccessException.class);
        }
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
        assertBothDenied(tools, JwtFilter.DEMO_USER_ID, link, ErrorCode.ACCESS_DENIED);
        SecurityContextHolder.clearContext();
        assertBothDenied(tools, trainer, link, ErrorCode.ACCESS_DENIED);
        assertBothDenied(tools, null, link, ErrorCode.ACCESS_DENIED);
    }

    @Test
    void unknownMalformedAndEndedLinksLookTheSame() {
        String ended = connect(trainer, member("끝난회원"));
        disconnect(ended);
        for (String unknown : List.of(UUID.randomUUID().toString(), link.toUpperCase(), "not-a-link", "", ended)) {
            assertDenied(() -> ask(unknown, NEXT_MONDAY), ErrorCode.NOT_FOUND);
        }
    }

    /** 읽기 전에 끝났든 예약을 읽은 직후에 끝났든, 고른 회원이면 거절하고 전체 일정이면 그 회원만 빠진다. */
    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SERVICE_WITHDRAWN", "SERVICE_RENEWED", "MEMBER_SUSPENDED", "MEMBER_RESTORED"})
    void aMemberWhoseAccessEndedBeforeOrDuringTheReadIsNotShown(String change) {
        String kept = connect(trainer, member("남은회원"));
        lesson(kept, MONDAY, "09:00", "10:00", "CONFIRMED");
        lesson(link, MONDAY, "10:00", "11:00", "CONFIRMED");
        String leaving = member("박두리");
        String leavingLink = connect(trainer, leaving);
        lesson(leavingLink, MONDAY, "12:00", "13:00", "CONFIRMED");

        assertThat(during(() -> revoke(change, member, link)).answer(trainer, null, NEXT_MONDAY).rows())
            .extracting(Row::value).containsExactly("2027-01-04 ~ 2027-01-04", "남은회원 · 확정", "박두리 · 확정");
        assertDenied(() -> during(() -> revoke(change, leaving, leavingLink)).answer(trainer, leavingLink, NEXT_MONDAY),
            ErrorCode.NOT_FOUND);

        assertThat(ask(null, NEXT_MONDAY).rows()).extracting(Row::value)
            .containsExactly("2027-01-04 ~ 2027-01-04", "남은회원 · 확정");
        for (String gone : List.of(link, leavingLink)) assertDenied(() -> ask(gone, NEXT_MONDAY), ErrorCode.NOT_FOUND);
    }

    /** 정지했다가 바로 복구해 역할이 그대로여도 세대가 달라 답하지 않는다. */
    @Test
    void aTrainerWhoseAccessChangedDuringTheReadGetsNothing() {
        lesson(link, MONDAY, "10:00", "11:00", "CONFIRMED");
        for (String linkId : Arrays.asList(null, link)) {
            assertDenied(() -> during(() -> jdbc.update(
                "UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", trainer))
                .answer(trainer, linkId, NEXT_MONDAY), ErrorCode.NOT_FOUND);
            jdbc.update("UPDATE user_profiles SET access_epoch = access_epoch - 1 WHERE user_id = ?", trainer);
            assertThat(ask(linkId, NEXT_MONDAY).rows()).hasSize(2);

            assertThatThrownBy(() -> during(() -> jdbc.update(
                "UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", trainer))
                .answer(trainer, linkId, NEXT_MONDAY)).isInstanceOf(AccountAccessException.class);
            jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", trainer);
        }
    }

    // ---------------------------------------------------------------- 소유자 샌드박스

    @Test
    void theOwnersSandboxAndRealAccountsNeverMix() {
        String owner = owner();
        SandboxPrincipal coach = persona(owner, SandboxPersona.TRAINER, "합성코치");
        String coachId = coach.getUser().getUserId();
        String synthetic = connect(coachId, persona(owner, SandboxPersona.MEMBER_1, "합성회원").getUser().getUserId());
        lesson(synthetic, MONDAY, "10:00", "11:00", "PENDING");
        lesson(link, MONDAY, "14:00", "15:00", "CONFIRMED");

        assertThat(ask(null, NEXT_MONDAY).rows()).extracting(Row::value)
            .containsExactly("2027-01-04 ~ 2027-01-04", "김하나 · 확정");
        assertDenied(() -> ask(synthetic, NEXT_MONDAY), ErrorCode.NOT_FOUND);

        login(coach);
        assertThat(tools.answer(coachId, null, NEXT_MONDAY).rows()).extracting(Row::value)
            .containsExactly("2027-01-04 ~ 2027-01-04", "합성회원 · 수락 대기");
        assertThat(tools.answer(coachId, synthetic, NEXT_MONDAY).rows()).hasSize(2);
        assertDenied(() -> tools.answer(coachId, link, NEXT_MONDAY), ErrorCode.NOT_FOUND);

        // 연결은 온전하지만 예약 행에 실제 회원이 적혀 있다.
        jdbc.update("UPDATE trainer_pt_appointments SET member_id = ? WHERE link_id = ?", member, synthetic);
        for (String linkId : Arrays.asList(null, synthetic)) {
            assertThat(tools.answer(coachId, linkId, NEXT_MONDAY).rows()).hasSize(1);
        }
        // 연결 자체가 경계를 넘으면 전체 일정에서 빠지고, 고르면 없는 연결과 같다.
        for (String table : List.of("trainer_links", "trainer_memberships")) {
            jdbc.update("UPDATE " + table + " SET member_id = ?, member_epoch = ? WHERE link_id = ?", member,
                access.epoch(member), synthetic);
        }
        assertThat(tools.answer(coachId, null, NEXT_MONDAY).rows()).hasSize(1);
        assertDenied(() -> tools.answer(coachId, synthetic, NEXT_MONDAY), ErrorCode.NOT_FOUND);
    }

    @Test
    void aSyntheticTrainerIsAnsweredOnlyThroughItsOwnersCurrentSandbox() {
        String owner = owner();
        SandboxPrincipal coach = persona(owner, SandboxPersona.TRAINER, "합성코치");
        String coachId = coach.getUser().getUserId();
        String synthetic = connect(coachId, persona(owner, SandboxPersona.MEMBER_1, "합성회원").getUser().getUserId());
        lesson(synthetic, MONDAY, "10:00", "11:00", "CONFIRMED");

        for (PrincipalDetails forged : List.of(new PrincipalDetails(coach.getUser()),
            new SandboxPrincipal(coach.getUser(), user("ADMIN", "다른소유자")), new SandboxPrincipal(coach.getUser(), null))) {
            login(forged);
            assertBothDenied(tools, coachId, synthetic, ErrorCode.ACCESS_DENIED);
        }

        login(coach);
        assertThat(tools.answer(coachId, synthetic, NEXT_MONDAY).rows()).hasSize(2);
        // 예약을 읽은 직후 소유자 권한이나 샌드박스 세대가 끝난다.
        for (String linkId : Arrays.asList(null, synthetic)) {
            assertDenied(() -> during(() -> jdbc.update(
                "UPDATE social_accounts SET provider_id = 'moved' WHERE user_id = ?", owner))
                .answer(coachId, linkId, NEXT_MONDAY), ErrorCode.ACCESS_DENIED);
            jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", OWNER_SUBJECT, owner);
        }
        assertDenied(() -> during(() -> jdbc.update(
            "UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", coachId))
            .answer(coachId, null, NEXT_MONDAY), ErrorCode.ACCESS_DENIED);
        assertBothDenied(tools, coachId, synthetic, ErrorCode.ACCESS_DENIED);
    }

    // ---------------------------------------------------------------- 쿼리 수, 플래그, 출력

    @Test
    void queriesDoNotGrowWithTheRoster() {
        lesson(link, MONDAY, "08:00", "09:00", "CONFIRMED");
        int one = rosterQueries();
        for (int i = 0; i < 4; i++) {
            lesson(connect(trainer, member("회원" + i)), MONDAY, 10 + i + ":00", 10 + i + ":30", "CONFIRMED");
        }
        assertThat(rosterQueries()).isEqualTo(one);
    }

    private int rosterQueries() {
        NamedParameterJdbcTemplate counted = spy(new NamedParameterJdbcTemplate(jdbc));
        MembershipService roster = mock(MembershipService.class, delegatesTo(memberships));
        TrainerLinks perLink = mock(TrainerLinks.class);
        build(roster, perLink, provider(PtAppointmentService.class, calendar), counted)
            .answer(trainer, null, NEXT_MONDAY);
        verify(roster, times(2)).members();
        verifyNoInteractions(perLink);
        return mockingDetails(counted).getInvocations().size();
    }

    /** 꺼졌거나 읽지 못하면 일정이 없다고 하지 않는다. */
    @Test
    void aDisabledOrFailingCalendarIsUnavailableInsteadOfEmpty() {
        lesson(link, MONDAY, "10:00", "11:00", "CONFIRMED");
        NamedParameterJdbcTemplate broken = mock(NamedParameterJdbcTemplate.class, call -> {
            throw new IllegalStateException(SECRET);
        });
        for (CoachDayTools target : List.of(
            build(memberships, links, provider(PtAppointmentService.class), new NamedParameterJdbcTemplate(jdbc)),
            build(memberships, links, provider(PtAppointmentService.class, calendar), broken))) {
            for (String linkId : Arrays.asList(null, link)) {
                CoachToolResult answer = target.answer(trainer, linkId, NEXT_MONDAY);
                assertThat(answer.answer()).contains("확인할 수 없어요").doesNotContain("SECRET", "일정이 없어요");
                assertThat(answer.rows()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void isNotRegisteredUnlessBothFlagsAreOn(boolean trainerEnabled, boolean helpEnabled) {
        new ApplicationContextRunner().withUserConfiguration(CoachDayTools.class)
            .withPropertyValues("fit.trainer.enabled=" + trainerEnabled, "fit.trainer.help.enabled=" + helpEnabled)
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachDayTools.class));
    }

    /** 이름은 한 줄로 다듬은 별칭만, 그것도 회원을 고르지 않았을 때의 목록에만 나온다. */
    @Test
    void noAnswerCarriesIdentifiersOrPrivateText() {
        String lesson = lesson(link, MONDAY, "10:00", "11:00", "CONFIRMED");
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", "김\u202E하\n나", member);
        assertThat(ask(null, NEXT_MONDAY).rows().getLast().value()).isEqualTo("김 하 나 · 확정");
        for (String linkId : Arrays.asList(null, link)) {
            for (String period : periods()) {
                CoachToolResult answer = ask(linkId, period);
                assertThat(answer.toString()).doesNotContain(trainer, member, link, lesson, "\u202E", "\n", "@");
                assertThat(answer.answer()).isNotBlank().doesNotContain("김");
                assertThat(answer.sources()).extracting(Source::path).containsExactly("/pt-calendar");
            }
        }
        assertThat(ask(link, NEXT_MONDAY).toString()).doesNotContain("김");
    }

    // ---------------------------------------------------------------- 묻기

    private CoachToolResult ask(String linkId, String period) {
        return tools.answer(trainer, linkId, period);
    }

    private CoachToolResult agenda(String linkId, String period) {
        return rosterTools.answer(trainer, linkId, "AGENDA", period);
    }

    /** 이번 주 월요일부터 다음 주 일요일까지 날짜순. */
    private static List<String> periods() {
        List<String> periods = new ArrayList<>();
        for (String week : List.of("THIS_WEEK_", "NEXT_WEEK_")) SUFFIXES.forEach(suffix -> periods.add(week + suffix));
        return periods;
    }

    private static void assertDenied(ThrowingCallable question, ErrorCode code) {
        assertThatThrownBy(question).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    private static void assertBothDenied(CoachDayTools target, String trainerId, String linkId, ErrorCode code) {
        assertDenied(() -> target.answer(trainerId, null, NEXT_MONDAY), code);
        assertDenied(() -> target.answer(trainerId, linkId, NEXT_MONDAY), code);
    }

    /** 예약을 읽은 직후에 change 가 커밋된다. */
    private CoachDayTools during(Runnable change) {
        return build(memberships, links, provider(PtAppointmentService.class, calendar),
            new NamedParameterJdbcTemplate(jdbc) {
                @Override
                public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
                    List<T> rows = super.query(sql, params, mapper);
                    if (sql.contains("trainer_pt_appointments")) change.run();
                    return rows;
                }
            });
    }

    private CoachDayTools build(MembershipService roster, TrainerLinks linkSource,
                                ObjectProvider<PtAppointmentService> pt, NamedParameterJdbcTemplate reader) {
        CoachRosterTools built = new CoachRosterTools(securityUtils, access, linkSource, consent, roster, pt,
            provider(PtSessionService.class), reader, false);
        ReflectionTestUtils.setField(built, "clock", clock("2026-12-30T12:00"));
        return new CoachDayTools(built);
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
        ReflectionTestUtils.setField(rosterTools, "clock", clock(koreanTime));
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
        return userId;
    }

    /** 설정된 카카오 계정이 연결된 관리자. 앞 테스트의 소유자는 이 계정을 잃는다. */
    private String owner() {
        String userId = user("ADMIN", "소유자");
        jdbc.update("DELETE FROM social_accounts WHERE provider_id IN (?, 'moved')", OWNER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            UUID.randomUUID().toString(), userId, OWNER_SUBJECT);
        return userId;
    }

    private SandboxPrincipal persona(String owner, SandboxPersona key, String nickname) {
        String userId = key == SandboxPersona.TRAINER ? user("TRAINER", nickname) : member(nickname);
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?", owner,
            key.name(), userId);
        return new SandboxPrincipal(users.findById(userId).orElseThrow(), owner);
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

    private void revoke(String change, String memberId, String linkId) {
        switch (change) {
            case "DISCONNECTED" -> disconnect(linkId);
            case "SERVICE_WITHDRAWN" -> privacy.withdraw(memberId, ConsentPurpose.SERVICE);
            case "SERVICE_RENEWED" -> {
                privacy.withdraw(memberId, ConsentPurpose.SERVICE);
                privacy.grant(memberId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
            }
            default -> {
                // 정지와 복구는 모두 epoch 를 올린다.
                jdbc.update("UPDATE user_profiles SET status = 'BANNED', access_epoch = access_epoch + 1"
                    + " WHERE user_id = ?", memberId);
                if (change.equals("MEMBER_RESTORED")) {
                    jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', access_epoch = access_epoch + 1"
                        + " WHERE user_id = ?", memberId);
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
}
