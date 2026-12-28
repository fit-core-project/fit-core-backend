package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.stream.Stream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.share.TrainerShares;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 모든 요청의 단일 권한 확인 지점. 결과를 저장하거나 캐시하지 않으므로 역할·연결·공유 철회가 다음 요청부터 바로 적용된다.
 * 서비스는 저장된 데이터(멱등 재요청 결과 포함)를 읽기 전에 이 확인을 먼저 통과해야 한다.
 */
@Component
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingGate {
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerShares shares;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    public enum Role { MEMBER, TRAINER }

    public record Party(String userId, String linkId, String memberId, String trainerId, Role role) {
        String otherId() {
            return role == Role.MEMBER ? trainerId : memberId;
        }

        @Override
        public String toString() {
            return "Party[" + role + "]";
        }
    }

    /** 연결 당사자만 통과한다. 비활성 연결과 남의 연결은 구분 없이 404. */
    public Party requireParty(String linkId) {
        String userId = securityUtils.getCurrentUserId();
        if (!links.active(linkId)) {
            throw error(HttpStatus.NOT_FOUND);
        }
        String memberId = links.memberId(linkId);
        String trainerId = links.trainerId(linkId);
        if (memberId == null || trainerId == null || memberId.equals(trainerId)) {
            throw error(HttpStatus.NOT_FOUND);
        }
        if (memberId.equals(userId)) {
            if (!access.activeMember(userId)) {
                throw error(HttpStatus.FORBIDDEN);
            }
            return new Party(userId, linkId, memberId, trainerId, Role.MEMBER);
        }
        if (trainerId.equals(userId)) {
            if (!access.activeTrainer(userId)) {
                throw error(HttpStatus.FORBIDDEN);
            }
            return new Party(userId, linkId, memberId, trainerId, Role.TRAINER);
        }
        throw error(HttpStatus.NOT_FOUND);
    }

    public Party requireRole(String linkId, Role role) {
        Party party = requireParty(linkId);
        if (party.role() != role) {
            throw error(HttpStatus.FORBIDDEN);
        }
        return party;
    }

    /** 공유 종료를 기록한 직후의 거부만 커밋하고 다른 오류는 정상적으로 롤백한다. */
    static final class ShareClosed extends ResponseStatusException {
        ShareClosed() {
            super(HttpStatus.NOT_FOUND);
        }
    }

    public Party requireShare(String linkId, String shareId) {
        Party party = requireParty(linkId);
        if (!shares.active(linkId, shareId)) {
            throw new ShareClosed();
        }
        return party;
    }

    /**
     * 쓰기 전용 확인. 철회가 바꾸는 행을 커밋까지 잠근 뒤 권한을 다시 본다. 먼저 끝난 철회는 여기서 404 가 되고,
     * 나중에 온 철회는 이 쓰기가 끝난 뒤에 커밋된다.
     *
     * <p>READ_COMMITTED 트랜잭션에서 불러야 한다. REPEATABLE READ 면 잠금을 기다린 뒤에도 MariaDB 가 예전 값을 준다.
     * <br>잠금 순서는 MembershipStore·ShareStore 와 같다. 계정(ID 순), 연결, 공유 동의, 공유, 그다음이 코칭 행이다.
     * <br>당사자가 아닌 사람이 남의 행을 잠그지 못하게 먼저 한 번 확인한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Party lockRole(String linkId, Role role) {
        lockLink(requireRole(linkId, role));
        return requireRole(linkId, role);
    }

    /** {@link #lockRole} 과 같고, 이 공유와 그 동의까지 잠근다. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ShareClosed.class)
    public Party lockShare(String linkId, String shareId) {
        lockLink(requireParty(linkId));
        MapSqlParameterSource params = new MapSqlParameterSource("linkId", linkId).addValue("shareId", shareId);
        // 동의는 기본 키로 잠근다. active_link_id 로 찾으며 잠그면 InnoDB 에서 철회와 인덱스 잠금 순서가 반대가 된다.
        jdbc.queryForList("SELECT consent_id FROM trainer_shares WHERE share_id = :shareId AND link_id = :linkId",
                params, String.class)
            .forEach(consentId -> {
                lockRow("trainer_share_consents", "consent_id", consentId);
                lockRow("trainer_shares", "share_id", shareId);
            });
        return requireShare(linkId, shareId);
    }

    private void lockLink(Party party) {
        Stream.of(party.trainerId(), party.memberId()).sorted().forEach(this::holdAccount);
        lockRow("trainer_links", "link_id", party.linkId());
    }

    /**
     * 정지와 SERVICE 철회만 막는 공유 잠금. 연결 해제는 연결 행을 쥔 채 외래 키 확인으로 트레이너 계정에 공유 잠금을
     * 걸기 때문에, 여기서 배타 잠금을 쥐고 연결을 기다리면 InnoDB 에서 교착된다.
     * 공유 잠금 문법은 DB 마다 달라 Hibernate 에 맡긴다 (H2 에서는 FOR UPDATE). 엔티티는 불러오지 않는다.
     */
    private void holdAccount(String userId) {
        entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
            .setParameter("userId", userId)
            .setLockMode(LockModeType.PESSIMISTIC_READ)
            .getResultList();
    }

    /** 잠그기만 한다. 행이 없거나 끝났는지는 이어지는 확인이 판단한다. */
    private void lockRow(String table, String key, String id) {
        jdbc.queryForList("SELECT " + key + " FROM " + table + " WHERE " + key + " = :id FOR UPDATE",
            new MapSqlParameterSource("id", id), String.class);
    }

    public boolean shareActive(String linkId, String shareId) {
        return shares.active(linkId, shareId);
    }

    /** 회원 본인 전용 기록. 대상 사용자 id 를 요청에서 받지 않는다. */
    public String requireOwner() {
        String userId = securityUtils.getCurrentUserId();
        access.requireMember(userId);
        return userId;
    }

    public String requireMemberOrTrainer() {
        String userId = securityUtils.getCurrentUserId();
        if (!access.activeMember(userId) && !access.activeTrainer(userId)) {
            throw error(HttpStatus.FORBIDDEN);
        }
        return userId;
    }

    public List<String> activeLinkIds(String userId) {
        List<String> ids = links.activeLinkIds(userId);
        return ids == null ? List.of() : ids;
    }

    /** 식별자나 이유를 담지 않는다. 전역 처리기가 상태 코드만 있는 안전한 응답으로 바꾼다. */
    static ResponseStatusException error(HttpStatus status) {
        return new ResponseStatusException(status);
    }
}
