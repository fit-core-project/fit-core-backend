package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.SensitiveConsentStarting;

/**
 * V17 민감정보 동의가 철회되면 그 동의로 만든 공유를 끝낸다.
 *
 * <p>커밋 뒤가 아니라 철회 트랜잭션 안에서 바로 실행한다. 둘은 함께 커밋되거나 함께 되돌아가므로 철회만 남고
 * 정리를 놓치는 틈이 없다. 대신 정리가 실패하면 철회도 실패한다.
 * <br>기능 스위치를 보지 않는다. 꺼 둔 동안의 철회를 놓치면 다시 켰을 때 예전 공유가 남는다.
 * <br>SERVICE 철회는 V17 이 SENSITIVE 철회 이벤트를 함께 낸다.
 */
@Component
@RequiredArgsConstructor
class ShareConsentListener {
    private final TrainerShareService service;

    @EventListener
    void on(ConsentWithdrawnEvent event) {
        if (event.purpose() == ConsentPurpose.SENSITIVE) {
            service.withdrawUpTo(event.userId(), event.epoch());
        }
    }

    /** 새 동의를 저장하기 전이라 유효한 공유는 없다. 철회 이벤트 없이 남은 것만 닫힌다. */
    @EventListener
    void beforeGrant(SensitiveConsentStarting event) {
        service.withdrawAll(event.userId());
    }
}
