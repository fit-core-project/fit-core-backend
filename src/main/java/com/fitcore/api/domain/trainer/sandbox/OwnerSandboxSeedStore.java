package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 가상 자료를 넣어도 되는지 확인하는 SQL 과 V37 표시. 쓰는 표는 V37 하나뿐이고 나머지는 읽기만 한다.
 * 다른 표와 조인하지 않는다. 예전에 만든 표와 콜레이션이 다르면 MariaDB 가 거부한다.
 */
@Component
@RequiredArgsConstructor
class OwnerSandboxSeedStore {
    private static final String OF_MEMBERS = "user_id IN (:memberIds)";
    private static final String OF_EITHER = "trainer_id IN (:ids) OR member_id IN (:ids)";
    /** 한쪽만 이 샌드박스의 계정인 행. 상대가 비어 있으면 해당하지 않는다. */
    private static final String CROSSING = "(trainer_id IN (:ids) AND member_id NOT IN (:ids))"
        + " OR (member_id IN (:ids) AND trainer_id NOT IN (:ids))";

    /**
     * 한 행이라도 있으면 넣지 않는다. 끝났거나 삭제 표시된 행도 누군가 쓴 기록으로 본다.
     * 샌드박스 안의 루틴, 프로그램, 초대, 일정 제안, 중량 추천은 가상 자료와 섞이지 않으므로 보지 않고 그대로 둔다.
     */
    static final List<Map.Entry<String, String>> CONFLICTS = List.of(
        Map.entry("social_accounts", "user_id IN (:ids)"),
        Map.entry("trainer_links", CROSSING),
        Map.entry("trainer_memberships", CROSSING),
        Map.entry("trainer_invites", CROSSING),
        Map.entry("workout_sessions", OF_MEMBERS),
        Map.entry("diet_logs", OF_MEMBERS),
        Map.entry("nutrition_targets", OF_MEMBERS),
        Map.entry("trainer_pt_appointments", OF_EITHER),
        // 기존 두 합성 회원의 등록만 있는 원장은 CoachPtFixture가 당사자와 버전까지 확인하고 보존한다.
        // 처음 상태에는 회원의 SERVICE 동의만 있다. 철회한 동의를 대신 되살리지 않는다.
        Map.entry("trainer_privacy_consents", "user_id IN (:ids) AND purpose <> 'SERVICE'"),
        Map.entry("trainer_share_consents", OF_EITHER),
        Map.entry("trainer_coach_metric_grants", "link_id IN (:linkIds)"),
        Map.entry("trainer_challenge_participations", "trainer_id IN (:ids) OR user_id IN (:ids)"),
        Map.entry("trainer_challenge_consent_events", "user_id IN (:ids)"),
        Map.entry("weight_analytics_consents", OF_MEMBERS),
        Map.entry("weight_trainer_permissions", OF_EITHER),
        Map.entry("weight_equipment", OF_MEMBERS + " AND shared_with_trainer = 1"));

    /** 값이 없는 체성분은 NULL 이거나 빈 목록이다. */
    private static final Set<String> NO_COMPOSITION = Set.of("", "null", "[]");

    private final NamedParameterJdbcTemplate jdbc;

    /** persona 는 글자 그대로다. 아직 모르는 종류나 탈퇴 처리된 행도 숨기지 않고 돌려준다. */
    record Account(String userId, String persona, String role, String status, boolean deleted, boolean bodyRecorded) {
    }

    record Link(String linkId, String trainerId, String memberId) {
    }

    record Marker(String version, LocalDate baseDate) {
    }

    /** 소유자를 잠근 다음 호출해야 한다. 이 계정들의 동의, 연결, 프로필 변경은 커밋할 때까지 기다린다. */
    List<Account> lockAccounts(String ownerId) {
        return jdbc.query("SELECT user_id, sandbox_persona, account_role, status, is_deleted, body_weight_kg,"
                + " body_fat_pct, body_composition_snapshot FROM user_profiles"
                + " WHERE sandbox_owner_id = :ownerId ORDER BY user_id FOR UPDATE",
            new MapSqlParameterSource("ownerId", ownerId), (rs, row) -> {
                String composition = rs.getString("body_composition_snapshot");
                return new Account(rs.getString("user_id"), rs.getString("sandbox_persona"),
                    rs.getString("account_role"), rs.getString("status"), rs.getBoolean("is_deleted"),
                    rs.getBigDecimal("body_weight_kg") != null || rs.getBigDecimal("body_fat_pct") != null
                        || (composition != null && !NO_COMPOSITION.contains(composition.strip())));
            });
    }

    /** V37 행이 매달릴 정원 행을 잠근다. */
    boolean lockCapacity(String trainerId) {
        return !jdbc.queryForList("SELECT trainer_id FROM trainer_member_capacities"
            + " WHERE trainer_id = :trainerId FOR UPDATE", trainer(trainerId), String.class).isEmpty();
    }

    /** 이 트레이너의 해제되지 않은 연결. 승인됐는지는 TrainerLinks 가 판단한다. */
    List<Link> openLinks(String trainerId) {
        return jdbc.query("SELECT link_id, trainer_id, member_id FROM trainer_links"
                + " WHERE trainer_id = :trainerId AND active_marker = 1", trainer(trainerId),
            (rs, row) -> new Link(rs.getString("link_id"), rs.getString("trainer_id"), rs.getString("member_id")));
    }

    /** @return 이미 기록이 있는 표의 이름. 없으면 비어 있다. */
    Optional<String> conflict(Collection<String> ids, Collection<String> memberIds, Collection<String> linkIds) {
        MapSqlParameterSource params = new MapSqlParameterSource("ids", ids)
            .addValue("memberIds", memberIds).addValue("linkIds", linkIds);
        return CONFLICTS.stream().filter(table -> !jdbc.queryForList(
                "SELECT 1 FROM " + table.getKey() + " WHERE " + table.getValue() + " LIMIT 1", params, Integer.class)
            .isEmpty()).map(Map.Entry::getKey).findFirst();
    }

    Optional<Marker> marker(String trainerId) {
        return jdbc.query("SELECT fixture_version, base_date FROM trainer_sandbox_coach_fixture"
                + " WHERE trainer_id = :trainerId", trainer(trainerId),
            (rs, row) -> new Marker(rs.getString("fixture_version"), rs.getObject("base_date", LocalDate.class)))
            .stream().findFirst();
    }

    void mark(String trainerId, Marker marker, LocalDateTime utcNow) {
        jdbc.update("INSERT INTO trainer_sandbox_coach_fixture (trainer_id, fixture_version, base_date, created_at)"
                + " VALUES (:trainerId, :version, :baseDate, :now)",
            trainer(trainerId).addValue("version", marker.version()).addValue("baseDate", marker.baseDate())
                .addValue("now", utcNow));
    }

    private static MapSqlParameterSource trainer(String trainerId) {
        return new MapSqlParameterSource("trainerId", trainerId);
    }
}
