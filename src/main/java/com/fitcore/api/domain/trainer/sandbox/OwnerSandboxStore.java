package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/** 합성 계정의 SQL. 계정은 언제나 (소유자, 종류)로만 찾는다. user_profiles 와 AI 사용량·금액 표에서는 아무것도 지우지 않는다. */
@Component
@RequiredArgsConstructor
class OwnerSandboxStore {
    /**
     * 사용자 표의 FK 를 따라 지워지도록 만든 기록. 샌드박스는 계정 행을 남기므로 직접 지운다.
     * 나머지 기록은 WithdrawnUserDataPurger.deleteRecords 가 지운다.
     */
    static final List<Map.Entry<String, List<String>>> CASCADING_RECORDS = List.of(
        Map.entry("trainer_challenge_reports", List.of("reporter_user_id")),
        Map.entry("trainer_challenge_consent_events", List.of("user_id")),
        Map.entry("trainer_challenge_participations", List.of("trainer_id", "user_id")),
        Map.entry("trainer_coaching_comments", List.of("trainer_id", "member_id")),
        Map.entry("trainer_coaching_schedules", List.of("trainer_id", "member_id")),
        Map.entry("trainer_coaching_notices", List.of("recipient_id")),
        Map.entry("trainer_coaching_checkins", List.of("user_id")),
        Map.entry("trainer_pt_session_events", List.of("trainer_id", "member_id")),
        Map.entry("trainer_pt_appointments", List.of("trainer_id", "member_id")),
        Map.entry("trainer_pt_participants", List.of("user_id")),
        Map.entry("weight_equipment", List.of("user_id")),
        Map.entry("weight_recommendations", List.of("user_id")),
        Map.entry("weight_analytics_consents", List.of("user_id")),
        Map.entry("weight_trainer_permissions", List.of("trainer_id", "member_id")),
        Map.entry("trainer_invites", List.of("trainer_id", "member_id")),
        Map.entry("trainer_memberships", List.of("trainer_id", "member_id")),
        Map.entry("trainer_member_codes", List.of("trainer_id")),
        Map.entry("trainer_member_capacities", List.of("trainer_id")),
        Map.entry("trainer_capacity_audit", List.of("trainer_id")),
        Map.entry("trainer_links", List.of("trainer_id", "member_id")),
        Map.entry("signup_agreements", List.of("user_id")));

    private final NamedParameterJdbcTemplate jdbc;

    record Account(String userId, SandboxPersona persona, String nickname) {
    }

    /** 같은 소유자의 만들기와 초기화를 한 줄로 세운다. 트랜잭션 안에서 호출해야 한다. */
    void lockOwner(String ownerId) {
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT user_id FROM user_profiles WHERE user_id = :ownerId FOR UPDATE", owner(ownerId), String.class));
    }

    /** 종류의 선언 순서. */
    List<Account> accounts(String ownerId) {
        return accounts(ownerId, "").stream()
            .sorted((a, b) -> a.persona().compareTo(b.persona())).toList();
    }

    /** 다른 모듈과 같은 순서(ID 순)로 잠근다. 진행 중인 샌드박스 요청이 끝난 뒤에 지우게 한다. */
    Map<SandboxPersona, String> lockAccounts(String ownerId) {
        return PtSessionLocks.acquire(() -> accounts(ownerId, " ORDER BY user_id FOR UPDATE")).stream()
            .collect(Collectors.toMap(Account::persona, Account::userId));
    }

    /** 탈퇴나 정지로 닫힌 합성 계정이 있는지. 탈퇴한 계정은 accounts 에 나오지 않지만 종류의 자리는 차지한다. */
    boolean hasClosedAccount(String ownerId) {
        Integer closed = jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles WHERE sandbox_owner_id = :ownerId"
            + " AND (is_deleted <> 0 OR status IS NULL OR status <> 'ACTIVE')", owner(ownerId), Integer.class);
        return closed == null || closed > 0;
    }

    /** 방금 만든 계정을 합성 계정으로 표시한다. 소셜 계정이 없는 행에만 할 수 있고 되돌리는 메서드는 없다. */
    void mark(String userId, String ownerId, SandboxPersona persona) {
        int marked = jdbc.update("UPDATE user_profiles SET sandbox_owner_id = :ownerId, sandbox_persona = :persona,"
                + " account_role = :role WHERE user_id = :userId AND sandbox_owner_id IS NULL"
                + " AND NOT EXISTS (SELECT 1 FROM social_accounts s WHERE s.user_id = :userId)",
            owner(ownerId).addValue("userId", userId).addValue("persona", persona.name())
                .addValue("role", persona.getRole().name()));
        if (marked != 1) {
            throw new IllegalStateException("Sandbox account could not be marked.");
        }
    }

    /** 초기화 전에 만든 연결, 동의, 코드가 늦게 저장되더라도 유효하지 않게 한다. */
    void raiseEpochs(String ownerId) {
        jdbc.update("UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE sandbox_owner_id = :ownerId",
            owner(ownerId));
    }

    void deleteCascadingRecords(Collection<String> userIds) {
        MapSqlParameterSource params = new MapSqlParameterSource("ids", userIds);
        CASCADING_RECORDS.forEach(table -> jdbc.update("DELETE FROM " + table.getKey() + " WHERE "
            + table.getValue().stream().map(column -> column + " IN (:ids)").collect(Collectors.joining(" OR ")), params));
    }

    private List<Account> accounts(String ownerId, String suffix) {
        return jdbc.query("SELECT user_id, sandbox_persona, nickname FROM user_profiles"
                + " WHERE sandbox_owner_id = :ownerId AND is_deleted = 0" + suffix, owner(ownerId),
            (rs, row) -> new Account(rs.getString("user_id"), SandboxPersona.valueOf(rs.getString("sandbox_persona")),
                rs.getString("nickname")));
    }

    private static MapSqlParameterSource owner(String ownerId) {
        return new MapSqlParameterSource("ownerId", ownerId);
    }
}
