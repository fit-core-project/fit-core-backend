package com.fitcore.api.domain.weight.trainer;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.Prescription;

/**
 * V31 두 테이블의 SQL 과 잠금. 허락이 지금 유효한지는 판단하지 않는다 ({@link WeightTrainerPermissions} 가 한다).
 *
 * <p>JPA 로 잠그다 실패해도 JDBC 와 같은 Spring 예외가 나오도록 Repository 로 둔다. JDBC 로 잠그는 문장은 PtSessionLocks 로
 * 감싼다. 그러지 않으면 MariaDB 의 잠금 대기 시간 초과가 409 가 아니라 500 이 된다.
 */
@Repository
@RequiredArgsConstructor
class WeightPrescriptionStore {
    /** 연결 행의 당사자와 다르면 없는 것으로 본다. */
    private static final String SELECT_PERMISSION = "SELECT p.permission_id, p.member_id, p.trainer_id, p.link_id,"
        + " p.share_consent_id FROM weight_trainer_permissions p JOIN trainer_links l ON l.link_id = p.link_id"
        + " AND l.member_id = p.member_id AND l.trainer_id = p.trainer_id WHERE p.member_id = :memberId";
    private static final String SELECT_PRESCRIPTION = "SELECT exercise_id, weight_kg, is_fixed, max_weight_kg, unit_kg,"
        + " min_reps, max_reps, target_rir, deload_until, deload_percent, note FROM weight_trainer_prescriptions"
        + " WHERE permission_id = :permissionId";

    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    /** 회원이 켤 때 고른 상대. shareConsentId 는 그때의 V16 공유 동의다. */
    record Permission(String id, String memberId, String trainerId, String linkId, String shareConsentId) {
        @Override
        public String toString() {
            return "Permission[redacted]";
        }
    }

    // ---- 잠금. READ_COMMITTED 트랜잭션에서 부른다. ----

    /**
     * 정지, 동의 철회, 연결 해제, 공유 철회가 바꾸는 행을 커밋까지 잡아 둔다. 잠금 순서는 CoachingGate 와 같다. 계정(ID 순),
     * 연결, 공유 동의, 공유이고, 그다음이 이 모듈의 행이다. 계정은 공유 잠금만 한다. 연결 해제가 연결 행을 쥔 채 외래 키
     * 확인으로 계정에 공유 잠금을 걸기 때문에, 배타 잠금을 쥐고 연결을 기다리면 InnoDB 에서 교착된다.
     *
     * <p>동의는 기본 키로 잠근다. active_link_id 로 찾으며 잠그면 InnoDB 에서 철회와 인덱스 잠금 순서가 반대가 된다.
     */
    void lockSharing(Permission permission, String shareId) {
        Stream.of(permission.trainerId(), permission.memberId()).sorted().forEach(userId ->
            entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
                .setParameter("userId", userId)
                .setLockMode(LockModeType.PESSIMISTIC_READ)
                .getResultList());
        lockRow("trainer_links", "link_id", permission.linkId());
        lockRow("trainer_share_consents", "consent_id", permission.shareConsentId());
        lockRow("trainer_shares", "share_id", shareId);
    }

    /** 없으면 아무것도 잠그지 않는다. 동시에 처음 켜는 요청은 기본 키가 하나만 남긴다. */
    void lockPermission(String memberId) {
        lockRow("weight_trainer_permissions", "member_id", memberId);
    }

    /** 잠그기만 한다. 행이 없거나 끝났는지는 이어지는 확인이 판단한다. */
    private void lockRow(String table, String key, String id) {
        PtSessionLocks.acquire(() -> jdbc.queryForList("SELECT " + key + " FROM " + table + " WHERE " + key
            + " = :id FOR UPDATE", new MapSqlParameterSource("id", id), String.class));
    }

    // ---- V16 공유 ----

    /** 이 연결의 끝나지 않은 공유 동의. 지금도 효력이 있는지는 TrainerShares 가 판단한다. */
    Optional<String> shareConsentId(String linkId) {
        return jdbc.queryForList("SELECT consent_id FROM trainer_share_consents WHERE active_link_id = :linkId",
            new MapSqlParameterSource("linkId", linkId), String.class).stream().findFirst();
    }

    /** 이 동의로 승인한 운동 공유. 기한이 많이 남은 것부터. 지금 볼 수 있는지는 TrainerShares 가 판단한다. */
    List<String> workoutShareIds(String shareConsentId) {
        return jdbc.queryForList("SELECT share_id FROM trainer_shares WHERE consent_id = :consentId"
                + " AND item_type = 'WORKOUT' AND ended_at IS NULL ORDER BY expires_at DESC, share_id",
            new MapSqlParameterSource("consentId", shareConsentId), String.class);
    }

    // ---- 허락 ----

    /** DB collation 이 대소문자를 구분하지 않을 수 있어 정확히 같은 ID 인지 한 번 더 본다. */
    Optional<Permission> permission(String memberId) {
        return jdbc.query(SELECT_PERMISSION, new MapSqlParameterSource("memberId", memberId),
                (rs, row) -> new Permission(rs.getString("permission_id"), rs.getString("member_id"),
                    rs.getString("trainer_id"), rs.getString("link_id"), rs.getString("share_consent_id")))
            .stream().filter(found -> found.memberId().equals(memberId)).findFirst();
    }

    void insert(Permission permission) {
        PtSessionLocks.acquire(() -> jdbc.update("INSERT INTO weight_trainer_permissions (member_id, permission_id,"
                + " trainer_id, link_id, share_consent_id, granted_at)"
                + " VALUES (:memberId, :id, :trainerId, :linkId, :shareConsentId, :now)",
            new MapSqlParameterSource("memberId", permission.memberId())
                .addValue("id", permission.id())
                .addValue("trainerId", permission.trainerId())
                .addValue("linkId", permission.linkId())
                .addValue("shareConsentId", permission.shareConsentId())
                .addValue("now", utcNow())));
    }

    /** 처방도 FK 로 함께 지워진다. */
    void deletePermission(String memberId) {
        PtSessionLocks.acquire(() -> jdbc.update("DELETE FROM weight_trainer_permissions WHERE member_id = :memberId",
            new MapSqlParameterSource("memberId", memberId)));
    }

    // ---- 처방 ----

    List<Prescription> prescriptions(String permissionId) {
        return jdbc.query(SELECT_PRESCRIPTION + " ORDER BY exercise_id",
            new MapSqlParameterSource("permissionId", permissionId), (rs, row) -> read(rs));
    }

    Optional<Prescription> prescription(String permissionId, String exerciseId) {
        return jdbc.query(SELECT_PRESCRIPTION + " AND exercise_id = :exerciseId",
                key(permissionId, exerciseId), (rs, row) -> read(rs))
            .stream().filter(found -> found.exerciseId().equals(exerciseId)).findFirst();
    }

    /** 허락 행을 잠근 뒤에 부른다. 같은 허락의 쓰기는 그 잠금이 한 줄로 세운다. */
    void replace(String permissionId, Prescription prescription) {
        deletePrescription(permissionId, prescription.exerciseId());
        jdbc.update("INSERT INTO weight_trainer_prescriptions (permission_id, exercise_id, weight_kg, is_fixed,"
                + " max_weight_kg, unit_kg, min_reps, max_reps, target_rir, deload_until, deload_percent, note, updated_at)"
                + " VALUES (:permissionId, :exerciseId, :weightKg, :fixed, :maxWeightKg, :unitKg, :minReps, :maxReps,"
                + " :targetRir, :deloadUntil, :deloadPercent, :note, :now)",
            key(permissionId, prescription.exerciseId())
                .addValue("weightKg", prescription.weightKg())
                .addValue("fixed", prescription.fixed() ? 1 : 0)
                .addValue("maxWeightKg", prescription.maxWeightKg())
                .addValue("unitKg", prescription.unitKg())
                .addValue("minReps", prescription.minReps())
                .addValue("maxReps", prescription.maxReps())
                .addValue("targetRir", prescription.targetRir())
                .addValue("deloadUntil", prescription.deloadUntil())
                .addValue("deloadPercent", prescription.deloadPercent())
                .addValue("note", prescription.note())
                .addValue("now", utcNow()));
    }

    void deletePrescription(String permissionId, String exerciseId) {
        jdbc.update("DELETE FROM weight_trainer_prescriptions WHERE permission_id = :permissionId"
            + " AND exercise_id = :exerciseId", key(permissionId, exerciseId));
    }

    int countPrescriptions(String permissionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM weight_trainer_prescriptions"
            + " WHERE permission_id = :permissionId", new MapSqlParameterSource("permissionId", permissionId), Integer.class);
        return count == null ? 0 : count;
    }

    private static MapSqlParameterSource key(String permissionId, String exerciseId) {
        return new MapSqlParameterSource("permissionId", permissionId).addValue("exerciseId", exerciseId);
    }

    private static Prescription read(ResultSet rs) throws SQLException {
        return new Prescription(rs.getString("exercise_id"), rs.getBigDecimal("weight_kg"), rs.getInt("is_fixed") == 1,
            rs.getBigDecimal("max_weight_kg"), rs.getBigDecimal("unit_kg"), rs.getObject("min_reps", Integer.class),
            rs.getObject("max_reps", Integer.class), rs.getBigDecimal("target_rir"),
            rs.getObject("deload_until", LocalDate.class), rs.getBigDecimal("deload_percent"), rs.getString("note"));
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }
}
