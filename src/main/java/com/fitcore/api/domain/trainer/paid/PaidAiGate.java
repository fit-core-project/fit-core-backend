package com.fitcore.api.domain.trainer.paid;

import java.util.Arrays;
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
    private static final Pattern USABLE_TOKEN = Pattern.compile("[\\x21-\\x7E]{32,256}");

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerMemberships memberships;
    private final PaidAiLedger ledger;
    private final String internalToken;
    private final boolean costEnabled;

    private record Caller(String memberId, List<String> trainerIds) {
    }

    /** costEnabled 는 V22 와 같은 설정이다. 꺼져 있으면 횟수를 쓰기 전에 거부하려고 여기서도 읽는다. */
    PaidAiGate(SecurityUtils securityUtils, TrainerAccess access, TrainerMemberships memberships, PaidAiLedger ledger,
               @Value("${FITCORE_AI_INTERNAL_TOKEN:}") String internalToken,
               @Value("${fit.trainer.cost.enabled:false}") boolean costEnabled) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.memberships = memberships;
        this.ledger = ledger;
        this.internalToken = internalToken;
        this.costEnabled = costEnabled;
    }

    /** 자격과 설정만 확인한다. 횟수는 차감하지 않는다. */
    public void requireAccess() {
        failClosed(this::check);
    }

    /**
     * 외부 요청 직전에 부른다. 부를 때마다 다시 확인하고 이 경로가 쓰는 기능마다 한 건을 예약한다.
     * 금액은 확인하지 않는다. 외부 모델을 쓰는 경로는 이어서 V22 예약까지 성공해야 보낼 수 있다.
     *
     * @return AI 서버로만 보내는 내부 토큰. 로그에 남기지 않는다.
     */
    public String reserveCall(PaidAiRoute route) {
        return failClosed(() -> {
            Caller caller = check();
            if (route.external() && !costEnabled) {
                throw PaidAiException.unavailable();
            }
            if (!ledger.reserve(caller.memberId(), caller.trainerIds(), route.features())) {
                throw PaidAiException.limitReached(ledger.secondsUntilReset());
            }
            return internalToken;
        });
    }

    /** 로그인한 회원 본인의 오늘 사용량. 승인 전이어도 볼 수 있지만 회원이 아니면 거부한다. */
    public PaidAiUsage usage() {
        return failClosed(() -> {
            String memberId = requireMember();
            List<String> trainerIds = approvedTrainerIds(memberId);
            PaidAiLedger.Usage usage = ledger.usage(memberId, trainerIds);
            boolean approved = !trainerIds.isEmpty();
            boolean enabled = costEnabled && configured();

            String blockReason = null;
            if (!approved) {
                blockReason = PaidAiException.APPROVAL_REQUIRED;
            } else if (!enabled) {
                blockReason = PaidAiException.UNAVAILABLE;
            } else if (usage.sharedLimitReached()) {
                blockReason = PaidAiException.RATE_LIMIT;
            }
            List<PaidAiUsage.Limit> limits = Arrays.stream(PaidAiFeature.values()).map(feature -> {
                int used = usage.used().getOrDefault(feature, 0);
                return new PaidAiUsage.Limit(feature, feature.perDay(), used, Math.max(0, feature.perDay() - used));
            }).toList();
            return new PaidAiUsage(approved, enabled, usage.day().toString(), limits, blockReason);
        });
    }

    private Caller check() {
        String memberId = requireMember();
        List<String> trainerIds = approvedTrainerIds(memberId);
        if (trainerIds.isEmpty()) {
            throw PaidAiException.approvalRequired();
        }
        if (!configured()) {
            throw PaidAiException.unavailable();
        }
        return new Caller(memberId, trainerIds);
    }

    private String requireMember() {
        String userId = currentUserId();
        if (userId == null || JwtFilter.DEMO_USER_ID.equals(userId) || !access.activeMember(userId)) {
            throw PaidAiException.approvalRequired();
        }
        return userId;
    }

    private List<String> approvedTrainerIds(String memberId) {
        return memberships.approvedTrainerIds(memberId).stream()
            .filter(access::activeTrainer)
            .toList();
    }

    private boolean configured() {
        return ledger.configured() && USABLE_TOKEN.matcher(internalToken).matches();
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
