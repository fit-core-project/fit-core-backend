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

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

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
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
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
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 승인, 연결, 동의, 공유, 샌드박스는 모두 실제 빈과 H2 를 쓴다. 시계는 KST 2026-12-30(수) 12:00 으로 고정한다. 모두 합성
 * 자료다.
 * <br>H2 는 MariaDB 의 콜레이션 차이를 재현하지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    // 정리 작업이 닫은 것을 조회가 막은 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachRankingToolsTest.OWNER_SUBJECT})
@ActiveProfiles("test")
class CoachRankingToolsTest {
    static final String OWNER_SUBJECT = "synthetic-ranking-owner";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String SECRET = "SECRET-무릎통증";
    private static final String LOW = "LOW_ATTENDANCE";
    private static final String PLATEAU = "ROSTER_PLATEAU";
    private static final List<String> TOPICS = List.of(LOW, PLATEAU);
    private static final List<String> PERIODS =
        List.of("TODAY", "THIS_WEEK", "THIS_MONTH", "LAST_MONTH", "LAST_14_DAYS", "LAST_3_MONTHS");
    private static final String BENCH = "30";
    private static final String SQUAT = "98";
    private static final String STALLED = "80 85 85 85 85";

    @Autowired
    private CoachRankingTools tools;
    @Autowired
    private CoachRosterTools rosterTools;
    @Autowired
    private CoachHealthTools healthTools;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @Autowired
    private SecurityUtils securityUtils;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private MembershipService memberships;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private PtAppointmentService calendar;
    @Autowired
    private PtSessionService sessions;

    private final AtomicLong ledger = new AtomicLong();
    private String trainer;
    private Linked first;

    private record Linked(String member, String link) {
    }

    @BeforeEach
    void setUp() {
        at("2026-12-30T12:00");
        trainer = user("TRAINER", "코치");
        first = join("김하나");
        login(trainer);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 출석률

    /** 셋 다 반올림하면 43% 지만 10/23 은 3/7 보다 높다. */
    @Test
    void theLowestExactRateWinsAndEveryTieIsShownWithItsDenominator() {
        Linked tied = join("박두리");
        Linked near = join("최세리");
        Linked high = join("정네리");
        Linked none = join("기록없음");
        attend(first, 3, 4);
        attend(tied, 6, 8);
        attend(near, 10, 13);
        attend(high, 5, 1);
        lesson(high, "2026-12-29", "10:00", "11:00", "CONFIRMED");
        // 취소, 거절, 제안, 아직 끝나지 않은 수업은 기록하지 않은 수업이 아니다.
        lesson(none, "2026-12-28", "10:00", "11:00", "CANCELLED");
        lesson(none, "2026-12-28", "11:00", "12:00", "DECLINED");
        lesson(none, "2026-12-28", "12:00", "13:00", "PENDING");
        lesson(none, "2026-12-30", "11:30", "12:01", "CONFIRMED");

        CoachToolResult answer = ask(LOW, "THIS_MONTH");

        assertThat(answer.rows()).containsExactlyInAnyOrder(new Row("기간", "2026-12-01 ~ 2026-12-30"),
            new Row("김하나", "출석률 43% · 완료 3회 / 기록 7회"), new Row("박두리", "출석률 43% · 완료 6회 / 기록 14회"),
            new Row("비교한 회원", "4명 / 연결된 회원 5명"), new Row("출석 기록이 없어 뺀 회원", "1명"),
            new Row("결과 미기록 수업", "1회"));
        assertThat(answer.answer()).contains("가장 낮은 회원은 43%인 2명", "기록이 없는 회원 1명은 비교하지 않았어요",
            "결과를 기록하지 않은 수업이 1회 있어").doesNotContain("김하나", "박두리", "기록없음");
        assertThat(answer.sources()).extracting(Source::path).containsExactly("/pt-calendar", "/trainer/members");
        assertThat(answer.suggestions()).isNotEmpty();
    }

    /** 같은 기준인지는 한 회원의 출석 답과 견준다. 정정, KST 자정, 늦게 한 기록, 끝나지 않은 수업을 모두 섞는다. */
    @Test
    void theCountsMatchTheSingleMemberAttendanceAnswerInEveryPeriod() {
        outcome(first, "COMPLETED", lesson(first, "2026-12-01", "00:00", "00:30", "CONFIRMED"), "2026-12-01T00:30");
        outcome(first, "NO_SHOW", lesson(first, "2026-12-20", "10:00", "11:00", "CONFIRMED"), "2026-12-20T11:00");
        String corrected = lesson(first, "2026-12-29", "10:00", "11:00", "CONFIRMED");
        reverse(first, outcome(first, "NO_SHOW", corrected, "2026-12-29T11:00"), corrected);
        outcome(first, "COMPLETED", lesson(first, "2026-12-30", "08:00", "09:00", "CONFIRMED"), "2026-12-30T09:00");
        lesson(first, "2026-12-30", "11:30", "12:01", "CONFIRMED");
        outcome(first, "NO_SHOW", lesson(first, "2026-11-30", "23:00", "23:59", "CONFIRMED"), "2026-11-30T23:59");
        lesson(first, "2026-10-01", "10:00", "11:00", "CONFIRMED");
        lesson(first, "2026-09-30", "10:00", "11:00", "CONFIRMED");

        List<String> found = new ArrayList<>();
        for (String period : PERIODS) {
            CoachToolResult one = rosterTools.answer(trainer, first.link(), "ATTENDANCE", period);
            int completed = count(row(one, "완료"));
            int recorded = completed + count(row(one, "불참"));
            int unrecorded = count(row(one, "결과 미기록"));
            CoachToolResult all = ask(LOW, period);
            assertThat(row(all, "기간")).as(period).isEqualTo(row(one, "기간"));
            assertThat(row(all, "김하나")).as(period).isEqualTo("출석률 " + row(one, "출석률 (기록한 수업 기준)") + " · 완료 "
                + completed + "회 / 기록 " + recorded + "회" + (unrecorded > 0 ? " · 결과 미기록 " + unrecorded + "회" : ""));
            assertThat(all.answer()).as(period).contains("1명뿐이라 다른 회원과 비교하지 못했어요");
            found.add(completed + "/" + recorded + "+" + unrecorded);
        }
        assertThat(found).containsExactly("1/1+0", "1/1+1", "2/3+1", "0/1+0", "1/2+1", "2/4+2");
    }

    /** 기록하지 않은 것은 불참도 0% 도 아니다. */
    @Test
    void withoutAnyOutcomeNobodyIsCalledLow() {
        lesson(first, "2026-12-29", "10:00", "11:00", "CONFIRMED");
        CoachToolResult answer = ask(LOW, "THIS_WEEK");
        assertThat(answer.answer()).contains("비교할 수 없어요", "0%라는 뜻은 아니에요", "1회 있어");
        assertThat(answer.rows()).containsExactly(new Row("기간", "2026-12-28 ~ 2026-12-30"),
            new Row("비교한 회원", "0명 / 연결된 회원 1명"), new Row("출석 기록이 없어 뺀 회원", "1명"), new Row("결과 미기록 수업", "1회"));
        assertThat(answer.toString()).doesNotContain("김하나");
    }

    @Test
    void whenEveryoneIsEqualNobodyIsSingledOutAndALongListIsCut() {
        attend(first, 2, 0);
        for (int i = 0; i < CoachRosterTools.MAX_ROWS; i++) attend(join("회원" + i), 1, 0);
        CoachToolResult answer = ask(LOW, "THIS_MONTH");
        assertThat(answer.answer()).contains("31명의 PT 출석률이 모두 100%로 같아요", "30명만").doesNotContain("가장 낮은");
        assertThat(answer.rows()).filteredOn(row -> row.value().startsWith("출석률")).hasSize(CoachRosterTools.MAX_ROWS);
        assertThat(row(answer, "비교한 회원")).isEqualTo("31명 / 연결된 회원 31명");
    }

    @Test
    void anotherTrainersMemberAnEndedLinkAndARowNamingSomeoneElseAreNeverCounted() {
        attend(first, 3, 1);
        attend(connect(user("TRAINER", "다른코치"), member("남의회원")), 0, 3);
        Linked ended = join("끝난회원");
        attend(ended, 0, 3);
        disconnect(ended);
        Linked mixed = join("섞인회원");
        attend(mixed, 0, 3);
        lesson(mixed, "2026-12-29", "20:00", "21:00", "CONFIRMED");
        String stranger = member("모르는회원");
        jdbc.update("UPDATE trainer_pt_session_events SET member_id = ? WHERE link_id = ?", stranger, mixed.link());
        jdbc.update("UPDATE trainer_pt_appointments SET member_id = ? WHERE link_id = ?", stranger, mixed.link());

        CoachToolResult answer = ask(LOW, "THIS_MONTH");

        assertThat(answer.rows()).containsExactly(new Row("기간", "2026-12-01 ~ 2026-12-30"),
            new Row("김하나", "출석률 75% · 완료 3회 / 기록 4회"), new Row("비교한 회원", "1명 / 연결된 회원 2명"),
            new Row("출석 기록이 없어 뺀 회원", "1명"));
    }

    // ---------------------------------------------------------------- 정체

    @Test
    void onlySharedStallsAreNamedAndTheOthersAreCounted() {
        series(first, BENCH, "2026-11-10", STALLED);
        series(first, SQUAT, "2026-11-10", "100 105 110 115 120");
        Linked squat = join("박두리");
        series(squat, SQUAT, "2026-10-06", "100 100 100 100 100 100");
        series(join("오르는회원"), BENCH, "2026-11-10", "80 82.5 85 87.5 90");
        series(join("내리는회원"), BENCH, "2026-11-10", "90 87.5 85 82.5 80");
        series(join("짧은회원"), BENCH, "2026-12-08", "80 80 80 80");
        grantSharing(join("빈회원"));
        // 공유하지 않은 회원은 정체로 보일 기록이 있어도 알 수 없으므로 이름 없이 수만 알린다.
        Linked closed = join("비공유회원");
        for (int week = 0; week < 6; week++) {
            workout(closed.member(), LocalDate.of(2026, 11, 10).plusWeeks(week), set(BENCH, "working", "80", 5));
        }

        CoachToolResult answer = ask(PLATEAU, "LAST_3_MONTHS");

        assertThat(answer.rows()).containsExactlyInAnyOrder(new Row("기간", "2026-10-01 ~ 2026-12-30"),
            new Row("김하나", "바벨 벤치프레스 최고 85kg × 5회(2026-11-17) 뒤 21일 동안 3번 운동"),
            new Row("박두리", "백 스쿼트 최고 100kg × 5회(2026-10-06) 뒤 35일 동안 5번 운동"),
            new Row("판단한 회원", "4명 / 연결된 회원 7명"), new Row("기록이 부족해 판단하지 않은 회원", "2명"),
            new Row("공유하지 않아 확인할 수 없는 회원", "1명"));
        assertThat(answer.answer()).contains("정체로 볼 수 있는 회원은 2명", "원인은 이 기록만으로 알 수 없어요", "공유한 기록만",
            "부족한 회원 2명", "확인할 수 없는 회원 1명").doesNotContain("김하나", "부상", "통증");
        assertThat(answer.toString()).doesNotContain("오르는회원", "내리는회원", "짧은회원", "빈회원", "비공유회원", "SECRET");
        assertThat(answer.sources()).extracting(Source::path).containsExactly("/trainer/shares", "/trainer/members");
    }

    /** 명단에 오르는지가 한 회원의 벤치 정체 답과 어긋나면 안 된다. */
    @ParameterizedTest
    @CsvSource({"80 85 85 85 85,true", "80 85 82.5 85 82.5,true", "80 82.5 85 87.5 90,false", "90 87.5 85 82.5 80,false",
        "80 81 180 85 87.5 90 92.5,false", "80 80 80 80,false", "80 80 80 90 80,false", "80 80 82.5 80 80 80,true",
        "85 80 80 80 80 80,true", "100 100 98 98 98 98,true", "100 100 97.5 97.5 97.5 97.5,false"})
    void theRosterAgreesWithTheSingleMemberPlateauAnswer(String weights, boolean stalled) {
        series(first, BENCH, "2026-11-10", weights);
        assertThat(healthTools.answer(trainer, first.link(), "PLATEAU", "LAST_3_MONTHS").answer()
            .contains("기록상 정체로 볼 수 있어요")).isEqualTo(stalled);
        assertThat(ask(PLATEAU, "LAST_3_MONTHS").rows().stream().anyMatch(row -> row.label().equals("김하나")))
            .isEqualTo(stalled);
    }

    /** 무게가 같아도 횟수가 늘면 새 기록이다. */
    @Test
    void moreRepsAtTheSameWeightIsProgress() {
        for (int week = 0; week < 6; week++) {
            share(first, workout(first.member(), LocalDate.of(2026, 11, 10).plusWeeks(week), set(BENCH, "working", "80", 5 + week)));
        }
        assertThat(ask(PLATEAU, "LAST_3_MONTHS").answer()).contains("회원은 0명");
    }

    /** 덤벨, 머신, 맨몸, 여러 기구로 할 수 있는 종목은 같은 kg 인지 알 수 없다. 직접 입력한 운동은 무엇인지 알 수 없다. */
    @ParameterizedTest
    @CsvSource({"34", "37", "40", "46", "47", "7", "72", "8", "custom-1", "999999"})
    void aLiftWithoutAKnownUnitAndEquipmentIsNeverJudged(String exerciseId) {
        series(first, exerciseId, "2026-11-10", STALLED);
        CoachToolResult answer = ask(PLATEAU, "LAST_3_MONTHS");
        assertThat(answer.answer()).contains("판단할 수 있는 회원이 없어요", "없다는 뜻은 아니에요");
        assertThat(row(answer, "기록이 부족해 판단하지 않은 회원")).isEqualTo("1명");
        assertThat(answer.toString()).doesNotContain("김하나", "SECRET");
    }

    /** 변형은 섞지 않고, 카탈로그에 같은 이름으로 두 번 있는 종목은 하나다. 번호 없이 이름만 같아도 그 종목이다. */
    @Test
    void liftsAreJoinedByTheirCatalogNameAndVariantsStayApart() {
        LocalDate day = LocalDate.of(2026, 11, 10);
        for (int week = 0; week < 5; week++, day = day.plusWeeks(1)) {
            share(first, workout(first.member(), day,
                set(week % 2 == 0 ? BENCH : "31", "working", "80", 5),
                set(week % 2 == 0 ? "67" : "126", "working", "90", 8),
                new SetSpec("custom-7", "barbell row", "working", "weightReps", "60", 8),
                new SetSpec("custom-9", SECRET, "working", "weightReps", "60", 8)));
        }
        assertThat(row(ask(PLATEAU, "LAST_3_MONTHS"), "김하나")).isEqualTo(
            "루마니안 데드리프트 최고 90kg × 8회(2026-11-10) 뒤 28일 동안 4번 운동"
                + " / 바벨 로우 최고 60kg × 8회(2026-11-10) 뒤 28일 동안 4번 운동");
    }

    /** 준비, 드롭, 보조 세트는 최고 기록이 아니고, 무게가 없거나 횟수로 적지 않은 날은 0kg 이 아니라 모르는 날이다. */
    @Test
    void onlyWeighedWorkingSetsCountAndMissingIsNotZero() {
        series(first, BENCH, "2026-11-10", STALLED);
        LocalDate later = LocalDate.of(2026, 12, 15);
        share(first, workout(first.member(), later, set(BENCH, "warmup", "200", 5), set(BENCH, "drop", "200", 5),
            set(BENCH, "assisted", "200", 5)));
        share(first, workout(first.member(), later.plusDays(1), set(BENCH, "working", null, 5)));
        share(first, workout(first.member(), later.plusDays(2), set(BENCH, "working", "0", 5), set(BENCH, "working", "900", 5),
            new SetSpec(BENCH, SECRET, "working", "timed", "200", 40)));

        assertThat(row(ask(PLATEAU, "LAST_3_MONTHS"), "김하나"))
            .isEqualTo("바벨 벤치프레스 최고 85kg × 5회(2026-11-17) 뒤 21일 동안 3번 운동, 무게를 알 수 없는 2일 제외");
    }

    /** 21일을 넘지 않는 기간은 건강 기록을 읽지도 않는다. */
    @ParameterizedTest
    @CsvSource({"2026-12-30T12:00,TODAY", "2026-12-30T12:00,THIS_WEEK", "2026-12-30T12:00,LAST_14_DAYS",
        "2026-12-21T23:59,THIS_MONTH"})
    void aPeriodTooShortForAPlateauReadsNoRecords(String now, String period) {
        MembershipService roster = mock(MembershipService.class);
        NamedParameterJdbcTemplate reader = mock(NamedParameterJdbcTemplate.class);
        CoachToolResult answer = build(roster, reader, true, true, now).answer(trainer, PLATEAU, period);
        assertThat(answer.answer()).contains("판단할 수 없어요", "최근 3개월");
        assertThat(answer.rows()).extracting(Row::label).containsExactly("기간");
        verifyNoInteractions(roster, reader);
    }

    // ---------------------------------------------------------------- 공유한 것만

    @Test
    void anUnsharedWorkoutNeverChangesAnyAnswer() {
        series(first, BENCH, "2026-11-10", STALLED);
        List<CoachToolResult> before = everyAnswer();
        workout(first.member(), LocalDate.of(2026, 12, 20), set(BENCH, "working", "120", 5));
        workout(first.member(), LocalDate.of(2026, 11, 20), set(SQUAT, "working", "120", 5));
        assertThat(everyAnswer()).isEqualTo(before);
    }

    /** 만료, 중지, 승인한 뒤 달라진 원본은 쓰지 않는다. 읽기만 하므로 정리하지도 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"EXPIRED", "STOPPED", "SOURCE_CHANGED", "OTHERS_WORKOUT"})
    void aShareThatIsNoLongerWhatTheMemberApprovedIsNotUsed(String change) {
        List<String> shared = series(first, BENCH, "2026-11-10", STALLED);
        assertThat(ask(PLATEAU, "LAST_3_MONTHS").answer()).contains("회원은 1명");
        String share = shared.getFirst();
        switch (change) {
            case "EXPIRED" -> jdbc.update("UPDATE trainer_shares SET expires_at = '2026-12-30 03:00:00' WHERE share_id = ?",
                share);
            case "STOPPED" -> shares.revoke(first.member(), share);
            case "SOURCE_CHANGED" -> jdbc.update("UPDATE workout_sets SET weight_kg = 81 WHERE workout_session_id ="
                + " (SELECT item_id FROM trainer_shares WHERE share_id = ?)", share);
            default -> jdbc.update("UPDATE trainer_shares SET item_id = ? WHERE share_id = ?",
                workout(member("모르는회원"), LocalDate.of(2026, 11, 10), set(BENCH, "working", "80", 5)), share);
        }
        List<LocalDateTime> ended = endedAt(shared);

        CoachToolResult answer = ask(PLATEAU, "LAST_3_MONTHS");

        assertThat(row(answer, "기록이 부족해 판단하지 않은 회원")).isEqualTo("1명");
        assertThat(answer.toString()).doesNotContain("김하나");
        assertThat(endedAt(shared)).isEqualTo(ended);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SENSITIVE_WITHDRAWN", "SENSITIVE_RENEWED", "GENERATION_ONLY", "SHARING_WITHDRAWN", "OLD_NOTICE",
        "OTHER_MEMBER", "OLD_TRAINER_EPOCH"})
    void aBrokenSharingConsentClosesTheRecordsButNotTheAttendance(String change) {
        series(first, BENCH, "2026-11-10", STALLED);
        attend(first, 1, 1);
        switch (change) {
            case "SENSITIVE_WITHDRAWN" -> privacy.withdraw(first.member(), ConsentPurpose.SENSITIVE);
            case "SENSITIVE_RENEWED" -> renewSensitive(first);
            // 공유 동의를 끝내는 이벤트를 놓쳤더라도 세대로 막는다.
            case "GENERATION_ONLY" -> jdbc.update("UPDATE trainer_privacy_consents SET generation = generation + 1"
                + " WHERE user_id = ? AND purpose = 'SENSITIVE'", first.member());
            case "SHARING_WITHDRAWN" -> shares.withdraw(first.member(), first.link());
            case "OLD_NOTICE" -> jdbc.update("UPDATE trainer_share_consents SET notice_version = 'old' WHERE link_id = ?",
                first.link());
            case "OTHER_MEMBER" -> jdbc.update("UPDATE trainer_share_consents SET member_id = ? WHERE link_id = ?",
                member("모르는회원"), first.link());
            default -> jdbc.update("UPDATE trainer_share_consents SET trainer_epoch = trainer_epoch + 1 WHERE link_id = ?",
                first.link());
        }
        CoachToolResult answer = ask(PLATEAU, "LAST_3_MONTHS");
        assertThat(row(answer, "공유하지 않아 확인할 수 없는 회원")).isEqualTo("1명");
        assertThat(answer.toString()).doesNotContain("김하나", "85kg");
        // PT 출석은 건강정보가 아니므로 민감정보 동의나 기록 공유와 무관하다.
        assertThat(row(ask(LOW, "THIS_MONTH"), "김하나")).contains("50%");
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheLoggedInTrainerIsAnswered() {
        attend(first, 0, 2);
        series(first, BENCH, "2026-11-10", STALLED);
        String stranger = user("TRAINER", "다른코치");
        for (String topic : TOPICS) {
            login(stranger);
            assertDenied(() -> ask(topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
            assertThat(tools.answer(stranger, topic, "LAST_3_MONTHS").answer()).contains("연결된 회원이 없어요");
            login(first.member());
            assertThatThrownBy(() -> tools.answer(first.member(), topic, "LAST_3_MONTHS"))
                .isInstanceOf(AccountAccessException.class);
            SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
            assertDenied(() -> tools.answer(JwtFilter.DEMO_USER_ID, topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
            SecurityContextHolder.clearContext();
            assertDenied(() -> ask(topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
            assertDenied(() -> tools.answer(null, topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
        }
    }

    /** 합성 트레이너는 소유자의 지금 샌드박스 요청으로만 묻고, 경계를 넘는 연결은 저장돼 있어도 회원 수에도 들어가지 않는다. */
    @Test
    void theSandboxTrainerSeesOnlyTheOwnersSyntheticMembers() {
        Linked real = join("실제회원");
        for (Linked each : List.of(first, real)) {
            attend(each, 0, 2);
            series(each, BENCH, "2026-11-10", STALLED);
        }
        String owner = user("ADMIN", "소유자");
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", OWNER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            UUID.randomUUID().toString(), owner, OWNER_SUBJECT);
        sandbox(first.member(), owner, "MEMBER_1");

        // 실제 트레이너의 명단에서 합성 회원이 빠진다.
        for (String topic : TOPICS) {
            assertThat(ask(topic, "LAST_3_MONTHS").toString()).contains("실제회원", "연결된 회원 1명").doesNotContain("김하나");
        }

        sandbox(trainer, owner, "TRAINER");
        SandboxPrincipal issued = new SandboxPrincipal(users.findById(trainer).orElseThrow(), owner);
        for (String topic : TOPICS) {
            login(trainer);
            assertDenied(() -> ask(topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
            login(new SandboxPrincipal(users.findById(trainer).orElseThrow(), UUID.randomUUID().toString()));
            assertDenied(() -> ask(topic, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
            login(issued);
            assertThat(ask(topic, "LAST_3_MONTHS").toString()).contains("김하나", "연결된 회원 1명").doesNotContain("실제회원");
        }

        // 읽는 사이 소유자가 권한을 잃으면 이미 읽었어도 답하지 않는다.
        NamedParameterJdbcTemplate losing = after("trainer_pt_session_events", () -> jdbc.update(
            "UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", "moved-" + UUID.randomUUID(), owner));
        assertDenied(() -> build(memberships, losing).answer(trainer, LOW, "THIS_MONTH"), ErrorCode.ACCESS_DENIED);
        assertDenied(() -> ask(PLATEAU, "LAST_3_MONTHS"), ErrorCode.ACCESS_DENIED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SERVICE_WITHDRAWN", "SERVICE_RENEWED", "MEMBER_SUSPENDED", "MEMBER_RESTORED"})
    void aMemberWhoseAccessEndedIsGoneBeforeAndDuringTheReading(String change) {
        attend(join("남은회원"), 1, 1);
        for (String topic : TOPICS) {
            for (boolean whileReading : List.of(false, true)) {
                Linked leaving = join("떠난회원");
                attend(leaving, 0, 2);
                series(leaving, BENCH, "2026-11-10", STALLED);
                assertThat(ask(topic, "LAST_3_MONTHS").toString()).contains("떠난회원");
                Runnable end = () -> revoke(leaving, change);
                if (!whileReading) end.run();
                NamedParameterJdbcTemplate reader = whileReading
                    ? after(topic.equals(LOW) ? "trainer_pt_appointments" : "FROM workout_sets", end)
                    : new NamedParameterJdbcTemplate(jdbc);
                CoachToolResult answer = build(memberships, reader).answer(trainer, topic, "LAST_3_MONTHS");
                assertThat(answer.toString()).as(topic + whileReading).doesNotContain("떠난회원").contains("연결된 회원 2명");
            }
        }
    }

    /** 연결은 그대로지만 기록을 읽는 사이 공유나 동의만 끝난 경우. */
    @ParameterizedTest
    @ValueSource(strings = {"SHARE_STOPPED", "SHARING_WITHDRAWN", "SENSITIVE_RENEWED"})
    void aShareEndedWhileReadingIsLeftOutOfTheJudgement(String change) {
        List<String> shared = series(first, BENCH, "2026-11-10", STALLED);
        NamedParameterJdbcTemplate reader = after("FROM workout_sets", () -> {
            switch (change) {
                case "SHARE_STOPPED" -> shares.revoke(first.member(), shared.getLast());
                case "SHARING_WITHDRAWN" -> shares.withdraw(first.member(), first.link());
                default -> renewSensitive(first);
            }
        });
        CoachToolResult answer = build(memberships, reader).answer(trainer, PLATEAU, "LAST_3_MONTHS");
        assertThat(answer.toString()).doesNotContain("김하나", "85kg");
        assertThat(row(answer, change.equals("SHARE_STOPPED") ? "기록이 부족해 판단하지 않은 회원" : "공유하지 않아 확인할 수 없는 회원"))
            .isEqualTo("1명");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEMOTED", "SUSPENDED_AND_RESTORED"})
    void aTrainerWhoseAccessChangedWhileReadingGetsNothing(String change) {
        attend(first, 0, 2);
        String role = change.equals("DEMOTED") ? "MEMBER" : "TRAINER";
        NamedParameterJdbcTemplate reader = after("trainer_pt_session_events", () -> jdbc.update(
            "UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?", role, trainer));
        assertThatThrownBy(() -> build(memberships, reader).answer(trainer, LOW, "THIS_MONTH"))
            .isInstanceOf(change.equals("DEMOTED") ? AccountAccessException.class : BusinessException.class);
    }

    // ---------------------------------------------------------------- 입력, 플래그, 쿼리 수, 출력

    @Test
    void inputOutsideTheAllowlistIsRefusedWithoutEchoingIt() {
        for (String[] bad : new String[][] {{SECRET, "TODAY"}, {"low_attendance", "TODAY"}, {null, "TODAY"},
            {"ATTENDANCE", "TODAY"}, {"PLATEAU", "TODAY"}, {LOW, SECRET}, {LOW, null}, {LOW, "0"}, {LOW, "NEXT_WEEK"},
            {PLATEAU, "NEXT_WEEK"}}) {
            assertThatThrownBy(() -> ask(bad[0], bad[1])).isInstanceOfSatisfying(BusinessException.class, e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
                assertThat(String.valueOf(e.getMessage())).doesNotContain("SECRET");
            });
        }
    }

    @ParameterizedTest
    @CsvSource({"TODAY,2026-12-30,2026-12-30", "THIS_WEEK,2026-12-28,2026-12-30", "THIS_MONTH,2026-12-01,2026-12-30",
        "LAST_MONTH,2026-11-01,2026-11-30", "LAST_14_DAYS,2026-12-17,2026-12-30", "LAST_3_MONTHS,2026-10-01,2026-12-30"})
    void periodsAreInclusiveKoreanDatesUpToToday(String period, String from, String to) {
        for (String topic : TOPICS) assertThat(row(ask(topic, period), "기간")).isEqualTo(from + " ~ " + to);
    }

    /** 꺼졌거나 읽지 못하면 0 명이나 "없음"이 아니라 확인할 수 없다고 답한다. */
    @Test
    void aDisabledOrFailingSourceIsUnavailableInsteadOfZero() {
        attend(first, 0, 2);
        series(first, BENCH, "2026-11-10", STALLED);
        NamedParameterJdbcTemplate broken = mock(NamedParameterJdbcTemplate.class, call -> {
            throw new IllegalStateException(SECRET);
        });
        for (CoachRankingTools target : List.of(
            build(memberships, new NamedParameterJdbcTemplate(jdbc), false, false, "2026-12-30T12:00"),
            build(memberships, broken), build(memberships, after("FROM workout_sets", () -> {
                throw new IllegalStateException(SECRET);
            })), build(memberships, after("trainer_pt_appointments", () -> {
                throw new IllegalStateException(SECRET);
            })))) {
            List<CoachToolResult> answers = TOPICS.stream()
                .map(topic -> target.answer(trainer, topic, "LAST_3_MONTHS")).toList();
            assertThat(answers.toString()).doesNotContain("SECRET");
            assertThat(answers).anySatisfy(answer -> {
                assertThat(answer.answer()).contains("확인할 수 없");
                assertThat(answer.rows()).isEmpty();
            });
        }
        CoachRankingTools off = build(memberships, broken);
        for (String topic : TOPICS) assertThat(off.answer(trainer, topic, "LAST_3_MONTHS").rows()).isEmpty();
    }

    @Test
    void queriesDoNotGrowWithTheRoster() {
        attend(first, 1, 1);
        series(first, BENCH, "2026-11-10", STALLED);
        List<Integer> one = queries();
        for (int i = 0; i < 4; i++) {
            Linked more = join("회원" + i);
            attend(more, 1, 1);
            series(more, BENCH, "2026-11-10", STALLED);
        }
        assertThat(queries()).isEqualTo(one);
    }

    private List<Integer> queries() {
        return TOPICS.stream().map(topic -> {
            NamedParameterJdbcTemplate counted = spy(new NamedParameterJdbcTemplate(jdbc));
            MembershipService roster = mock(MembershipService.class, delegatesTo(memberships));
            build(roster, counted).answer(trainer, topic, "LAST_3_MONTHS");
            verify(roster, times(2)).members();
            return mockingDetails(counted).getInvocations().size();
        }).toList();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void isNotRegisteredUnlessBothFlagsAreOn(boolean trainerEnabled, boolean helpEnabled) {
        new ApplicationContextRunner().withUserConfiguration(CoachRankingTools.class)
            .withPropertyValues("fit.trainer.enabled=" + trainerEnabled, "fit.trainer.help.enabled=" + helpEnabled)
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachRankingTools.class));
    }

    @Test
    void noAnswerCarriesIdentifiersPrivateTextOrExternalPaths() {
        attend(first, 0, 2);
        List<String> shared = series(first, BENCH, "2026-11-10", STALLED);
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", "김\u202E하\n나", first.member());

        for (CoachToolResult answer : everyAnswer()) {
            assertThat(answer.toString()).doesNotContain("SECRET", trainer, first.member(), first.link(), "\u202E", "\n")
                .doesNotContain(shared).doesNotContainPattern("[0-9a-f]{8}-[0-9a-f]{4}-");
            assertThat(answer.answer()).isNotBlank().doesNotContain("김");
            assertThat(answer.sources()).isNotEmpty().extracting(Source::path)
                .allMatch(List.of("/pt-calendar", "/trainer/members", "/trainer/shares")::contains);
            assertThat(answer.suggestions()).isNotEmpty();
        }
        assertThat(ask(LOW, "THIS_MONTH").rows()).extracting(Row::label).contains("김 하 나");
    }

    // ---------------------------------------------------------------- 묻기

    private CoachToolResult ask(String topic, String period) {
        return tools.answer(trainer, topic, period);
    }

    private List<CoachToolResult> everyAnswer() {
        List<CoachToolResult> answers = new ArrayList<>();
        for (String topic : TOPICS) {
            for (String period : PERIODS) answers.add(ask(topic, period));
        }
        return answers;
    }

    private static String row(CoachToolResult answer, String label) {
        return answer.rows().stream().filter(row -> row.label().equals(label)).findFirst()
            .orElseThrow(() -> new AssertionError("No " + label + " in " + answer)).value();
    }

    private static int count(String value) {
        return Integer.parseInt(value.replace("회", ""));
    }

    private static void assertDenied(Runnable question, ErrorCode code) {
        assertThatThrownBy(question::run).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    private CoachRankingTools build(MembershipService roster, NamedParameterJdbcTemplate reader) {
        return build(roster, reader, true, true, "2026-12-30T12:00");
    }

    private CoachRankingTools build(MembershipService roster, NamedParameterJdbcTemplate reader, boolean pt, boolean sharing,
                                    String now) {
        CoachRankingTools built = new CoachRankingTools(securityUtils, access, roster,
            pt ? provider(PtAppointmentService.class, calendar) : provider(PtAppointmentService.class),
            pt ? provider(PtSessionService.class, sessions) : provider(PtSessionService.class), reader, sharing);
        ReflectionTestUtils.setField(built, "clock", clock(now));
        return built;
    }

    /** table 을 처음 읽은 직후에 action 이 커밋된다. */
    private NamedParameterJdbcTemplate after(String table, Runnable action) {
        boolean[] done = {false};
        return new NamedParameterJdbcTemplate(jdbc) {
            @Override
            public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
                List<T> rows = super.query(sql, params, mapper);
                if (!done[0] && sql.contains(table)) {
                    done[0] = true;
                    action.run();
                }
                return rows;
            }
        };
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
        for (Object target : List.of(tools, rosterTools, healthTools)) {
            ReflectionTestUtils.setField(target, "clock", clock(koreanTime));
        }
    }

    // ---------------------------------------------------------------- 회원과 연결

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

    private Linked join(String nickname) {
        return connect(trainer, member(nickname));
    }

    private Linked connect(String trainerId, String memberId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, active_marker,"
                + " created_at) VALUES (?, ?, ?, ?, ?, 1, '2026-10-01 00:00:00')",
            id, trainerId, memberId, access.epoch(trainerId), access.epoch(memberId));
        ApprovedLinkFixture.approve(jdbc, id);
        return new Linked(memberId, id);
    }

    private void disconnect(Linked linked) {
        jdbc.update("UPDATE trainer_links SET revoked_at = '2026-12-30 03:00:00', active_marker = NULL WHERE link_id = ?",
            linked.link());
    }

    private void sandbox(String userId, String owner, String persona) {
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?", owner, persona,
            userId);
    }

    private void renewSensitive(Linked linked) {
        privacy.withdraw(linked.member(), ConsentPurpose.SENSITIVE);
        privacy.grant(linked.member(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
    }

    private void revoke(Linked linked, String change) {
        switch (change) {
            case "DISCONNECTED" -> disconnect(linked);
            case "SERVICE_WITHDRAWN" -> privacy.withdraw(linked.member(), ConsentPurpose.SERVICE);
            case "SERVICE_RENEWED" -> {
                privacy.withdraw(linked.member(), ConsentPurpose.SERVICE);
                privacy.grant(linked.member(), ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
                privacy.grant(linked.member(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            }
            default -> {
                // 정지와 복구는 모두 epoch 를 올린다.
                jdbc.update("UPDATE user_profiles SET status = 'BANNED', access_epoch = access_epoch + 1 WHERE user_id = ?",
                    linked.member());
                if (change.equals("MEMBER_RESTORED")) {
                    jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', access_epoch = access_epoch + 1"
                        + " WHERE user_id = ?", linked.member());
                }
            }
        }
    }

    // ---------------------------------------------------------------- PT

    /** 12월 1일부터 하루에 한 번. 완료가 먼저다. */
    private void attend(Linked linked, int completed, int absent) {
        for (int i = 0; i < completed + absent; i++) {
            String date = LocalDate.of(2026, 12, 1).plusDays(i).toString();
            outcome(linked, i < completed ? "COMPLETED" : "NO_SHOW", lesson(linked, date, "09:00", "10:00", "CONFIRMED"),
                date + "T10:00");
        }
    }

    private String lesson(Linked linked, String date, String start, String end, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id, appointment_date,"
                + " start_time, end_time, status, version, created_at, updated_at) SELECT ?, link_id, trainer_id, member_id,"
                + " ?, ?, ?, ?, 1, '2026-10-01 00:00:00', '2026-10-01 00:00:00' FROM trainer_links WHERE link_id = ?",
            id, LocalDate.parse(date), LocalTime.parse(start), LocalTime.parse(end), status, linked.link());
        return id;
    }

    private String outcome(Linked linked, String kind, String lessonId, String endedAt) {
        return event(linked, kind, 1, lessonId, endedAt, null);
    }

    private void reverse(Linked linked, String eventId, String lessonId) {
        event(linked, "REVERSAL", -1, lessonId, null, eventId);
    }

    /** 기록한 시각은 늘 12월 30일이다. 출석은 수업이 끝난 날로 세어야 한다. */
    private String event(Linked linked, String kind, int quantity, String lessonId, String endedAt, String reverses) {
        String id = UUID.randomUUID().toString();
        LocalDateTime ended = endedAt == null ? null : LocalDateTime.ofInstant(
            LocalDateTime.parse(endedAt).atZone(KST).toInstant(), ZoneOffset.UTC);
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at, reverses_id,"
                + " reason, created_at) SELECT ?, link_id, ?, ?, member_id, trainer_id, ?, ?, 0, ?, ?, ?, ?, ?,"
                + " '2026-12-30 02:00:00' FROM trainer_links WHERE link_id = ?",
            id, ledger.incrementAndGet(), UUID.randomUUID().toString(), kind, quantity, lessonId, ended == null ? null : 1L,
            ended, reverses, reverses == null ? null : "ENTRY_ERROR", linked.link());
        return id;
    }

    // ---------------------------------------------------------------- 운동과 공유

    private record SetSpec(String exerciseId, String name, String type, String mode, String weight, int reps) {
    }

    /** 저장된 이름은 자유 입력이라 답에 나오면 안 된다. */
    private static SetSpec set(String exerciseId, String type, String weight, int reps) {
        return new SetSpec(exerciseId, SECRET, type, "weightReps", weight, reps);
    }

    private String workout(String memberId, LocalDate date, SetSpec... sets) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, memberId, date, SECRET, SECRET);
        for (int i = 0; i < sets.length; i++) {
            jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                    + " exercise_name_snapshot, set_index, set_type, tracking_mode, weight_kg, reps, rest_sec, set_note)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 90, ?)", UUID.randomUUID().toString(), id, i / 2 + 1,
                sets[i].exerciseId(), sets[i].name(), i + 1, sets[i].type(), sets[i].mode(),
                sets[i].weight() == null ? null : new BigDecimal(sets[i].weight()), sets[i].reps(), SECRET);
        }
        return id;
    }

    /** 매주 한 번씩 한 종목을 하고 모두 공유한다. */
    private List<String> series(Linked linked, String exerciseId, String from, String weights) {
        List<String> shared = new ArrayList<>();
        LocalDate date = LocalDate.parse(from);
        for (String weight : weights.split(" ")) {
            shared.add(share(linked, workout(linked.member(), date, set(exerciseId, "working", weight, 5))));
            date = date.plusWeeks(1);
        }
        return shared;
    }

    private void grantSharing(Linked linked) {
        shares.grant(linked.member(), linked.link(),
            new ConsentRequest(shares.consent(linked.member(), linked.link()).noticeVersion(), true));
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인을 실제 서비스로 거친다. 기한만 고정한 시계보다 늦춘다. */
    private String share(Linked linked, String workoutId) {
        grantSharing(linked);
        var preview = shares.preview(linked.member(), new PreviewRequest(linked.link(), ShareItemType.WORKOUT, workoutId));
        String shareId = shares.create(linked.member(), new CreateRequest(linked.link(), ShareItemType.WORKOUT, workoutId,
            preview.previewHash(), preview.noticeVersion(), true)).shareId();
        jdbc.update("UPDATE trainer_shares SET expires_at = '2099-01-01 00:00:00' WHERE share_id = ?", shareId);
        return shareId;
    }

    private List<LocalDateTime> endedAt(List<String> shareIds) {
        List<LocalDateTime> ended = new ArrayList<>();
        shareIds.forEach(id -> ended.add(jdbc.queryForObject("SELECT ended_at FROM trainer_shares WHERE share_id = ?",
            LocalDateTime.class, id)));
        return ended;
    }
}
