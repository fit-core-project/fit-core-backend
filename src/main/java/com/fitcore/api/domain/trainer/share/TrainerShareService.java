package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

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
 * <p>민감정보 동의(V17)는 지금 켜져 있는지가 아니라 동의를 받을 때의 세대가 이어지는지로 본다. 철회한 뒤 바로 다시
 * 동의해도 세대가 달라져 이전 동의와 공유는 끝나고, 회원이 트레이너별 동의와 항목 승인을 다시 해야 한다.
 *
 * <p>READ_COMMITTED: 잠금을 얻은 뒤의 조회와 원본을 읽은 뒤의 재확인이 방금 커밋된 철회를 봐야 한다.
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
        store.lockSensitiveConsent(parties.memberId());
        store.lockLink(linkId);
        if (!parties.equals(memberLink(userId, linkId))) throw ShareException.notFound();
        Optional<Consent> current = openConsent(parties, true, now);
        long sensitiveEpoch = gate.sensitiveEpoch(parties.memberId())
            .orElseThrow(ShareException::sensitiveConsentRequired);
        if (current.isEmpty()) {
            Consent granted = new Consent(UUID.randomUUID().toString(), linkId, parties.memberId(), parties.trainerId(),
                parties.memberEpoch(), parties.trainerEpoch(), sensitiveEpoch, ShareNotice.VERSION, now);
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

    /**
     * 연결이 이미 끝났어도 본인 동의는 철회할 수 있다. 멈추는 일은 기능 스위치를 보지 않는다. 꺼 둔 동안 멈추지 못하면
     * 다시 켰을 때 공유가 되살아난다. 본인 것인지는 SQL 이 확인하고, 아니면 없는 것과 똑같이 404 다.
     */
    public void withdraw(String userId, String linkId) {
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
        store.lockSensitiveConsent(parties.memberId());
        store.lockLink(request.linkId());
        if (!parties.equals(memberLink(userId, request.linkId()))) throw ShareException.notFound();
        Optional<Consent> open = openConsent(parties, true, now);
        if (gate.sensitiveEpoch(parties.memberId()).isEmpty()) throw ShareException.sensitiveConsentRequired();
        Consent consent = open.orElseThrow(ShareException::consentRequired);

        ShareContent content = items.read(parties.memberId(), request.itemType(), request.itemId())
            .orElseThrow(ShareException::notFound);
        String hash = items.hash(request.linkId(), request.itemType(), request.itemId(), content);
        if (!hash.equals(request.previewHash())) throw ShareException.previewChanged();

        Optional<Share> existing = store.activeShareOf(request.linkId(), request.itemType(), request.itemId());
        if (existing.isPresent()) {
            Share share = existing.get();
            boolean expired = expired(share, now);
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

    /** withdraw 처럼 기능이 꺼져 있어도 본인 공유는 멈출 수 있다. */
    public void revoke(String userId, String shareId) {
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
        Consent consent = openConsent(parties, false, now).orElseThrow(ShareException::notFound);
        List<Share> found = store.activeShare(consent.consentId(), shareId).stream().toList();
        return open(consent, found, parties, now).stream().findFirst()
            .map(open -> new ReceivedShareDetail(open.share().shareId(), open.share().type(),
                iso(open.share().approvedAt()), iso(open.share().expiresAt()), open.content()))
            .orElseThrow(ShareException::notFound);
    }

    // ---- TrainerShares, ShareConsentListener, ShareSweeper 가 쓴다 ----

    /** 코칭 경로도 원본 변경을 확인한 순간 공유를 끝내야 원래 값으로 되돌려도 다시 열리지 않는다. */
    public boolean isActive(String linkId, String shareId) {
        Parties parties = gate.parties(linkId).orElse(null);
        if (parties == null || shareId == null) return false;
        LocalDateTime now = now();
        return openConsent(parties, false, now)
            .flatMap(consent -> store.activeShare(consent.consentId(), shareId)
                .map(share -> !open(consent, List.of(share), parties, now).isEmpty()))
            .orElse(false);
    }

    public void withdrawAll(String memberId) {
        withdrawUpTo(memberId, Long.MAX_VALUE);
    }

    /** 부르는 쪽의 트랜잭션이 있으면 거기에 참여한다. */
    public void withdrawUpTo(String memberId, long maxSensitiveEpoch) {
        store.withdrawUpTo(memberId, maxSensitiveEpoch, now());
    }

    /**
     * 기능이 꺼져 있어도 돈다. 만료, 탈퇴, 보관 기한은 외부 컴포넌트 없이 판단할 수 있다.
     * 철회와 교착하지 않게 잠금 순서를 맞춘다. 공유 동의가 먼저, 공유가 나중이다.
     */
    public int purge() {
        LocalDateTime now = now();
        return store.deleteForMissingUsers() + store.deleteEndedBefore(now.minusDays(ShareNotice.AUDIT_DAYS))
            + store.endExpired(now);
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

    /** 동의를 받을 때의 상대·권한·고지·민감정보 동의가 모두 그대로인지. 부를 때마다 민감정보 동의를 DB 에서 다시 본다. */
    private boolean allowed(Consent consent, Parties parties) {
        return matches(consent, parties) && gate.sensitiveAllowed(parties.memberId(), consent.sensitiveEpoch());
    }

    /** 지금도 유효한 동의. 조건이 깨진 동의는 그 자리에서 끝내므로 조건이 되돌아와도 살아나지 않는다. */
    private Optional<Consent> openConsent(Parties parties, boolean lock, LocalDateTime now) {
        Optional<Consent> found = store.activeConsent(parties.linkId(), lock);
        if (found.isEmpty() || allowed(found.get(), parties)) return found;
        store.endConsent(found.get().consentId(), EndReason.ACCESS_ENDED, now);
        return Optional.empty();
    }

    private List<Open> openShares(Parties parties, LocalDateTime now) {
        return openConsent(parties, false, now)
            .map(consent -> open(consent, store.activeShares(consent.consentId()), parties, now))
            .orElse(List.of());
    }

    /**
     * 지금 보여줄 수 있는 공유만 돌려주고, 기한이 지났거나 원본이 바뀐 공유는 끝낸다.
     *
     * <p>원본을 다 읽은 뒤 동의를 다시 확인한다. 그 사이 철회가 커밋됐으면 이미 읽은 내용도 내보내지 않는다.
     * 그 사이 새로 받은 동의는 다른 동의다. 공유는 그 뒤에 끝낸다. 먼저 끝내면 잠금 순서가 거꾸로 된다.
     *
     * <p>동의가 그대로여도 역할이나 연결이 끝났거나 이 항목만 멈췄을 수 있어 함께 다시 본다. 공유를 끝내며 잠금을 기다릴
     * 수 있으므로 그 뒤에 본다. 동의가 끝나면 그 공유도 같은 트랜잭션에서 끝나므로 공유를 마지막에 본다.
     *
     * <p>여러 건을 끝낼 때는 철회와 같은 순서(V17 행, 공유 동의, 공유)로 먼저 잠근다. 공유만 하나씩 잠그면 같은 공유를
     * 다른 순서로 잠그는 철회와 교착돼 철회가 실패할 수 있다. 한 건이면 맞물릴 것이 없고, 코칭은 동의와 공유를 이미
     * 잠근 채 한 건만 확인하므로 거기서 V17 행을 잠그면 오히려 순서가 거꾸로 된다.
     */
    private List<Open> open(Consent consent, List<Share> shares, Parties parties, LocalDateTime now) {
        List<Open> opened = new ArrayList<>();
        List<Share> broken = new ArrayList<>();
        for (Share share : shares) {
            Optional<ShareContent> content = expired(share, now) ? Optional.empty() : approvedContent(parties, share);
            content.ifPresentOrElse(approved -> opened.add(new Open(share, approved)), () -> broken.add(share));
        }
        boolean endsSeveral = broken.size() > 1;
        if (endsSeveral) store.lockSensitiveConsent(parties.memberId());
        boolean stillOpen = openConsent(parties, endsSeveral, now)
            .filter(current -> current.consentId().equals(consent.consentId())).isPresent();
        if (!stillOpen) return List.of();
        for (Share share : broken) {
            store.endShare(share.shareId(), expired(share, now) ? EndReason.EXPIRED : EndReason.SOURCE_CHANGED, now);
        }
        if (opened.isEmpty() || gate.parties(parties.linkId()).filter(parties::equals).isEmpty()) return List.of();
        Set<String> active = store.activeShares(consent.consentId()).stream().map(Share::shareId)
            .collect(Collectors.toSet());
        opened.removeIf(open -> !active.contains(open.share().shareId()));
        return opened;
    }

    private static boolean expired(Share share, LocalDateTime now) {
        return !now.isBefore(share.expiresAt());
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
            gate.sensitiveEpoch(parties.memberId()).isPresent(), ShareNotice.VERSION, ShareNotice.LINES);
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
