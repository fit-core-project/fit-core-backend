package com.fitcore.api.domain.routine.service;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.SplitType;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext.PainArea;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext.Profile;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext.RecentSet;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext.Strength;

/**
 * 로그인한 본인의 프로필과 최근 세 세션의 본 세트를 읽는다. fit-core-ai 의 engines/db_queries.py 와 같은 기준이다.
 *
 * <p>누구의 기록을 읽을지 인자로 받지 않는다. 요청에 적힌 id 가 들어올 길이 없다. 샌드박스에서는 합성 계정의 기록이다.
 * 조회나 해석에 실패하면 예외로 끝나고, 읽은 값은 로그나 예외 문구에 넣지 않는다.
 */
@Component
@RequiredArgsConstructor
public class RoutineContextReader {
    /** AI 서버는 이 글자가 하나라도 있으면 요청 전체를 거부한다. 프롬프트의 변수나 구역으로 읽힐 수 있기 때문이다. */
    private static final Pattern REFUSED = Pattern.compile("[{}\\x00-\\x1f\\x7f-\\x9f\\u2028\\u2029]");
    /** AI 서버가 받는 strength_baseline 의 키 수. 기록 하나가 id 와 이름으로 두 개를 쓴다. */
    private static final int MAX_BASELINE_KEYS = 500;

    private final SecurityUtils securityUtils;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    private record Exercise(long id, String nameKr, String nameEn, String muscle, String equipment, String movement) {
    }

    /** 외부 호출 전에 트랜잭션이 끝나야 한다. PaidAiInterceptor 는 트랜잭션 안의 호출을 거부한다. */
    @Transactional(readOnly = true)
    public RoutineContext forCurrentUser() {
        String userId = securityUtils.getCurrentUserId();
        return new RoutineContext(userId, profile(userId), recentSets(userId));
    }

    private Profile profile(String userId) {
        return jdbc.query("""
            SELECT goal_type, split_type, split_label, experience_level, strength_baseline, equipment_access, pain_areas
            FROM user_profiles
            WHERE user_id = ? AND is_deleted = 0
            """, (rs, row) -> profile(rs), userId).stream().findFirst().orElse(null);
    }

    /** AI 서버는 goal_type 과 split_type 이 비어 있으면 요청 전체를 거부한다. 고르지 않은 회원은 기본값으로 보낸다. */
    private Profile profile(ResultSet rs) throws SQLException {
        String goal = rs.getString("goal_type");
        String split = rs.getString("split_type");
        return new Profile(
            goal == null ? UserProfileEntity.DEFAULT_GOAL_TYPE.name() : goal,
            split == null ? SplitType.custom.name() : split,
            clean(rs.getString("split_label")),
            rs.getString("experience_level"),
            strengthBaseline(json(rs.getString("strength_baseline"))),
            equipmentAccess(json(rs.getString("equipment_access"))),
            painAreas(json(rs.getString("pain_areas"))));
    }

    /** 목록은 운동 id 와 이름 둘 다를 키로 하는 객체로 바꾼다. 이미 객체면 키를 그대로 쓴다. */
    private static Map<String, Strength> strengthBaseline(JsonNode stored) {
        Map<String, Strength> baseline = new LinkedHashMap<>();
        if (stored.isObject()) {
            stored.properties().forEach(entry -> {
                Strength strength = strength(entry.getValue());
                String name = clean(entry.getKey());
                if (strength != null && name != null && baseline.size() < MAX_BASELINE_KEYS) {
                    baseline.put(name, strength);
                }
            });
        } else if (stored.isArray()) {
            for (JsonNode item : stored) {
                Strength strength = strength(item);
                if (strength == null || baseline.size() > MAX_BASELINE_KEYS - 2) {
                    continue;
                }
                if (strength.exerciseId() != null) {
                    baseline.put(strength.exerciseId(), strength);
                }
                if (strength.exerciseNameSnapshot() != null) {
                    baseline.put(strength.exerciseNameSnapshot(), strength);
                }
            }
        }
        return baseline;
    }

    /** 중량이나 횟수가 없거나 0 이면 기준으로 쓸 수 없다. */
    private static Strength strength(JsonNode item) {
        double weight = first(item, "workingWeightKg", "working_weight_kg", "weight_kg").asDouble(0);
        int reps = item.path("reps").asInt(0);
        return weight > 0 && reps > 0 ? new Strength(text(item, "exerciseId", "exercise_id"),
            text(item, "exerciseNameSnapshot", "exercise_name_snapshot"), weight, reps) : null;
    }

    private static List<String> equipmentAccess(JsonNode stored) {
        List<String> equipment = new ArrayList<>();
        if (stored.isArray()) {
            stored.forEach(item -> {
                String name = item.isTextual() ? clean(item.textValue()) : null;
                if (name != null) {
                    equipment.add(name);
                }
            });
        }
        return equipment;
    }

    /** 부위만 보낸다. 회원이 적은 메모(note)는 AI 가 쓰지 않으므로 보내지 않는다. */
    private static List<PainArea> painAreas(JsonNode stored) {
        List<PainArea> areas = new ArrayList<>();
        if (stored.isArray()) {
            for (JsonNode item : stored) {
                String bodyPart = text(item, "area", "bodyPart", "body_part");
                if (bodyPart != null) {
                    areas.add(new PainArea(bodyPart, text(item, "side"), text(item, "severity")));
                }
            }
        }
        return areas;
    }

    /** 최근 세션 셋에 본 세트가 없으면 더 오래된 세션으로 채우지 않는다. */
    private List<RecentSet> recentSets(String userId) {
        List<RecentSet> sets = jdbc.query("""
            SELECT ws.exercise_id, ws.exercise_name_snapshot, ws.weight_kg, ws.reps, ws.rir, ws.rpe, ws.is_failure
            FROM workout_sets ws
            JOIN (
                SELECT workout_session_id, workout_date
                FROM workout_sessions
                WHERE user_id = ?
                ORDER BY workout_date DESC, created_at DESC, workout_session_id DESC
                LIMIT 3
            ) latest ON latest.workout_session_id = ws.workout_session_id
            WHERE ws.set_type = 'working'
            ORDER BY ws.created_at DESC, latest.workout_date DESC, ws.exercise_order, ws.set_index, ws.workout_set_id
            LIMIT 90
            """, (rs, row) -> new RecentSet(clean(rs.getString("exercise_id")),
                clean(rs.getString("exercise_name_snapshot")), null,
                number(rs, "weight_kg"), rs.getInt("reps"), number(rs, "rir"), number(rs, "rpe"),
                rs.getBoolean("is_failure"), null, null), userId)
            .stream().filter(set -> set.exerciseName() != null).toList();
        return sets.isEmpty() ? sets : withCatalog(sets);
    }

    /**
     * 운동 id, 한글 이름, 영어 이름 순으로 찾아 하나만 붙인다. 카탈로그에는 이름이 같은 운동이 있어서, AI 서버의 조회처럼 셋을
     * OR 로 묶으면 세트 하나가 여러 줄이 되고 90개 한도도 그만큼 줄어든다.
     */
    private List<RecentSet> withCatalog(List<RecentSet> sets) {
        Map<String, Exercise> ids = new HashMap<>();
        Map<String, Exercise> korean = new HashMap<>();
        Map<String, Exercise> english = new HashMap<>();
        jdbc.query("""
            SELECT id, name_kr, name_en, primary_muscle, equipment_req, movement_type FROM exercise_tier ORDER BY id
            """, (rs, row) -> new Exercise(rs.getLong("id"), rs.getString("name_kr"), rs.getString("name_en"),
                rs.getString("primary_muscle"), rs.getString("equipment_req"), rs.getString("movement_type")))
            .forEach(exercise -> {
                ids.put(Long.toString(exercise.id()), exercise);
                korean.putIfAbsent(key(exercise.nameKr()), exercise);
                english.putIfAbsent(key(exercise.nameEn()), exercise);
            });
        return sets.stream().map(set -> {
            String name = key(set.exerciseName());
            Exercise found = ids.get(key(set.exerciseId()));
            if (found == null && !name.isEmpty()) {
                found = korean.getOrDefault(name, english.get(name));
            }
            return found == null ? set : new RecentSet(set.exerciseId(), set.exerciseName(), found.muscle(),
                set.weightKg(), set.reps(), set.rir(), set.rpe(), set.failure(), found.equipment(), found.movement());
        }).toList();
    }

    private static String key(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    private static Double number(ResultSet rs, String column) throws SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    private JsonNode json(String stored) {
        if (!StringUtils.hasText(stored)) {
            return MissingNode.getInstance();
        }
        try {
            return objectMapper.readTree(stored);
        } catch (JsonProcessingException e) {
            // 원래 예외의 문구에는 저장된 값이 들어 있어 원인으로도 넘기지 않는다.
            throw new IllegalStateException("Stored profile JSON is unreadable.");
        }
    }

    /** 값이 있는 첫 필드. Python 의 or 처럼 null, 빈 문자열, 0 은 없는 것으로 본다. */
    private static JsonNode first(JsonNode item, String... names) {
        for (String name : names) {
            JsonNode value = item.path(name);
            if (value.isNumber() ? value.doubleValue() != 0 : value.isTextual() && !value.textValue().isBlank()) {
                return value;
            }
        }
        return MissingNode.getInstance();
    }

    private static String text(JsonNode item, String... names) {
        JsonNode value = first(item, names);
        return value.isMissingNode() ? null : clean(value.asText());
    }

    /** 거부되는 글자는 빈칸으로 바꾼다. 남는 글자가 없으면 null. */
    private static String clean(String value) {
        String cleaned = value == null ? "" : REFUSED.matcher(value).replaceAll(" ");
        return cleaned.isBlank() ? null : cleaned;
    }
}
