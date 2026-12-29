package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminAuditLogResponse;

/** 관리 이력. 추가와 조회만 있다. 변경과 같은 트랜잭션에서 기록한다. */
@Component
@RequiredArgsConstructor
class AccountAuditStore {
    private final NamedParameterJdbcTemplate jdbc;

    /** actorUserId 가 null 이면 설정에 의한 시스템 처리다. */
    void record(
        String actorUserId, String targetUserId, AccountAuditAction action, AdminReasonCode reasonCode,
        String beforeState, String afterState, Long epoch) {
        jdbc.update("INSERT INTO account_audit_logs"
                + " (actor_user_id, target_user_id, audit_action, reason_code,"
                + " before_state, after_state, access_epoch, created_at)"
                + " VALUES (:actor, :target, :action, :reasonCode, :beforeState, :afterState, :epoch, :now)",
            new MapSqlParameterSource()
                .addValue("actor", actorUserId, Types.VARCHAR)
                .addValue("target", targetUserId)
                .addValue("action", action.name())
                .addValue("reasonCode", reasonCode == null ? null : reasonCode.name(), Types.VARCHAR)
                .addValue("beforeState", beforeState, Types.VARCHAR)
                .addValue("afterState", afterState, Types.VARCHAR)
                .addValue("epoch", epoch, Types.BIGINT)
                .addValue("now", LocalDateTime.now(ZoneOffset.UTC)));
    }

    /**
     * 이 계정의 가장 최근 이력이 actorUserId 가 지금의 epoch 로 준 ADMIN 인지. 관리자 위임의 유일한 근거다.
     * 이력이 지워졌거나 부여한 사람을 알 수 없으면 false. collation 차이 때문에 값은 Java 에서 정확히 비교한다.
     */
    boolean lastChangeGrantedAdmin(String actorUserId, AccountSnapshot target) {
        return jdbc.query("SELECT actor_user_id, audit_action, access_epoch FROM account_audit_logs"
                    + " WHERE target_user_id = :target ORDER BY audit_id DESC LIMIT 1",
                new MapSqlParameterSource("target", target.userId()),
                (rs, row) -> AccountAuditAction.ADMIN_GRANTED.name().equals(rs.getString("audit_action"))
                    && actorUserId.equals(rs.getString("actor_user_id"))
                    && target.epoch() == rs.getLong("access_epoch") && !rs.wasNull())
            .stream().findFirst().orElse(false);
    }

    List<AdminAuditLogResponse> list(AccountAuditAction action, String targetId, int limit, long offset) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("limit", limit).addValue("offset", offset);
        String where = condition(action, targetId, params);
        return jdbc.query("SELECT audit_id, actor_user_id, target_user_id, audit_action, reason_code,"
                + " before_state, after_state, created_at FROM account_audit_logs" + where
                + " ORDER BY audit_id DESC LIMIT :limit OFFSET :offset", params,
            (rs, row) -> {
                String reasonCode = rs.getString("reason_code");
                return new AdminAuditLogResponse(
                    rs.getString("audit_id"),
                    AccountAuditAction.valueOf(rs.getString("audit_action")),
                    rs.getString("actor_user_id"),
                    rs.getString("target_user_id"),
                    reasonCode == null ? null : AdminReasonCode.valueOf(reasonCode),
                    rs.getString("before_state"),
                    rs.getString("after_state"),
                    rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
            });
    }

    long count(AccountAuditAction action, String targetId) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = condition(action, targetId, params);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM account_audit_logs" + where, params, Long.class);
        return count == null ? 0 : count;
    }

    private static String condition(AccountAuditAction action, String targetId, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (action != null) {
            where.append(" AND audit_action = :action");
            params.addValue("action", action.name());
        }
        if (targetId != null) {
            where.append(" AND target_user_id = :targetId");
            params.addValue("targetId", targetId);
        }
        return where.toString();
    }
}
