package com.fitcore.api.domain.trainer.credit;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.credit.TrainerCreditStore.StoredAdjustment;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAccount;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAdjustment;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeKind;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeRequest;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeResponse;

/**
 * 소유자가 직접 하는 크레딧 지급과 회수. 잔액이 늘어나는 길은 여기뿐이다. 모든 메서드가 먼저 소유자인지 확인하며, 위임받은
 * 관리자는 거부한다.
 *
 * <p>소유자가 가르치는 회원도 정해진 잔액을 함께 쓰므로 소유자 본인에게도 지급할 수 있다. requireOwner 는 actorId 가
 * TrainerAccess.masterUserId() 와 같을 때만 통과시키므로, 그 뒤의 actorId 를 소유자의 ID 로 쓴다.
 */
@Service
@RequiredArgsConstructor
class TrainerCreditAdminService {
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;
    private static final int MAX_AMOUNT = 1_000_000;
    private static final int MAX_REASON = 200;
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private final TrainerAccess trainerAccess;
    private final TrainerCreditStore store;

    private record Change(String requestId, CreditChangeKind kind, long amount, String reason) {
        boolean sameAs(CreditAdjustment earlier) {
            return kind == earlier.kind() && amount == earlier.amount() && reason.equals(earlier.reason());
        }
    }

    @Transactional(readOnly = true)
    public Page<CreditAccount> accounts(String actorId, Integer pageNumber, Integer size) {
        trainerAccess.requireOwner(actorId);
        PageRequest page = page(pageNumber, size);
        return new PageImpl<>(store.accounts(page.getPageSize(), page.getOffset(), actorId), page,
            store.countAccounts(actorId));
    }

    @Transactional(readOnly = true)
    public CreditAccount account(String actorId, String trainerId) {
        trainerAccess.requireOwner(actorId);
        return find(trainerId, actorId);
    }

    @Transactional(readOnly = true)
    public Page<CreditAdjustment> history(String actorId, String trainerId, Integer pageNumber, Integer size) {
        trainerAccess.requireOwner(actorId);
        String id = find(trainerId, actorId).trainerId();
        PageRequest page = page(pageNumber, size);
        return new PageImpl<>(store.history(id, page.getPageSize(), page.getOffset()), page, store.countHistory(id));
    }

    /**
     * 같은 requestId 를 다시 보내면 잔액을 바꾸지 않고 처음 결과를 돌려준다. 그 사이 트레이너가 비활성이 됐어도 마찬가지다.
     * READ_COMMITTED: 잠금을 얻은 뒤에 먼저 끝난 같은 요청이 보여야 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreditChangeResponse change(String actorId, String trainerId, CreditChangeKind kind,
                                       CreditChangeRequest request) {
        trainerAccess.requireOwner(actorId);
        Change change = new Change(requestId(request.requestId()), kind, amount(request.amount()),
            reason(request.reason()));
        String id = find(trainerId, actorId).trainerId();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        store.lock(id, now);
        // 잠금을 기다리는 동안 권한을 잃었을 수 있다.
        trainerAccess.requireOwner(actorId);

        StoredAdjustment earlier = store.adjustment(change.requestId()).orElse(null);
        if (earlier != null) {
            if (!id.equals(earlier.trainerId()) || !change.sameAs(earlier.adjustment())) {
                throw TrainerCreditException.requestConflict();
            }
            return new CreditChangeResponse(false, earlier.adjustment(), find(id, actorId));
        }
        if (kind == CreditChangeKind.GRANT) {
            if (!trainerAccess.activeTrainer(id)) {
                throw TrainerCreditException.trainerInactive();
            }
            store.grant(id, change.amount(), now);
        } else if (!store.revoke(id, change.amount(), now)) {
            throw TrainerCreditException.insufficient();
        }
        store.record(change.requestId(), id, actorId, kind, change.amount(), change.reason(), now);
        return new CreditChangeResponse(true, store.adjustment(change.requestId()).orElseThrow().adjustment(),
            find(id, actorId));
    }

    /**
     * 저장된 ID 를 돌려준다. DB collation 에 따라 대소문자가 다른 ID 로도 찾을 수 있다.
     *
     * @param ownerId requireOwner 를 통과한 actorId
     */
    private CreditAccount find(String trainerId, String ownerId) {
        return store.account(trainerId, ownerId).orElseThrow(TrainerCreditException::trainerNotFound);
    }

    private static String requestId(Object value) {
        if (value instanceof String text && UUID_TEXT.matcher(text).matches()) {
            return text;
        }
        throw TrainerCreditException.invalidInput("요청 ID 형식이 올바르지 않습니다.");
    }

    /** JSON 정수만 Integer 로 들어온다. 소수·문자열·int 범위를 넘는 수·누락은 다른 타입이거나 null 이다. */
    private static int amount(Object value) {
        if (value instanceof Integer amount && amount >= 1 && amount <= MAX_AMOUNT) {
            return amount;
        }
        throw TrainerCreditException.invalidInput("크레딧은 1~1000000 사이의 정수로 입력해 주세요.");
    }

    private static String reason(Object value) {
        String reason = value instanceof String text ? text.strip() : "";
        if (reason.isEmpty() || reason.length() > MAX_REASON || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw TrainerCreditException.invalidInput("사유를 1~200자의 한 줄로 입력해 주세요.");
        }
        return reason;
    }

    private static PageRequest page(Integer page, Integer size) {
        return PageRequest.of(
            page == null ? 0 : Math.max(0, page),
            size == null ? DEFAULT_SIZE : Math.min(MAX_SIZE, Math.max(1, size)));
    }
}
