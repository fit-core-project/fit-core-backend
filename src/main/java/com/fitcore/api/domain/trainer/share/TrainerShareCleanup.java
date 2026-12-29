package com.fitcore.api.domain.trainer.share;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.share.ShareStore.EndReason;

import lombok.RequiredArgsConstructor;

/** 소유권을 확인한 원본 변경·연결 종료 트랜잭션에서만 호출한다. 기능을 꺼도 정리는 계속한다. */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class TrainerShareCleanup {
    private final ShareStore store;

    /** 연결 행을 잠그기 전에 동의·철회와 같은 순서로 잠근다. */
    public void lockConsent(String memberId) {
        store.lockSensitiveConsent(memberId);
    }

    public void sourceChanged(String ownerId, ShareItemType type, String itemId) {
        // 승인과 같은 행을 먼저 잠근다. 수정이 먼저면 승인이 새 값을 읽고, 승인이 먼저면 방금 만든 공유도 끝낸다.
        store.lockSensitiveConsent(ownerId);
        store.endSource(ownerId, type, itemId, now());
    }

    public void endLink(String linkId) {
        endLink(linkId, EndReason.ACCESS_ENDED);
    }

    public void withdrawLink(String linkId) {
        endLink(linkId, EndReason.WITHDRAWN);
    }

    /**
     * 연결을 잠시 중지할 때. 공유 동의, 공유와 거기에 딸린 글, 코치 도우미 허락을 끝내므로 다시 시작해도 회원이 새로 동의해야
     * 한다. 연결은 끝나지 않았으므로 일정은 지우지 않는다.
     */
    public void pauseLink(String linkId) {
        endConsent(linkId, EndReason.ACCESS_ENDED);
        store.deleteMetricGrants(linkId);
    }

    private void endLink(String linkId, EndReason reason) {
        endConsent(linkId, reason);
        store.deleteCoachingForLink(linkId);
    }

    private void endConsent(String linkId, EndReason reason) {
        store.activeConsent(linkId, true)
            .ifPresent(consent -> store.endConsent(consent.consentId(), reason, now()));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
