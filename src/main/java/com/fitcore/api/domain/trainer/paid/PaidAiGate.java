package com.fitcore.api.domain.trainer.paid;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.paid.PaidAiUsage.QuotaScope;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * 유료 AI 호출의 유일한 허가 지점. 로그인한 본인의 계정이 활성이고, 외부 모델을 부르는 경로라면 크레딧(V50)을 낼 트레이너가
 * 있어야 한다. 트레이너는 자기 크레딧을, 회원은 지금 연결된 트레이너의 크레딧을 쓴다. 하루 한도는 역할과 상관없이 같다.
 * 지금 확인된 소유자의 로그인과 그 소유자가 고른 합성 계정만 본인의 하루 총량, 기능별 한도, 크레딧을 적용받지 않으며, 전체
 * 한도와 금액은 똑같이 적용받는다. 데모와 없거나 탈퇴·정지·휴면인 계정은 거부하고, 설정이 빠졌거나 확인하지 못하면 닫힌다.
 */
@Slf4j
@Component
public class PaidAiGate {
    private static final Pattern USABLE_TOKEN = Pattern.compile("[\\x21-\\x7E]{32,256}");
    private static final String READY = PaidAiGate.class.getName() + ".READY";

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final PaidAiLedger ledger;
    private final PaidAiReadiness readiness;
    private final PaidAiCredits credits;
    private final String internalToken;
    private final boolean costEnabled;

    /** costEnabled 는 V22 와 같은 설정이다. 꺼져 있으면 횟수를 쓰기 전에 거부하려고 여기서도 읽는다. */
    PaidAiGate(SecurityUtils securityUtils, TrainerAccess access, PaidAiLedger ledger, PaidAiReadiness readiness,
               PaidAiCredits credits,
               @Value("${FITCORE_AI_INTERNAL_TOKEN:}") String internalToken,
               @Value("${fit.trainer.cost.enabled:false}") boolean costEnabled) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.ledger = ledger;
        this.readiness = readiness;
        this.credits = credits;
        this.internalToken = internalToken;
        this.costEnabled = costEnabled;
    }

    /** 자격과 설정만 확인한다. 횟수는 차감하지 않는다. */
    public void requireAccess() {
        failClosed(this::check);
    }

    /** 실제 선불이면 AI 서버가 이 기능을 받을 수 있는지 확인한다. 횟수는 차감하지 않는다. */
    void requireReady(PaidAiRoute route) {
        failClosed(() -> {
            confirmReady(route);
            return null;
        });
    }

    /** 로그인한 본인에게 보여 줄 준비 상태. 확인하지 못한 이유는 알리지 않는다. */
    PaidAiReady readiness() {
        return failClosed(() -> {
            requireActiveAccount();
            return askReadiness(false);
        });
    }

    /**
     * 외부 모델을 부르는 경로만 해당한다. 누가 크레딧을 낼지 정하고, 낼 사람이 없거나 잔액이 모자라거나 이미 처리한 요청이면
     * 횟수를 쓰기 전에 거부한다. 아무것도 차감하지 않으며, 잔액과 중복은 V22 예약이 잠근 채로 다시 확인한다.
     *
     * @param secondStage 코치 둘째 단계인지
     */
    public PaidAiAdmission admit(PaidAiRoute route, boolean secondStage) {
        return failClosed(() -> {
            String userId = check();
            if (!costEnabled) {
                throw PaidAiException.unavailable();
            }
            PaidAiRequestKey key = PaidAiRequestKey.of(userId, route, secondStage);
            if (key.keyed() && credits.requestUsed(key.requestId())) {
                throw PaidAiException.duplicateRequest();
            }
            QuotaScope scope = quotaScope(userId);
            // 크레딧 없이 부르게 하는 근거이므로 코치의 도구 선택도 여기서는 다시 확인한다.
            refuseFormerOwner(scope);
            if (scope != QuotaScope.ACCOUNT) {
                return PaidAiAdmission.creditFree(key.requestId());
            }
            String trainerId = credits.trainerFor(userId).orElseThrow(PaidAiException::trainerRequired);
            if (!credits.covers(trainerId, route)) {
                throw PaidAiException.creditExhausted();
            }
            return new PaidAiAdmission(key.requestId(), false, trainerId);
        });
    }

    /**
     * 외부 요청 직전에 부른다. 부를 때마다 다시 확인하고 이 경로가 쓰는 기능마다 한 건을 예약한다.
     * 크레딧과 금액은 확인하지 않는다. 외부 모델을 쓰는 경로는 admit 과 V22 예약까지 성공해야 보낼 수 있다.
     *
     * @return AI 서버로만 보내는 내부 토큰. 로그에 남기지 않는다.
     */
    public String reserveCall(PaidAiRoute route) {
        return failClosed(() -> {
            String userId = check();
            if (route.external() && !costEnabled) {
                throw PaidAiException.unavailable();
            }
            confirmReady(route);
            QuotaScope scope = quotaScope(userId);
            // 코치의 도구 선택은 CoachAskService 가 부르기 전에 outsideOwnSandbox 로 같은 확인을 한다.
            if (route != PaidAiRoute.COACH_PLAN) {
                refuseFormerOwner(scope);
            }
            boolean reserved = scope.unlimited()
                ? ledger.reserveUnlimited(userId, route.features())
                : ledger.reserve(userId, route.features());
            if (!reserved) {
                throw PaidAiException.limitReached(ledger.secondsUntilReset());
            }
            return internalToken;
        });
    }

    /**
     * 로그인한 본인의 오늘 사용량. AI 를 쓸 수 없는 계정이면 거부한다. 자기 크레딧을 쓰는 트레이너가 아닌 보통 계정에는 횟수를
     * 보여 주지 않고 막힌 이유만 알린다.
     */
    public PaidAiUsage usage() {
        return failClosed(() -> {
            String userId = requireActiveAccount();
            PaidAiLedger.Usage usage = ledger.usage(userId);
            QuotaScope scope = quotaScope(userId);
            refuseFormerOwner(scope);
            boolean unlimited = scope.unlimited();
            boolean enabled = costEnabled && configured();
            boolean creditFree = scope != QuotaScope.ACCOUNT;
            String trainerId = creditFree ? null : credits.trainerFor(userId).orElse(null);
            boolean approved = creditFree || trainerId != null;

            String blockReason = null;
            if (!enabled) {
                blockReason = PaidAiException.UNAVAILABLE;
            } else if (!approved) {
                blockReason = PaidAiException.TRAINER_REQUIRED;
            } else if (usage.globalLimitReached() || !unlimited && usage.accountLimitReached()) {
                blockReason = PaidAiException.RATE_LIMIT;
            } else if (!creditFree && credits.exhausted(trainerId)) {
                blockReason = PaidAiException.CREDIT_EXHAUSTED;
            }
            boolean ownCredits = userId.equals(trainerId);
            List<PaidAiUsage.Limit> limits = creditFree || ownCredits ? limits(usage, unlimited) : List.of();
            Long sharedAvailable = ownCredits ? credits.sharedAvailable(userId).orElse(null) : null;
            return new PaidAiUsage(approved, enabled, usage.day().toString(), limits, blockReason, unlimited, scope,
                sharedAvailable);
        });
    }

    private static List<PaidAiUsage.Limit> limits(PaidAiLedger.Usage usage, boolean unlimited) {
        return Arrays.stream(PaidAiFeature.values()).map(feature -> {
            int used = usage.used().getOrDefault(feature, 0);
            int remaining = unlimited ? feature.perDay() : Math.max(0, feature.perDay() - used);
            return new PaidAiUsage.Limit(feature, feature.perDay(), used, remaining);
        }).toList();
    }

    private String check() {
        String userId = requireActiveAccount();
        if (!configured()) {
            throw PaidAiException.unavailable();
        }
        return userId;
    }

    /**
     * 회원 요청 하나에 한 번만 묻는다. 컨트롤러 앞에서 확인한 결과를 같은 요청의 예약 직전에 다시 쓰고, 다른 요청에는 쓰지
     * 않는다. 컨트롤러를 거치지 않은 호출은 예약 직전에 처음 확인한다.
     *
     * <p>COACH_PLAN 은 나중에 생긴 경로라 AI 서버에 있는지까지 늘 확인한다. 없는데 보내면 404 를 받고도 예약액 전체가 차감된다.
     * 선불이 아닌 서버에서는 확인할 수 없으므로 닫힌다.
     */
    private void confirmReady(PaidAiRoute route) {
        boolean coachPlan = route == PaidAiRoute.COACH_PLAN;
        if (!coachPlan && !readiness.appliesTo(route)) {
            return;
        }
        RequestAttributes incoming = RequestContextHolder.getRequestAttributes();
        if (incoming != null && incoming.getAttribute(READY, RequestAttributes.SCOPE_REQUEST) == route) {
            return;
        }
        if (!askReadiness(coachPlan).covers(route)) {
            throw PaidAiException.notReady();
        }
        if (incoming != null) {
            incoming.setAttribute(READY, route, RequestAttributes.SCOPE_REQUEST);
        }
    }

    private PaidAiReady askReadiness(boolean coachPlan) {
        if (!configured()) {
            return PaidAiReady.NO;
        }
        return coachPlan ? readiness.askCoachPlan(internalToken) : readiness.ask(internalToken);
    }

    /** 역할은 보지 않는다. 샌드박스에서는 합성 계정과 실제 소유자가 모두 활성이어야 한다. */
    private String requireActiveAccount() {
        String userId = currentUserId();
        if (userId == null || JwtFilter.DEMO_USER_ID.equals(userId) || !active(userId)
            || SandboxPrincipal.active() && !active(SandboxPrincipal.payer(userId))) {
            throw PaidAiException.accountNotEligible();
        }
        return userId;
    }

    /** 요청을 시작한 뒤 소유자 권한을 잃은 샌드박스 요청은 합성 계정의 남은 횟수로도 부르지 못한다. */
    private void refuseFormerOwner(QuotaScope scope) {
        if (scope == QuotaScope.SANDBOX && !access.activeSandboxOwner()) {
            throw PaidAiException.accountNotEligible();
        }
    }

    /** sameEpoch 는 없거나 활성이 아닌 계정, 두 조회 사이에 정지된 계정에 false 를 준다. */
    private boolean active(String userId) {
        return access.sameEpoch(userId, access.epoch(userId));
    }

    /** 부를 때마다 DB 로 다시 확인한다. 소유자의 계정이나 합성 계정이라도 이번 로그인이 확인되지 않으면 보통 한도를 쓴다. */
    private QuotaScope quotaScope(String userId) {
        if (SandboxPrincipal.active()) {
            if (access.ownSandboxTrainer(userId)) {
                return QuotaScope.SANDBOX_TRAINER;
            }
            return access.ownSandboxMember(userId) ? QuotaScope.SANDBOX_MEMBER : QuotaScope.SANDBOX;
        }
        return access.activeOwner(SecurityContextHolder.getContext().getAuthentication())
            ? QuotaScope.MASTER : QuotaScope.ACCOUNT;
    }

    private boolean configured() {
        return ledger.configured() && USABLE_TOKEN.matcher(internalToken).matches();
    }

    /** 샌드박스에서는 합성 계정의 ID. 초기화해도 바뀌지 않으므로 횟수도 그대로 남는다. */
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
