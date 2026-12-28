package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.exercise.entity.ExerciseTierEntity;
import com.fitcore.api.domain.exercise.repository.ExerciseTierRepository;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.trainer.share.ShareContract.Exercise;
import com.fitcore.api.domain.trainer.share.ShareContract.ExerciseSet;
import com.fitcore.api.domain.trainer.share.ShareContract.Food;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;

/**
 * 원본에서 허용된 값만 뽑는다. 미리보기, 승인, 트레이너 조회가 모두 이 경로 하나를 쓴다.
 * 운동·식단은 필요한 컬럼만 SELECT 하므로 통증·근육통·메모는 메모리에도 올라오지 않는다.
 */
@Component
@RequiredArgsConstructor
class ShareItems {
    /** 카탈로그에 없는 운동 이름은 자유 입력일 수 있어 내보내지 않는다. */
    static final String CUSTOM_EXERCISE = "직접 입력한 운동";

    private static final Set<String> MEAL_TYPES = Set.of("breakfast", "lunch", "dinner", "snack");
    private static final Set<String> SET_TYPES =
        Set.of("working", "warmup", "drop", "failure", "timed", "distance", "interval");
    private static final ObjectMapper CANONICAL = JsonMapper.builder().build();

    private final NamedParameterJdbcTemplate jdbc;
    private final RoutineFinalRepository routines;
    private final ExerciseTierRepository catalog;

    /** ownerId 가 가진 기록이 아니거나 공유할 내용이 없으면 비어 있다. */
    Optional<ShareContent> read(String ownerId, ShareItemType type, String itemId) {
        return switch (type) {
            case ROUTINE -> routine(ownerId, itemId);
            case WORKOUT -> workout(ownerId, itemId);
            case DIET -> diet(ownerId, itemId);
        };
    }

    /** 고지 버전·연결·기록까지 묶는다. 다른 연결에서 받은 미리보기로는 승인할 수 없다. */
    String hash(String linkId, ShareItemType type, String itemId, ShareContent content) {
        try {
            byte[] json = CANONICAL.writeValueAsBytes(
                new Approved(ShareNotice.VERSION, linkId, type.name(), itemId, content));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            // 원인 메시지에는 기록 내용이 섞일 수 있어 붙이지 않는다.
            throw new IllegalStateException("share hash failed");
        }
    }

    record Approved(String notice, String linkId, String itemType, String itemId, ShareContent content) {
    }

    private Optional<ShareContent> routine(String ownerId, String itemId) {
        FinalRoutinePayload payload = routines.findById(itemId)
            .filter(routine -> ownerId.equals(routine.getUserId()))
            .map(RoutineFinalEntity::getFinalRoutinePayload)
            .orElse(null);
        if (payload == null || payload.getRoutineBlocks() == null) return Optional.empty();

        Map<Source, List<ExerciseSet>> grouped = new LinkedHashMap<>();
        payload.getRoutineBlocks().stream()
            .filter(Objects::nonNull)
            .sorted(Comparator.comparingInt(RoutineBlock::getOrder))
            .forEach(block -> {
                var sets = grouped.computeIfAbsent(
                    new Source(block.getOrder(), block.getExerciseId(), block.getExerciseName()), key -> new ArrayList<>());
                if (block.getPrescription() == null) return;
                for (Prescription set : block.getPrescription()) {
                    if (set == null) continue;
                    // 목표 무게는 최근 기록에서 채워지는 값이라 루틴 공유에서는 뺀다.
                    sets.add(new ExerciseSet(sets.size() + 1, setType(set.getSetType()),
                        set.getTargetReps(), null, set.getTargetRestSec()));
                }
            });
        Integer minutes = payload.getTotalEstimatedTime() > 0 ? payload.getTotalEstimatedTime() : null;
        return exerciseContent(null, minutes, grouped);
    }

    private Optional<ShareContent> workout(String ownerId, String itemId) {
        record Header(String date, Integer minutes) {
        }
        MapSqlParameterSource params = params(ownerId, itemId);
        List<Header> found = jdbc.query("SELECT workout_date, duration_min FROM workout_sessions"
                + " WHERE workout_session_id = :itemId AND user_id = :ownerId",
            params, (rs, row) -> new Header(rs.getObject("workout_date", LocalDate.class).toString(),
                rs.getObject("duration_min", Integer.class)));
        if (found.isEmpty()) return Optional.empty();

        Map<Source, List<ExerciseSet>> grouped = new LinkedHashMap<>();
        jdbc.query("SELECT exercise_order, exercise_id, exercise_name_snapshot, set_type, weight_kg, reps, rest_sec"
                + " FROM workout_sets WHERE workout_session_id = :itemId"
                + " ORDER BY exercise_order, set_index, workout_set_id",
            params, rs -> {
                var sets = grouped.computeIfAbsent(new Source(rs.getObject("exercise_order", Integer.class),
                    rs.getString("exercise_id"), rs.getString("exercise_name_snapshot")), key -> new ArrayList<>());
                sets.add(new ExerciseSet(sets.size() + 1, setType(rs.getString("set_type")), rs.getInt("reps"),
                    plain(rs.getBigDecimal("weight_kg")), rs.getObject("rest_sec", Integer.class)));
            });
        return exerciseContent(found.getFirst().date(), found.getFirst().minutes(), grouped);
    }

    private Optional<ShareContent> diet(String ownerId, String itemId) {
        // amount_raw·logged_at·source 와 미량영양소는 지도에 꼭 필요하지 않아 뺀다.
        return jdbc.query("SELECT log_date, meal_type, food_name, amount_g, kcal, protein_g, carbs_g, fat_g"
                + " FROM diet_logs WHERE id = :itemId AND user_id = :ownerId AND is_deleted = 0",
            params(ownerId, itemId), (rs, row) -> {
                String meal = rs.getString("meal_type");
                return new ShareContent(rs.getObject("log_date", LocalDate.class).toString(), null, null,
                    new Food(meal != null && MEAL_TYPES.contains(meal) ? meal : null,
                        rs.getString("food_name"), plain(rs.getBigDecimal("amount_g")), rs.getInt("kcal"),
                        plain(rs.getBigDecimal("protein_g")), plain(rs.getBigDecimal("carbs_g")),
                        plain(rs.getBigDecimal("fat_g"))));
            }).stream().findFirst();
    }

    private static MapSqlParameterSource params(String ownerId, String itemId) {
        return new MapSqlParameterSource().addValue("ownerId", ownerId).addValue("itemId", itemId);
    }

    /** 원본의 운동 한 줄. 이름과 id 는 카탈로그 이름을 찾는 데만 쓴다. */
    private record Source(Integer order, String exerciseId, String name) {
        Long catalogId() {
            return exerciseId != null && exerciseId.matches("[0-9]{1,18}") ? Long.valueOf(exerciseId) : null;
        }
    }

    private Optional<ShareContent> exerciseContent(String date, Integer minutes, Map<Source, List<ExerciseSet>> grouped) {
        grouped.values().removeIf(List::isEmpty);
        if (grouped.isEmpty()) return Optional.empty();
        Map<Source, String> names = catalogNames(grouped.keySet());
        List<Exercise> exercises = new ArrayList<>();
        grouped.forEach((source, sets) -> exercises.add(new Exercise(names.get(source), List.copyOf(sets))));
        return Optional.of(new ShareContent(date, minutes, List.copyOf(exercises), null));
    }

    private Map<Source, String> catalogNames(Collection<Source> sources) {
        Set<Long> ids = sources.stream().map(Source::catalogId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> byId = new HashMap<>();
        catalog.findAllById(ids).forEach(exercise -> byId.put(exercise.getId(), displayName(exercise)));

        Map<Source, String> names = new HashMap<>();
        List<ExerciseTierEntity> all = null;
        for (Source source : sources) {
            String name = byId.get(source.catalogId());
            if (name == null) {
                // id 가 카탈로그 번호가 아니어도 이름이 카탈로그와 똑같으면 자유 입력이 아니다.
                if (all == null) all = catalog.findAll();
                name = all.stream().filter(exercise -> sameName(exercise, source.name()))
                    .map(ShareItems::displayName).filter(Objects::nonNull).findFirst().orElse(CUSTOM_EXERCISE);
            }
            names.put(source, name);
        }
        return names;
    }

    private static boolean sameName(ExerciseTierEntity exercise, String name) {
        if (name == null || name.isBlank()) return false;
        String wanted = name.strip();
        return (exercise.getNameKr() != null && wanted.equalsIgnoreCase(exercise.getNameKr().strip()))
            || (exercise.getNameEn() != null && wanted.equalsIgnoreCase(exercise.getNameEn().strip()));
    }

    private static String displayName(ExerciseTierEntity exercise) {
        if (exercise.getNameKr() != null && !exercise.getNameKr().isBlank()) return exercise.getNameKr().strip();
        if (exercise.getNameEn() != null && !exercise.getNameEn().isBlank()) return exercise.getNameEn().strip();
        return null;
    }

    private static String setType(String value) {
        return value != null && SET_TYPES.contains(value) ? value : "working";
    }

    /** 70.00 과 70 이 같은 해시가 되도록 맞춘다. */
    private static BigDecimal plain(BigDecimal value) {
        if (value == null) return null;
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
