package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;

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

    void insertPending(String userId, TrainerApplicationRequest request) {
        jdbc.update("INSERT INTO trainer_applications"
                + " (user_id, status, display_name, introduction, notice_version, created_at)"
                + " VALUES (:userId, 'PENDING', :displayName, :introduction, :noticeVersion, :now)",
            new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("displayName", request.displayName())
                .addValue("introduction", request.introduction(), Types.VARCHAR)
                .addValue("noticeVersion", request.noticeVersion())
                .addValue("now", nowUtc()));
    }

    Optional<Row> find(long applicationId) {
        return jdbc.query(SELECT + " WHERE application_id = :id",
            new MapSqlParameterSource("id", applicationId), (rs, row) -> toRow(rs)).stream().findFirst();
    }

    Optional<Row> findLatest(String userId) {
        return jdbc.query(SELECT + " WHERE user_id = :userId ORDER BY application_id DESC LIMIT 1",
            new MapSqlParameterSource("userId", userId), (rs, row) -> toRow(rs)).stream().findFirst();
    }

    /** 심사 대기 중일 때만 결정한다. 그 사이 취소되거나 결정됐으면 false. */
    boolean decide(long applicationId, TrainerApplicationStatus decision, AdminReasonCode reasonCode) {
        return jdbc.update("UPDATE trainer_applications"
                + " SET status = :decision, reason_code = :reasonCode, decided_at = :now"
                + " WHERE application_id = :id AND status = 'PENDING'",
            new MapSqlParameterSource()
                .addValue("decision", decision.name())
                .addValue("reasonCode", reasonCode.name())
                .addValue("now", nowUtc())
                .addValue("id", applicationId)) == 1;
    }

    void revokeApproved(String userId, AdminReasonCode reasonCode) {
        jdbc.update("UPDATE trainer_applications"
                + " SET status = 'REVOKED', reason_code = :reasonCode, decided_at = :now"
                + " WHERE user_id = :userId AND status = 'APPROVED'",
            new MapSqlParameterSource()
                .addValue("reasonCode", reasonCode.name())
                .addValue("now", nowUtc())
                .addValue("userId", userId));
    }

    void deletePending(String userId) {
        jdbc.update("DELETE FROM trainer_applications WHERE user_id = :userId AND status = 'PENDING'",
            new MapSqlParameterSource("userId", userId));
    }

    List<Row> list(TrainerApplicationStatus status, int limit, long offset) {
        return jdbc.query(SELECT + " WHERE status = :status ORDER BY application_id DESC LIMIT :limit OFFSET :offset",
            new MapSqlParameterSource()
                .addValue("status", status.name())
                .addValue("limit", limit)
                .addValue("offset", offset), (rs, row) -> toRow(rs));
    }

    long count(TrainerApplicationStatus status) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_applications WHERE status = :status",
            new MapSqlParameterSource("status", status.name()), Long.class);
        return count == null ? 0 : count;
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

    private static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
