package com.fitcore.api.domain.weight.history;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Stream;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 무게 추천에 쓰는 본인의 운동 기록. 저장된 값만 읽고, 없는 값은 추측하지 않고 null 이나 notRecorded 로 알린다.
 *
 * <p>누구의 기록을 읽을지 인자로 받지 않는다. 샌드박스에서는 합성 계정의 기록이다. 트레이너에게 보여 줄 값이 아니다.
 * 컨디션 체크인은 회원에게 본인만 본다고 안내했으므로, condition 은 추천에 저장하거나 로그에 남기지 않는다.
 *
 * <p>조회나 해석에 실패하면 예외로 끝난다. 기록이 없는 것처럼 보이면 안 된다. 읽은 값은 예외 문구에 넣지 않는다.
 *
 * <p>추천의 실제 결과는 {@link ActualFacts} 가 history, recent 에 합친다. 이 운동의 결과를 오늘 남겼으면 today 가, 오늘 수면이나
 * 컨디션을 적었으면 condition 에 sleepHours, readiness 가 더 있다. 장비에 맞는 근거는 {@link WeightEvidence} 로 고른다.
 *
 * <p>history 와 condition 의 키는 WeightEngine 의 Session, SetLog, Condition 과 같다. readiness 와 deload 는 요청과 트레이너
 * 처방에서 오므로 넣지 않는다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WeightHistoryService {
    private static final int MAX_ID_LENGTH = 128;
    /** workout_sets 에는 기구, 한 손 무게 여부, 자세, 세트별 통증, 중단 이유가 없다. 수면은 점수만 있고 시간이 없다. */
    private static final List<String> NOT_RECORDED =
        List.of("equipmentId", "perHandLoad", "poorForm", "setPain", "stopReason", "sleepHours");

    private final SecurityUtils securityUtils;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ActualSets actuals;
    private Clock clock = Clock.system(ZoneId.of("Asia/Seoul"));

    private record Profile(String goal, String experience, Double bodyWeightKg, JsonNode painAreas,
                           JsonNode strengthBaseline, JsonNode bodyComposition) {
        private static final Profile EMPTY = new Profile(null, null, null, MissingNode.getInstance(),
            MissingNode.getInstance(), MissingNode.getInstance());
    }

    public Map<String, Object> current(String exerciseId) {
        if (!StringUtils.hasText(exerciseId) || exerciseId.length() > MAX_ID_LENGTH) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        LocalDate today = LocalDate.now(clock);
        MapSqlParameterSource mine = new MapSqlParameterSource("userId", securityUtils.getCurrentUserId())
            .addValue("today", today);
        // 데모 계정은 여러 사람이 같이 쓴다. 최근 기록 조회처럼 남의 기록을 내 기록으로 보여 주지 않는다.
        boolean shared = JwtFilter.DEMO_USER_ID.equals(mine.getValue("userId"));

        Exercise exercise = exercise(exerciseId);
        List<Exercise> sameMuscle = sameMuscle(exercise);
        Profile profile = shared ? Profile.EMPTY : profile(mine);
        HistoryFacts facts = new HistoryFacts(exercise, sameMuscle,
            shared ? List.of() : sets(mine, exercise, sameMuscle), today);
        ActualFacts done = new ActualFacts(exerciseId, facts.unit(),
            facts.history(painfulSessions(mine, facts.sessionIds(), exercise)),
            shared ? List.of() : actuals.of(securityUtils.getCurrentUserId(), exerciseId, today), today);
        Integer idleDays = shared ? null : daysSinceLastWorkout(mine, today);

        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("returning", idleDays != null && idleDays >= HistoryFacts.DAYS_MONTH);
        condition.put("pain", done.painToday() || exercise.loads(areas(profile.painAreas())));
        condition.put("fatigued", !shared && fatigued(mine));
        condition.put("sameMuscleMaintained", facts.sameMuscleMaintained());
        condition.put("leanMassChangePct", leanMassChange(profile.bodyComposition(), today));
        if (!shared) {
            condition.putAll(actuals.reported(securityUtils.getCurrentUserId(), today));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("exerciseId", exerciseId);
        result.put("goal", goal(profile));
        result.put("movement", exercise.movement());
        result.put("kind", exercise.kind());
        result.put("unit", facts.unit());
        result.put("history", done.history());
        if (!done.doneToday().isEmpty()) {
            result.put("today", done.doneToday());
        }
        result.put("condition", condition);
        result.put("recent", done.recent(facts.recent()));
        result.put("trend", facts.trend());
        result.put("representative", facts.representative());
        result.put("best", facts.best());
        result.put("muscle", facts.muscle());
        result.put("volume", facts.volume());
        result.put("failures", facts.failures());
        result.put("restSecMedian", facts.restSecMedian() == null ? done.restSecMedian() : facts.restSecMedian());
        result.put("excludedSets28d", facts.excludedSets());
        result.put("baseline", baseline(profile.strengthBaseline(), exercise));
        result.put("relativeStrength", relativeStrength(facts.strongest(), profile, today));
        result.put("bodyWeightChangePct",
            changePct(measured(profile.bodyComposition(), today, item -> number(item, "bodyWeightKg"))));
        result.put("daysSinceLastWorkout", idleDays);
        result.put("notRecorded", NOT_RECORDED);
        return Collections.unmodifiableMap(result);
    }

    // ---------------------------------------------------------------- 운동

    private static final String CATALOG = "SELECT id, name_kr, name_en, primary_muscle, secondary_muscle,"
        + " equipment_req, movement_type, pain_triggers FROM exercise_tier";

    /** 카탈로그에는 이름이 같은 운동이 있어 id 로만 찾는다. */
    private Exercise exercise(String exerciseId) {
        if (!exerciseId.matches("[1-9][0-9]{0,17}")) {
            return Exercise.unknown(exerciseId);
        }
        return jdbc.query(CATALOG + " WHERE id = :id", Map.of("id", Long.parseLong(exerciseId)),
            (rs, row) -> exercise(rs)).stream().findFirst().orElseGet(() -> Exercise.unknown(exerciseId));
    }

    private List<Exercise> sameMuscle(Exercise exercise) {
        return StringUtils.hasText(exercise.primaryMuscle())
            ? jdbc.query(CATALOG + " WHERE primary_muscle = :muscle ORDER BY id",
                Map.of("muscle", exercise.primaryMuscle()), (rs, row) -> exercise(rs))
            : List.of();
    }

    private static Exercise exercise(ResultSet rs) throws SQLException {
        return new Exercise(Long.toString(rs.getLong("id")), rs.getString("name_kr"), rs.getString("name_en"),
            rs.getString("primary_muscle"), rs.getString("secondary_muscle"), rs.getString("equipment_req"),
            rs.getString("movement_type"), rs.getString("pain_triggers"));
    }

    // ---------------------------------------------------------------- 운동 기록

    /** 앞날로 적은 운동은 아직 하지 않은 것이라 뺀다. */
    private List<SetRow> sets(MapSqlParameterSource mine, Exercise exercise, List<Exercise> sameMuscle) {
        Set<String> ids = new HashSet<>(Set.of(exercise.id()));
        sameMuscle.forEach(other -> ids.add(other.id()));
        return jdbc.query("""
            SELECT s.workout_session_id, s.workout_date, ws.exercise_id, ws.set_index, ws.set_type, ws.tracking_mode,
                   ws.weight_kg, ws.reps, ws.rir, ws.rpe, ws.is_failure, ws.rest_sec
            FROM workout_sessions s
            JOIN workout_sets ws ON ws.workout_session_id = s.workout_session_id
            WHERE s.user_id = :userId AND s.workout_date <= :today AND ws.exercise_id IN (:ids)
            ORDER BY s.workout_date DESC, s.created_at DESC, s.workout_session_id DESC,
                     ws.exercise_order, ws.set_index, ws.workout_set_id
            """, new MapSqlParameterSource(mine.getValues()).addValue("ids", ids),
            (rs, row) -> SetRow.of(rs.getString("workout_session_id"), rs.getObject("workout_date", LocalDate.class),
                rs.getString("exercise_id"), rs.getInt("set_index"), rs.getString("set_type"),
                rs.getString("tracking_mode"), number(rs, "weight_kg"), rs.getInt("reps"), number(rs, "rir"),
                number(rs, "rpe"), rs.getBoolean("is_failure"), rs.getObject("rest_sec", Integer.class)));
    }

    private Integer daysSinceLastWorkout(MapSqlParameterSource mine, LocalDate today) {
        LocalDate last = jdbc.queryForObject("""
            SELECT MAX(s.workout_date)
            FROM workout_sessions s
            JOIN workout_sets ws ON ws.workout_session_id = s.workout_session_id
            WHERE s.user_id = :userId AND s.workout_date <= :today AND ws.set_index >= 1 AND ws.reps > 0
            """, mine, LocalDate.class);
        return last == null ? null : (int) ChronoUnit.DAYS.between(last, today);
    }

    /** 통증은 세트가 아니라 세션에 적혀 있다. 그날 아프다고 한 부위를 이 운동이 쓰면 그 세션의 세트를 모두 표시한다. */
    private Set<String> painfulSessions(MapSqlParameterSource mine, Set<String> sessionIds, Exercise exercise) {
        Set<String> painful = new HashSet<>();
        if (!sessionIds.isEmpty()) {
            jdbc.query("""
                SELECT workout_session_id, current_pain_areas FROM workout_sessions
                WHERE user_id = :userId AND workout_session_id IN (:sessionIds)
                """, new MapSqlParameterSource(mine.getValues()).addValue("sessionIds", sessionIds), rs -> {
                    if (exercise.loads(areas(json(rs.getString("current_pain_areas"))))) {
                        painful.add(rs.getString("workout_session_id"));
                    }
                });
        }
        return painful;
    }

    // ---------------------------------------------------------------- 프로필과 체크인

    private Profile profile(MapSqlParameterSource mine) {
        return jdbc.query("""
            SELECT goal_type, experience_level, body_weight_kg, pain_areas, strength_baseline, body_composition_snapshot
            FROM user_profiles
            WHERE user_id = :userId AND is_deleted = 0
            """, mine, (rs, row) -> new Profile(rs.getString("goal_type"), rs.getString("experience_level"),
                number(rs, "body_weight_kg"), json(rs.getString("pain_areas")), json(rs.getString("strength_baseline")),
                json(rs.getString("body_composition_snapshot")))).stream().findFirst().orElse(Profile.EMPTY);
    }

    /** 감량, 재구성, 건강 목적은 정해진 반복 범위가 없어 비워 둔다. */
    private static String goal(Profile profile) {
        if ("beginner".equals(profile.experience())) {
            return "BEGINNER";
        }
        return "strength".equals(profile.goal()) ? "STRENGTH"
            : "hypertrophy".equals(profile.goal()) ? "HYPERTROPHY" : null;
    }

    /** 프로필의 doms 는 운동을 저장할 때마다 서버가 써 넣는 값이라 쓰지 않는다. 오늘 회원이 직접 적은 체크인만 본다. */
    private boolean fatigued(MapSqlParameterSource mine) {
        return jdbc.query("""
            SELECT energy, sleep_quality, soreness FROM trainer_coaching_checkins
            WHERE user_id = :userId AND check_date = :today
            """, mine, (rs, row) -> rs.getInt("energy") <= 2 || rs.getInt("sleep_quality") <= 2
                || rs.getInt("soreness") >= 4).contains(true);
    }

    /** 목록이나 운동을 키로 하는 객체. id 가 같은 기록이 먼저고, 이름은 id 가 없는 기록에만 맞춰 본다. */
    private static Map<String, Object> baseline(JsonNode stored, Exercise exercise) {
        Map<String, Object> byId = null;
        Map<String, Object> byName = null;
        for (Map.Entry<String, JsonNode> entry : entries(stored)) {
            JsonNode item = entry.getValue();
            Double weight = Stream.of("workingWeightKg", "working_weight_kg", "weight_kg")
                .map(name -> number(item, name)).filter(value -> value != null && value > 0).findFirst().orElse(null);
            Double reps = number(item, "reps");
            if (weight == null || weight > 500 || reps == null || reps < 1 || reps > 50) {
                continue;
            }
            Map<String, Object> found = new LinkedHashMap<>();
            found.put("weightKg", weight);
            found.put("reps", reps.intValue());
            String id = text(item, "exerciseId", "exercise_id");
            if (exercise.id().equals(id == null ? entry.getKey() : id)) {
                byId = found;
            } else if (id == null && (exercise.named(entry.getKey())
                || exercise.named(text(item, "exerciseNameSnapshot", "exercise_name_snapshot")))) {
                byName = found;
            }
        }
        return byId != null ? byId : byName;
    }

    private static List<Map.Entry<String, JsonNode>> entries(JsonNode stored) {
        if (stored.isObject()) {
            return List.copyOf(stored.properties());
        }
        return stored.isArray() ? stored.valueStream().map(item -> Map.entry("", item)).toList() : List.of();
    }

    /** 제지방량이 두 번 이상 있으면 그 값을, 아니면 몸무게에서 체지방량을 뺀 값을 쓴다. 둘을 섞지 않는다. */
    private static Double leanMassChange(JsonNode records, LocalDate today) {
        Double measured = changePct(measured(records, today, item -> number(item, "fatFreeMassKg")));
        return measured != null ? measured : changePct(measured(records, today, item -> {
            Double weight = number(item, "bodyWeightKg");
            Double fat = number(item, "bodyFatMassKg");
            return weight == null || fat == null ? null : weight - fat;
        }));
    }

    /** 비율일 뿐이다. 몸무게 변화를 드는 무게로 바꾸지 않는다. */
    private static Double relativeStrength(OptionalDouble strongest, Profile profile, LocalDate today) {
        var weights = measured(profile.bodyComposition(), today, item -> number(item, "bodyWeightKg"));
        Double weight = weights.isEmpty() ? profile.bodyWeightKg() : weights.lastEntry().getValue();
        return strongest.isEmpty() || weight == null || weight <= 0 ? null
            : HistoryFacts.round(strongest.getAsDouble() / weight, 2);
    }

    /** 최근 90일에 잰 날짜별 값. 날짜가 없거나 앞날인 기록은 언제의 값인지 알 수 없어 뺀다. */
    private static TreeMap<LocalDate, Double> measured(JsonNode records, LocalDate today,
                                                       Function<JsonNode, Double> field) {
        TreeMap<LocalDate, Double> values = new TreeMap<>();
        if (records.isArray()) {
            for (JsonNode item : records) {
                LocalDate date = date(text(item, "measuredAt"));
                Double value = field.apply(item);
                if (date != null && !date.isAfter(today) && date.isAfter(today.minusDays(HistoryFacts.DAYS_QUARTER))
                    && value != null && value > 0) {
                    values.put(date, value);
                }
            }
        }
        return values;
    }

    private static Double changePct(TreeMap<LocalDate, Double> values) {
        return values.size() < 2 ? null : HistoryFacts.round(
            HistoryFacts.change(values.firstEntry().getValue(), values.lastEntry().getValue()), 1);
    }

    // ---------------------------------------------------------------- 저장된 값 읽기

    /** 세션은 문자열 목록이고 프로필은 {area, note} 목록이다. 메모는 읽지 않는다. */
    private static Set<String> areas(JsonNode stored) {
        Set<String> areas = new HashSet<>();
        if (stored.isArray()) {
            stored.valueStream().map(item -> item.isTextual() ? item.textValue()
                : text(item, "area", "bodyPart", "body_part")).filter(StringUtils::hasText).forEach(areas::add);
        }
        return areas;
    }

    private JsonNode json(String stored) {
        if (!StringUtils.hasText(stored)) {
            return MissingNode.getInstance();
        }
        try {
            return objectMapper.readTree(stored);
        } catch (JsonProcessingException e) {
            // 원래 예외의 문구에는 저장된 값이 들어 있어 원인으로도 넘기지 않는다.
            throw new IllegalStateException("Stored history JSON is unreadable.");
        }
    }

    private static String text(JsonNode item, String... names) {
        return Stream.of(names).map(item::path).filter(JsonNode::isValueNode).map(JsonNode::asText)
            .filter(value -> StringUtils.hasText(value) && !"null".equals(value)).findFirst().orElse(null);
    }

    /** 숫자나 숫자로 된 문자열. */
    private static Double number(JsonNode item, String name) {
        double value = item.path(name).asDouble(Double.NaN);
        return Double.isFinite(value) ? value : null;
    }

    private static Double number(ResultSet rs, String column) throws SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    private static LocalDate date(String value) {
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
