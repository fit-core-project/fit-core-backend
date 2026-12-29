package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.sandbox.CoachNutritionPlan.Body;
import com.fitcore.api.domain.trainer.sandbox.CoachNutritionPlan.Day;
import com.fitcore.api.domain.trainer.sandbox.CoachNutritionPlan.Food;

/** 지어낸 계획이 손으로 계산한 표, 공유 상한, 저장 API 의 범위와 맞는지만 본다. */
class CoachNutritionPlanTest {

    static IntStream numbers() {
        return IntStream.rangeClosed(1, 10);
    }

    @ParameterizedTest
    @MethodSource("numbers")
    void everyPlanMatchesTheHandCalculatedTable(int number) {
        CoachNutritionPlan plan = CoachNutritionPlan.of(number);
        CoachNutritionExpected expected = CoachNutritionExpected.of(number);

        assertThat(expected.number()).isEqualTo(number);
        assertThat(plan.kcalGoal()).isEqualTo(expected.kcalGoal());
        assertThat(plan.proteinGoalG()).isEqualTo(expected.proteinGoalG());
        assertThat(plan.days().stream().map(CoachNutritionPlanTest::compact).collect(Collectors.joining(" ")))
            .isEqualTo(expected.days());
        assertThat(plan.days()).filteredOn(day -> kcal(day) > plan.kcalGoal()).hasSize(expected.metKcal());
        assertThat(plan.days()).filteredOn(day -> known(day) > 0).hasSize(expected.knownProtein());
        assertThat(plan.days()).filteredOn(day -> known(day) > 0 && protein(day) >= plan.proteinGoalG())
            .hasSize(expected.metProtein());
        assertThat(plan.days().stream().mapToInt(day -> day.foods().size()).sum()).isEqualTo(expected.dietCount());
    }

    @ParameterizedTest
    @MethodSource("numbers")
    void datesStayInsideWhatTheCoachToolsRead(int number) {
        CoachNutritionPlan plan = CoachNutritionPlan.of(number);
        List<Integer> days = plan.days().stream().map(Day::daysAgo).toList();
        assertThat(days).as("the base date is always in this week").startsWith(0).isSorted().doesNotHaveDuplicates()
            .allMatch(day -> day >= 0 && day <= 9);
        assertThat(days.getLast()).as("7 to 10 days").isBetween(6, 9);
        assertThat(expectedItems(plan)).as("item shares per member").isLessThanOrEqualTo(28);

        List<Integer> measured = plan.bodies().stream().map(Body::daysAgo).toList();
        assertThat(measured).hasSizeBetween(3, 4).doesNotHaveDuplicates().allMatch(day -> day >= 0 && day <= 84);
        assertThat(plan.bodies()).allSatisfy(body -> {
            assertThat(new BigDecimal(body.weightKg())).isBetween(new BigDecimal(20), new BigDecimal(300));
            assertThat(new BigDecimal(body.muscleKg())).isBetween(new BigDecimal(5), new BigDecimal(100));
            assertThat(new BigDecimal(body.fatPct())).isBetween(new BigDecimal(1), new BigDecimal(60));
        });
    }

    @Test
    void theMembersDiffer() {
        assertThat(numbers().mapToObj(CoachNutritionPlan::of)).doesNotHaveDuplicates().hasSize(10);
        assertThat(CoachNutritionExpected.ALL.stream().map(CoachNutritionExpected::days)).doesNotHaveDuplicates();
        assertThat(CoachNutritionExpected.ALL.stream().map(CoachNutritionExpected::body)).doesNotHaveDuplicates();
    }

    @Test
    void foodsAreOrdinaryManualEntries() {
        assertThat(Food.values()).allSatisfy(food -> {
            assertThat(food.mealType()).isIn("breakfast", "lunch", "dinner", "snack");
            assertThat(food.foodName).isNotBlank().hasSizeLessThanOrEqualTo(255);
            assertThat(food.kcal()).isBetween(1, 5000);
        });
        assertThat(Food.S3.proteinG).as("not recorded, which is not zero").isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 11})
    void thereIsNoPlanForAnyoneElse(int number) {
        assertThatThrownBy(() -> CoachNutritionPlan.of(number)).isInstanceOf(IllegalArgumentException.class);
    }

    private static int expectedItems(CoachNutritionPlan plan) {
        return plan.days().stream().mapToInt(day -> day.foods().size()).sum();
    }

    private static String compact(Day day) {
        long unknown = day.foods().size() - known(day);
        return "%d:%d/%d/%d%s".formatted(day.daysAgo(), kcal(day), protein(day), day.foods().size(),
            unknown == 0 ? "" : "+" + unknown);
    }

    private static int kcal(Day day) {
        return day.foods().stream().mapToInt(Food::kcal).sum();
    }

    private static int protein(Day day) {
        return day.foods().stream().filter(food -> food.proteinG != null).mapToInt(food -> food.proteinG).sum();
    }

    private static long known(Day day) {
        return day.foods().stream().filter(food -> food.proteinG != null).count();
    }
}
