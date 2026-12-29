package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.Exercise;
import com.fitcore.api.domain.trainer.share.ShareContract.ExerciseSet;
import com.fitcore.api.domain.trainer.share.ShareContract.Food;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareDetail;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 계산 규칙만 본다. 권한과 실제 공유는 CoachHealthToolsAccessTest 가 확인한다. 시계는 KST 2026-12-30(수), 모두 합성 자료다. */
class CoachHealthToolsTest {
    private static final String LINK = "00000000-0000-4000-8000-000000000001";
    private static final String BENCH = "바벨 벤치프레스";

    private final TrainerShareService shares = mock(TrainerShareService.class);
    private final CoachInquiryService inquiries = mock(CoachInquiryService.class);
    private final List<ReceivedShareView> listed = new ArrayList<>();
    private CoachHealthTools tools;

    @BeforeEach
    void setUp() {
        TrainerLinks links = mock(TrainerLinks.class);
        TrainerConsent consent = mock(TrainerConsent.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(links.active(LINK)).thenReturn(true);
        when(links.trainerId(LINK)).thenReturn("trainer");
        when(links.memberId(LINK)).thenReturn("member");
        when(consent.sensitiveEpoch("member")).thenReturn(OptionalLong.of(1));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(0);
        when(shares.received("trainer", LINK)).thenReturn(listed);
        tools = new CoachHealthTools(mock(TrainerAccess.class), links, consent, shares, inquiries, jdbc);
        setClock("2026-12-30T12:00");
    }

    // ---------------------------------------------------------------- 추세

    @ParameterizedTest
    @CsvSource({"80 82.5 82.5 85 87.5, 오르는 흐름", "87.5 85 85 82.5 80, 내려가는 흐름", "80 80 81 80 80, 큰 변화가 없어요",
        // 하루가 잘못 적혔거나 하루만 가볍게 했어도 방향이 바뀌지 않는다.
        "80 82.5 180 85 87.5, 오르는 흐름", "180 80 80 80 80, 큰 변화가 없어요", "80 80 80 80 180, 큰 변화가 없어요",
        "80 82.5 85 87.5 40, 오르는 흐름"})
    void theTrendComparesEveryDayInsteadOfTheFirstAndTheLast(String weights, String expected) {
        weekly("2026-11-25", weights);
        assertThat(ask("BENCH_TREND", "LAST_3_MONTHS").answer()).contains(expected, "바벨 벤치프레스");
    }

    @Test
    void tooFewDaysShowTheMeasuredSetsWithoutATrend() {
        weekly("2026-12-02", "80 85 90 95");
        CoachToolResult answer = ask("BENCH_TREND", "LAST_3_MONTHS");

        assertThat(answer.answer()).contains("4일뿐", "판단하지 않았어요").doesNotContain("오르는");
        assertThat(answer.rows()).containsExactly(new Row("첫 기록 (2026-12-02)", "80kg × 5회"),
            new Row("최근 기록 (2026-12-23)", "95kg × 5회"), new Row("최고 기록 (2026-12-23)", "95kg × 5회"),
            new Row("비교한 날", "4일"));
    }

    /** 다섯 날이라도 며칠 안에 몰려 있으면 추세가 아니다. */
    @Test
    void fiveDaysInOneWeekAreNotATrend() {
        for (int day = 24; day <= 28; day++) bench("2026-12-" + day, String.valueOf(60 + day), 5);
        assertThat(ask("BENCH_TREND", "LAST_14_DAYS").answer()).contains("판단하지 않았어요");
    }

    /** 워밍업, 드롭, 다른 변형, 직접 입력한 운동은 벤치 최고 기록이 아니고, 무게가 없는 날은 0kg 이 아니다. */
    @Test
    void onlyWeighedWorkingSetsOfTheSameLiftCount() {
        workout("2026-12-21", exercise(BENCH, set("warmup", "120", 5), set("drop", "110", 5), set("working", "80", 5),
            set("failure", "80", 7)), exercise("인클라인 바벨 벤치프레스", set("working", "130", 5)),
            exercise("스미스 머신 벤치프레스", set("working", "140", 5)), exercise("직접 입력한 운동", set("working", "150", 5)));
        workout("2026-12-22", exercise(BENCH, set("working", null, 5)));
        workout("2026-12-23", exercise(BENCH, set("working", "0", 5), set("working", "900", 5), set("working", "80", 0)));

        CoachToolResult answer = ask("BENCH_TREND", "THIS_MONTH");

        assertThat(answer.rows()).containsExactly(new Row("최근 기록 (2026-12-21)", "80kg × 7회"),
            new Row("최고 기록 (2026-12-21)", "80kg × 7회"), new Row("비교한 날", "1일"),
            new Row("무게를 알 수 없어 뺀 날", "2일"));
    }

    @Test
    void noBenchIsUnknownNotZero() {
        workout("2026-12-22", exercise(BENCH, set("working", null, 5)));
        CoachToolResult answer = ask("PLATEAU", "THIS_MONTH");
        assertThat(answer.answer()).contains("판단하지 않았어요", "하지 않았다는 뜻은 아니에요").doesNotContain("0kg");
        assertThat(answer.rows()).containsExactly(new Row("무게를 알 수 없어 뺀 날", "1일"));
    }

    // ---------------------------------------------------------------- 정체

    @ParameterizedTest
    @CsvSource({"80 85 85 85 85, 정체로 볼 수 있어요", "80 85 82.5 85 82.5, 정체로 볼 수 있어요",
        "80 82.5 85 87.5 90, 정체로 보이지 않아요", "90 87.5 85 82.5 80, 내려가고 있어요",
        "80 81 180 85 87.5 90 92.5, 정체로 보지 않았어요"})
    void aPlateauNeedsThreeWeeksWithoutANewBest(String weights, String expected) {
        weekly("2026-11-10", weights);
        assertThat(ask("PLATEAU", "LAST_3_MONTHS").answer()).contains(expected).doesNotContain("null");
    }

    /** 무게가 같아도 횟수가 늘면 새 기록이다. */
    @Test
    void moreRepsAtTheSameWeightIsANewBest() {
        LocalDate date = LocalDate.of(2026, 11, 25);
        for (int reps = 5; reps < 10; reps++, date = date.plusDays(7)) bench(date.toString(), "80", reps);
        assertThat(ask("PLATEAU", "LAST_3_MONTHS").answer()).contains("정체로 보이지 않아요", "2026-12-23");
    }

    @Test
    void aShortPeriodOrTooFewLaterSessionsIsNotCalledAPlateau() {
        for (int day = 18; day <= 29; day += 2) bench("2026-12-" + day, "80", 5);
        assertThat(ask("PLATEAU", "LAST_14_DAYS").answer()).contains("부족해").doesNotContain("볼 수 있어요");

        listed.clear();
        for (String date : List.of("2026-10-05", "2026-10-12", "2026-10-19")) bench(date, "80", 5);
        bench("2026-10-26", "90", 5);
        bench("2026-12-21", "80", 5);
        assertThat(ask("PLATEAU", "LAST_3_MONTHS").answer()).contains("1일뿐").doesNotContain("볼 수 있어요");
    }

    // ---------------------------------------------------------------- 단백질

    @Test
    void proteinKeepsUnknownApartFromZeroAndNeverJudgesTheGoal() {
        diet("2026-12-29", "30.5");
        diet("2026-12-29", "20");
        diet("2026-12-29", null);
        diet("2026-12-28", "0");
        diet("2026-12-27", null);

        CoachToolResult answer = ask("PROTEIN_GOAL", "LAST_14_DAYS");

        assertThat(answer.rows()).containsExactly(new Row("2026-12-29", "50.5g (식단 2개) + 미기록 1개"),
            new Row("2026-12-28", "0g (식단 1개)"), new Row("2026-12-27", "단백질 미기록 (식단 1개)"));
        assertThat(answer.answer()).contains("3일", "하루 전체 섭취량이 아닐 수", "달성 여부는 판단하지 않아요");
        // 음식 이름은 답에 필요하지 않다.
        assertThat(answer.toString()).doesNotContain("합성음식");
    }

    @Test
    void proteinWithoutAnyValueIsNotZeroAndCutRowsAreAnnounced() {
        assertThat(ask("PROTEIN_GOAL", "THIS_WEEK").answer()).contains("공유된 식단이 없어", "먹지 않았다는 뜻은 아니에요");
        diet("2026-12-29", null);
        assertThat(ask("PROTEIN_GOAL", "THIS_WEEK").answer()).contains("0g이라는 뜻은 아니에요");

        for (int day = 10; day <= 21; day++) diet("2026-12-" + day, "10");
        CoachToolResult answer = ask("PROTEIN_GOAL", "THIS_MONTH");
        assertThat(answer.rows()).hasSize(10);
        assertThat(answer.answer()).contains("13일", "최근 10일만");
    }

    // ---------------------------------------------------------------- 적자

    @ParameterizedTest
    @CsvSource({"1200, '1,200kcal 적자'", "-500, 500kcal 초과 섭취", "0, 같아요"})
    void aVerifiedDeficitIsRepeatedWithItsSign(int kcal, String expected) {
        when(inquiries.answer("trainer", LINK, "ENERGY_DEFICIT")).thenReturn(CoachInsight.energy(
            LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 30), "출처", List.of(LocalDate.of(2026, 12, 28)), kcal));
        CoachToolResult answer = ask("CALORIE_DEFICIT", "THIS_WEEK");
        assertThat(answer.answer()).contains(expected, "추정치");
        assertThat(answer.rows()).containsExactly(new Row("계산한 날", "2026-12-28"));
    }

    @Test
    void aDeficitWithoutEvidenceOrForAnotherPeriodHasNoNumber() {
        when(inquiries.answer("trainer", LINK, "ENERGY_DEFICIT")).thenReturn(CoachInsight.unavailable(
            CoachInsight.Topic.ENERGY_DEFICIT, LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 30), "출처", "근거 없음"));
        assertThat(ask("CALORIE_DEFICIT", "THIS_WEEK").answer()).isEqualTo("근거 없음");

        CoachInquiryService untouched = mock(CoachInquiryService.class);
        ReflectionTestUtils.setField(tools, "inquiries", untouched);
        CoachToolResult answer = ask("CALORIE_DEFICIT", "LAST_MONTH");
        assertThat(answer.answer()).contains("이번 주만").doesNotContain("kcal");
        assertThat(answer.rows()).isEmpty();
        verifyNoInteractions(untouched);
    }

    // ---------------------------------------------------------------- 기간과 입력

    /** 시계는 UTC 지만 날짜는 KST 로 바뀐다. 양 끝 날짜를 포함하고 바로 바깥은 뺀다. */
    @ParameterizedTest
    @CsvSource({"2026-12-30T12:00, TODAY, 2026-12-30, 2026-12-30", "2026-12-30T12:00, THIS_WEEK, 2026-12-28, 2026-12-30",
        "2026-12-30T12:00, THIS_MONTH, 2026-12-01, 2026-12-30", "2026-12-30T12:00, LAST_MONTH, 2026-11-01, 2026-11-30",
        "2026-12-30T12:00, LAST_14_DAYS, 2026-12-17, 2026-12-30",
        "2026-12-30T12:00, LAST_3_MONTHS, 2026-10-01, 2026-12-30",
        "2026-12-31T23:59, THIS_MONTH, 2026-12-01, 2026-12-31", "2027-01-01T00:00, THIS_MONTH, 2027-01-01, 2027-01-01",
        "2027-01-01T00:00, LAST_MONTH, 2026-12-01, 2026-12-31"})
    void periodsAreInclusiveKoreanDates(String now, String period, LocalDate from, LocalDate to) {
        setClock(now);
        diet(from.minusDays(1).toString(), "10");
        diet(from.toString(), "20");
        if (!to.equals(from)) diet(to.toString(), "30");
        diet(to.plusDays(1).toString(), "40");

        CoachToolResult answer = ask("PROTEIN_GOAL", period);

        assertThat(answer.answer()).contains(from.equals(to) ? "(" + to + ")" : "(" + from + "~" + to + ")");
        assertThat(answer.rows()).extracting(Row::label).containsExactlyElementsOf(
            to.equals(from) ? List.of(to.toString()) : List.of(to.toString(), from.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL"})
    void nextWeekHasNoRecordsYet(String topic) {
        CoachToolResult answer = ask(topic, "NEXT_WEEK");
        assertThat(answer.answer()).contains("2027-01-04~2027-01-10", "아직 오지 않아");
        verifyNoInteractions(shares, inquiries);
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL,TODAY", "SECRET,TODAY", "AGENDA,TODAY", "bench_trend,TODAY", "BENCH_TREND,NULL",
        "BENCH_TREND,SECRET", "BENCH_TREND,today"}, nullValues = "NULL")
    void onlyItsOwnTopicsAndKnownPeriodsAreAcceptedWithoutEchoingInput(String topic, String period) {
        assertThatThrownBy(() -> ask(topic, period)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE);
            assertThat(String.valueOf(e.getMessage())).doesNotContain("SECRET");
        });
        verifyNoInteractions(shares, inquiries);
    }

    // ---------------------------------------------------------------- 조회 실패

    /** 하나만 읽지 못해도, 목록과 내용의 날짜가 달라도 나머지를 전체처럼 답하지 않는다. */
    @ParameterizedTest
    @CsvSource({"BENCH_TREND,FAILS", "PLATEAU,FAILS", "PROTEIN_GOAL,FAILS", "BENCH_TREND,REDATED", "PROTEIN_GOAL,REDATED"})
    void oneUnreadableShareMakesTheAnswerUnavailable(String topic, String flaw) {
        weekly("2026-11-25", "80 82.5 85 87.5 90");
        diet("2026-12-29", "30");
        ReceivedShareView last = listed.get(topic.equals("PROTEIN_GOAL") ? listed.size() - 1 : 0);
        if (flaw.equals("FAILS")) {
            when(shares.receivedOne("trainer", LINK, last.shareId())).thenThrow(new IllegalStateException("SECRET"));
        } else {
            ShareContent read = shares.receivedOne("trainer", LINK, last.shareId()).content();
            when(shares.receivedOne("trainer", LINK, last.shareId())).thenReturn(new ReceivedShareDetail(last.shareId(),
                last.itemType(), "", "", new ShareContent("2026-12-01", null, read.exercises(), read.food())));
        }

        CoachToolResult answer = ask(topic, "LAST_3_MONTHS");

        assertThat(answer.answer()).contains("확인할 수 없어").doesNotContain("SECRET");
        assertThat(answer.rows()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void isNotRegisteredUnlessBothFlagsAreOn(boolean trainer, boolean help) {
        new ApplicationContextRunner().withUserConfiguration(CoachHealthTools.class)
            .withPropertyValues("fit.trainer.enabled=" + trainer, "fit.trainer.help.enabled=" + help)
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachHealthTools.class));
    }

    // ---------------------------------------------------------------- 준비

    private CoachToolResult ask(String topic, String period) {
        return tools.answer("trainer", LINK, topic, period);
    }

    private void setClock(String koreanTime) {
        ReflectionTestUtils.setField(tools, "clock", Clock.fixed(
            LocalDateTime.parse(koreanTime).atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneOffset.UTC));
    }

    private void weekly(String first, String weights) {
        LocalDate date = LocalDate.parse(first);
        for (String weight : weights.split(" ")) {
            bench(date.toString(), weight, 5);
            date = date.plusDays(7);
        }
    }

    private void bench(String date, String weight, int reps) {
        workout(date, exercise(BENCH, set("working", weight, reps)));
    }

    private static Exercise exercise(String name, ExerciseSet... sets) {
        return new Exercise(name, List.of(sets));
    }

    private static ExerciseSet set(String type, String weight, int reps) {
        return new ExerciseSet(1, type, reps, weight == null ? null : new BigDecimal(weight), null);
    }

    private void workout(String date, Exercise... exercises) {
        share(ShareItemType.WORKOUT, new ShareContent(date, 45, List.of(exercises), null));
    }

    private void diet(String date, String protein) {
        share(ShareItemType.DIET, new ShareContent(date, null, null, new Food("lunch", "합성음식", null, 777,
            protein == null ? null : new BigDecimal(protein), null, null)));
    }

    private void share(ShareItemType type, ShareContent content) {
        String shareId = "share-" + listed.size();
        listed.add(new ReceivedShareView(shareId, type, content.date(), "", ""));
        when(shares.receivedOne("trainer", LINK, shareId))
            .thenReturn(new ReceivedShareDetail(shareId, type, "", "", content));
    }
}
