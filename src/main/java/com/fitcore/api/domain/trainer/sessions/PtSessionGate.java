package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * PT 횟수 API 의 단일 권한 확인. 로그인한 사용자와 DB 만 보고, 결과를 저장하지 않으므로 정지·해제·철회가 다음 요청부터
 * 적용된다. 멱등 재요청의 결과도 이 확인을 통과한 뒤에만 읽는다.
 *
 * <p>JPA 로 잠그다 실패해도 JDBC 와 같은 Spring 예외가 나와 컨트롤러가 409 로 답하도록 Repository 로 둔다.
 */
@Repository
@PtSessionsEnabled
@RequiredArgsConstructor
public class PtSessionGate {
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    public record Party(String memberId, String trainerId, boolean trainer) {
        @Override
        public String toString() {
            return "Party[trainer=" + trainer + "]";
        }
    }

    /** 활성 연결의 당사자만 통과한다. 없는 연결, 끝난 연결, 남의 연결을 구분하지 않고 404 로 답한다. */
    public Party requireParty(String linkId) {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw error(HttpStatus.FORBIDDEN);
        }
        if (!links.active(linkId)) {
            throw error(HttpStatus.NOT_FOUND);
        }
        String memberId = links.memberId(linkId);
        String trainerId = links.trainerId(linkId);
        boolean trainer = trainerId.equals(userId);
        if (memberId.equals(trainerId) || !trainer && !memberId.equals(userId)
            || !access.activeTrainer(trainerId) || !access.activeMember(memberId) || !consent.serviceAllowed(memberId)) {
            throw error(HttpStatus.NOT_FOUND);
        }
        return new Party(memberId, trainerId, trainer);
    }

    /**
     * 쓰기 전용 확인. 정지·철회·해제가 바꾸는 행을 커밋까지 잠근 뒤 권한을 다시 본다. 먼저 끝난 철회는 여기서 404 가 되고,
     * 나중에 온 철회는 이 쓰기가 끝난 뒤에 커밋된다. 연결 행의 잠금은 같은 연결의 원장 쓰기를 한 줄로 세우기도 한다.
     *
     * <p>READ_COMMITTED 트랜잭션에서 불러야 한다. REPEATABLE READ 면 잠금을 기다린 뒤에도 MariaDB 가 예전 값을 준다.
     * <br>당사자가 아닌 사람이 남의 행을 잠그지 못하게 먼저 한 번 확인한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Party lockTrainer(String linkId) {
        Party party = requireTrainer(linkId);
        Stream.of(party.trainerId(), party.memberId()).sorted().forEach(this::holdAccount);
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId), String.class));
        return requireTrainer(linkId);
    }

    private Party requireTrainer(String linkId) {
        Party party = requireParty(linkId);
        if (!party.trainer()) {
            throw error(HttpStatus.FORBIDDEN);
        }
        return party;
    }

    /**
     * 정지와 동의 철회만 막는 공유 잠금. 연결 해제는 연결 행을 쥔 채 외래 키 확인으로 트레이너 계정에 공유 잠금을 걸기
     * 때문에, 여기서 배타 잠금을 쥐고 연결을 기다리면 InnoDB 에서 교착된다. 그 사이 다른 요청이 같은 계정의 배타 잠금을
     * 기다리면 공유 잠금으로도 셋이 교착될 수 있다(CoachingGate 와 같은 한계). 그때는 한 요청이 롤백될 뿐 기록은 어긋나지 않는다.
     * 공유 잠금 문법은 DB 마다 달라 Hibernate 에 맡긴다 (H2 에서는 FOR UPDATE). 엔티티는 불러오지 않는다.
     */
    private void holdAccount(String userId) {
        entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
            .setParameter("userId", userId)
            .setLockMode(LockModeType.PESSIMISTIC_READ)
            .getResultList();
    }

    /** 식별자나 이유를 담지 않는다. 전역 처리기가 상태 코드만 있는 안전한 응답으로 바꾼다. */
    static ResponseStatusException error(HttpStatus status) {
        return new ResponseStatusException(status);
    }
}
