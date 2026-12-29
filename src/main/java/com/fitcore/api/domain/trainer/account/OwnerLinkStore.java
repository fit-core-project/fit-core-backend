package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/** 소셜 로그인 연결에 필요한 SQL. 바꾸는 것은 social_accounts 행과 예전 계정의 epoch 뿐이고 다른 데이터는 읽기만 한다. */
@Component
@RequiredArgsConstructor
class OwnerLinkStore {
    /** 한 행이라도 있으면 빈 계정이 아니다. 삭제 표시된 행도 기록으로 본다. */
    static final Map<String, List<String>> USER_RECORDS = Map.ofEntries(
        Map.entry("workout_sessions", List.of("user_id")),
        Map.entry("diet_logs", List.of("user_id")),
        Map.entry("nutrition_targets", List.of("user_id")),
        Map.entry("routine_drafts", List.of("user_id")),
        Map.entry("routine_finals", List.of("user_id")),
        Map.entry("routine_programs", List.of("user_id")),
        Map.entry("trainer_applications", List.of("user_id")),
        Map.entry("trainer_links", List.of("trainer_id", "member_id")),
        Map.entry("trainer_invites", List.of("trainer_id", "member_id")),
        Map.entry("trainer_share_consents", List.of("trainer_id", "member_id")),
        Map.entry("trainer_privacy_consents", List.of("user_id")),
        Map.entry("research_consents", List.of("user_id")),
        Map.entry("trainer_privacy_consent_audit", List.of("user_id")),
        Map.entry("trainer_challenge_participations", List.of("trainer_id", "user_id")),
        Map.entry("trainer_challenge_reports", List.of("reporter_user_id")),
        Map.entry("trainer_challenge_consent_events", List.of("user_id")),
        Map.entry("trainer_coaching_comments", List.of("trainer_id", "member_id")),
        Map.entry("trainer_coaching_schedules", List.of("trainer_id", "member_id")),
        Map.entry("trainer_coaching_notices", List.of("recipient_id")),
        Map.entry("trainer_coaching_checkins", List.of("user_id")),
        Map.entry("trainer_member_capacities", List.of("trainer_id")),
        Map.entry("trainer_capacity_audit", List.of("trainer_id", "actor_id")),
        Map.entry("trainer_member_codes", List.of("trainer_id")),
        Map.entry("trainer_memberships", List.of("trainer_id", "member_id")),
        Map.entry("invitations", List.of("actor_id", "user_id")),
        Map.entry("invitation_qr_signups", List.of("user_id")),
        Map.entry("trainer_pt_participants", List.of("user_id")),
        Map.entry("trainer_pt_appointments", List.of("trainer_id", "member_id")),
        Map.entry("trainer_pt_session_events", List.of("trainer_id", "member_id")),
        Map.entry("weight_equipment", List.of("user_id")),
        Map.entry("weight_recommendations", List.of("user_id")),
        Map.entry("weight_analytics_consents", List.of("user_id")),
        Map.entry("weight_trainer_permissions", List.of("trainer_id", "member_id")),
        // 권한을 받은 계정의 로그인을 다른 계정으로 옮기면 그 권한이 말없이 끝난다.
        Map.entry("delegation_grants", List.of("user_id")));

    private final NamedParameterJdbcTemplate jdbc;

    record Social(String id, String userId, String provider, String subject) {
        /** DB collation 이 대소문자를 구분하지 않을 수 있어 Java 에서 정확히 비교한다. */
        boolean is(String otherProvider, String otherSubject) {
            return otherProvider.equals(provider) && otherSubject.equals(subject);
        }
    }

    List<Social> findSocials(String userId) {
        return socials(userId, "");
    }

    /** 트랜잭션 안에서 사용자 행을 잠근 다음 호출해야 한다. */
    List<Social> lockSocials(String userId) {
        return PtSessionLocks.acquire(() -> socials(userId, " FOR UPDATE"));
    }

    boolean hasRecords(String userId) {
        MapSqlParameterSource params = new MapSqlParameterSource("userId", userId);
        return USER_RECORDS.entrySet().stream().anyMatch(table -> table.getValue().stream().anyMatch(column ->
            !jdbc.queryForList("SELECT 1 FROM " + table.getKey() + " WHERE " + column + " = :userId LIMIT 1",
                params, Integer.class).isEmpty()));
    }

    /** 아직 아무 계정에도 없는 소셜 로그인을 붙인다. 동시에 가입했으면 유일 제약에 걸려 DuplicateKeyException 이 난다. */
    void attach(String userId, String provider, String subject) {
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id, created_at, updated_at)"
                + " VALUES (:id, :userId, :provider, :subject, :now, :now)",
            new MapSqlParameterSource().addValue("id", UUID.randomUUID().toString()).addValue("userId", userId)
                .addValue("provider", provider).addValue("subject", subject)
                .addValue("now", LocalDateTime.now())); // JPA 감사 기능과 같은 서버 시간대
    }

    void detach(Social social) {
        jdbc.update("DELETE FROM social_accounts WHERE id = :id AND user_id = :userId",
            new MapSqlParameterSource().addValue("id", social.id()).addValue("userId", social.userId()));
    }

    boolean move(Social social, String toUserId) {
        return jdbc.update("UPDATE social_accounts SET user_id = :to WHERE id = :id AND user_id = :from",
            new MapSqlParameterSource().addValue("to", toUserId).addValue("id", social.id())
                .addValue("from", social.userId())) == 1;
    }

    /**
     * 로그인을 넘겨준 예전 계정의 epoch 를 1 올려 지금까지 발급된 토큰을 모두 무효로 만든다.
     * lock() 으로 읽은 계정이어야 하며, 역할·상태·동의는 그대로 둔다.
     */
    void invalidate(AccountSnapshot source) {
        jdbc.update("UPDATE user_profiles SET access_epoch = :epoch, min_token_epoch = :epoch"
                + " WHERE user_id = :userId AND is_deleted = 0",
            new MapSqlParameterSource().addValue("epoch", source.epoch() + 1)
                .addValue("userId", source.userId()));
    }

    private List<Social> socials(String userId, String suffix) {
        return jdbc.query("SELECT id, user_id, provider, provider_id FROM social_accounts WHERE user_id = :userId" + suffix,
            new MapSqlParameterSource("userId", userId),
            (rs, row) -> new Social(rs.getString("id"), rs.getString("user_id"),
                rs.getString("provider"), rs.getString("provider_id")));
    }
}
