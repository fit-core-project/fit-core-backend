package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentView;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.MemberShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewView;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareDetail;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareGate.Parties;
import com.fitcore.api.domain.trainer.share.ShareStore.Consent;
import com.fitcore.api.domain.trainer.share.ShareStore.EndReason;
import com.fitcore.api.domain.trainer.share.ShareStore.Share;

/**
 * 공유의 규칙. 어떤 조회든 연결·역할·권한 세대·두 동의·기한·원본 해시를 그 요청에서 다시 확인한다.
 *
 * <p>READ_COMMITTED: 잠금을 얻은 뒤의 조회가 방금 커밋된 철회를 봐야 한다.
 * <br>noRollbackFor: 조회하다 발견한 끝난 공유는 404 로 답하면서도 정리한 상태를 남긴다.
 */
@Service
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ShareException.class)
public class TrainerShareService {
    static final int MAX_ACTIVE_PER_LINK = 50;

    private final ShareGate gate;
    private final ShareStore store;
    private final ShareItems items;

    private record Open(Share share, ShareContent content) {
    }

    // ---- 회원 ----

    public ConsentView consent(String userId, String linkId) {
        Parties parties = memberLink(userId, linkId);
        return view(parties, openConsent(parties, false, now()));
    }

    public ConsentView grant(String userId, String linkId, ConsentRequest request) {
        Parties parties = memberLink(userId, linkId);
        if (!ShareNotice.VERSION.equals(request.noticeVersion())) throw ShareException.noticeChanged();
        LocalDateTime now = now();
        Optional<Consent> current = openConsent(parties, true, now);
        if (!gate.sensitiveAllowed(parties.memberId())) throw ShareException.sensitiveConsentRequired();
        if (current.isEmpty()) {
            Consent granted = new Consent(UUID.randomUUID().toString(), linkId, parties.memberId(), parties.trainerId(),
                parties.memberEpoch(), parties.trainerEpoch(), ShareNotice.VERSION, now);
            try {
                store.insert(granted);
                current = Optional.of(granted);
            } catch (DuplicateKeyException e) {
                // 같은 동의를 동시에 두 번 눌렀다. 먼저 저장된 것을 쓴다.
                current = openConsent(parties, true, now);
            }
        }
        return view(parties, current);
    }

    /** 연결이 이미 끝났어도 본인 동의는 철회할 수 있다. */
    public void withdraw(String userId, String linkId) {
        requireReady();
        if (!store.withdraw(userId, linkId, now())) throw ShareException.notFound();
    }

    public PreviewView preview(String userId, PreviewRequest request) {
        Parties parties = memberLink(userId, request.linkId());
        ShareContent content = items.read(parties.memberId(), request.itemType(), request.itemId())
            .orElseThrow(ShareException::notFound);
        return new PreviewView(request.linkId(), request.itemType(), request.itemId(),
            items.hash(request.linkId(), request.itemType(), request.itemId(), content),
            ShareNotice.VERSION, ShareNotice.SHARE_DAYS, content);
    }

    public MemberShareView create(String userId, CreateRequest request) {
        Parties parties = memberLink(userId, request.linkId());
        if (!ShareNotice.VERSION.equals(request.noticeVersion())) throw ShareException.noticeChanged();
        LocalDateTime now = now();
        Optional<Consent> open = openConsent(parties, true, now);
        if (!gate.sensitiveAllowed(parties.memberId())) throw ShareException.sensitiveConsentRequired();
        Consent consent = open.orElseThrow(ShareException::consentRequired);

        ShareContent content = items.read(parties.memberId(), request.itemType(), request.itemId())
            .orElseThrow(ShareException::notFound);
        String hash = items.hash(request.linkId(), request.itemType(), request.itemId(), content);
        if (!hash.equals(request.previewHash())) throw ShareException.previewChanged();

        Optional<Share> existing = store.activeShareOf(request.linkId(), request.itemType(), request.itemId());
        if (existing.isPresent()) {
            Share share = existing.get();
            boolean expired = !now.isBefore(share.expiresAt());
            // 같은 내용을 다시 눌러도 기한은 늘어나지 않는다.
            if (!expired && share.consentId().equals(consent.consentId()) && share.contentHash().equals(hash)) {
                return memberView(new Open(share, content));
            }
            store.endShare(share.shareId(), expired ? EndReason.EXPIRED : EndReason.SOURCE_CHANGED, now);
        }
        if (store.countActive(consent.consentId(), now) >= MAX_ACTIVE_PER_LINK) throw ShareException.limitReached();

        Share share = new Share(UUID.randomUUID().toString(), consent.consentId(), request.linkId(),
            request.itemType(), request.itemId(), hash, now, now.plusDays(ShareNotice.SHARE_DAYS));
        store.insert(share);
        return memberView(new Open(share, content));
    }

    public List<MemberShareView> mine(String userId, String linkId) {
        return openShares(memberLink(userId, linkId), now()).stream().map(TrainerShareService::memberView).toList();
    }

    public void revoke(String userId, String shareId) {
        requireReady();
        if (!store.revoke(userId, shareId, now())) throw ShareException.notFound();
    }

    // ---- 트레이너 ----

    public List<ReceivedShareView> received(String userId, String linkId) {
        return openShares(trainerLink(userId, linkId), now()).stream()
            .map(open -> new ReceivedShareView(open.share().shareId(), open.share().type(), open.content().date(),
                iso(open.share().approvedAt()), iso(open.share().expiresAt())))
            .toList();
    }

    public ReceivedShareDetail receivedOne(String userId, String linkId, String shareId) {
        Parties parties = trainerLink(userId, linkId);
        LocalDateTime now = now();
        return openConsent(parties, false, now)
            .flatMap(consent -> store.activeShare(consent.consentId(), shareId))
            .flatMap(share -> open(parties, share, now))
            .map(open -> new ReceivedShareDetail(open.share().shareId(), open.share().type(),
                iso(open.share().approvedAt()), iso(open.share().expiresAt()), open.content()))
            .orElseThrow(ShareException::notFound);
    }

    // ---- TrainerShares 와 ShareSweeper 가 쓴다 ----

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public boolean isActive(String linkId, String shareId) {
        Parties parties = gate.parties(linkId).orElse(null);
        if (parties == null || shareId == null || !gate.sensitiveAllowed(parties.memberId())) return false;
        LocalDateTime now = now();
        return store.activeConsent(linkId, false)
            .filter(consent -> matches(consent, parties))
            .flatMap(consent -> store.activeShare(consent.consentId(), shareId))
            .filter(share -> now.isBefore(share.expiresAt()))
            .flatMap(share -> approvedContent(parties, share))
            .isPresent();
    }

    public void withdrawAll(String memberId) {
        store.withdrawAll(memberId, now());
    }

    /** 기능이 꺼져 있어도 돈다. 만료, 탈퇴, 보관 기한은 외부 컴포넌트 없이 판단할 수 있다. */
    public int purge() {
        LocalDateTime now = now();
        return store.endExpired(now) + store.deleteForMissingUsers()
            + store.deleteEndedBefore(now.minusDays(ShareNotice.AUDIT_DAYS));
    }

    public List<String> consentIdsAfter(String lastId, int limit) {
        return store.activeConsentIdsAfter(lastId, limit);
    }

    /** 아무도 조회하지 않은 공유도 끝낼 것은 끝낸다. 판단할 수 없으면 그대로 둔다 (조회는 어차피 막힌다). */
    public void recheck(String consentId) {
        if (!gate.ready()) return;
        LocalDateTime now = now();
        store.activeConsentById(consentId).ifPresent(consent -> gate.parties(consent.linkId()).ifPresentOrElse(
            parties -> openShares(parties, now),
            () -> store.endConsent(consentId, EndReason.ACCESS_ENDED, now)));
    }

    // ---- 확인 ----

    private void requireReady() {
        if (!gate.ready()) throw ShareException.notFound();
    }

    private Parties memberLink(String userId, String linkId) {
        gate.requireMember(userId);
        return gate.parties(linkId).filter(parties -> parties.memberId().equals(userId))
            .orElseThrow(ShareException::notFound);
    }

    private Parties trainerLink(String userId, String linkId) {
        gate.requireTrainer(userId);
        return gate.parties(linkId).filter(parties -> parties.trainerId().equals(userId))
            .orElseThrow(ShareException::notFound);
    }

    private static boolean matches(Consent consent, Parties parties) {
        return consent.memberId().equals(parties.memberId())
            && consent.trainerId().equals(parties.trainerId())
            && consent.memberEpoch() == parties.memberEpoch()
            && consent.trainerEpoch() == parties.trainerEpoch()
            && consent.noticeVersion().equals(ShareNotice.VERSION);
    }

    /** 지금도 유효한 동의. 조건이 깨진 동의는 그 자리에서 끝내므로 조건이 되돌아와도 살아나지 않는다. */
    private Optional<Consent> openConsent(Parties parties, boolean lock, LocalDateTime now) {
        Optional<Consent> found = store.activeConsent(parties.linkId(), lock);
        if (found.isEmpty()) return found;
        if (matches(found.get(), parties) && gate.sensitiveAllowed(parties.memberId())) return found;
        store.endConsent(found.get().consentId(), EndReason.ACCESS_ENDED, now);
        return Optional.empty();
    }

    private List<Open> openShares(Parties parties, LocalDateTime now) {
        return openConsent(parties, false, now)
            .map(consent -> store.activeShares(consent.consentId()).stream()
                .map(share -> open(parties, share, now)).flatMap(Optional::stream).toList())
            .orElse(List.of());
    }

    private Optional<Open> open(Parties parties, Share share, LocalDateTime now) {
        boolean expired = !now.isBefore(share.expiresAt());
        Optional<ShareContent> content = expired ? Optional.empty() : approvedContent(parties, share);
        if (content.isEmpty()) {
            store.endShare(share.shareId(), expired ? EndReason.EXPIRED : EndReason.SOURCE_CHANGED, now);
        }
        return content.map(approved -> new Open(share, approved));
    }

    /** 원본이 아직 회원 것이고, 회원이 승인한 미리보기와 똑같을 때만 내용을 돌려준다. */
    private Optional<ShareContent> approvedContent(Parties parties, Share share) {
        return items.read(parties.memberId(), share.type(), share.itemId())
            .filter(content -> items.hash(share.linkId(), share.type(), share.itemId(), content)
                .equals(share.contentHash()));
    }

    // ---- 응답 ----

    private ConsentView view(Parties parties, Optional<Consent> consent) {
        return new ConsentView(parties.linkId(), consent.isPresent(),
            consent.map(granted -> iso(granted.grantedAt())).orElse(null),
            gate.sensitiveAllowed(parties.memberId()), ShareNotice.VERSION, ShareNotice.LINES);
    }

    private static MemberShareView memberView(Open open) {
        Share share = open.share();
        return new MemberShareView(share.shareId(), share.type(), share.itemId(),
            iso(share.approvedAt()), iso(share.expiresAt()), open.content());
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    private static String iso(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC).toString();
    }
}
