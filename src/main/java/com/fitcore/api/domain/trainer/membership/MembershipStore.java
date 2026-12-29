package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.AccountAccessEnded;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.ServiceConsentStarting;
import com.fitcore.api.domain.trainer.pt.PtLessonCancellation;

/**
 * V20 테이블과 V38 의 일시 중지 SQL. 잠금 순서는 항상 계정(ID 순), 정원, 신청, 연결이다. 코드 행은 계정을 잠근 뒤에만
 * 바꾼다.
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
    /**
     * 신청 이후 어느 쪽도 역할·상태가 바뀌지 않았다. 트레이너는 TRAINER 이거나 확인된 소유자다. 이 조건을 쓰는 조회는 인자에
     * withOwner 를 붙인다. 확인된 소유자가 없으면 :ownerId 가 null 이라 어떤 ADMIN 도 통과하지 못한다.
     */
    private static final String ACCOUNTS_VALID =
        "t.is_deleted = 0 AND t.status = 'ACTIVE' AND t.access_epoch = m.trainer_epoch"
            + " AND (t.account_role = 'TRAINER' OR (t.account_role = 'ADMIN' AND t.user_id = :ownerId))"
            + " AND u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.account_role = 'MEMBER'"
            + " AND u.access_epoch = m.member_epoch AND " + SAME_SANDBOX
            + " AND EXISTS (SELECT 1 FROM trainer_privacy_consents pc WHERE pc.user_id = m.member_id"
            + " AND pc.purpose = 'SERVICE' AND pc.granted = 1 AND pc.access_epoch = m.member_epoch"
            + " AND pc.notice_version = '" + ConsentPurpose.SERVICE.version() + "')";
    /** 승인할 때 만든 바로 그 연결이 아직 끝나지 않았다. 일시 중지한 연결도 여기에 든다. */
    private static final String LINK_OPEN =
        "l.trainer_id = m.trainer_id AND l.member_id = m.member_id AND l.active_marker = 1 AND l.revoked_at IS NULL"
            + " AND l.trainer_epoch = m.trainer_epoch AND l.member_epoch = m.member_epoch";
    /** 회원의 트레이너로 세는 연결. 중지한 것도 들어 있으므로 열람 권한이나 정원에는 APPROVED 를 쓴다. */
    private static final String CONNECTED = "m.status = 'ACTIVE' AND " + ACCOUNTS_VALID + " AND " + LINK_OPEN;
    private static final String APPROVED = CONNECTED + " AND l.paused_at IS NULL";
    private static final String SELECT_ROW = "SELECT m.application_id, m.trainer_id, m.member_id, m.trainer_epoch,"
        + " m.member_epoch, m.status, m.code_hash, m.link_id, m.transfer_link_id, m.created_at,"
        + " l.created_at AS linked_at, l.paused_at, l.revoked_at,"
        + " t.nickname AS trainer_nickname, u.nickname AS member_nickname,"
        + " CASE WHEN " + ACCOUNTS_VALID + " AND (m.status = 'PENDING' OR (" + LINK_OPEN + "))"
        + " THEN 1 ELSE 0 END AS still_valid" + FROM;

    /** 정원을 정한 적이 없는 소유자의 정원. AccountAdminService 가 새 트레이너에게 정하는 값과 같다. */
    private static final int OWNER_MAX_MEMBERS = 10;

    private final NamedParameterJdbcTemplate jdbc;
    private final TrainerShareCleanup shareCleanup;
    /** PT 플래그가 꺼져 있으면 비어 있다. */
    private final ObjectProvider<PtLessonCancellation> lessonCancellation;
    private final TrainerAccess trainerAccess;

    /**
     * status 는 저장된 값이 아니라 계정과 연결까지 본 실제 상태다. transferLinkId 는 이 신청이 승인되면 끝내도 된다고 회원이
     * 승인한 연결이다.
     */
    record Row(String applicationId, String trainerId, String memberId, long trainerEpoch, long memberEpoch,
               MembershipStatus status, String codeHash, String linkId, String transferLinkId, LocalDateTime createdAt,
               LocalDateTime linkedAt, LocalDateTime pausedAt, LocalDateTime revokedAt,
               String trainerNickname, String memberNickname) {
    }

    /** 회원의 끝나지 않은 연결 하나 */
    record Connection(String linkId, String trainerId, boolean paused) {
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

    /**
     * 소유자는 트레이너로 지정된 적이 없어 정원 행이 없을 수 있다. 그때는 저장하지 않고 기본값으로 본다. 잠글 행이 없어도
     * 연결을 만들거나 다시 시작하는 쪽이 모두 트레이너 계정을 먼저 잠그므로 마지막 한 자리는 하나만 얻는다.
     */
    private Optional<Integer> maxMembers(String trainerId, String lock) {
        return jdbc.queryForList("SELECT max_members FROM trainer_member_capacities WHERE trainer_id = :trainerId" + lock,
                new MapSqlParameterSource("trainerId", trainerId), Integer.class).stream().findFirst()
            .or(() -> trainerAccess.ownerTrainerId().filter(ownerId -> ownerId.equals(trainerId))
                .map(ownerId -> OWNER_MAX_MEMBERS));
    }

    /** lockMaxMembers 를 먼저 호출해야 한다. 소유자의 기본값은 저장된 행이 아니므로 소유자에게는 쓰지 않는다. */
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
            withOwner(new MapSqlParameterSource("trainerId", trainerId)), Integer.class);
        return count == null ? 0 : count;
    }

    // ---- 승인된 연결 ----

    boolean approved(String linkId) {
        return !jdbc.queryForList("SELECT m.link_id" + FROM + " WHERE m.link_id = :linkId AND " + APPROVED,
            withOwner(new MapSqlParameterSource("linkId", linkId)), String.class).isEmpty();
    }

    Optional<String> approvedLink(String trainerId, String memberId) {
        return jdbc.queryForList("SELECT m.link_id" + FROM
                + " WHERE m.trainer_id = :trainerId AND m.member_id = :memberId AND " + APPROVED,
            withOwner(pair(trainerId, memberId)), String.class).stream().findFirst();
    }

    List<String> approvedTrainerIds(String memberId) {
        return jdbc.queryForList("SELECT DISTINCT m.trainer_id" + FROM + " WHERE m.member_id = :memberId AND " + APPROVED
            + " ORDER BY m.trainer_id", withOwner(new MapSqlParameterSource("memberId", memberId)), String.class);
    }

    // ---- 회원마다 트레이너 한 명 ----

    /**
     * 이 회원과 이어진 다른 트레이너. 중지한 연결도 나온다. 이 규칙이 생기기 전의 회원은 둘 이상일 수 있다.
     *
     * <p>연결을 새로 만들거나 다시 시작하기 전에는 lockAccounts 로 회원을 잠근 뒤에 부른다. 그래야 다른 트레이너의 승인이
     * 끼어들지 않는다 (READ_COMMITTED).
     */
    List<Connection> otherTrainers(String trainerId, String memberId) {
        return jdbc.query("SELECT m.link_id, m.trainer_id, l.paused_at" + FROM
                + " WHERE m.member_id = :memberId AND m.trainer_id <> :trainerId AND " + CONNECTED
                + " ORDER BY l.created_at, m.link_id", withOwner(pair(trainerId, memberId)),
            (rs, row) -> new Connection(rs.getString("link_id"), rs.getString("trainer_id"),
                rs.getObject("paused_at", LocalDateTime.class) != null));
    }

    /** 이 신청이 승인되면 linkId 연결을 끝내도 된다는 회원의 승인. null 이면 승인을 거둔다. */
    void saveTransfer(String applicationId, String linkId) {
        jdbc.update("UPDATE trainer_memberships SET transfer_link_id = :linkId WHERE application_id = :id",
            new MapSqlParameterSource("id", applicationId).addValue("linkId", linkId, Types.VARCHAR));
    }

    // ---- 연결 행 ----

    /** 기본 키로만 잠근다. 해제와 같은 행을 같은 순서로 잠가 서로 기다리게 한다. */
    void lockLink(String linkId) {
        jdbc.queryForList("SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId), String.class);
    }

    /** lockLink 를 먼저 불러야 하고 now 도 그 뒤의 시각이어야 한다. active_marker 는 1 로 남는다. */
    void pauseLink(String linkId, LocalDateTime now) {
        jdbc.update("UPDATE trainer_links SET paused_at = :now WHERE link_id = :linkId AND active_marker = 1",
            new MapSqlParameterSource("linkId", linkId).addValue("now", now));
        cancelLessons(linkId);
    }

    /**
     * lockLink 를 먼저 불러야 한다. PT 를 꺼 둔 동안 중지한 연결에는 예약이 남아 있다. 그 사이 트레이너가 같은 시간에 다른
     * 예약을 받았을 수 있으므로 되살리지 않고 취소한다.
     */
    void resumeLink(String linkId) {
        cancelLessons(linkId);
        jdbc.update("UPDATE trainer_links SET paused_at = NULL WHERE link_id = :linkId AND active_marker = 1",
            new MapSqlParameterSource("linkId", linkId));
    }

    /**
     * 연결과 그 공유, 남은 PT 예약을 끝낸다. 그 사이 상대가 먼저 끝냈으면 끝낸 시각을 바꾸지 않는다. 계정 열은 건드리지
     * 않아야 외래 키 확인으로 예전 트레이너의 계정을 기다리지 않는다.
     */
    void endLink(String linkId) {
        lockLink(linkId);
        jdbc.update("UPDATE trainer_links SET revoked_at = :now, active_marker = NULL"
                + " WHERE link_id = :linkId AND active_marker = 1",
            new MapSqlParameterSource("linkId", linkId).addValue("now", utcNow()));
        shareCleanup.endLink(linkId);
        cancelLessons(linkId);
    }

    /**
     * 멈춘 연결의 끝나지 않은 PT 예약을 멈춘 트랜잭션에서 함께 취소한다. 연결 행을 잠그고 멈춘 시각을 저장한 뒤에 부른다.
     *
     * <p>PtSettlementGate 와 똑같이 저장된 paused_at 과 revoked_at 가운데 이른 쪽을 기준으로 한다. 다른 시각을 쓰면 취소되지도
     * 정산할 수도 없는 수업이 생긴다. 멈추지 않은 연결이면 아무 일도 하지 않고, 다시 불러도 결과가 같다.
     */
    void cancelLessons(String linkId) {
        lessonCancellation.ifAvailable(lessons -> stoppedAt(linkId)
            .ifPresent(stoppedAt -> lessons.cancelUnfinished(linkId, stoppedAt.toInstant(ZoneOffset.UTC))));
    }

    private Optional<LocalDateTime> stoppedAt(String linkId) {
        return jdbc.query("SELECT paused_at, revoked_at FROM trainer_links WHERE link_id = :linkId",
                new MapSqlParameterSource("linkId", linkId),
                (rs, row) -> Stream.of(Optional.ofNullable(rs.getObject("paused_at", LocalDateTime.class)),
                    Optional.ofNullable(rs.getObject("revoked_at", LocalDateTime.class))))
            .stream().flatMap(times -> times).flatMap(Optional::stream).min(LocalDateTime::compareTo);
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
            withOwner(new MapSqlParameterSource("id", applicationId)), (rs, row) -> row(rs)).stream().findFirst();
    }

    /** 승인으로 만든 연결만 나온다. 부른 사람이 당사자인지는 확인하지 않는다. */
    Optional<Row> findByLink(String linkId) {
        return jdbc.query(SELECT_ROW + " WHERE m.link_id = :linkId",
            withOwner(new MapSqlParameterSource("linkId", linkId)), (rs, row) -> row(rs)).stream().findFirst();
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
        var args = new MapSqlParameterSource("userId", userId).addValue("now", utcNow());
        jdbc.update("UPDATE trainer_memberships SET open_marker = NULL, closed_at = :now,"
            + " status = CASE WHEN status = 'ACTIVE' THEN 'RELEASED' ELSE 'CANCELED' END"
            + " WHERE " + party + " AND open_marker = 1", args);
        List<String> links = jdbc.queryForList("SELECT link_id FROM trainer_links"
            + " WHERE " + party + " AND active_marker = 1 ORDER BY link_id FOR UPDATE", args, String.class);
        // 잠금을 기다리는 동안 끝난 수업은 취소하지 않고 끝난 수업으로 남긴다.
        args.addValue("now", utcNow());
        jdbc.update("UPDATE trainer_links SET revoked_at = :now, active_marker = NULL"
            + " WHERE " + party + " AND active_marker = 1", args);
        for (String link : links) {
            if (bothRoles) shareCleanup.endLink(link);
            else shareCleanup.withdrawLink(link);
            cancelLessons(link);
        }
    }

    void close(String applicationId, MembershipStatus status, LocalDateTime now) {
        jdbc.update("UPDATE trainer_memberships SET status = :status, open_marker = NULL, closed_at = :now"
                + " WHERE application_id = :id",
            new MapSqlParameterSource("id", applicationId).addValue("status", status.name()).addValue("now", now));
    }

    private List<Row> list(String column, String userId) {
        return jdbc.query(SELECT_ROW + " WHERE " + column + " = :userId ORDER BY m.created_at DESC, m.application_id",
            withOwner(new MapSqlParameterSource("userId", userId)), (rs, row) -> row(rs));
    }

    /** ACCOUNTS_VALID 의 :ownerId. 부를 때마다 소유자를 다시 확인한다. */
    private MapSqlParameterSource withOwner(MapSqlParameterSource params) {
        return params.addValue("ownerId", trainerAccess.ownerTrainerId().orElse(null), Types.VARCHAR);
    }

    /** DATETIME 컬럼은 소수 초를 저장하지 않으므로 초 단위로 맞춘다. */
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    private static MapSqlParameterSource pair(String trainerId, String memberId) {
        return new MapSqlParameterSource("trainerId", trainerId).addValue("memberId", memberId);
    }

    private static Row row(ResultSet rs) throws SQLException {
        MembershipStatus status = MembershipStatus.valueOf(rs.getString("status"));
        LocalDateTime pausedAt = rs.getObject("paused_at", LocalDateTime.class);
        if (status.open() && rs.getInt("still_valid") == 0) {
            status = status == MembershipStatus.PENDING ? MembershipStatus.CANCELED : MembershipStatus.RELEASED;
        } else if (status == MembershipStatus.ACTIVE && pausedAt != null) {
            status = MembershipStatus.PAUSED;
        }
        return new Row(rs.getString("application_id"), rs.getString("trainer_id"), rs.getString("member_id"),
            rs.getLong("trainer_epoch"), rs.getLong("member_epoch"), status, rs.getString("code_hash"),
            rs.getString("link_id"), rs.getString("transfer_link_id"), rs.getObject("created_at", LocalDateTime.class),
            rs.getObject("linked_at", LocalDateTime.class), pausedAt, rs.getObject("revoked_at", LocalDateTime.class),
            rs.getString("trainer_nickname"), rs.getString("member_nickname"));
    }
}
