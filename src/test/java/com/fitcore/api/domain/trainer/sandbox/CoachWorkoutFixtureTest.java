package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import jakarta.validation.Validator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.inquiry.CoachHealthTools;
import com.fitcore.api.domain.trainer.inquiry.CoachRosterTools;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sandbox.CoachFixture.Member;
import com.fitcore.api.domain.trainer.sandbox.CoachWorkoutFixture.Workout;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.workout.request.WorkoutSessionRequest;
import com.fitcore.api.domain.workout.request.WorkoutSetRequest;
import com.fitcore.api.domain.workout.response.PrResponse;
import com.fitcore.api.domain.workout.response.WorkoutSessionResponse;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 실제 서비스와 H2 로 확인한다. V36 전에는 합성 회원이 둘뿐이라 상황 열 가지를 두 명씩 나눠 넣는다. 모두 합성 자료이고,
 * 기준일은 KST 2026-12-29(화)로 고정한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.help.enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachWorkoutFixtureTest.SUBJECT})
@ActiveProfiles("test")
class CoachWorkoutFixtureTest {
    static final String SUBJECT = "synthetic-workout-fixture-owner";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate BASE = LocalDate.of(2026, 12, 29);

    @Autowired private CoachWorkoutFixture fixture;
    @Autowired private OwnerSandboxService sandbox;
    @Autowired private MasterBootstrapService bootstrap;
    @Autowired private PrivacyConsentService consents;
    @Autowired private TrainerShareService shares;
    @Autowired private CoachHealthTools health;
    @Autowired private CoachRosterTools roster;
    @Autowired private WorkoutSessionService workouts;
    @Autowired private UserRepository users;
    @Autowired private SocialAccountRepository socialAccounts;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private Validator validator;

    private String ownerId;
    private String trainerId;

    /** 테스트마다 새 소유자와 새 샌드박스다. */
    @BeforeEach
    void openSandbox() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", SUBJECT);
        UserProfileEntity owner = users.saveAndFlush(
            UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build());
        ownerId = owner.getUserId();
        SocialAccountEntity login = socialAccounts.saveAndFlush(
            SocialAccountEntity.builder().user(owner).provider("kakao").providerId(SUBJECT).build());
        bootstrap.onVerifiedLogin(login);
        sandbox.create(login(new PrincipalDetails(users.findById(ownerId).orElseThrow(), null, login.getId())));
        trainerId = sandbox.principal(ownerId, SandboxPersona.TRAINER).getUser().getUserId();
        today(BASE);
    }

    @AfterEach
    void logOut() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 트레이너가 보는 값

    private record Expected(String trend, String plateau, int days14, int days90, List<Row> bench) {
    }

    private static final Map<Integer, Expected> EXPECTED = Map.of(
        1, new Expected("오르는 흐름이에요", "정체로 보이지 않아요. 2026-12-26에", 2, 14,
            bench("2026-10-06", "60kg × 6회", "2026-12-26", "72.5kg × 5회", "2026-12-26", "72.5kg × 5회", 8)),
        2, new Expected("큰 변화가 없어요", "2026-10-28 뒤로 59일 동안 6번 운동했지만 최고 기록을 넘지 못했어요. 기록상 정체로 볼 수 있어요", 3, 14,
            bench("2026-10-06", "77.5kg × 5회", "2026-12-26", "77.5kg × 5회", "2026-10-28", "80kg × 5회", 9)),
        3, new Expected("큰 변화가 없어요", "2026-11-11 뒤로 43일 동안 4번 운동했지만 최고 기록을 넘지 못했어요. 기록상 정체로 볼 수 있어요", 2, 13,
            bench("2026-10-08", "42.5kg × 8회", "2026-12-24", "45kg × 7회", "2026-11-11", "45kg × 8회", 8)),
        4, new Expected("오르는 흐름이에요", "정체로 보이지 않아요. 2026-12-02에", 0, 11,
            bench("2026-10-06", "50kg × 8회", "2026-12-02", "57.5kg × 7회", "2026-12-02", "57.5kg × 7회", 6)),
        5, new Expected("큰 변화가 없어요", "정체로 보이지 않아요. 2026-11-24에", 0, 9,
            bench("2026-10-06", "40kg × 8회", "2026-11-24", "40kg × 12회", "2026-11-24", "40kg × 12회", 5)),
        6, new Expected("기록이 2일뿐이라 추세는 판단하지 않았어요", "기록이 부족해 정체인지 판단하지 않았어요", 3, 3,
            bench("2026-12-18", "30kg × 10회", "2026-12-26", "32.5kg × 8회", "2026-12-26", "32.5kg × 8회", 2)),
        7, new Expected("오르는 흐름이에요", "정체로 보이지 않아요. 2026-12-27에", 2, 12,
            bench("2026-10-07", "45kg × 8회", "2026-12-27", "52.5kg × 9회", "2026-12-27", "52.5kg × 9회", 7)),
        8, new Expected("내려가는 흐름이에요", "2026-10-06 뒤로 80일 동안 7번 운동했지만 최고 기록을 넘지 못했어요. 전체 흐름은 내려가고 있어요", 3, 13,
            bench("2026-10-06", "90kg × 5회", "2026-12-25", "80kg × 6회", "2026-10-06", "90kg × 5회", 8)));

    private static List<Row> bench(String first, String firstSet, String last, String lastSet, String best, String bestSet,
                                   int days) {
        return List.of(new Row("첫 기록 (%s)".formatted(first), firstSet), new Row("최근 기록 (%s)".formatted(last), lastSet),
            new Row("최고 기록 (%s)".formatted(best), bestSet), new Row("비교한 날", days + "일"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 5, 7})
    void theCoachReadsExactlyThePlannedStoryOfEverySharingMember(int number) {
        CoachFixture data = seeded(number, number + 1);

        asCoach();
        for (Member member : data.members()) {
            Expected expected = EXPECTED.get(member.number());
            CoachToolResult trend = health.answer(trainerId, member.linkId(), "BENCH_TREND", "LAST_3_MONTHS");
            CoachToolResult plateau = health.answer(trainerId, member.linkId(), "PLATEAU", "LAST_3_MONTHS");

            assertThat(trend.answer()).startsWith("최근 3개월(2026-09-30~2026-12-29) 바벨 벤치프레스").contains(expected.trend());
            assertThat(plateau.answer()).contains(expected.plateau());
            assertThat(trend.rows()).isEqualTo(expected.bench());
            assertThat(plateau.rows()).isEqualTo(expected.bench());
            assertThat(workoutDays(member, "LAST_3_MONTHS")).isEqualTo(expected.days90());
            assertThat(workoutDays(member, "LAST_14_DAYS")).isEqualTo(expected.days14());
            assertThat(shares.received(trainerId, member.linkId())).hasSize(expected.days90()).hasSizeLessThanOrEqualTo(14);
            assertThat(trend + "" + plateau).doesNotContain("합성 데모", member.userId(), member.linkId());
        }
    }

    /** 넣은 날이 아니라 며칠 뒤에 물어도 같은 상황으로 보여야 한다. */
    @ParameterizedTest
    @ValueSource(ints = {1, 3, 5, 7})
    void theStoryStaysTheSameForAWeek(int number) {
        CoachFixture data = seeded(number, number + 1);

        asCoach();
        for (int later = 1; later <= 7; later++) {
            today(BASE.plusDays(later));
            for (Member member : data.members()) {
                Expected expected = EXPECTED.get(member.number());
                assertThat(health.answer(trainerId, member.linkId(), "BENCH_TREND", "LAST_3_MONTHS").answer())
                    .as("#%d, %d days later", member.number(), later).contains(expected.trend());
                String plateau = health.answer(trainerId, member.linkId(), "PLATEAU", "LAST_3_MONTHS").answer();
                assertThat(plateau.contains("기록상 정체로 볼 수 있어요")).as("#%d, %d days later", member.number(), later)
                    .isEqualTo(member.number() == 2 || member.number() == 3);
                assertThat(workoutDays(member, "LAST_14_DAYS") == 0).isEqualTo(expected.days14() == 0);
            }
        }
    }

    @Test
    void onlyMembersFourAndFiveAreListedAsInactive() {
        seeded(4, 5);
        asCoach();
        CoachToolResult answer = roster.answer(trainerId, null, "INACTIVE", "LAST_14_DAYS");
        assertThat(answer.answer()).contains("모두 없는 회원은 2명이에요").doesNotContain("확인할 수 없는 회원");
        assertThat(answer.rows()).hasSize(3);
    }

    @Test
    void theActiveMembersAreNotListed() {
        seeded(3, 6);
        asCoach();
        assertThat(roster.answer(trainerId, null, "INACTIVE", "LAST_14_DAYS").answer())
            .contains("모두 없는 회원은 0명이에요").doesNotContain("확인할 수 없는 회원");
    }

    /** 기록은 있지만 동의도 공유도 없다. 트레이너에게는 없는 것과 똑같이 보인다. */
    @Test
    void thePrivateMembersKeepTheirRecordsToThemselves() {
        CoachFixture data = seeded(9, 10);
        List<Integer> recorded = List.of(10, 8);

        asCoach();
        for (Member member : data.members()) {
            for (String topic : List.of("BENCH_TREND", "PLATEAU")) {
                assertHidden(() -> health.answer(trainerId, member.linkId(), topic, "LAST_3_MONTHS"));
            }
            assertHidden(() -> roster.answer(trainerId, member.linkId(), "WORKOUT_DATES", "LAST_3_MONTHS"));
            assertThat(shares.received(trainerId, member.linkId())).isEmpty();
        }
        assertThat(roster.answer(trainerId, null, "INACTIVE", "LAST_14_DAYS").answer())
            .contains("회원은 0명이에요", "확인할 수 없는 회원 2명");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares s JOIN trainer_share_consents c"
            + " ON c.consent_id = s.consent_id WHERE c.trainer_id = ?", Integer.class, trainerId)).isZero();
        for (int i = 0; i < 2; i++) {
            asMember(i);
            assertThat(mine()).hasSize(recorded.get(i));
        }
    }

    // ---------------------------------------------------------------- 회원이 보는 값

    /** 회원 화면이 읽는 응답이 운동 저장 API 의 검증을 그대로 통과한다. 상태와 집계 값도 비어 있지 않다. */
    @ParameterizedTest
    @ValueSource(ints = {1, 3, 5, 7, 9})
    void everySessionIsOneTheWorkoutApiWouldHaveAccepted(int number) {
        seeded(number, number + 1);
        for (int i = 0; i < 2; i++) {
            asMember(i);
            List<WorkoutSessionResponse> sessions = mine();
            List<Workout> planned = CoachWorkoutFixture.workouts(number + i, BASE);
            assertThat(sessions).hasSameSizeAs(planned);
            for (WorkoutSessionResponse session : sessions) {
                WorkoutSessionRequest request = new WorkoutSessionRequest();
                BeanUtils.copyProperties(session, request, "sets");
                request.setSets(session.getSets().stream().map(set -> {
                    WorkoutSetRequest copy = new WorkoutSetRequest();
                    BeanUtils.copyProperties(set, copy);
                    return copy;
                }).toList());
                assertThat(validator.validate(request)).isEmpty();
                assertThat(session.getSets()).extracting(set -> set.getExerciseOrder() + ":" + set.getSetIndex())
                    .doesNotHaveDuplicates();
                assertThat(session.getSets()).extracting(set -> set.getSetType()).contains("working")
                    .isSubsetOf("warmup", "working", "failure");
                assertThat(session.getSets()).allMatch(set -> set.getIsFailure() == set.getSetType().equals("failure"));
                assertThat(session.getSets()).allMatch(set -> set.getWeightKg() != null && set.getRpe() != null);
                assertThat(session.getSplitLabel()).isIn("push", "pull", "legs");
                assertThat(session.getReadinessLevel()).isIn("low", "normal", "high");
                assertThat((int) session.getDurationMin()).isBetween(30, session.getTimeAvailableMin().intValue());
                assertThat(session.getSourceRoutineFinalId()).isNull();
                assertThat(session.getCurrentPainAreas()).isNull();
                assertThat(session.getCreatedAt().toLocalDate()).isEqualTo(session.getWorkoutDate()).isBefore(BASE);
            }
            PrResponse bench = workouts.getPrs().stream().filter(pr -> pr.getExerciseId().equals("30")).findFirst()
                .orElseThrow();
            assertThat(bench.getExerciseNameSnapshot()).isEqualTo("바벨 벤치프레스");
            if (EXPECTED.containsKey(number + i)) {
                Row best = EXPECTED.get(number + i).bench().get(2);
                assertThat(best.label()).contains(bench.getAchievedDate().toString());
                assertThat(best.value()).isEqualTo("%skg × %d회"
                    .formatted(bench.getWeightKg().stripTrailingZeros().toPlainString(), bench.getReps()));
            }
        }
    }

    @Test
    void everyPlanFitsTheSharingLimitAndAnyThreeMonthWindow() {
        assertThat(CoachWorkoutFixture.PLANS).containsOnlyKeys(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        CoachWorkoutFixture.PLANS.forEach((number, plan) -> {
            assertThat(plan.days()).hasSizeBetween(3, 14);
            assertThat(plan.days().getFirst().split()).isEqualTo(CoachWorkoutFixture.Split.PUSH);
            assertThat(plan.days()).extracting(CoachWorkoutFixture.Day::daysAgo).doesNotHaveDuplicates()
                .isSortedAccordingTo((a, b) -> b - a).allMatch(daysAgo -> daysAgo >= 1);
            // 2월이 끼면 최근 3개월이 가장 짧다.
            for (LocalDate base = BASE; base.isBefore(BASE.plusYears(4)); base = base.plusDays(1)) {
                assertThat(base.minusDays(plan.days().getFirst().daysAgo())).isAfter(base.minusMonths(3));
            }
        });
    }

    // ---------------------------------------------------------------- 하나라도 다르면 아무것도 쓰지 않는다

    @Test
    void seedingOnlyAddsWorkoutsAndSharesAndHappensOnce() {
        CoachFixture data = consented(1, 2);
        List<Map<String, Object>> profiles = jdbc.queryForList("SELECT * FROM user_profiles ORDER BY user_id");
        Map<String, Integer> before = rowCounts();
        inTransaction(() -> fixture.seed(data));

        assertThat(jdbc.queryForList("SELECT * FROM user_profiles ORDER BY user_id")).isEqualTo(profiles);
        Map<String, Integer> after = rowCounts();
        assertThat(after.keySet().stream().filter(table -> !after.get(table).equals(before.get(table))))
            .containsExactlyInAnyOrder("WORKOUT_SESSIONS", "WORKOUT_SETS", "TRAINER_SHARES");

        assertRefused(data, "workouts already exist");
        assertThat(rowCounts()).isEqualTo(after);
    }

    @Test
    void anythingButTheOwnersOwnEmptySyntheticMembersIsRefused() {
        CoachFixture valid = consented(1, 2);
        Member first = valid.members().getFirst();
        Member second = valid.members().getLast();
        String real = users.saveAndFlush(
            UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build()).getUserId();
        Map<String, Integer> before = rowCounts();

        assertThatThrownBy(() -> fixture.seed(valid)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("a transaction is required");
        assertRefused(with(first, new Member(2, real, second.linkId())), "a member is not synthetic");
        assertRefused(with(first, new Member(2, ownerId, second.linkId())), "a member is not synthetic");
        assertRefused(with(first, new Member(2, trainerId, second.linkId())), "a member is not synthetic");
        assertRefused(with(first, new Member(2, second.userId(), first.linkId())), "a link does not match");
        assertRefused(with(first, new Member(2, second.userId(), UUID.randomUUID().toString())), "a link does not match");
        assertRefused(with(first, new Member(1, second.userId(), second.linkId())), "the members are not distinct");
        assertRefused(with(first, new Member(2, first.userId(), first.linkId())), "the members are not distinct");
        assertRefused(with(first, new Member(11, second.userId(), second.linkId())), "the members are not distinct");
        assertRefused(with(), "the fixture is incomplete");
        assertRefused(new CoachFixture(real, trainerId, BASE, valid.members()), "the trainer is not synthetic");
        assertRefused(new CoachFixture(ownerId, ownerId, BASE, valid.members()), "the trainer is not synthetic");
        assertThat(rowCounts()).isEqualTo(before);
    }

    @Test
    void aRenamedExerciseInTheCatalogIsRefused() {
        CoachFixture data = consented(1, 2);
        jdbc.update("UPDATE exercise_tier SET name_kr = '다른 운동' WHERE id = 30");
        try {
            assertRefused(data, "the exercise catalog has changed");
        } finally {
            jdbc.update("UPDATE exercise_tier SET name_kr = '바벨 벤치프레스' WHERE id = 30");
        }
    }

    /** 동의를 대신 만들지 않는다. 두 번째 회원에게 동의가 없으면 먼저 넣은 첫 회원의 기록까지 되돌린다. */
    @Test
    void aMissingConsentRollsEverythingBack() {
        CoachFixture data = fixture(1, 2);
        agree(data.members().getFirst());
        Map<String, Integer> before = rowCounts();

        assertThatThrownBy(() -> inTransaction(() -> fixture.seed(data))).isInstanceOf(RuntimeException.class)
            .hasFieldOrPropertyWithValue("code", "SHARE_SENSITIVE_CONSENT_REQUIRED");
        assertThat(rowCounts()).isEqualTo(before);
    }

    // ---------------------------------------------------------------- 준비

    private CoachFixture fixture(int firstNumber, int secondNumber) {
        return with(member(firstNumber, SandboxPersona.MEMBER_1), member(secondNumber, SandboxPersona.MEMBER_2));
    }

    private CoachFixture with(Member... members) {
        return new CoachFixture(ownerId, trainerId, BASE, List.of(members));
    }

    private Member member(int number, SandboxPersona persona) {
        String userId = sandbox.principal(ownerId, persona).getUser().getUserId();
        return new Member(number, userId, jdbc.queryForObject(
            "SELECT link_id FROM trainer_links WHERE trainer_id = ? AND member_id = ?", String.class, trainerId, userId));
    }

    /** 핵심 작업이 하듯 공유하는 회원만 서비스로 동의한다. */
    private CoachFixture consented(int firstNumber, int secondNumber) {
        CoachFixture data = fixture(firstNumber, secondNumber);
        data.members().stream().filter(Member::shared).forEach(this::agree);
        return data;
    }

    private void agree(Member member) {
        consents.grant(member.userId(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        String notice = shares.consent(member.userId(), member.linkId()).noticeVersion();
        shares.grant(member.userId(), member.linkId(), new ConsentRequest(notice, true));
    }

    private CoachFixture seeded(int firstNumber, int secondNumber) {
        CoachFixture data = consented(firstNumber, secondNumber);
        inTransaction(() -> fixture.seed(data));
        return data;
    }

    private void inTransaction(Runnable work) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.executeWithoutResult(status -> work.run());
    }

    private void assertRefused(CoachFixture data, String reason) {
        assertThatThrownBy(() -> inTransaction(() -> fixture.seed(data))).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(reason);
    }

    private static void assertHidden(Supplier<CoachToolResult> question) {
        assertThatThrownBy(question::get).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private int workoutDays(Member member, String period) {
        return roster.answer(trainerId, member.linkId(), "WORKOUT_DATES", period).rows().stream()
            .filter(row -> row.label().equals("운동한 날")).map(row -> Integer.parseInt(row.value().replace("일", "")))
            .findFirst().orElse(0);
    }

    private List<WorkoutSessionResponse> mine() {
        return workouts.getWorkoutSessions(PageRequest.of(0, 50)).getContent();
    }

    private Map<String, Integer> rowCounts() {
        Map<String, Integer> counts = new TreeMap<>();
        for (String table : jdbc.queryForList("SELECT table_name FROM information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE'", String.class)) {
            counts.put(table.toUpperCase(), jdbc.queryForObject("SELECT COUNT(*) FROM \"" + table + "\"", Integer.class));
        }
        return counts;
    }

    private void today(LocalDate date) {
        Clock clock = Clock.fixed(date.atTime(12, 0).atZone(KST).toInstant(), KST);
        ReflectionTestUtils.setField(health, "clock", clock);
        ReflectionTestUtils.setField(roster, "clock", clock);
    }

    private void asCoach() {
        login(sandbox.principal(ownerId, SandboxPersona.TRAINER));
    }

    private void asMember(int index) {
        login(sandbox.principal(ownerId, index == 0 ? SandboxPersona.MEMBER_1 : SandboxPersona.MEMBER_2));
    }

    private static Authentication login(PrincipalDetails principal) {
        Authentication login = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(login);
        return login;
    }
}
