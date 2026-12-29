package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.AccountAccessEnded;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.ServiceConsentStarting;

/**
 * V20 테이블의 SQL. 잠금 순서는 항상 계정(ID 순), 정원, 신청, 연결이다. 코드 행은 계정을 잠근 뒤에만 바꾼다.
 *
 * <p>계정·연결과 조인해도 되는 이유: V15 와 V20 의 FK 가 만들어졌다면 user_id 의 콜레이션이 서로 같다.
 */
@Component
@RequiredArgsConstructor
class MembershipStore {
    private static final String FROM = " FROM trainer_memberships m"
        + " JOIN user_profiles t ON t.user_id = m.trainer_id"
        + " JOIN user_profiles u ON u.user_id = m.member_id"
        + " LEFT JOIN trainer_links l ON l.link_id = m.link_id";
    /** 둘 다 실제 계정이거나 같은 소유자의 샌드박스 계정이다. */
    private static final String SAME_SANDBOX = "(t.sandbox_owner_id = u.sandbox_owner_id"
        + " OR (t.sandbox_owner_id IS NULL AND u.sandbox_owner_id IS NULL))";
    /** 신청 이후 어느 쪽도 역할·상태가 바뀌지 않았다. */
    private static final String ACCOUNTS_VALID =
        "t.is_deleted = 0 AND t.status = 'ACTIVE' AND t.account_role = 'TRAINER' AND t.access_epoch = m.trainer_epoch"
            + " AND u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.account_role = 'MEMBER'"
            + " AND u.access_epoch = m.member_epoch AND " + SAME_SANDBOX
            + " AND EXISTS (SELECT 1 FROM trainer_privacy_consents pc WHERE pc.user_id = m.member_id"
            + " AND pc.purpose = 'SERVICE' AND pc.granted = 1 AND pc.access_epoch = m.member_epoch"
            + " AND pc.notice_version = '" + ConsentPurpose.SERVICE.version() + "')";
    /** 승인할 때 만든 바로 그 연결이 아직 열려 있다. */
    private static final String LINK_VALID =
        "l.trainer_id = m.trainer_id AND l.member_id = m.member_id AND l.active_marker = 1 AND l.revoked_at IS NULL"
            + " AND l.trainer_epoch = m.trainer_epoch AND l.member_epoch = m.member_epoch";
    private static final String APPROVED = "m.status = 'ACTIVE' AND " + ACCOUNTS_VALID + " AND " + LINK_VALID;
    private static final String SELECT_ROW = "SELECT m.application_id, m.trainer_id, m.member_id, m.trainer_epoch,"
        + " m.member_epoch, m.status, m.code_hash, m.link_id, m.created_at,"
        + " t.nickname AS trainer_nickname, u.nickname AS member_nickname,"
        + " CASE WHEN " + ACCOUNTS_VALID + " AND (m.status = 'PENDING' OR (" + LINK_VALID + "))"
        + " THEN 1 ELSE 0 END AS still_valid" + FROM;

    private final NamedParameterJdbcTemplate jdbc;
    private final TrainerShareCleanup shareCleanup;

    /** status 는 저장된 값이 아니라 계정과 연결까지 본 실제 상태다. */
    record Row(String applicationId, String trainerId, String memberId, long trainerEpoch, long memberEpoch,
               MembershipStatus status, String codeHash, String linkId, LocalDateTime createdAt,
               String trainerNickname, String memberNickname) {
    }

    record Code(String hash, long trainerEpoch, LocalDateTime expiresAt) {
    }

    // ---- 계정 ----

    /** 잠근 시점의 역할. 없거나 정지·탈퇴한 계정이면 비어 있다. */
    Optional<AccountRole> lockActiveRole(String userId) {
        return jdbc.queryForList("SELECT account_role FROM user_profiles"
                    + " WHERE user_id = :userId AND is_deleted = 0 AND status = 'ACTIVE' FOR UPDATE",
                new MapSqlParameterSource("userId", userId), String.class)
            .stream().findFirst().map(AccountRole::valueOf);
    }

    /** 두 계정을 늘 같은 순서로 잠가 서로 다른 요청이 교착되지 않게 한다. */
    void lockAccounts(String trainerId, String memberId) {
        Stream.of(trainerId, memberId).sorted().forEach(this::lockActiveRole);
    }

    // ---- 정원 ----

    Optional<Integer> maxMembers(String trainerId) {
        return maxMembers(trainerId, "");
    }

    /** 같은 트레이너의 승인과 정원 변경을 한 줄로 세운다. */
    Optional<Integer> lockMaxMembers(String trainerId) {
        return maxMembers(trainerId, " FOR UPDATE");
    }

    private Optional<Integer> maxMembers(String trainerId, String lock) {
        return jdbc.queryForList("SELECT max_members FROM trainer_member_capacities WHERE trainer_id = :trainerId" + lock,
            new MapSqlParameterSource("trainerId", trainerId), Integer.class).stream().findFirst();
    }

    /** lockMaxMembers 를 먼저 호출해야 한다. */
    void saveMaxMembers(String trainerId, Integer before, int maxMembers, String actorId, LocalDateTime now) {
        MapSqlParameterSource params = new MapSqlParameterSource("trainerId", trainerId)
            .addValue("before", before, Types.INTEGER)
            .addValue("max", maxMembers)
            .addValue("actorId", actorId)
            .addValue("now", now);
        jdbc.update(before == null
            ? "INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (:trainerId, :max, :now)"
            : "UPDATE trainer_member_capacities SET max_members = :max, updated_at = :now WHERE trainer_id = :trainerId",
            params);
        jdbc.update("INSERT INTO trainer_capacity_audit (trainer_id, actor_id, old_max, new_max, created_at)"
            + " VALUES (:trainerId, :actorId, :before, :max, :now)", params);
    }

    int activeCount(String trainerId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(DISTINCT m.member_id)" + FROM
                + " WHERE m.trainer_id = :trainerId AND " + APPROVED,
            new MapSqlParameterSource("trainerId", trainerId), Integer.class);
        return count == null ? 0 : count;
    }

    // ---- 승인된 연결 ----

    boolean approved(String linkId) {
        return !jdbc.queryForList("SELECT m.link_id" + FROM + " WHERE m.link_id = :linkId AND " + APPROVED,
            new MapSqlParameterSource("linkId", linkId), String.class).isEmpty();
    }

    Optional<String> approvedLink(String trainerId, String memberId) {
        return jdbc.queryForList("SELECT m.link_id" + FROM
                + " WHERE m.trainer_id = :trainerId AND m.member_id = :memberId AND " + APPROVED,
            pair(trainerId, memberId), String.class).stream().findFirst();
    }

    List<String> approvedTrainerIds(String memberId) {
        return jdbc.queryForList("SELECT DISTINCT m.trainer_id" + FROM + " WHERE m.member_id = :memberId AND " + APPROVED
            + " ORDER BY m.trainer_id", new MapSqlParameterSource("memberId", memberId), String.class);
    }

    // ---- 참여 코드 ----

    /**
     * 이 코드를 쓸 수 있는 트레이너, 또는 이 회원이 이미 이 코드로 신청한 트레이너.
     * 샌드박스와 실제 계정 사이의 코드는 없는 코드와 똑같이 처리한다.
     */
    Optional<String> trainerOfCode(String codeHash, String memberId) {
        MapSqlParameterSource params = new MapSqlParameterSource("hash", codeHash).addValue("memberId", memberId);
        return jdbc.queryForList("SELECT c.trainer_id FROM trainer_member_codes c"
                    + " JOIN user_profiles t ON t.user_id = c.trainer_id JOIN user_profiles u ON u.user_id = :memberId"
                    + " WHERE c.code_hash = :hash AND " + SAME_SANDBOX,
                params, String.class).stream().findFirst()
            .or(() -> jdbc.queryForList("SELECT trainer_id FROM trainer_memberships"
                + " WHERE code_hash = :hash AND member_id = :memberId", params, String.class).stream().findFirst());
    }

    Optional<Code> lockCode(String trainerId) {
        return jdbc.query("SELECT code_hash, trainer_epoch, expires_at FROM trainer_member_codes"
                + " WHERE trainer_id = :trainerId FOR UPDATE", new MapSqlParameterSource("trainerId", trainerId),
            (rs, row) -> new Code(rs.getString("code_hash"), rs.getLong("trainer_epoch"),
                rs.getObject("expires_at", LocalDateTime.class))).stream().findFirst();
    }

    /** 이전 코드는 이 순간부터 쓸 수 없다. */
    void replaceCode(String trainerId, Code code) {
        deleteCode(trainerId);
        jdbc.update("INSERT INTO trainer_member_codes (trainer_id, trainer_epoch, code_hash, expires_at)"
                + " VALUES (:trainerId, :epoch, :hash, :expiresAt)",
            new MapSqlParameterSource("trainerId", trainerId)
                .addValue("epoch", code.trainerEpoch())
                .addValue("hash", code.hash())
                .addValue("expiresAt", code.expiresAt()));
    }

    void deleteCode(String trainerId) {
        jdbc.update("DELETE FROM trainer_member_codes WHERE trainer_id = :trainerId",
            new MapSqlParameterSource("trainerId", trainerId));
    }

    // ---- 신청 ----

    Optional<Row> find(String applicationId) {
        return jdbc.query(SELECT_ROW + " WHERE m.application_id = :id",
            new MapSqlParameterSource("id", applicationId), (rs, row) -> row(rs)).stream().findFirst();
    }

    /** 잠근 뒤에 다시 읽으므로 기다리는 동안 바뀐 상태가 보인다 (READ_COMMITTED). */
    Optional<Row> lock(String applicationId) {
        return jdbc.queryForList("SELECT application_id FROM trainer_memberships WHERE application_id = :id FOR UPDATE",
            new MapSqlParameterSource("id", applicationId), String.class).stream().findFirst().flatMap(this::find);
    }

    /** 이 쌍의 닫지 않은 신청. 이미 무효가 된 것도 나온다. */
    Optional<Row> lockUnclosed(String trainerId, String memberId) {
        return jdbc.queryForList("SELECT application_id FROM trainer_memberships"
                + " WHERE trainer_id = :trainerId AND member_id = :memberId AND open_marker = 1 FOR UPDATE",
            pair(trainerId, memberId), String.class).stream().findFirst().flatMap(this::find);
    }

    List<Row> listByTrainer(String trainerId) {
        return list("m.trainer_id", trainerId);
    }

    List<Row> listByMember(String memberId) {
        return list("m.member_id", memberId);
    }

    void insertPending(String applicationId, String trainerId, String memberId, long trainerEpoch, long memberEpoch,
                       String codeHash, LocalDateTime now) {
        jdbc.update("INSERT INTO trainer_memberships (application_id, trainer_id, member_id, trainer_epoch, member_epoch,"
                + " status, open_marker, code_hash, created_at)"
                + " VALUES (:id, :trainerId, :memberId, :trainerEpoch, :memberEpoch, 'PENDING', 1, :hash, :now)",
            pair(trainerId, memberId)
                .addValue("id", applicationId)
                .addValue("trainerEpoch", trainerEpoch)
                .addValue("memberEpoch", memberEpoch)
                .addValue("hash", codeHash)
                .addValue("now", now));
    }

    void activate(String applicationId, String linkId, LocalDateTime now) {
        jdbc.update("UPDATE trainer_memberships SET status = 'ACTIVE', link_id = :linkId, approved_at = :now"
                + " WHERE application_id = :id",
            new MapSqlParameterSource("id", applicationId).addValue("linkId", linkId).addValue("now", now));
    }

    /** Runs in the withdrawal transaction. A later grant must not reopen a link or pending request. */
    @EventListener
    void onWithdrawal(ConsentWithdrawnEvent event) {
        if (event.purpose() == ConsentPurpose.SERVICE) closeRelationships(event.userId(), false);
    }

    @EventListener
    void beforeGrant(ServiceConsentStarting event) {
        closeRelationships(event.userId(), false);
    }

    @EventListener
    void onAccountEnd(AccountAccessEnded event) {
        closeRelationships(event.userId(), true);
    }

    private void closeRelationships(String userId, boolean bothRoles) {
        String party = bothRoles ? "(member_id = :userId OR trainer_id = :userId)" : "member_id = :userId";
        var args = new MapSqlParameterSource("userId", userId).addValue("now", LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("UPDATE trainer_memberships SET open_marker = NULL, closed_at = :now,"
            + " status = CASE WHEN status = 'ACTIVE' THEN 'RELEASED' ELSE 'CANCELED' END"
            + " WHERE " + party + " AND open_marker = 1", args);
        List<String> links = jdbc.queryForList("SELECT link_id FROM trainer_links"
            + " WHERE " + party + " AND active_marker = 1 ORDER BY link_id FOR UPDATE", args, String.class);
        jdbc.update("UPDATE trainer_links SET revoked_at = :now, active_marker = NULL"
            + " WHERE " + party + " AND active_marker = 1", args);
        for (String link : links) {
            if (bothRoles) shareCleanup.endLink(link);
            else shareCleanup.withdrawLink(link);
        }
    }

    void close(String applicationId, MembershipStatus status, LocalDateTime now) {
        jdbc.update("UPDATE trainer_memberships SET status = :status, open_marker = NULL, closed_at = :now"
                + " WHERE application_id = :id",
            new MapSqlParameterSource("id", applicationId).addValue("status", status.name()).addValue("now", now));
    }

    private List<Row> list(String column, String userId) {
        return jdbc.query(SELECT_ROW + " WHERE " + column + " = :userId ORDER BY m.created_at DESC, m.application_id",
            new MapSqlParameterSource("userId", userId), (rs, row) -> row(rs));
    }

    private static MapSqlParameterSource pair(String trainerId, String memberId) {
        return new MapSqlParameterSource("trainerId", trainerId).addValue("memberId", memberId);
    }

    private static Row row(ResultSet rs) throws SQLException {
        MembershipStatus status = MembershipStatus.valueOf(rs.getString("status"));
        if (status.open() && rs.getInt("still_valid") == 0) {
            status = status == MembershipStatus.PENDING ? MembershipStatus.CANCELED : MembershipStatus.RELEASED;
        }
        return new Row(rs.getString("application_id"), rs.getString("trainer_id"), rs.getString("member_id"),
            rs.getLong("trainer_epoch"), rs.getLong("member_epoch"), status, rs.getString("code_hash"),
            rs.getString("link_id"), rs.getObject("created_at", LocalDateTime.class),
            rs.getString("trainer_nickname"), rs.getString("member_nickname"));
    }
}
