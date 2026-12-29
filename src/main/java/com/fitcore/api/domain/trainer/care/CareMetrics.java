package com.fitcore.api.domain.trainer.care;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.care.CareContract.CareBody;
import com.fitcore.api.domain.trainer.care.CareContract.CareTargets;

/**
 * 한 회원의 체성분과 오늘 영양 목표. 회원이 켰는지는 부르는 쪽이 읽기 전과 뒤에 확인한다. 코치 도우미의 답(CoachHealthTools)과 같은
 * 값과 범위만 쓴다.
 */
@Component
@RequiredArgsConstructor
class CareMetrics {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final BigDecimal MAX_KCAL_TARGET = BigDecimal.valueOf(10_000);
    private static final BigDecimal MAX_PROTEIN_TARGET_G = BigDecimal.valueOf(1_000);

    private final CareQueries queries;

    /** 같은 날 값이 서로 다르면 어느 쪽이 맞는지 알 수 없어 그 지표를 뺀다. 80 과 80.0 은 같은 값이다. */
    private record Day(TreeSet<BigDecimal> weight, TreeSet<BigDecimal> fat, TreeSet<BigDecimal> muscle) {
        Day() {
            this(new TreeSet<>(), new TreeSet<>(), new TreeSet<>());
        }

        Optional<CareBody> view(LocalDate date) {
            CareBody body = new CareBody(date.toString(), only(weight), only(fat), only(muscle));
            return body.weightKg() == null && body.bodyFatPct() == null && body.muscleKg() == null
                ? Optional.empty() : Optional.of(body);
        }

        private static BigDecimal only(TreeSet<BigDecimal> values) {
            return values.size() == 1 ? CareQueries.plain(values.first()) : null;
        }
    }

    /**
     * from 부터 today 까지의 측정, 최근 날부터. 측정일과 세 지표만 꺼내고, 날짜를 알 수 없는 기록은 뺀다. 프로필의 현재 체중은 언제 잰
     * 값인지 알 수 없어 쓰지 않는다.
     *
     * @return 저장된 기록을 읽을 수 없으면 비어 있다. 측정이 없는 것과 다르다.
     */
    Optional<List<CareBody>> body(String memberId, LocalDate from, LocalDate today) {
        List<String> stored = queries.in(List.of(memberId),
            "SELECT body_composition_snapshot FROM user_profiles WHERE user_id IN (:ids) AND is_deleted = 0", Map.of(),
            (rs, row) -> rs.getString("body_composition_snapshot"));
        return stored.isEmpty() ? Optional.of(List.of()) : records(stored.getFirst()).map(records -> {
            TreeMap<LocalDate, Day> days = new TreeMap<>(Collections.reverseOrder());
            for (JsonNode record : records) {
                measuredOn(record).filter(date -> !date.isBefore(from) && !date.isAfter(today)).ifPresent(date -> {
                    Day day = days.computeIfAbsent(date, key -> new Day());
                    value(record, "bodyWeightKg", 20, 300).ifPresent(day.weight()::add);
                    value(record, "bodyFatPct", 1, 60).ifPresent(day.fat()::add);
                    value(record, "skeletalMuscleMassKg", 5, 100).ifPresent(day.muscle()::add);
                });
            }
            return days.entrySet().stream().flatMap(day -> day.getValue().view(day.getKey()).stream()).toList();
        });
    }

    CareTargets targets(String memberId) {
        return queries.in(List.of(memberId),
            "SELECT kcal_goal, protein_g_min FROM nutrition_targets WHERE user_id IN (:ids) AND is_deleted = 0", Map.of(),
            (rs, row) -> new CareTargets(target(rs.getBigDecimal("kcal_goal"), MAX_KCAL_TARGET),
                target(rs.getBigDecimal("protein_g_min"), MAX_PROTEIN_TARGET_G)))
            .stream().findFirst().orElse(new CareTargets(null, null));
    }

    /** 0 이하이거나 터무니없이 큰 목표로는 견줄 수 없다. */
    private static BigDecimal target(BigDecimal value, BigDecimal max) {
        return value == null || value.signum() <= 0 || value.compareTo(max) > 0 ? null : CareQueries.plain(value);
    }

    private static Optional<JsonNode> records(String stored) {
        try {
            JsonNode read = JSON.readTree(stored);
            if (read.isNull()) return Optional.of(JSON.createArrayNode());
            return Optional.of(read).filter(JsonNode::isArray);
        } catch (JsonProcessingException e) {
            // 예외의 문구에는 저장된 값이 들어 있어 남기지 않는다.
            return Optional.empty();
        }
    }

    private static Optional<LocalDate> measuredOn(JsonNode record) {
        try {
            return Optional.ofNullable(record.path("measuredAt").textValue()).map(LocalDate::parse);
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private static Optional<BigDecimal> value(JsonNode record, String field, int min, int max) {
        return Optional.of(record.path(field)).filter(JsonNode::isNumber).map(JsonNode::decimalValue)
            .filter(value -> value.compareTo(BigDecimal.valueOf(min)) >= 0 && value.compareTo(BigDecimal.valueOf(max)) <= 0);
    }
}
