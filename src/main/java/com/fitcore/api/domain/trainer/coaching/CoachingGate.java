package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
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

    public Party requireShare(String linkId, String shareId) {
        Party party = requireParty(linkId);
        if (!shares.active(linkId, shareId)) {
            throw error(HttpStatus.NOT_FOUND);
        }
        return party;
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
