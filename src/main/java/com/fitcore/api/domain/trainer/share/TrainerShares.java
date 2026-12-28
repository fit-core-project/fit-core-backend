package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Component;

/** 다른 도메인이 쓰는 공유 확인 창구. 기능이 꺼져 있어도 빈은 있고 늘 false 를 돌려준다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class TrainerShares {
    private final TrainerShareService service;

    /**
     * 이 연결에서 이 공유를 지금 볼 수 있는지. 요청마다 다시 부르고 결과를 저장하지 않는다.
     * 부른 사람이 연결의 당사자인지는 확인하지 않으므로 호출하는 쪽이 TrainerLinks 로 확인한다.
     */
    public boolean active(String linkId, String shareId) {
        try {
            return service.isActive(linkId, shareId);
        } catch (RuntimeException e) {
            log.warn("event=trainer_share_check_failed type={}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 회원의 공유를 모두 끝낸다. 다시 동의해도 이전 공유는 살아나지 않는다.
     * 민감정보 동의 철회는 ShareConsentListener 가 이벤트를 받아 처리하므로 따로 부르지 않아도 된다.
     */
    public void withdrawAll(String memberId) {
        service.withdrawAll(memberId);
    }

    /**
     * 연결을 해제하는 트랜잭션 안에서 불러 공유 동의와 공유를 함께 끝낸다. 여러 번 불러도 된다.
     * 부른 사람이 연결의 당사자인지는 호출하는 쪽이 먼저 확인한다.
     */
    public void endLink(String linkId) {
        service.endLink(linkId);
    }
}
