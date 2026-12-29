package com.fitcore.api.domain.trainer.care;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.fitcore.api.domain.trainer.care.CareContract.CareDietDay;
import com.fitcore.api.domain.trainer.care.CareContract.CareFood;
import com.fitcore.api.domain.trainer.care.CareRecords.Meal;

/** 공유한 음식을 날짜마다 더한다. */
final class CareMeals {
    private static final List<String> ORDER = List.of("breakfast", "lunch", "dinner", "snack");

    private CareMeals() {
    }

    /** from 부터의 날, 최근 날부터. 하루 안에서는 끼니 순서이고 끼니를 모르는 음식이 마지막이다. */
    static List<CareDietDay> since(LocalDate from, List<Meal> meals) {
        return meals.stream().filter(meal -> !meal.date().isBefore(from))
            .collect(Collectors.groupingBy(Meal::date, () -> new TreeMap<>(Collections.reverseOrder()), Collectors.toList()))
            .entrySet().stream().map(day -> day(day.getKey(), day.getValue())).toList();
    }

    private static CareDietDay day(LocalDate date, List<Meal> meals) {
        int kcal = meals.stream().mapToInt(meal -> meal.food().kcal()).sum();
        List<BigDecimal> protein = meals.stream().map(meal -> meal.food().proteinG()).toList();
        // 모르는 단백질을 0 으로 더하면 적게 먹은 것처럼 보인다.
        BigDecimal total = protein.stream().anyMatch(Objects::isNull) ? null
            : CareQueries.plain(protein.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        return new CareDietDay(date.toString(), kcal, total, meals.stream()
            .sorted(Comparator.comparingInt((Meal meal) -> order(meal.food().mealType())).thenComparing(Meal::shareId))
            .map(meal -> new CareFood(meal.shareId(), meal.food().mealType(), meal.food().name(), meal.food().kcal(),
                meal.food().proteinG()))
            .toList());
    }

    private static int order(String meal) {
        return meal == null ? ORDER.size() : ORDER.indexOf(meal);
    }
}
