package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.inquiry.CoachHealthTools;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sandbox.CoachFixture.Member;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.dto.BodyComposition;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 실제 빈과 커밋된 H2 행으로 확인한다. 지금 샌드박스의 회원은 둘뿐이라 번호를 두 개씩 바꿔 끼워 열 명의 계획을 모두 돌린다.
 * 기준일은 수요일이고 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000", "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachNutritionFixtureTest.SUBJECT})
@ActiveProfiles("test")
class CoachNutritionFixtureTest {
    static final String SUBJECT = "synthetic-nutrition-owner";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate BASE = LocalDate.of(2026, 12, 23);
    private static final Pattern KCAL = Pattern.compile("([0-9,]+)kcal \\(식단 (\\d+)개\\).*");
    private static final Pattern PROTEIN = Pattern.compile("(\\d+)g \\(식단 (\\d+)개\\)(?: \\+ 미기록 (\\d+)개)?.*");
    private static final Pattern UNKNOWN_PROTEIN = Pattern.compile("단백질 미기록 \\(식단 (\\d+)개\\)");

    @Autowired private CoachNutritionFixture fixture;
    @Autowired private OwnerSandboxService sandbox;
    @Autowired private MasterBootstrapService bootstrap;
    @Autowired private PrivacyConsentService consents;
    @Autowired private TrainerShareService shares;
    @Autowired private CoachMetricGrants grants;
    @Autowired private CoachHealthTools tools;
    @Autowired private UserRepository users;
    @Autowired private SocialAccountRepository socialAccounts;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private Authentication owner;
    private String ownerId;
    private String trainerId;

    @BeforeEach
    void createSandbox() {
        ReflectionTestUtils.setField(tools, "clock", Clock.fixed(BASE.atTime(12, 0).atZone(KST).toInstant(), ZoneOffset.UTC));
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", SUBJECT);
        UserProfileEntity user = realAccount();
        SocialAccountEntity login = socialAccounts.saveAndFlush(
            SocialAccountEntity.builder().user(user).provider("kakao").providerId(SUBJECT).build());
        bootstrap.onVerifiedLogin(login);
        ownerId = user.getUserId();
        PrincipalDetails principal = new PrincipalDetails(user, null, login.getId());
        owner = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        sandbox.create(owner);
        trainerId = account(SandboxPersona.TRAINER).getUserId();
    }

    @AfterEach
    void logOut() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 코치 도우미가 읽는 값

    /** 동의와 만들기가 한 트랜잭션이면 V35 의 커밋 직전 정리가 함께 돈다. 그래도 회원이 켠 것은 남아야 한다. */
    @ParameterizedTest
    @ValueSource(ints = {1, 3, 5, 7, 9})
    void theCoachReadsExactlyWhatEachMemberSharedAfterOneAtomicSeed(int number) {
        CoachFixture data = data(number, number + 1);
        atomically(() -> {
            agree(data);
            fixture.seed(data);
        });
        data.members().forEach(this::assertCoachView);
    }

    @Test
    void consentGivenInAnEarlierTransactionGivesTheSameResult() {
        CoachFixture data = data(6, 8);
        atomically(() -> agree(data));
        atomically(() -> fixture.seed(data));
        data.members().forEach(this::assertCoachView);
    }

    private void assertCoachView(Member member) {
        CoachNutritionExpected expected = CoachNutritionExpected.of(member.number());
        assertStoredForTheMember(member, expected);
        CoachMetricGrants.Grant grant = grants.lookup(trainerId, member.linkId());
        assertThat(grant.bodyTrend()).isEqualTo(expected.bodyShared());
        assertThat(grant.nutritionTargets()).isEqualTo(expected.targetsShared());

        actAsCoach();
        if (!member.shared()) {
            assertThat(count("SELECT COUNT(*) FROM trainer_shares WHERE link_id = ?", member.linkId())).isZero();
            for (String topic : List.of("BODY_TREND", "PROTEIN_GOAL", "CALORIE_DEFICIT")) {
                assertThatThrownBy(() -> tools.answer(trainerId, member.linkId(), topic, "LAST_14_DAYS"))
                    .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
            }
            return;
        }
        assertThat(shares.received(trainerId, member.linkId())).hasSize(expected.dietCount());
        assertBody(member, expected);
        assertProtein(member, expected);
        assertCalories(member, expected);
    }

    private void assertBody(Member member, CoachNutritionExpected expected) {
        CoachToolResult body = tools.answer(trainerId, member.linkId(), "BODY_TREND", "LAST_3_MONTHS");
        if (expected.bodyShared()) {
            assertThat(body.rows()).extracting(Row::value).containsExactlyElementsOf(expected.body());
        } else {
            assertThat(body.answer()).contains("공유하는 항목에 없어");
            assertThat(body.rows()).isEmpty();
        }
    }

    private void assertProtein(Member member, CoachNutritionExpected expected) {
        CoachToolResult protein = tools.answer(trainerId, member.linkId(), "PROTEIN_GOAL", "LAST_14_DAYS");
        List<Row> days = new ArrayList<>(protein.rows());
        if (expected.targetsShared()) {
            assertThat(days.removeFirst()).isEqualTo(
                new Row("오늘 단백질 목표 (2026-12-23)", "하루 최소 " + expected.proteinGoalG() + "g"));
            assertThat(protein.answer()).contains("단백질이 적힌 %d일 중 %d일은 공유한 식단만으로 오늘 목표 이상"
                .formatted(expected.knownProtein(), expected.metProtein()));
        } else {
            assertThat(protein.answer()).contains("달성 여부는 판단하지 않아요");
            assertThat(protein.toString()).doesNotContain(expected.proteinGoalG() + "g", "목표보다");
        }
        assertThat(days.stream().map(CoachNutritionFixtureTest::proteinDay).collect(Collectors.joining(" ")))
            .isEqualTo(expected.days().replaceAll(":\\d+/", ":"));
    }

    private void assertCalories(Member member, CoachNutritionExpected expected) {
        CoachToolResult calories = tools.answer(trainerId, member.linkId(), "CALORIE_DEFICIT", "LAST_14_DAYS");
        CoachToolResult week = tools.answer(trainerId, member.linkId(), "CALORIE_DEFICIT", "THIS_WEEK");
        if (!expected.targetsShared()) {
            for (CoachToolResult answer : List.of(calories, week)) {
                assertThat(answer.rows()).isEmpty();
                assertThat(answer.answer()).doesNotContain("kcal");
            }
            return;
        }
        List<Row> days = new ArrayList<>(calories.rows());
        assertThat(days.removeFirst()).isEqualTo(new Row("오늘 칼로리 목표 (2026-12-23)",
            "하루 %,dkcal".formatted(expected.kcalGoal())));
        assertThat(calories.answer()).contains("식단이 공유된 %d일 중 %d일은 공유한 식단만으로 오늘 목표를 넘었어요"
            .formatted(expected.dayCount(), expected.metKcal()));
        assertThat(days.stream().map(CoachNutritionFixtureTest::kcalDay).collect(Collectors.joining(" ")))
            .isEqualTo(expected.days().replaceAll("/\\d+/", "/").replaceAll("\\+\\d+", ""));

        List<String> monday = List.of(expected.days().split(" ")).stream().map(day -> day.split(":")[0])
            .filter(ago -> Integer.parseInt(ago) <= 2).map(ago -> BASE.minusDays(Integer.parseInt(ago)).toString()).toList();
        assertThat(week.rows().stream().skip(1).map(Row::label)).containsExactlyElementsOf(monday);
        assertThat(week.answer()).contains("이번 주(2026-12-21~2026-12-23)", "실제 칼로리 적자가 아니에요");
    }

    /** 공유하지 않은 회원과 켜지 않은 지표도 본인 기록에는 있다. 체성분은 앱이 쓰는 매핑으로 읽힌다. */
    private void assertStoredForTheMember(Member member, CoachNutritionExpected expected) {
        assertThat(count("SELECT COUNT(*) FROM diet_logs WHERE user_id = ? AND is_deleted = 0", member.userId()))
            .isEqualTo(expected.dietCount());
        assertThat(jdbc.queryForMap("SELECT kcal_goal, protein_g_min FROM nutrition_targets WHERE user_id = ?",
            member.userId()).values()).extracting(value -> ((Number) value).intValue())
            .containsExactly(expected.kcalGoal(), expected.proteinGoalG());
        UserProfileEntity stored = users.findById(member.userId()).orElseThrow();
        assertThat(stored.getBodyCompositionSnapshot()).hasSize(Integer.parseInt(expected.body().getLast().replace("일", "")))
            .extracting(BodyComposition::getMeasuredAt).allMatch(date -> !date.isAfter(BASE)
                && date.isAfter(BASE.minusDays(90)));
        assertThat(stored.getNickname()).startsWith("샌드박스 회원");
        assertThat(stored.getProfileVersion()).isEqualTo(1);
    }

    /** "2026-12-22" 과 "1,644kcal (식단 4개) · …" 을 "1:1644/4" 로. */
    private static String kcalDay(Row row) {
        Matcher value = KCAL.matcher(row.value());
        assertThat(value.matches()).as(row.value()).isTrue();
        return "%d:%s/%s".formatted(daysAgo(row), value.group(1).replace(",", ""), value.group(2));
    }

    /** 도구는 단백질이 적힌 식단과 적지 않은 식단을 따로 세므로 식단 수는 둘을 더한다. */
    private static String proteinDay(Row row) {
        Matcher unknown = UNKNOWN_PROTEIN.matcher(row.value());
        if (unknown.matches()) return "%d:0/%s+%s".formatted(daysAgo(row), unknown.group(1), unknown.group(1));
        Matcher value = PROTEIN.matcher(row.value());
        assertThat(value.matches()).as(row.value()).isTrue();
        int missing = value.group(3) == null ? 0 : Integer.parseInt(value.group(3));
        return "%d:%s/%d%s".formatted(daysAgo(row), value.group(1), Integer.parseInt(value.group(2)) + missing,
            missing == 0 ? "" : "+" + missing);
    }

    private static long daysAgo(Row row) {
        return BASE.toEpochDay() - LocalDate.parse(row.label()).toEpochDay();
    }

    // ---------------------------------------------------------------- 하나라도 맞지 않으면 아무것도 남기지 않는다

    @ParameterizedTest
    @ValueSource(strings = {"DIET", "DELETED_DIET", "TARGET", "BODY", "SOCIAL", "BANNED", "REVOKED_LINK", "OWNER", "REAL_MEMBER",
        "REAL_TRAINER", "OTHER_OWNER", "SWAPPED_LINKS", "SAME_MEMBER", "SAME_NUMBER", "UNKNOWN_NUMBER", "NO_MEMBERS", "FUTURE"})
    void anyConflictIsRefusedAndNothingIsWritten(String conflict) {
        CoachFixture valid = data(1, 2);
        atomically(() -> agree(valid));
        CoachFixture data = conflicting(conflict, valid);
        Map<String, List<Map<String, Object>>> before = everything();

        assertThatThrownBy(() -> atomically(() -> fixture.seed(data)))
            .isInstanceOfAny(IllegalStateException.class, IllegalArgumentException.class)
            .hasMessageNotContainingAny(ownerId, trainerId, valid.members().getFirst().userId());
        assertThat(everything()).isEqualTo(before);
    }

    private CoachFixture conflicting(String conflict, CoachFixture valid) {
        Member first = valid.members().getFirst();
        Member second = valid.members().getLast();
        switch (conflict) {
            case "DIET", "DELETED_DIET" -> jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, food_name, kcal, source,"
                + " is_deleted) VALUES (?, ?, ?, '합성', 1, 'manual', ?)", UUID.randomUUID().toString(), second.userId(), BASE,
                conflict.equals("DIET") ? 0 : 1);
            case "TARGET" -> jdbc.update("INSERT INTO nutrition_targets (id, user_id) VALUES (?, ?)",
                UUID.randomUUID().toString(), second.userId());
            case "BODY" -> jdbc.update("UPDATE user_profiles SET body_composition_snapshot ="
                + " '[{\"measuredAt\":\"2026-12-01\",\"bodyWeightKg\":70}]' WHERE user_id = ?", second.userId());
            case "SOCIAL" -> jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'x', ?)",
                UUID.randomUUID().toString(), second.userId(), UUID.randomUUID().toString());
            case "BANNED" -> jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", second.userId());
            case "REVOKED_LINK" -> jdbc.update("UPDATE trainer_links SET active_marker = NULL, revoked_at = CURRENT_TIMESTAMP"
                + " WHERE link_id = ?", second.linkId());
            default -> {
                // 아래에서 입력을 바꾼다.
            }
        }
        return switch (conflict) {
            case "OWNER" -> with(valid, first, new Member(2, ownerId, second.linkId()));
            case "REAL_MEMBER" -> with(valid, first, new Member(2, realAccount().getUserId(), second.linkId()));
            case "REAL_TRAINER" -> new CoachFixture(ownerId, realAccount().getUserId(), BASE, valid.members());
            case "OTHER_OWNER" -> new CoachFixture(realAccount().getUserId(), trainerId, BASE, valid.members());
            case "SWAPPED_LINKS" -> with(valid, new Member(1, first.userId(), second.linkId()),
                new Member(2, second.userId(), first.linkId()));
            case "SAME_MEMBER" -> with(valid, first, new Member(2, first.userId(), first.linkId()));
            case "SAME_NUMBER" -> with(valid, first, new Member(1, second.userId(), second.linkId()));
            case "UNKNOWN_NUMBER" -> with(valid, first, new Member(11, second.userId(), second.linkId()));
            case "NO_MEMBERS" -> with(valid);
            case "FUTURE" -> new CoachFixture(ownerId, trainerId, LocalDate.now(KST).plusDays(2), valid.members());
            default -> valid;
        };
    }

    private static CoachFixture with(CoachFixture valid, Member... members) {
        return new CoachFixture(valid.ownerId(), valid.trainerId(), valid.baseDate(), List.of(members));
    }

    @Test
    void missingConsentUndoesTheWholeSeed() {
        CoachFixture data = data(9, 1);
        Map<String, List<Map<String, Object>>> before = everything();
        assertThatThrownBy(() -> atomically(() -> fixture.seed(data))).isInstanceOf(RuntimeException.class);
        assertThat(everything()).as("the private member seeded first is undone too").isEqualTo(before);
    }

    @Test
    void aSecondSeedIsRefusedAndKeepsTheFirst() {
        CoachFixture data = data(1, 2);
        atomically(() -> {
            agree(data);
            fixture.seed(data);
        });
        Map<String, List<Map<String, Object>>> before = everything();
        assertThatThrownBy(() -> atomically(() -> fixture.seed(data))).isInstanceOf(IllegalStateException.class);
        assertThat(everything()).isEqualTo(before);
    }

    /** 허락은 커밋 직전에 저장되므로, 그 뒤가 실패하거나 부르는 쪽이 되돌리면 남지 않는다. */
    @Test
    void aCallerThatFailsAfterwardsLeavesNothing() {
        CoachFixture data = data(1, 2);
        atomically(() -> agree(data));
        Map<String, List<Map<String, Object>>> before = everything();
        assertThatThrownBy(() -> atomically(() -> {
            fixture.seed(data);
            throw new IllegalArgumentException("later step");
        })).hasMessage("later step");
        assertThat(everything()).isEqualTo(before);
    }

    @Test
    void seedingOutsideATransactionIsImpossible() {
        CoachFixture data = data(1, 2);
        assertThatThrownBy(() -> fixture.seed(data)).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void anEmptyJsonListCountsAsNoBodyRecordAndTheResetClearsEverything() {
        CoachFixture data = data(1, 2);
        Member first = data.members().getFirst();
        jdbc.update("UPDATE user_profiles SET body_composition_snapshot = '[]' WHERE user_id = ?", first.userId());
        atomically(() -> {
            agree(data);
            fixture.seed(data);
        });
        assertCoachView(first);

        sandbox.reset(owner);
        for (Member member : data.members()) {
            assertThat(count("SELECT COUNT(*) FROM diet_logs WHERE user_id = ?", member.userId())).isZero();
            assertThat(count("SELECT COUNT(*) FROM nutrition_targets WHERE user_id = ?", member.userId())).isZero();
            assertThat(count("SELECT COUNT(*) FROM trainer_coach_metric_grants WHERE link_id = ?", member.linkId())).isZero();
            assertThat(users.findById(member.userId()).orElseThrow().getBodyCompositionSnapshot()).isNull();
        }
    }

    // ---------------------------------------------------------------- 준비

    private CoachFixture data(int firstNumber, int secondNumber) {
        return new CoachFixture(ownerId, trainerId, BASE, List.of(
            member(firstNumber, SandboxPersona.MEMBER_1), member(secondNumber, SandboxPersona.MEMBER_2)));
    }

    private Member member(int number, SandboxPersona persona) {
        String userId = account(persona).getUserId();
        return new Member(number, userId, jdbc.queryForObject("SELECT link_id FROM trainer_links WHERE trainer_id = ?"
            + " AND member_id = ? AND active_marker = 1", String.class, trainerId, userId));
    }

    /** 만드는 쪽이 회원 1~8 에게 먼저 하는 일. 민감정보 동의와 트레이너별 공유 동의를 실제 서비스로 한다. */
    private void agree(CoachFixture data) {
        data.members().stream().filter(Member::shared).forEach(member -> {
            consents.grant(member.userId(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            String notice = shares.consent(member.userId(), member.linkId()).noticeVersion();
            shares.grant(member.userId(), member.linkId(), new ConsentRequest(notice, true));
        });
    }

    private void atomically(Runnable work) {
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> work.run());
    }

    private void actAsCoach() {
        SandboxPrincipal coach = new SandboxPrincipal(account(SandboxPersona.TRAINER), ownerId);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(coach, null, coach.getAuthorities()));
    }

    private UserProfileEntity account(SandboxPersona persona) {
        return users.findBySandboxOwnerIdAndSandboxPersona(ownerId, persona).orElseThrow();
    }

    private UserProfileEntity realAccount() {
        return users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build());
    }

    private int count(String sql, String id) {
        return jdbc.queryForObject(sql, Integer.class, id);
    }

    private Map<String, List<Map<String, Object>>> everything() {
        return Map.of(
            "profiles", jdbc.queryForList("SELECT user_id, CAST(body_composition_snapshot AS VARCHAR) AS body, profile_version"
                + " FROM user_profiles ORDER BY user_id"),
            "diets", jdbc.queryForList("SELECT * FROM diet_logs ORDER BY id"),
            "targets", jdbc.queryForList("SELECT * FROM nutrition_targets ORDER BY id"),
            "shares", jdbc.queryForList("SELECT * FROM trainer_shares ORDER BY share_id"),
            "grants", jdbc.queryForList("SELECT * FROM trainer_coach_metric_grants ORDER BY link_id"));
    }
}
