package com.fitcore.api.domain.trainer.privacy;

import java.util.List;
import java.util.OptionalLong;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 다른 트레이너 모듈이 매 요청 확인하는 동의 상태. 기능이 꺼졌거나, 활성 회원이 아니거나, 안내문 버전 또는
 * 계정 epoch 가 동의할 때와 다르면 모두 거부한다. 항목별 공유 동의는 V16 이 따로 받는다.
 */
@Component
public class TrainerConsent {

    private final JdbcTemplate jdbc;
    private final PrivacyAccessGate access;
    private final boolean enabled;

    TrainerConsent(JdbcTemplate jdbc, PrivacyAccessGate access,
                   @Value("${fit.trainer.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.access = access;
        this.enabled = enabled;
    }

    public boolean serviceAllowed(String userId) {
        return epoch(userId, ConsentPurpose.SERVICE).isPresent();
    }

    /** 지금 민감정보 공유에 동의한 상태인지. 예전 공유가 유효한지는 {@link #sensitiveAllowed(String, long)} 로 본다. */
    public boolean sensitiveAllowed(String userId) {
        return sensitiveEpoch(userId).isPresent();
    }

    /** 공유를 만들 때 함께 저장할 값. 동의하지 않았으면 비어 있다. */
    public OptionalLong sensitiveEpoch(String userId) {
        return serviceAllowed(userId) ? epoch(userId, ConsentPurpose.SENSITIVE) : OptionalLong.empty();
    }

    /** 공유를 만들 때의 동의가 끊기지 않고 이어지고 있는지. 철회 뒤 다시 동의하면 false 다. */
    public boolean sensitiveAllowed(String userId, long shareEpoch) {
        OptionalLong current = sensitiveEpoch(userId);
        return current.isPresent() && current.getAsLong() == shareEpoch;
    }

    private OptionalLong epoch(String userId, ConsentPurpose purpose) {
        if (!enabled || userId == null) {
            return OptionalLong.empty();
        }
        OptionalLong accessEpoch = access.activeMemberEpoch(userId);
        if (accessEpoch.isEmpty()) {
            return OptionalLong.empty();
        }
        List<Long> generations = jdbc.queryForList(
            "SELECT generation FROM trainer_privacy_consents"
                + " WHERE user_id = ? AND purpose = ? AND granted = 1 AND notice_version = ? AND access_epoch = ?",
            Long.class, userId, purpose.name(), purpose.version(), accessEpoch.getAsLong());
        return generations.isEmpty() ? OptionalLong.empty() : OptionalLong.of(generations.getFirst());
    }
}
