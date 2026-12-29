package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;

/** 예전에 받은 신청 기록. 새 신청은 받지 않으므로 추가와 승인은 없다. */
@Component
@RequiredArgsConstructor
class TrainerApplicationStore {
    private static final String SELECT =
        "SELECT application_id, user_id, status, display_name, introduction, reason_code, created_at, decided_at"
            + " FROM trainer_applications";

    private final NamedParameterJdbcTemplate jdbc;

    record Row(
        long id, String userId, TrainerApplicationStatus status, String displayName, String introduction,
        AdminReasonCode reasonCode, Instant submittedAt, Instant decidedAt) {

        TrainerApplicationResponse toResponse() {
            return new TrainerApplicationResponse(
                Long.toString(id), displayName, introduction, status, reasonCode, submittedAt, decidedAt);
        }
    }

    Optional<Row> findLatest(String userId) {
        return jdbc.query(SELECT + " WHERE user_id = :userId ORDER BY application_id DESC LIMIT 1",
            new MapSqlParameterSource("userId", userId), (rs, row) -> toRow(rs)).stream().findFirst();
    }

    /** reasonCode 는 사유를 받지 않는 변경이면 null 이다. */
    void revokeApproved(String userId, AdminReasonCode reasonCode) {
        jdbc.update("UPDATE trainer_applications"
                + " SET status = 'REVOKED', reason_code = :reasonCode, decided_at = :now"
                + " WHERE user_id = :userId AND status = 'APPROVED'",
            new MapSqlParameterSource()
                .addValue("reasonCode", reasonCode == null ? null : reasonCode.name(), Types.VARCHAR)
                .addValue("now", LocalDateTime.now(ZoneOffset.UTC))
                .addValue("userId", userId));
    }

    void deletePending(String userId) {
        jdbc.update("DELETE FROM trainer_applications WHERE user_id = :userId AND status = 'PENDING'",
            new MapSqlParameterSource("userId", userId));
    }

    private static Row toRow(ResultSet rs) throws SQLException {
        String reasonCode = rs.getString("reason_code");
        LocalDateTime decidedAt = rs.getObject("decided_at", LocalDateTime.class);
        return new Row(
            rs.getLong("application_id"),
            rs.getString("user_id"),
            TrainerApplicationStatus.valueOf(rs.getString("status")),
            rs.getString("display_name"),
            rs.getString("introduction"),
            reasonCode == null ? null : AdminReasonCode.valueOf(reasonCode),
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
            decidedAt == null ? null : decidedAt.toInstant(ZoneOffset.UTC));
    }
}
