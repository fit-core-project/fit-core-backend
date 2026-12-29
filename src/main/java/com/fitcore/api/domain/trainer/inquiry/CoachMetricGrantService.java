package com.fitcore.api.domain.trainer.inquiry;

import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrantStore.Saved;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService.SensitiveConsentStarting;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 체성분 추세와 영양 목표를 코치 도우미에 허락하는 회원의 설정. 회원이 직접 저장한 것만 있고 다른 동의나 공유에서 짐작하지 않는다.
 *
 * <p>결과를 저장해 두지 않는다. 역할·정지·epoch·승인·SERVICE 동의는 TrainerLinks 가, 민감정보 동의의 세대와 샌드박스 소유자의
 * epoch, 고지 버전, 기한은 여기서 부를 때마다 확인한다. 하나라도 끊겼다 이어지면 세대가 달라 예전 허락은 살아나지 않는다.
 *
 * <p>빈은 기능을 꺼도 있다. 꺼 둔 동안의 동의 철회도 정리해야 한다. 끝난 연결의 행은 ShareStore 가 지운다.
 */
@Slf4j
@Service
public class CoachMetricGrantService implements CoachMetricGrants {
    /** 화면의 안내 문구, 항목, 기간이 바뀌면 올린다. 그러면 예전 허락은 모두 무효다. */
    static final String VERSION = "2026-12-29.1";
    static final int GRANT_DAYS = 30;

    private static final Grant NONE = new Grant(false, false, "");
    /** 소문자 UUID. 대소문자만 다른 값이 DB 에서 같은 연결로 잡히지 않게 한다. */
    private static final String LINK_ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final CoachMetricGrantStore store;
    private final boolean enabled;

    CoachMetricGrantService(TrainerAccess access, TrainerLinks links, TrainerConsent consent, CoachMetricGrantStore store,
                            @Value("${fit.trainer.help.enabled:false}") boolean helpEnabled,
                            @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled) {
        this.access = access;
        this.links = links;
        this.consent = consent;
        this.store = store;
        this.enabled = helpEnabled && sharingEnabled;
    }

    /** 회원에게 보여 줄 지금 상태. 둘 다 꺼져 있으면 expiresAt 은 null 이다. */
    public record Sharing(boolean bodyTrend, boolean nutritionTargets, String version, String expiresAt) {
    }

    /** ownerEpoch 는 샌드박스 연결에만 있다. */
    private record Party(String trainerId, String memberId, Long ownerEpoch) {
    }

    // ---- 코치 도우미 ----

    /** 부르는 쪽의 트랜잭션을 쓰지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 방금 커밋된 철회를 보지 못한다. */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Grant lookup(String trainerId, String linkId) {
        try {
            return effective(linkId, party -> party.trainerId().equals(trainerId))
                .map(saved -> new Grant(saved.bodyTrend(), saved.nutritionTargets(), saved.revision())).orElse(NONE);
        } catch (RuntimeException e) {
            log.warn("event=coach_metric_grant_check_failed type={}", e.getClass().getSimpleName());
            return NONE;
        }
    }

    // ---- 회원 ----

    /** 본인의 유효한 연결이 아니면 이유를 구분하지 않고 404 다. */
    public Sharing current(String memberId, String linkId) {
        requireOwnLink(memberId, linkId);
        return view(effective(linkId, party -> party.memberId().equals(memberId)));
    }

    /**
     * 화면에서 저장한 두 값으로 통째로 바꾼다. 같은 값을 다시 저장해도 새 허락이고 기한은 저장한 때부터 다시 센다. 끄는 일은
     * 민감정보 동의가 없거나 공유 기능이 꺼져 있어도 된다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Sharing save(String memberId, String linkId, String version, boolean bodyTrend, boolean nutritionTargets) {
        requireMember(memberId);
        if (!VERSION.equals(version)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        store.lock(memberId, linkId);
        Party party = requireOwnLink(memberId, linkId);
        store.delete(linkId);
        if (!bodyTrend && !nutritionTargets) return view(Optional.empty());

        if (!enabled) throw notFound();
        OptionalLong sensitiveEpoch = consent.sensitiveEpoch(memberId);
        if (sensitiveEpoch.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        LocalDateTime now = now();
        Saved saved = new Saved(linkId, UUID.randomUUID().toString(), bodyTrend, nutritionTargets, VERSION,
            sensitiveEpoch.getAsLong(), party.ownerEpoch(), now, now.plusDays(GRANT_DAYS));
        store.insert(saved);
        return view(Optional.of(saved));
    }

    // ---- 동의 철회 ----

    /**
     * 철회와 함께 커밋되거나 함께 되돌아간다. 커밋 직전에 실행하는 이유는 잠금 순서다. 공유 동의(V16)를 먼저 잠그는 다른 정리가
     * 모두 끝난 뒤에 이 모듈의 행을 잠가야 연결 해제와 교착하지 않는다.
     */
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void onWithdrawal(ConsentWithdrawnEvent event) {
        if (event.purpose() == ConsentPurpose.SENSITIVE) store.deleteForMember(event.userId());
    }

    /** 동의 행이 사라졌다 다시 생기면 세대가 겹칠 수 있다. 새로 동의하기 전의 허락은 남기지 않는다. */
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void beforeGrant(SensitiveConsentStarting event) {
        store.deleteForMember(event.userId());
    }

    // ---- 확인 ----

    /** 저장한 허락을 먼저 읽는다. 뒤의 조건은 한 번 끊기면 같은 값으로 돌아오지 않으므로 읽은 때에도 모두 유효했다. */
    private Optional<Saved> effective(String linkId, Predicate<Party> caller) {
        if (!enabled || !validId(linkId)) return Optional.empty();
        return store.find(linkId).filter(saved -> VERSION.equals(saved.noticeVersion()))
            .filter(saved -> party(linkId).filter(caller)
                .filter(party -> Objects.equals(party.ownerEpoch(), saved.ownerEpoch()))
                .filter(party -> consent.sensitiveAllowed(party.memberId(), saved.sensitiveEpoch())).isPresent())
            .filter(saved -> now().isBefore(saved.expiresAt()));
    }

    /** 지금 유효한 연결의 양쪽. 둘 다 실제 계정이거나 활성 소유자 한 명의 샌드박스 계정이어야 한다. */
    private Optional<Party> party(String linkId) {
        if (!validId(linkId) || !links.active(linkId)) return Optional.empty();
        String trainerId = links.trainerId(linkId);
        String memberId = links.memberId(linkId);
        List<String> owners = store.sandboxOwners(trainerId, memberId);
        if (owners.size() != 1 || demo(trainerId) || demo(memberId)) return Optional.empty();
        String ownerId = owners.getFirst();
        if (ownerId == null) return Optional.of(new Party(trainerId, memberId, null));
        long ownerEpoch = access.epoch(ownerId);
        return access.sameEpoch(ownerId, ownerEpoch)
            ? Optional.of(new Party(trainerId, memberId, ownerEpoch)) : Optional.empty();
    }

    private Party requireOwnLink(String memberId, String linkId) {
        requireMember(memberId);
        return party(linkId).filter(party -> party.memberId().equals(memberId))
            .orElseThrow(CoachMetricGrantService::notFound);
    }

    private void requireMember(String memberId) {
        if (demo(memberId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        access.requireMember(memberId);
    }

    private static boolean demo(String userId) {
        return JwtFilter.DEMO_USER_ID.equals(userId);
    }

    private static boolean validId(String linkId) {
        return linkId != null && linkId.matches(LINK_ID);
    }

    private static Sharing view(Optional<Saved> saved) {
        return saved.map(grant -> new Sharing(grant.bodyTrend(), grant.nutritionTargets(), VERSION,
            grant.expiresAt().toInstant(ZoneOffset.UTC).toString())).orElse(new Sharing(false, false, VERSION, null));
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    /** DATETIME 컬럼은 소수 초를 저장하지 않는다. */
    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
