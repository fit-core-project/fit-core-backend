package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** V16 두 테이블의 SQL. 시각은 모두 UTC 이고 초 단위다. */
@Component
@RequiredArgsConstructor
class ShareStore {

    enum EndReason { REVOKED, WITHDRAWN, EXPIRED, SOURCE_CHANGED, ACCESS_ENDED }

    /** sensitiveEpoch 는 이 동의를 받을 때의 V17 민감정보 동의 세대. 공유는 자기 동의의 세대를 따른다. */
    record Consent(String consentId, String linkId, String memberId, String trainerId, long memberEpoch,
                   long trainerEpoch, long sensitiveEpoch, String noticeVersion, LocalDateTime grantedAt) {
    }

    record Share(String shareId, String consentId, String linkId, ShareItemType type, String itemId,
                 String contentHash, LocalDateTime approvedAt, LocalDateTime expiresAt) {
    }

    private static final String SELECT_CONSENT = "SELECT consent_id, link_id, member_id, trainer_id, member_epoch,"
        + " trainer_epoch, sensitive_epoch, notice_version, granted_at FROM trainer_share_consents";
    private static final String SELECT_SHARE = "SELECT share_id, consent_id, link_id, item_type, item_id,"
        + " content_hash, approved_at, expires_at FROM trainer_shares";
    private static final String END_CONSENT = "UPDATE trainer_share_consents"
        + " SET active_link_id = NULL, ended_at = :now, end_reason = :reason WHERE ended_at IS NULL AND ";
    private static final String END_SHARE = "UPDATE trainer_shares SET item_id = NULL, content_hash = NULL,"
        + " ended_at = :now, end_reason = :reason WHERE ended_at IS NULL AND ";
    private static final int CHUNK = 500;

    private final NamedParameterJdbcTemplate jdbc;

    // ---- 동의 ----

    /**
     * V17 이 동의와 철회를 한 줄로 세우는 SERVICE 행을 함께 잠근다. 승인과 철회가 겹치면 하나가 끝난 뒤 다른 하나가
     * 시작하므로, 철회가 커밋된 뒤에 살아 있는 공유가 새로 생기지 않는다.
     * 허용 여부는 여기서 판단하지 않는다 (TrainerConsent 가 한다).
     *
     * <p>잠금 순서는 V17 행, 공유 동의, 공유다. 공유 동의를 잠그기 전에 불러야 한다.
     */
    void lockSensitiveConsent(String memberId) {
        jdbc.queryForList("SELECT purpose FROM trainer_privacy_consents"
                + " WHERE user_id = :memberId AND purpose = 'SERVICE' FOR UPDATE",
            new MapSqlParameterSource("memberId", memberId), String.class);
    }

    /** lock 이면 같은 연결의 승인과 철회를 한 줄로 세운다. */
    Optional<Consent> activeConsent(String linkId, boolean lock) {
        return jdbc.query(SELECT_CONSENT + " WHERE active_link_id = :linkId" + (lock ? " FOR UPDATE" : ""),
            new MapSqlParameterSource("linkId", linkId), (rs, row) -> consent(rs)).stream().findFirst();
    }

    Optional<Consent> activeConsentById(String consentId) {
        return jdbc.query(SELECT_CONSENT + " WHERE consent_id = :consentId AND ended_at IS NULL",
            new MapSqlParameterSource("consentId", consentId), (rs, row) -> consent(rs)).stream().findFirst();
    }

    List<String> activeConsentIdsAfter(String lastId, int limit) {
        return jdbc.queryForList("SELECT consent_id FROM trainer_share_consents"
                + " WHERE ended_at IS NULL AND consent_id > :lastId ORDER BY consent_id LIMIT :limit",
            new MapSqlParameterSource("lastId", lastId).addValue("limit", limit), String.class);
    }

    void insert(Consent consent) {
        jdbc.update("INSERT INTO trainer_share_consents (consent_id, link_id, active_link_id, member_id, trainer_id,"
                + " member_epoch, trainer_epoch, sensitive_epoch, notice_version, granted_at)"
                + " VALUES (:id, :linkId, :linkId, :memberId, :trainerId, :memberEpoch, :trainerEpoch, :sensitiveEpoch,"
                + " :version, :now)",
            new MapSqlParameterSource("id", consent.consentId())
                .addValue("linkId", consent.linkId())
                .addValue("memberId", consent.memberId())
                .addValue("trainerId", consent.trainerId())
                .addValue("memberEpoch", consent.memberEpoch())
                .addValue("trainerEpoch", consent.trainerEpoch())
                .addValue("sensitiveEpoch", consent.sensitiveEpoch())
                .addValue("version", consent.noticeVersion())
                .addValue("now", consent.grantedAt()));
    }

    void endConsent(String consentId, EndReason reason, LocalDateTime now) {
        MapSqlParameterSource params = end(reason, now).addValue("consentId", consentId);
        jdbc.update(END_CONSENT + "consent_id = :consentId", params);
        jdbc.update(END_SHARE + "consent_id = :consentId", params);
    }

    boolean withdraw(String memberId, String linkId, LocalDateTime now) {
        MapSqlParameterSource params = end(EndReason.WITHDRAWN, now)
            .addValue("memberId", memberId).addValue("linkId", linkId);
        int ended = jdbc.update(END_CONSENT + "active_link_id = :linkId AND member_id = :memberId", params);
        jdbc.update(END_SHARE + "consent_id IN (SELECT consent_id FROM trainer_share_consents"
            + " WHERE link_id = :linkId AND member_id = :memberId)", params);
        return ended > 0;
    }

    /**
     * 이 회원이 maxSensitiveEpoch 세대까지 해 둔 동의와 공유를 모든 연결에서 끝낸다. 그 뒤 세대는 건드리지 않는다.
     *
     * <p>동의 id 를 먼저 찾아 하나씩 끝낸다. 철회 트랜잭션은 REPEATABLE READ 일 수 있어, 서브쿼리로 한 번에 바꾸면
     * MariaDB 가 공유 테이블을 훑으며 다른 회원의 행까지 잠글 수 있다.
     */
    void withdrawUpTo(String memberId, long maxSensitiveEpoch, LocalDateTime now) {
        jdbc.queryForList("SELECT consent_id FROM trainer_share_consents"
                + " WHERE member_id = :memberId AND sensitive_epoch <= :maxEpoch AND ended_at IS NULL FOR UPDATE",
            new MapSqlParameterSource("memberId", memberId).addValue("maxEpoch", maxSensitiveEpoch), String.class)
            .forEach(consentId -> endConsent(consentId, EndReason.WITHDRAWN, now));
    }

    // ---- 공유 ----

    List<Share> activeShares(String consentId) {
        return jdbc.query(SELECT_SHARE + " WHERE consent_id = :consentId AND ended_at IS NULL"
                + " ORDER BY approved_at DESC, share_id",
            new MapSqlParameterSource("consentId", consentId), (rs, row) -> share(rs));
    }

    Optional<Share> activeShare(String consentId, String shareId) {
        return jdbc.query(SELECT_SHARE + " WHERE share_id = :shareId AND consent_id = :consentId AND ended_at IS NULL",
            new MapSqlParameterSource("shareId", shareId).addValue("consentId", consentId),
            (rs, row) -> share(rs)).stream().findFirst();
    }

    Optional<Share> activeShareOf(String linkId, ShareItemType type, String itemId) {
        return jdbc.query(SELECT_SHARE + " WHERE link_id = :linkId AND item_type = :type AND item_id = :itemId",
            new MapSqlParameterSource("linkId", linkId).addValue("type", type.name()).addValue("itemId", itemId),
            (rs, row) -> share(rs)).stream().findFirst();
    }

    int countActive(String consentId, LocalDateTime now) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares"
                + " WHERE consent_id = :consentId AND ended_at IS NULL AND expires_at > :now",
            new MapSqlParameterSource("consentId", consentId).addValue("now", now), Integer.class);
        return count == null ? 0 : count;
    }

    void insert(Share share) {
        jdbc.update("INSERT INTO trainer_shares (share_id, consent_id, link_id, item_type, item_id, content_hash,"
                + " approved_at, expires_at)"
                + " VALUES (:id, :consentId, :linkId, :type, :itemId, :hash, :approvedAt, :expiresAt)",
            new MapSqlParameterSource("id", share.shareId())
                .addValue("consentId", share.consentId())
                .addValue("linkId", share.linkId())
                .addValue("type", share.type().name())
                .addValue("itemId", share.itemId())
                .addValue("hash", share.contentHash())
                .addValue("approvedAt", share.approvedAt())
                .addValue("expiresAt", share.expiresAt()));
    }

    void endShare(String shareId, EndReason reason, LocalDateTime now) {
        jdbc.update(END_SHARE + "share_id = :shareId", end(reason, now).addValue("shareId", shareId));
    }

    boolean revoke(String memberId, String shareId, LocalDateTime now) {
        return jdbc.update(END_SHARE + "share_id = :shareId AND consent_id IN"
                + " (SELECT consent_id FROM trainer_share_consents WHERE member_id = :memberId)",
            end(EndReason.REVOKED, now).addValue("shareId", shareId).addValue("memberId", memberId)) > 0;
    }

    // ---- 정리 ----

    int endExpired(LocalDateTime now) {
        return jdbc.update(END_SHARE + "expires_at <= :now", end(EndReason.EXPIRED, now));
    }

    int deleteEndedBefore(LocalDateTime cutoff) {
        MapSqlParameterSource params = new MapSqlParameterSource("cutoff", cutoff);
        return jdbc.update("DELETE FROM trainer_share_consents WHERE ended_at < :cutoff", params)
            + jdbc.update("DELETE FROM trainer_shares WHERE ended_at < :cutoff", params);
    }

    /**
     * 탈퇴했거나 이미 삭제된 회원·트레이너의 이력을 지운다. 공유는 FK 로 함께 지워진다.
     * 두 테이블을 SQL 로 바로 비교하지 않는다. 예전에 만든 user_profiles 와 콜레이션이 다르면 MariaDB 가 거부한다.
     */
    int deleteForMissingUsers() {
        List<String> users = jdbc.getJdbcTemplate().queryForList("SELECT member_id FROM trainer_share_consents"
            + " UNION SELECT trainer_id FROM trainer_share_consents", String.class);
        int deleted = 0;
        for (int from = 0; from < users.size(); from += CHUNK) {
            List<String> chunk = users.subList(from, Math.min(from + CHUNK, users.size()));
            Set<String> present = new HashSet<>(jdbc.queryForList(
                "SELECT user_id FROM user_profiles WHERE is_deleted = 0 AND user_id IN (:ids)",
                new MapSqlParameterSource("ids", chunk), String.class));
            List<String> missing = new ArrayList<>(chunk);
            missing.removeAll(present);
            if (missing.isEmpty()) continue;
            deleted += jdbc.update("DELETE FROM trainer_share_consents"
                + " WHERE member_id IN (:ids) OR trainer_id IN (:ids)", new MapSqlParameterSource("ids", missing));
        }
        return deleted;
    }

    private static MapSqlParameterSource end(EndReason reason, LocalDateTime now) {
        return new MapSqlParameterSource("reason", reason.name()).addValue("now", now);
    }

    private static Consent consent(ResultSet rs) throws SQLException {
        return new Consent(rs.getString("consent_id"), rs.getString("link_id"), rs.getString("member_id"),
            rs.getString("trainer_id"), rs.getLong("member_epoch"), rs.getLong("trainer_epoch"),
            rs.getLong("sensitive_epoch"), rs.getString("notice_version"),
            rs.getObject("granted_at", LocalDateTime.class));
    }

    private static Share share(ResultSet rs) throws SQLException {
        return new Share(rs.getString("share_id"), rs.getString("consent_id"), rs.getString("link_id"),
            ShareItemType.valueOf(rs.getString("item_type")), rs.getString("item_id"), rs.getString("content_hash"),
            rs.getObject("approved_at", LocalDateTime.class), rs.getObject("expires_at", LocalDateTime.class));
    }
}
