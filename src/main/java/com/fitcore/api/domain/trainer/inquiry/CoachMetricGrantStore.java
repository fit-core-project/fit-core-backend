package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** V35 테이블의 SQL. 시각은 모두 UTC 이고 초 단위다. 지금 유효한지는 판단하지 않는다 (CoachMetricGrantService 가 한다). */
@Component
@RequiredArgsConstructor
class CoachMetricGrantStore {
    private final NamedParameterJdbcTemplate jdbc;

    /** ownerEpoch 는 샌드박스 연결에만 있다. */
    record Saved(String linkId, String revision, boolean bodyTrend, boolean nutritionTargets, String noticeVersion,
                 long sensitiveEpoch, Long ownerEpoch, LocalDateTime grantedAt, LocalDateTime expiresAt) {
    }

    /**
     * 동의 철회, 연결 해제와 한 줄로 세운다. 잠금 순서는 ShareStore 와 같다. V17 의 SERVICE 행, 연결이고 이 모듈의 행이
     * 마지막이다. 남의 연결은 잠그지 않으며, 지금도 유효한지는 잠근 뒤에 부르는 쪽이 확인한다.
     */
    void lock(String memberId, String linkId) {
        MapSqlParameterSource params = new MapSqlParameterSource("memberId", memberId).addValue("linkId", linkId);
        jdbc.queryForList("SELECT purpose FROM trainer_privacy_consents"
            + " WHERE user_id = :memberId AND purpose = 'SERVICE' FOR UPDATE", params, String.class);
        jdbc.queryForList("SELECT link_id FROM trainer_links WHERE link_id = :linkId AND member_id = :memberId FOR UPDATE",
            params, String.class);
    }

    Optional<Saved> find(String linkId) {
        return jdbc.query("SELECT link_id, revision, body_trend, nutrition_targets, notice_version, sensitive_epoch,"
                + " owner_epoch, granted_at, expires_at FROM trainer_coach_metric_grants WHERE link_id = :linkId",
            new MapSqlParameterSource("linkId", linkId),
            (rs, row) -> new Saved(rs.getString("link_id"), rs.getString("revision"), rs.getBoolean("body_trend"),
                rs.getBoolean("nutrition_targets"), rs.getString("notice_version"), rs.getLong("sensitive_epoch"),
                rs.getObject("owner_epoch", Long.class), rs.getObject("granted_at", LocalDateTime.class),
                rs.getObject("expires_at", LocalDateTime.class))).stream().findFirst();
    }

    void insert(Saved saved) {
        jdbc.update("INSERT INTO trainer_coach_metric_grants (link_id, revision, body_trend, nutrition_targets,"
                + " notice_version, sensitive_epoch, owner_epoch, granted_at, expires_at) VALUES (:linkId, :revision,"
                + " :bodyTrend, :nutritionTargets, :version, :sensitiveEpoch, :ownerEpoch, :grantedAt, :expiresAt)",
            new MapSqlParameterSource("linkId", saved.linkId())
                .addValue("revision", saved.revision())
                .addValue("bodyTrend", saved.bodyTrend() ? 1 : 0)
                .addValue("nutritionTargets", saved.nutritionTargets() ? 1 : 0)
                .addValue("version", saved.noticeVersion())
                .addValue("sensitiveEpoch", saved.sensitiveEpoch())
                .addValue("ownerEpoch", saved.ownerEpoch(), Types.BIGINT)
                .addValue("grantedAt", saved.grantedAt())
                .addValue("expiresAt", saved.expiresAt()));
    }

    void delete(String linkId) {
        jdbc.update("DELETE FROM trainer_coach_metric_grants WHERE link_id = :linkId",
            new MapSqlParameterSource("linkId", linkId));
    }

    /** 먼저 찾고 기본 키로 하나씩 지운다. 서브쿼리로 한 번에 지우면 MariaDB 가 다른 회원의 행까지 잠글 수 있다. */
    void deleteForMember(String memberId) {
        jdbc.queryForList("SELECT g.link_id FROM trainer_coach_metric_grants g"
                + " JOIN trainer_links l ON l.link_id = g.link_id WHERE l.member_id = :memberId ORDER BY g.link_id",
            new MapSqlParameterSource("memberId", memberId), String.class).forEach(this::delete);
    }

    /** 두 계정이 속한 샌드박스의 소유자. 실제 계정은 null 이고, 서로 다르면 둘 이상이다. */
    List<String> sandboxOwners(String trainerId, String memberId) {
        return jdbc.queryForList("SELECT DISTINCT sandbox_owner_id FROM user_profiles"
                + " WHERE user_id IN (:trainerId, :memberId)",
            new MapSqlParameterSource("trainerId", trainerId).addValue("memberId", memberId), String.class);
    }
}
