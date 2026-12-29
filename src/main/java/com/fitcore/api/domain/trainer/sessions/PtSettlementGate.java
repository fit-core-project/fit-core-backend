package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 일시정지되거나 끝난 연결의 정산에만 쓰는 권한 확인. 활성 연결만 여는 {@link PtSessionGate} 와 반대로, 멈춘 연결만 연다.
 * 로그인한 사용자와 DB 만 보고 결과를 저장하지 않는다.
 *
 * <p>연결이 유효하지 않으므로 TrainerLinks 를 쓸 수 없다. 대신 트레이너가 바로 이 연결을 승인한 기록이 있고, 그 뒤로 양쪽의
 * 역할·상태·epoch 와 회원의 SERVICE 동의가 한 번도 끊기지 않았는지 본다. 조건은 MembershipStore 의 승인 확인과 같고 연결이
 * 열려 있는지만 다르다. 신청에 저장된 상태는 같은 트레이너에게 다시 신청하기만 해도 RELEASED 가 되므로 보지 않는다.
 * 트레이너 쪽의 역할은 SQL 에 적지 않고 TrainerAccess 에 묻는다.
 *
 * <p>trainer_links.paused_at 은 V38 소유다. V38 이 없는 스키마에서는 정산 API 만 실패한다.
 */
@Repository
@PtSessionsEnabled
@RequiredArgsConstructor
class PtSettlementGate {
    /** 대소문자나 뒤 공백을 구분하지 않는 DB 비교가 다른 표기의 ID 를 같은 연결로 보지 않게 한다. */
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String SELECT = "SELECT l.link_id, l.trainer_id, l.member_id, l.created_at, l.paused_at,"
        + " l.revoked_at,"
        + " m.application_id, m.approved_at, c.granted_at"
        + " FROM trainer_links l"
        + " JOIN trainer_memberships m ON m.link_id = l.link_id AND m.trainer_id = l.trainer_id"
        + " AND m.member_id = l.member_id AND m.trainer_epoch = l.trainer_epoch AND m.member_epoch = l.member_epoch"
        + " JOIN user_profiles t ON t.user_id = l.trainer_id"
        + " JOIN user_profiles u ON u.user_id = l.member_id"
        + " JOIN trainer_privacy_consents c ON c.user_id = l.member_id AND c.purpose = 'SERVICE'"
        + " WHERE (l.trainer_id = :userId OR l.member_id = :userId) AND l.trainer_id <> l.member_id"
        + " AND m.approved_at IS NOT NULL"
        + " AND t.is_deleted = 0 AND t.status = 'ACTIVE'"
        + " AND (t.account_role = 'TRAINER' OR (t.account_role = 'ADMIN' AND t.user_id = :ownerId))"
        + " AND t.access_epoch = l.trainer_epoch"
        + " AND u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.account_role = 'MEMBER'"
        + " AND u.access_epoch = l.member_epoch"
        + " AND (t.sandbox_owner_id = u.sandbox_owner_id"
        + " OR (t.sandbox_owner_id IS NULL AND u.sandbox_owner_id IS NULL))"
        + " AND c.granted = 1 AND c.access_epoch = l.member_epoch AND c.notice_version = :notice";

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    /**
     * @param linkedAt 연결한 시각(trainer_links.created_at)
     * @param stoppedAt 일시정지와 해제 가운데 먼저 일어난 시각. 멈추지 않았으면 null
     */
    record Party(String linkId, String applicationId, String memberId, String trainerId, boolean trainer, boolean ended,
                 Instant linkedAt, Instant stoppedAt) {
        @Override
        public String toString() {
            return "Party[trainer=" + trainer + ", ended=" + ended + "]";
        }
    }

    /** 당사자에게만 답한다. 없는 연결, 남의 연결, 더는 볼 수 없는 연결은 모두 404 이고, 멈추지 않은 자기 연결은 409 다. */
    Party requireParty(String linkId) {
        String userId = currentUserId();
        if (linkId == null || !linkId.matches(ID)) {
            throw PtSessionGate.error(HttpStatus.NOT_FOUND);
        }
        Party party = find(userId, " AND l.link_id = :linkId", linkId).stream().findFirst()
            .orElseThrow(() -> PtSessionGate.error(HttpStatus.NOT_FOUND));
        if (party.stoppedAt() == null) {
            throw PtSessionGate.error(HttpStatus.CONFLICT);
        }
        return party;
    }

    /** 이 사용자의 멈춘 연결 전부. 최근에 연결한 것부터. */
    List<Party> stoppedLinks() {
        return find(currentUserId(), " AND (l.paused_at IS NOT NULL OR l.revoked_at IS NOT NULL)"
            + " ORDER BY l.created_at DESC, l.link_id", null);
    }

    /**
     * 쓰기 전용 확인. {@link PtSessionGate#lockTrainer} 와 같은 순서로 계정(ID 순)과 연결을 커밋까지 잠그고 다시 확인한다.
     * 동의 철회와 정지는 계정 잠금을, 재개와 해제는 연결 잠금을 기다린다. READ_COMMITTED 트랜잭션에서 불러야 한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    Party lockTrainer(String linkId) {
        Party party = requireTrainer(linkId);
        Stream.of(party.trainerId(), party.memberId()).sorted().forEach(userId ->
            entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
                .setParameter("userId", userId)
                .setLockMode(LockModeType.PESSIMISTIC_READ)
                .getResultList());
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId), String.class));
        return requireTrainer(linkId);
    }

    private Party requireTrainer(String linkId) {
        Party party = requireParty(linkId);
        if (!party.trainer()) {
            throw PtSessionGate.error(HttpStatus.FORBIDDEN);
        }
        return party;
    }

    private String currentUserId() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw PtSessionGate.error(HttpStatus.FORBIDDEN);
        }
        return userId;
    }

    private List<Party> find(String userId, String condition, String linkId) {
        List<Party> parties = jdbc.query(SELECT + condition,
            new MapSqlParameterSource("userId", userId)
                .addValue("notice", ConsentPurpose.SERVICE.version())
                .addValue("ownerId", access.ownerTrainerId().orElse(null), Types.VARCHAR)
                .addValue("linkId", linkId),
            (rs, row) -> consentUnbroken(rs) ? party(rs, userId) : null).stream().filter(Objects::nonNull).toList();
        Map<String, Boolean> trainers = new HashMap<>();
        parties.forEach(party -> trainers.computeIfAbsent(party.trainerId(), trainerId -> party.trainer()
            ? PtSettlementTrainerLogin.active(access, trainerId) : access.activeTrainer(trainerId)));
        return parties.stream().filter(party -> trainers.get(party.trainerId())).toList();
    }

    /**
     * 승인 뒤에 새로 한 동의는 그 사이 철회했다는 뜻이고, 다시 동의해도 예전 연결은 열리지 않는다. approved_at 은 초까지만
     * 저장되므로 승인과 같은 초의 동의는 승인 전의 것으로 본다.
     */
    private static boolean consentUnbroken(ResultSet rs) throws SQLException {
        LocalDateTime grantedAt = rs.getObject("granted_at", LocalDateTime.class);
        return grantedAt != null
            && grantedAt.isBefore(rs.getObject("approved_at", LocalDateTime.class).plusSeconds(1));
    }

    private static Party party(ResultSet rs, String userId) throws SQLException {
        LocalDateTime pausedAt = rs.getObject("paused_at", LocalDateTime.class);
        LocalDateTime revokedAt = rs.getObject("revoked_at", LocalDateTime.class);
        Instant stoppedAt = Stream.concat(Stream.ofNullable(pausedAt), Stream.ofNullable(revokedAt))
            .map(time -> time.toInstant(ZoneOffset.UTC)).min(Instant::compareTo).orElse(null);
        String trainerId = rs.getString("trainer_id");
        return new Party(rs.getString("link_id"), rs.getString("application_id"), rs.getString("member_id"), trainerId,
            trainerId.equals(userId), revokedAt != null,
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), stoppedAt);
    }
}
