package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/** 계정 통합에 필요한 SQL. 옮기는 것은 social_accounts.user_id 하나뿐이고 다른 데이터는 읽기만 한다. */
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
        Map.entry("trainer_pt_participants", List.of("user_id")),
        Map.entry("trainer_pt_appointments", List.of("trainer_id", "member_id")),
        Map.entry("trainer_pt_session_events", List.of("trainer_id", "member_id")));

    private final NamedParameterJdbcTemplate jdbc;

    record Social(String id, String userId, String provider, String subject) {
        /** DB collation 이 대소문자를 구분하지 않을 수 있어 Java 에서 정확히 비교한다. */
        boolean is(OwnerLinkIdentities.Identity identity) {
            return identity.provider().equals(provider) && identity.subject().equals(subject)
                && identity.userId().equals(userId);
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

    boolean move(Social social, String toUserId) {
        return jdbc.update("UPDATE social_accounts SET user_id = :to WHERE id = :id AND user_id = :from",
            new MapSqlParameterSource().addValue("to", toUserId).addValue("id", social.id())
                .addValue("from", social.userId())) == 1;
    }

    /**
     * lock() 으로 읽은 계정의 epoch 만 1 올린다. 역할·상태·동의는 그대로 둔다.
     *
     * @param endSessions true 면 지금까지 발급된 토큰을 모두 무효로 만든다.
     */
    void advanceEpoch(AccountSnapshot before, boolean endSessions) {
        long epoch = before.epoch() + 1;
        jdbc.update("UPDATE user_profiles SET access_epoch = :epoch, min_token_epoch = :minTokenEpoch"
                + " WHERE user_id = :userId AND is_deleted = 0",
            new MapSqlParameterSource().addValue("epoch", epoch)
                .addValue("minTokenEpoch", endSessions ? epoch : before.minTokenEpoch())
                .addValue("userId", before.userId()));
    }

    private List<Social> socials(String userId, String suffix) {
        return jdbc.query("SELECT id, user_id, provider, provider_id FROM social_accounts WHERE user_id = :userId" + suffix,
            new MapSqlParameterSource("userId", userId),
            (rs, row) -> new Social(rs.getString("id"), rs.getString("user_id"),
                rs.getString("provider"), rs.getString("provider_id")));
    }
}
