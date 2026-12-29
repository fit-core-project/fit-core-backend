package com.fitcore.api.domain.trainer.desk;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.util.stream.Stream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.desk.DeskException.Reason;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.trainer.sessions.PtSettlementTrainerLogin;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 데스크의 단일 권한 확인 지점. 결과를 저장하지 않고 요청마다 다시 본다.
 *
 * <p>연결이 유효한지는 TrainerLinks 에만 묻는다. 역할, epoch, 승인, 동의, 앞으로 생길 휴면 같은 상태가 거기에 더해지면
 * 여기에도 그대로 적용된다.
 *
 * <p>JPA 로 잠그다 실패해도 JDBC 와 같은 Spring 예외가 나오도록 Repository 로 둔다.
 */
@Repository
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class DeskGate {
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerLinks links;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    enum Role { TRAINER, MEMBER }

    record Party(String linkId, String trainerId, String memberId, Role role) {
        @Override
        public String toString() {
            return "Party[" + role + "]";
        }
    }

    /** 회원 전체를 보는 요청. 연결을 고르지 않으므로 역할만 확인한다. */
    String requireTrainer() {
        String userId = currentUser();
        if (!trainerRequest(userId)) {
            throw new DeskException(Reason.FORBIDDEN);
        }
        return userId;
    }

    /** 없는 연결, 끝난 연결, 남의 연결은 똑같이 404 다. 유효한 연결의 상대방만 403 을 받는다. */
    Party require(String linkId, Role role) {
        Party party = party(linkId);
        if (party.role() != role || role == Role.TRAINER && !trainerRequest(party.trainerId())) {
            throw new DeskException(Reason.FORBIDDEN);
        }
        return party;
    }

    private boolean trainerRequest(String userId) {
        return PtSettlementTrainerLogin.active(access, userId) && !access.outsideOwnSandbox(userId);
    }

    /**
     * 쓰기 전용 확인. 철회가 바꾸는 행을 커밋까지 잠근 뒤 권한을 다시 본다. 먼저 끝난 철회는 여기서 404 가 되고, 나중에 온
     * 철회는 이 쓰기가 끝난 뒤에 커밋된다. 같은 연결의 데스크 쓰기는 연결 행에서 한 줄로 선다.
     *
     * <p>READ_COMMITTED 트랜잭션에서 불러야 한다. REPEATABLE READ 면 잠금을 기다린 뒤에도 MariaDB 가 예전 값을 준다.
     * <br>잠금 순서는 다른 트레이너 모듈과 같은 계정(ID 순), 연결이고, 그다음이 PT 나 데스크의 행이다.
     * <br>당사자가 아닌 사람이 남의 행을 잠그지 못하게 먼저 한 번 확인한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Party lock(String linkId, Role role) {
        Party party = require(linkId, role);
        // 계정은 공유 잠금만 한다. 연결 해제가 연결 행을 쥔 채 계정에 공유 잠금을 걸어, 배타 잠금이면 교착된다.
        Stream.of(party.trainerId(), party.memberId()).sorted().forEach(userId ->
            entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
                .setParameter("userId", userId)
                .setLockMode(LockModeType.PESSIMISTIC_READ)
                .getResultList());
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId), String.class));
        return require(linkId, role);
    }

    private Party party(String linkId) {
        String userId = currentUser();
        if (!DeskInput.isId(linkId)) throw new DeskException(Reason.NOT_FOUND);
        String trainerId;
        String memberId;
        try {
            trainerId = links.trainerId(linkId);
            memberId = links.memberId(linkId);
        } catch (BusinessException e) {
            throw new DeskException(Reason.NOT_FOUND);
        }
        if (trainerId.equals(memberId)) throw new DeskException(Reason.NOT_FOUND);
        if (trainerId.equals(userId)) return new Party(linkId, trainerId, memberId, Role.TRAINER);
        if (memberId.equals(userId)) return new Party(linkId, trainerId, memberId, Role.MEMBER);
        throw new DeskException(Reason.NOT_FOUND);
    }

    private String currentUser() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) throw new DeskException(Reason.FORBIDDEN);
        return userId;
    }
}
