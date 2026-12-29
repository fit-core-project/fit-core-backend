package com.fitcore.api.domain.weight.trainer;

import lombok.RequiredArgsConstructor;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 트레이너 경로의 {memberId} 자리에 온 값을 회원 ID 로 바꾼다. 화면이 받는 연결·회원 목록에는 linkId 만 있고 회원 ID 는 없다.
 *
 * <p>누구를 가리키는지만 정하고 권한은 주지 않는다. 바꾼 값도 원래 받던 회원 ID 와 똑같이 각 서비스의 확인을 모두 거쳐야 한다.
 */
@Component
@RequiredArgsConstructor
public class WeightMemberAlias {
    private final SecurityUtils securityUtils;
    private final TrainerLinkRepository linkRepository;
    private final TrainerLinks links;

    /**
     * 로그인한 사람이 트레이너로 맺은, 지금 유효한 연결의 ID 만 바꾼다. 남의 연결, 끝난 연결, 본인이 회원인 연결은 없는 회원 ID
     * 처럼 그대로 돌려주므로 거절 응답도 같다.
     *
     * @return 같은 값이 연결된 다른 회원의 ID 이기도 하면 null. 누구인지 정할 수 없고, null 은 어느 확인도 통과하지 못한다.
     */
    public String memberId(String memberOrLinkId) {
        String trainerId = securityUtils.getCurrentUserId();
        Optional<String> linked = linkRepository.findMemberIdForParty(memberOrLinkId, trainerId)
            .filter(memberId -> !memberId.equals(trainerId))
            .filter(memberId -> links.active(memberOrLinkId));
        if (linked.isEmpty()) {
            return memberOrLinkId;
        }
        return linkRepository.findOpenId(trainerId, memberOrLinkId).isPresent() ? null : linked.get();
    }
}
