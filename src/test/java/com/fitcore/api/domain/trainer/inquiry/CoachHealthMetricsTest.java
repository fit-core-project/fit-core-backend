package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.Food;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareDetail;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;

/**
 * 회원이 따로 켜는 체성분 변화와 오늘 영양 목표. 켜졌는지와 저장된 값은 모두 가짜로 주고 판단과 계산만 본다. 실제 저장 형식과
 * 연결·동의는 CoachHealthToolsAccessTest 가 확인한다. 시계는 KST 2026-12-30(수), 모두 합성 자료다.
 */
class CoachHealthMetricsTest {
    private static final String LINK = "00000000-0000-4000-8000-000000000001";
    private static final Grant OFF = new Grant(false, false, "");
    private static final Grant ON = new Grant(true, true, "r1");
    private static final String TWO_RECORDS = """
        [{"measuredAt":"2026-12-20","bodyWeightKg":70.1,"skeletalMuscleMassKg":33.0,"bodyFatPct":17.4},
         {"measuredAt":"2026-12-01","bodyWeightKg":71.3,"skeletalMuscleMassKg":32.5,"bodyFatPct":18.9}]
        """;

    private final TrainerLinks links = mock(TrainerLinks.class);
    private final TrainerConsent consent = mock(TrainerConsent.class);
    private final TrainerShareService shares = mock(TrainerShareService.class);
    private final CoachInquiryService inquiries = mock(CoachInquiryService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final List<ReceivedShareView> listed = new ArrayList<>();
    /** 앞에서부터 한 번씩 답하고 마지막 것은 계속 답한다. */
    private final Deque<Supplier<Grant>> lookups = new ArrayDeque<>();
    private CoachHealthTools tools;
    private int asked;

    @BeforeEach
    void setUp() {
        when(links.active(LINK)).thenReturn(true);
        when(links.trainerId(LINK)).thenReturn("trainer");
        when(links.memberId(LINK)).thenReturn("member");
        when(consent.sensitiveEpoch("member")).thenReturn(OptionalLong.of(1));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(0);
        when(shares.received("trainer", LINK)).thenReturn(listed);
        when(inquiries.answer("trainer", LINK, "ENERGY_DEFICIT")).thenReturn(CoachInsight.unavailable(
            CoachInsight.Topic.ENERGY_DEFICIT, LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 30), "출처", "근거 없음."));
        tools = build();
        tools.setGrants((trainerId, linkId) -> {
            assertThat(List.of(trainerId, linkId)).containsExactly("trainer", LINK);
            asked++;
            return (lookups.size() > 1 ? lookups.poll() : lookups.peek()).get();
        });
        grants(ON);
    }

    // ---------------------------------------------------------------- 켜지 않았거나 확인할 수 없음

    /** 구현 없음, 꺼짐, 확인 실패가 같은 답이고 어느 경우에도 원본 테이블을 조회하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"OFF", "NULL", "FAILS", "NULL_REVISION", "BLANK_REVISION"})
    void withoutAKnownGrantNothingIsQueriedAndTheAnswerIsTheSameAsBefore(String state) {
        everythingRecorded();
        switch (state) {
            case "OFF" -> grants(OFF);
            case "NULL" -> grants((Grant) null);
            case "FAILS" -> lookups(() -> {
                throw new IllegalStateException("SECRET");
            });
            case "NULL_REVISION" -> grants(new Grant(true, true, null));
            default -> grants(new Grant(true, true, " "));
        }
        assertSameAsNeverOffered();
        assertThat(queried()).noneMatch(CoachHealthMetricsTest::optional);
    }

    @Test
    void theAnswerWithoutAGrantClaimsNeitherAValueNorItsAbsence() {
        everythingRecorded();
        grants(OFF);
        assertThat(ask("BODY_TREND", "THIS_MONTH").answer()).contains("켜지 않았거나", "확인할 수 없는 경우", "없다는 뜻은 아니에요");
        assertThat(ask("BODY_TREND", "THIS_MONTH").rows()).isEmpty();
        assertThat(ask("PROTEIN_GOAL", "THIS_MONTH").answer()).contains("달성 여부는 판단하지 않아요");
        assertThat(ask("CALORIE_DEFICIT", "THIS_WEEK").answer()).isEqualTo("근거 없음.");
    }

    /** 하나를 켰다고 다른 하나를 짐작하지 않는다. */
    @Test
    void oneOptInNeverOpensTheOther() {
        everythingRecorded();
        grants(new Grant(true, false, "r1"));
        assertThat(ask("BODY_TREND", "THIS_MONTH").rows()).isNotEmpty();
        assertThat(ask("PROTEIN_GOAL", "THIS_MONTH")).isEqualTo(neverOffered("PROTEIN_GOAL", "THIS_MONTH"));
        assertThat(ask("CALORIE_DEFICIT", "THIS_MONTH")).isEqualTo(neverOffered("CALORIE_DEFICIT", "THIS_MONTH"));
        assertThat(queried()).noneMatch(sql -> sql.contains("nutrition_targets"));

        grants(new Grant(false, true, "r2"));
        int before = queried().size();
        assertThat(ask("BODY_TREND", "THIS_MONTH")).isEqualTo(neverOffered("BODY_TREND", "THIS_MONTH"));
        assertThat(ask("PROTEIN_GOAL", "THIS_MONTH").answer()).contains("오늘 목표");
        assertThat(queried().subList(before, queried().size())).noneMatch(sql -> sql.contains("body_composition"));
    }

    /** 읽는 사이에 끄거나, 껐다 다시 켰거나, 다시 확인하지 못하면 이미 읽은 값도 내보내지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "RENEWED", "OTHER_CHANGED", "NULL", "FAILS"})
    void aGrantThatChangedWhileReadingDropsWhatWasRead(String change) {
        everythingRecorded();
        Supplier<Grant> second = switch (change) {
            case "REVOKED" -> () -> OFF;
            case "RENEWED" -> () -> new Grant(true, true, "r2");
            case "OTHER_CHANGED" -> () -> new Grant(true, true, "r1 ");
            case "NULL" -> () -> null;
            default -> () -> {
                throw new IllegalStateException("SECRET");
            };
        };
        for (String topic : List.of("BODY_TREND", "PROTEIN_GOAL", "CALORIE_DEFICIT")) {
            lookups(() -> ON, second);
            assertThat(ask(topic, "THIS_MONTH")).as(topic).isEqualTo(neverOffered(topic, "THIS_MONTH"));
        }
        assertThat(queried()).anyMatch(CoachHealthMetricsTest::optional);
    }

    @Test
    void everyQuestionLooksTheGrantUpAgain() {
        everythingRecorded();
        assertThat(ask("BODY_TREND", "THIS_MONTH").rows()).isNotEmpty();
        assertThat(asked).isEqualTo(2);
        grants(OFF);
        assertThat(ask("BODY_TREND", "THIS_MONTH").rows()).isEmpty();
        grants(new Grant(true, true, "r3"));
        assertThat(ask("BODY_TREND", "THIS_MONTH").rows()).isNotEmpty();
    }

    /** 켜져 있어도 저장된 값을 믿을 수 없거나 읽지 못하면 켜지 않은 것과 같은 답이다. */
    @ParameterizedTest
    @ValueSource(strings = {"SECRET{", "{\"measuredAt\":\"2026-12-01\",\"bodyWeightKg\":70}", "\"SECRET\"", "7"})
    void unreadableBodyRecordsLookTheSameAsNoGrant(String stored) {
        body(stored);
        assertThat(ask("BODY_TREND", "THIS_MONTH")).isEqualTo(neverOffered("BODY_TREND", "THIS_MONTH"));
    }

    @ParameterizedTest
    @CsvSource({"PROTEIN_GOAL, protein_g_min, -1", "PROTEIN_GOAL, protein_g_min, 1000.1", "PROTEIN_GOAL, protein_g_min, FAILS",
        "CALORIE_DEFICIT, kcal_goal, -1", "CALORIE_DEFICIT, kcal_goal, 10001", "CALORIE_DEFICIT, kcal_goal, FAILS"})
    void anUntrustedTargetLooksTheSameAsNoGrant(String topic, String column, String stored) {
        diet("2026-12-29", 700, "30");
        if (stored.equals("FAILS")) {
            when(jdbc.queryForList(contains(column), eq(BigDecimal.class), eq("member")))
                .thenThrow(new IllegalStateException("SECRET"));
        } else {
            target(column, stored);
        }
        assertThat(ask(topic, "THIS_MONTH")).isEqualTo(neverOffered(topic, "THIS_MONTH"));
    }

    @Test
    void oneUnreadableMealLeavesTheCalorieComparisonOut() {
        target("kcal_goal", "2000");
        diet("2026-12-28", 700, "30");
        diet("2026-12-29", 800, "30");
        when(shares.receivedOne("trainer", LINK, "share-1")).thenThrow(new IllegalStateException("SECRET"));
        assertThat(ask("CALORIE_DEFICIT", "THIS_MONTH")).isEqualTo(neverOffered("CALORIE_DEFICIT", "THIS_MONTH"));
    }

    // ---------------------------------------------------------------- 체성분

    @Test
    void theBodyChangeComparesTheFirstAndLastMeasurementWithDatesAndUnits() {
        body(TWO_RECORDS);
        CoachToolResult answer = ask("BODY_TREND", "THIS_MONTH");

        assertThat(answer.rows()).containsExactly(
            new Row("체중 (2026-12-01 → 2026-12-20)", "71.3kg → 70.1kg (-1.2kg)"),
            new Row("골격근량 (2026-12-01 → 2026-12-20)", "32.5kg → 33kg (+0.5kg)"),
            new Row("체지방률 (2026-12-01 → 2026-12-20)", "18.9% → 17.4% (-1.5%p)"), new Row("측정한 날", "2일"));
        assertThat(answer.answer()).contains("이번 달(2026-12-01~2026-12-30)", "2일", "판단하지 않아요");
    }

    /** 오늘을 포함한 90일만 본다. 첫날은 넣고 그 전날, 앞날, 날짜가 없거나 달력에 없는 기록은 뺀다. */
    @Test
    void onlyNinetyDaysIncludingTodayAreUsed() {
        body("""
            [{"measuredAt":"2026-10-01","bodyWeightKg":99},{"measuredAt":"2026-10-02","bodyWeightKg":75},
             {"measuredAt":"2026-12-30","bodyWeightKg":75.0},{"measuredAt":"2026-12-31","bodyWeightKg":98},
             {"bodyWeightKg":97},{"measuredAt":"2026-11-31","bodyWeightKg":96},{"measuredAt":20261201,"bodyWeightKg":95}, 7]
            """);
        CoachToolResult answer = ask("BODY_TREND", "LAST_3_MONTHS");

        assertThat(answer.answer()).contains("최근 90일(2026-10-02~2026-12-30)", "2일");
        assertThat(answer.rows()).contains(new Row("체중 (2026-10-02 → 2026-12-30)", "75kg → 75kg (0kg)"));
        assertThat(answer.toString()).doesNotContain("95", "96", "97", "98", "99");
    }

    @Test
    void theAskedPeriodIsKeptInsideTheNinetyDays() {
        body("""
            [{"measuredAt":"2026-10-31","bodyWeightKg":74},{"measuredAt":"2026-11-01","bodyWeightKg":73},
             {"measuredAt":"2026-11-30","bodyWeightKg":72},{"measuredAt":"2026-12-01","bodyWeightKg":71}]
            """);
        CoachToolResult answer = ask("BODY_TREND", "LAST_MONTH");
        assertThat(answer.answer()).contains("지난달(2026-11-01~2026-11-30)");
        assertThat(answer.rows()).contains(new Row("체중 (2026-11-01 → 2026-11-30)", "73kg → 72kg (-1kg)"));
    }

    /** 재지 않은 지표, 한 번만 잰 지표, 단위 착오로 보이는 값은 0 이나 변화 없음이 아니다. */
    @Test
    void missingSingleAndImpossibleValuesAreUnknown() {
        body("""
            [{"measuredAt":"2026-12-01","bodyWeightKg":71.3,"skeletalMuscleMassKg":null,"bodyFatPct":0},
             {"measuredAt":"2026-12-20","bodyWeightKg":"70.1","skeletalMuscleMassKg":3300}]
            """);
        CoachToolResult answer = ask("BODY_TREND", "THIS_MONTH");
        assertThat(answer.rows()).containsExactly(new Row("체중 (2026-12-01)", "71.3kg (비교할 다른 날 기록 없음)"),
            new Row("골격근량", "확인할 수 있는 기록 없음"), new Row("체지방률", "확인할 수 있는 기록 없음"), new Row("측정한 날", "1일"));
        assertThat(answer.answer()).contains("변화는 계산하지 않았어요");
    }

    /** 같은 날 값이 다르면 어느 쪽도 고르지 않는다. 나눠 적은 지표와 같은 값의 반복은 충돌이 아니다. */
    @Test
    void conflictingValuesOfOneDayAreLeftOutAndAnnounced() {
        body("""
            [{"measuredAt":"2026-12-01","bodyWeightKg":72},{"measuredAt":"2026-12-01","bodyFatPct":20},
             {"measuredAt":"2026-12-10","bodyWeightKg":71},{"measuredAt":"2026-12-10","bodyWeightKg":71.0},
             {"measuredAt":"2026-12-20","bodyWeightKg":60,"bodyFatPct":19},{"measuredAt":"2026-12-20","bodyWeightKg":70}]
            """);
        CoachToolResult answer = ask("BODY_TREND", "THIS_MONTH");
        assertThat(answer.rows()).contains(new Row("체중 (2026-12-01 → 2026-12-10)", "72kg → 71kg (-1kg)"),
            new Row("체지방률 (2026-12-01 → 2026-12-20)", "20% → 19% (-1%p)"),
            new Row("같은 날 값이 서로 달라 일부를 뺀 날", "1일"));
        assertThat(answer.toString()).doesNotContain("60kg", "70kg");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_ROW", "NULL", "null", "[]", "[{\"measuredAt\":\"2026-11-30\",\"bodyWeightKg\":70}]"})
    void noMeasurementInThePeriodIsNotNoChange(String stored) {
        if (!stored.equals("NO_ROW")) body(stored.equals("NULL") ? null : stored);
        CoachToolResult answer = ask("BODY_TREND", "THIS_MONTH");
        assertThat(answer.answer()).contains("측정 기록이 없어", "변화가 없었다는 뜻은 아니에요");
        assertThat(answer.rows()).isEmpty();
    }

    /** 질문에 필요 없는 측정값, 점수, 메모와 출처는 답에 없다. */
    @Test
    void nothingButTheThreeMetricsAndTheirDatesIsShown() {
        body("""
            [{"measuredAt":"2026-12-01","bodyWeightKg":71.3,"inBodyScore":74,"bodyFatMassKg":13.7,"fatFreeMassKg":57.9,
              "waistHipRatio":0.86,"visceralFatLevel":6,"source":"SECRET","sourceVendor":"SECRET","note":"SECRET"}]
            """);
        assertThat(ask("BODY_TREND", "THIS_MONTH").toString()).contains("71.3kg")
            .doesNotContain("74", "13.7", "57.9", "0.86", "SECRET", "점수", "member");
    }

    @Test
    void nextWeekNeedsNoGrantAtAll() {
        assertThat(ask("BODY_TREND", "NEXT_WEEK").answer()).contains("2027-01-04~2027-01-10", "아직 오지 않아");
        assertThat(asked).isZero();
        assertThat(queried()).noneMatch(CoachHealthMetricsTest::optional);
    }

    // ---------------------------------------------------------------- 단백질 목표

    @Test
    void proteinIsComparedWithTodaysTargetWithoutCallingAPartialDayAMiss() {
        target("protein_g_min", "120.5");
        diet("2026-12-30", 500, "120.5");
        diet("2026-12-29", 500, "100");
        diet("2026-12-29", 500, "30");
        diet("2026-12-28", 500, "50.5");
        diet("2026-12-28", 500, null);
        diet("2026-12-27", 500, null);
        diet("2026-12-26", 500, "0");

        CoachToolResult answer = ask("PROTEIN_GOAL", "LAST_14_DAYS");

        assertThat(answer.rows()).containsExactly(new Row("오늘 단백질 목표 (2026-12-30)", "하루 최소 120.5g"),
            new Row("2026-12-30", "120.5g (식단 1개) · 오늘 목표와 같음"),
            new Row("2026-12-29", "130g (식단 2개) · 오늘 목표보다 9.5g 많음"),
            new Row("2026-12-28", "50.5g (식단 1개) + 미기록 1개 · 오늘 목표보다 70g 적음"),
            new Row("2026-12-27", "단백질 미기록 (식단 1개)"), new Row("2026-12-26", "0g (식단 1개) · 오늘 목표보다 120.5g 적음"));
        assertThat(answer.answer()).contains("4일 중 2일은", "하루 전체 섭취량이 아닐 수", "미달로 판단하지 않아요",
            "다른 날의 목표도 오늘과 같다고 가정");
        assertThat(queried()).noneMatch(sql -> sql.contains("kcal_goal"));
    }

    @Test
    void todayNeedsNoAssumptionAndCutRowsKeepTheWholeCount() {
        target("protein_g_min", "10");
        diet("2026-12-30", 500, "20");
        assertThat(ask("PROTEIN_GOAL", "TODAY").answer()).contains("1일 중 1일은").doesNotContain("가정");

        for (int day = 10; day <= 21; day++) diet("2026-12-" + day, 500, "10");
        CoachToolResult answer = ask("PROTEIN_GOAL", "THIS_MONTH");
        assertThat(answer.answer()).contains("13일 중 13일은", "최근 10일만");
        assertThat(answer.rows()).hasSize(11);
    }

    /** 정하지 않은 목표와 0 으로 저장된 목표는 다르고, 어느 쪽도 달성으로 세지 않는다. */
    @ParameterizedTest
    @CsvSource(value = {"NO_ROW, 저장된 단백질 목표가 없어", "NULL, 저장된 단백질 목표가 없어", "0.0, 저장된 단백질 목표(0g)로는"})
    void anUnsetTargetIsNotZeroAndNeitherIsMet(String stored, String expected) {
        if (!stored.equals("NO_ROW")) target("protein_g_min", stored.equals("NULL") ? null : stored);
        diet("2026-12-29", 500, "30");
        CoachToolResult answer = ask("PROTEIN_GOAL", "THIS_MONTH");
        assertThat(answer.answer()).contains(expected).doesNotContain("목표 이상");
        assertThat(answer.rows()).containsExactly(new Row("2026-12-29", "30g (식단 1개)"));
    }

    @Test
    void aTargetWithoutAnyProteinRecordComparesNothing() {
        target("protein_g_min", "120");
        CoachToolResult nothing = ask("PROTEIN_GOAL", "THIS_MONTH");
        assertThat(nothing.answer()).contains("공유된 식단이 없어", "먹지 않았다는 뜻은 아니에요").doesNotContain("목표 이상", "0일");
        assertThat(nothing.rows()).containsExactly(new Row("오늘 단백질 목표 (2026-12-30)", "하루 최소 120g"));

        diet("2026-12-29", 500, null);
        CoachToolResult unknown = ask("PROTEIN_GOAL", "THIS_MONTH");
        assertThat(unknown.answer()).contains("0g이라는 뜻은 아니에요").doesNotContain("목표 이상");
        assertThat(unknown.rows()).contains(new Row("2026-12-29", "단백질 미기록 (식단 1개)"));
    }

    // ---------------------------------------------------------------- 칼로리 목표

    /** 총소모를 모르므로 목표와의 차이를 적자라고 하지 않고, 물어본 기간만 본다. */
    @ParameterizedTest
    @CsvSource({"THIS_WEEK, 근거 없음., 이번 주(2026-12-28~2026-12-30)", "THIS_MONTH, 이번 주만 확인할 수, 이번 달(2026-12-01~2026-12-30)"})
    void theCalorieTargetIsAComparisonAndNeverADeficit(String period, String reason, String range) {
        target("kcal_goal", "2300");
        diet("2026-12-30", 2300, null);
        diet("2026-12-29", 1500, null);
        diet("2026-12-29", 1200, null);
        diet("2026-12-28", 0, null);
        diet("2026-11-30", 9999, null);

        CoachToolResult answer = ask("CALORIE_DEFICIT", period);

        assertThat(answer.answer()).startsWith(neverOffered("CALORIE_DEFICIT", period).answer()).contains(reason, range,
            "실제 칼로리 적자가 아니에요", "3일 중 1일은", "덜 먹었다고 판단하지 않아요", "다른 날의 목표도 오늘과 같다고 가정");
        assertThat(answer.rows()).containsExactly(new Row("오늘 칼로리 목표 (2026-12-30)", "하루 2,300kcal"),
            new Row("2026-12-30", "2,300kcal (식단 1개) · 오늘 목표와 같음"),
            new Row("2026-12-29", "2,700kcal (식단 2개) · 오늘 목표보다 400kcal 많음"),
            new Row("2026-12-28", "0kcal (식단 1개) · 오늘 목표보다 2,300kcal 적음"));
        assertThat(answer.rows().toString()).doesNotContain("적자", "초과 섭취");
        assertThat(queried()).noneMatch(sql -> sql.contains("protein_g_min"));
    }

    @Test
    void noMealsMeansNoComparison() {
        target("kcal_goal", "2300");
        CoachToolResult answer = ask("CALORIE_DEFICIT", "LAST_MONTH");
        assertThat(answer.answer()).contains("지난달(2026-11-01~2026-11-30)에 공유된 식단이 없어", "먹지 않았다는 뜻은 아니에요");
        assertThat(answer.rows()).containsExactly(new Row("오늘 칼로리 목표 (2026-12-30)", "하루 2,300kcal"));
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL, 저장된 칼로리 목표가 없어", "0, 저장된 칼로리 목표(0kcal)로는"})
    void anUnsetCalorieTargetReadsNoMeals(String stored, String expected) {
        target("kcal_goal", stored.equals("NULL") ? null : stored);
        diet("2026-12-29", 700, null);
        CoachToolResult answer = ask("CALORIE_DEFICIT", "THIS_MONTH");
        assertThat(answer.answer()).contains(expected);
        assertThat(answer.rows()).isEmpty();
        assertThat(mockingDetails(shares).getInvocations()).noneMatch(call -> call.getMethod().getName().startsWith("received"));
    }

    /** 실제 총소모로 계산한 적자가 있으면 목표는 읽을 이유가 없다. */
    @Test
    void aRealDeficitNeedsNoTarget() {
        everythingRecorded();
        when(inquiries.answer("trainer", LINK, "ENERGY_DEFICIT")).thenReturn(CoachInsight.energy(LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 30), "출처", List.of(LocalDate.of(2026, 12, 28)), 500));
        assertThat(ask("CALORIE_DEFICIT", "THIS_WEEK").answer()).contains("500kcal 적자").doesNotContain("목표");
        assertThat(asked).isZero();
        assertThat(queried()).noneMatch(CoachHealthMetricsTest::optional);
    }

    // ---------------------------------------------------------------- 빈 연결

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theGrantsBeanIsOptional(boolean present) {
        CoachMetricGrants bean = (trainerId, linkId) -> OFF;
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(CoachHealthTools.class)
            .withPropertyValues("fit.trainer.enabled=true", "fit.trainer.help.enabled=true")
            .withBean(TrainerAccess.class, () -> mock(TrainerAccess.class)).withBean(TrainerLinks.class, () -> links)
            .withBean(TrainerConsent.class, () -> consent).withBean(TrainerShareService.class, () -> shares)
            .withBean(CoachInquiryService.class, () -> inquiries).withBean(JdbcTemplate.class, () -> jdbc);
        (present ? runner.withBean(CoachMetricGrants.class, () -> bean) : runner).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(ReflectionTestUtils.getField(context.getBean(CoachHealthTools.class), "grants"))
                .isSameAs(present ? bean : null);
        });
    }

    // ---------------------------------------------------------------- 준비

    private CoachHealthTools build() {
        CoachHealthTools built = new CoachHealthTools(mock(TrainerAccess.class), links, consent, shares, inquiries, jdbc);
        ReflectionTestUtils.setField(built, "clock", Clock.fixed(LocalDateTime.parse("2026-12-30T12:00")
            .atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneOffset.UTC));
        return built;
    }

    private CoachToolResult ask(String topic, String period) {
        return tools.answer("trainer", LINK, topic, period);
    }

    /** 켜고 끄는 기능이 아예 없는 도구의 답. */
    private CoachToolResult neverOffered(String topic, String period) {
        return build().answer("trainer", LINK, topic, period);
    }

    private void assertSameAsNeverOffered() {
        for (String topic : List.of("BODY_TREND", "PROTEIN_GOAL", "CALORIE_DEFICIT")) {
            for (String period : List.of("THIS_WEEK", "LAST_MONTH", "LAST_3_MONTHS")) {
                assertThat(ask(topic, period)).as(topic + " " + period).isEqualTo(neverOffered(topic, period));
            }
        }
    }

    private void grants(Grant always) {
        lookups(() -> always);
    }

    @SafeVarargs
    private void lookups(Supplier<Grant>... answers) {
        lookups.clear();
        lookups.addAll(Arrays.asList(answers));
    }

    private List<String> queried() {
        return mockingDetails(jdbc).getInvocations().stream().map(call -> String.valueOf((Object) call.getArgument(0)))
            .toList();
    }

    private static boolean optional(String sql) {
        return sql.contains("nutrition_targets") || sql.contains("body_composition");
    }

    private void everythingRecorded() {
        body(TWO_RECORDS);
        target("protein_g_min", "163.5");
        target("kcal_goal", "2345");
        diet("2026-12-29", 777, "41.5");
        diet("2026-11-20", 888, "51.5");
    }

    private void body(String stored) {
        when(jdbc.queryForList(contains("body_composition_snapshot"), eq(String.class), eq("member")))
            .thenReturn(Collections.singletonList(stored));
    }

    private void target(String column, String stored) {
        when(jdbc.queryForList(contains(column), eq(BigDecimal.class), eq("member")))
            .thenReturn(Collections.singletonList(stored == null ? null : new BigDecimal(stored)));
    }

    private void diet(String date, int kcal, String protein) {
        String shareId = "share-" + listed.size();
        listed.add(new ReceivedShareView(shareId, ShareItemType.DIET, date, "", ""));
        when(shares.receivedOne("trainer", LINK, shareId)).thenReturn(new ReceivedShareDetail(shareId, ShareItemType.DIET, "",
            "", new ShareContent(date, null, null, new Food("lunch", "합성음식", null, kcal,
                protein == null ? null : new BigDecimal(protein), null, null))));
    }
}
