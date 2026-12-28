package com.fitcore.api.domain.trainer.paid;

import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * 유료 AI 호출의 유일한 허가 지점. 로그인한 본인이 활성 MEMBER 이고 활성 트레이너의 승인을 받았을 때만 통과한다.
 * 관리자, 트레이너, 데모에 대한 예외는 없다. 설정이 빠졌거나 확인하지 못하면 닫힌다.
 */
@Slf4j
@Component
public class PaidAiGate {
    private static final Pattern USABLE_TOKEN = Pattern.compile("[\\x21-\\x7E]{32,}");

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerMemberships memberships;
    private final PaidAiLedger ledger;
    private final String internalToken;

    private record Caller(String memberId, List<String> trainerIds) {
    }

    PaidAiGate(SecurityUtils securityUtils, TrainerAccess access, TrainerMemberships memberships, PaidAiLedger ledger,
               @Value("${FITCORE_AI_INTERNAL_TOKEN:}") String internalToken) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.memberships = memberships;
        this.ledger = ledger;
        this.internalToken = internalToken;
    }

    /** 자격과 설정만 확인한다. 횟수는 차감하지 않는다. */
    public void requireAccess() {
        failClosed(this::check);
    }

    /**
     * 외부 요청 직전에 부른다. 부를 때마다 다시 확인하고 한 건을 예약하므로 재시도도 한도를 쓴다.
     *
     * @return AI 서버로만 보내는 내부 토큰. 로그에 남기지 않는다.
     */
    public String reserveCall() {
        return failClosed(() -> {
            Caller caller = check();
            if (!ledger.reserve(caller.memberId(), caller.trainerIds())) {
                throw PaidAiException.limitReached(ledger.secondsUntilReset());
            }
            return internalToken;
        });
    }

    private Caller check() {
        String userId = currentUserId();
        if (userId == null || JwtFilter.DEMO_USER_ID.equals(userId) || !access.activeMember(userId)) {
            throw PaidAiException.approvalRequired();
        }
        List<String> trainerIds = memberships.approvedTrainerIds(userId).stream()
            .filter(access::activeTrainer)
            .toList();
        if (trainerIds.isEmpty()) {
            throw PaidAiException.approvalRequired();
        }
        if (!ledger.configured() || !USABLE_TOKEN.matcher(internalToken).matches()) {
            throw PaidAiException.unavailable();
        }
        return new Caller(userId, trainerIds);
    }

    private String currentUserId() {
        try {
            return securityUtils.getCurrentUserId();
        } catch (IllegalStateException e) {
            return null; // 로그인 정보가 없는 스레드
        }
    }

    private static <T> T failClosed(Supplier<T> work) {
        try {
            return work.get();
        } catch (PaidAiException e) {
            log.info("event=paid_ai_denied code={}", e.getCode());
            throw e;
        } catch (RuntimeException e) {
            log.warn("event=paid_ai_check_failed type={}", e.getClass().getSimpleName());
            throw PaidAiException.unavailable();
        }
    }
}
