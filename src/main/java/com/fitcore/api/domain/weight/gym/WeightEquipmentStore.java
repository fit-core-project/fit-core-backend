package com.fitcore.api.domain.weight.gym;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** V30, V34 의 SQL. 장비는 언제나 (사용자, 장비 ID)로만 찾으므로 남의 장비는 없는 장비와 같다. */
@Component
@RequiredArgsConstructor
class WeightEquipmentStore {
    private static final String SELECT = "SELECT equipment_id, gym_name, machine_alias, exercise_id, unit_kg, weights_kg,"
        + " selected_marker, shared_with_trainer, unit FROM weight_equipment WHERE user_id = :userId";
    private static final String NEWEST_FIRST = " ORDER BY created_at DESC, equipment_id";

    private final NamedParameterJdbcTemplate jdbc;

    /** 같은 사람의 쓰기를 한 줄로 세우고 탈퇴와 순서를 정한다. @return 탈퇴하지 않은 계정이 있는지 */
    boolean lockAccount(String userId) {
        return !jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = :userId AND is_deleted = 0 FOR UPDATE",
            user(userId), String.class).isEmpty();
    }

    // ---- 조회 ----

    List<WeightEquipment> list(String userId) {
        return query(SELECT + NEWEST_FIRST, user(userId));
    }

    List<WeightEquipment> listShared(String userId) {
        return query(SELECT + " AND shared_with_trainer = 1" + NEWEST_FIRST, user(userId));
    }

    Optional<WeightEquipment> find(String userId, String id) {
        return query(SELECT + " AND equipment_id = :id", user(userId).addValue("id", id)).stream().findFirst();
    }

    Optional<WeightEquipment> selected(String userId, String exerciseId) {
        return query(SELECT + " AND exercise_id = :exerciseId AND selected_marker = 1",
            user(userId).addValue("exerciseId", exerciseId)).stream().findFirst();
    }

    int count(String userId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM weight_equipment WHERE user_id = :userId",
            user(userId), Integer.class);
        return count == null ? 0 : count;
    }

    int countOtherUnits(String userId, String exerciseId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM weight_equipment WHERE user_id = :userId"
                + " AND exercise_id = :exerciseId AND unit IN ('PER_HAND_KG', 'ASSIST_KG')",
            user(userId).addValue("exerciseId", exerciseId), Integer.class);
        return count == null ? 0 : count;
    }

    /** 이 연결에서 끝나지 않은 운동 공유의 후보. 지금도 유효한지는 TrainerShares 가 판단한다. */
    List<String> workoutShareIds(String linkId) {
        return jdbc.queryForList("SELECT share_id FROM trainer_shares"
                + " WHERE link_id = :linkId AND item_type = 'WORKOUT' AND ended_at IS NULL ORDER BY approved_at DESC",
            new MapSqlParameterSource("linkId", linkId), String.class);
    }

    // ---- 쓰기. lockAccount 를 부른 트랜잭션에서만 쓴다. ----

    void insert(String userId, WeightEquipment created) {
        makeRoom(userId, created);
        jdbc.update("INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id, unit_kg,"
                + " weights_kg, selected_marker, shared_with_trainer, unit, created_at, updated_at) VALUES (:id, :userId,"
                + " :gymName, :alias, :exerciseId, :unitKg, :weightsKg, :selected, :shared, :unit, :now, :now)",
            params(userId, created));
    }

    /** 단위는 등록할 때만 정하므로 여기서 쓰지 않는다. */
    void update(String userId, WeightEquipment changed) {
        makeRoom(userId, changed);
        jdbc.update("UPDATE weight_equipment SET gym_name = :gymName, machine_alias = :alias, exercise_id = :exerciseId,"
                + " unit_kg = :unitKg, weights_kg = :weightsKg, selected_marker = :selected, shared_with_trainer = :shared,"
                + " updated_at = :now WHERE equipment_id = :id AND user_id = :userId", params(userId, changed));
    }

    boolean delete(String userId, String id) {
        return jdbc.update("DELETE FROM weight_equipment WHERE equipment_id = :id AND user_id = :userId",
            user(userId).addValue("id", id)) == 1;
    }

    /** 새로 고르는 장비면 같은 운동에서 고른 것을 먼저 푼다. 유일 제약은 문장마다 확인된다. */
    private void makeRoom(String userId, WeightEquipment next) {
        if (next.selected()) {
            jdbc.update("UPDATE weight_equipment SET selected_marker = NULL"
                    + " WHERE user_id = :userId AND exercise_id = :exerciseId AND selected_marker = 1",
                user(userId).addValue("exerciseId", next.exerciseId()));
        }
    }

    private List<WeightEquipment> query(String sql, MapSqlParameterSource params) {
        return jdbc.query(sql, params, (rs, row) -> read(rs));
    }

    private static MapSqlParameterSource user(String userId) {
        return new MapSqlParameterSource("userId", userId);
    }

    private static MapSqlParameterSource params(String userId, WeightEquipment equipment) {
        return user(userId)
            .addValue("id", equipment.id())
            .addValue("gymName", equipment.gymName())
            .addValue("alias", equipment.alias())
            .addValue("exerciseId", equipment.exerciseId())
            .addValue("unitKg", equipment.unitKg())
            .addValue("weightsKg", equipment.weightsKg().stream().map(BigDecimal::toPlainString)
                .collect(Collectors.joining(",")))
            .addValue("selected", equipment.selected() ? 1 : null)
            .addValue("shared", equipment.sharedWithTrainer())
            .addValue("unit", equipment.unit())
            .addValue("now", LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS));
    }

    private static WeightEquipment read(ResultSet rs) throws SQLException {
        String weights = rs.getString("weights_kg");
        return new WeightEquipment(rs.getString("equipment_id"), rs.getString("gym_name"), rs.getString("machine_alias"),
            rs.getString("exercise_id"), WeightEquipmentRequest.kg(rs.getBigDecimal("unit_kg")),
            weights.isEmpty() ? List.of() : Arrays.stream(weights.split(",")).map(BigDecimal::new).toList(),
            rs.getBoolean("selected_marker"), rs.getBoolean("shared_with_trainer"), rs.getString("unit"));
    }
}
