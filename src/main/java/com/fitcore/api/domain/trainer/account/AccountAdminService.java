package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSearchRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSummary;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminActionResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAuditLogResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminCapacityRequest;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 소유자와 위임받은 관리자의 계정 관리. 모든 메서드가 먼저 권한을 확인한다.
 * 역할을 바꾸거나 다른 관리자를 대상으로 하는 일은 소유자만 할 수 있고, 소유자 계정은 누구도 바꿀 수 없다.
 * 회원의 운동·식단·신체 기록을 조회하는 기능은 두지 않는다.
 */
@Service
@RequiredArgsConstructor
public class AccountAdminService {
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;
    private static final int MAX_MEMBERS = 10_000;
    /** 정원을 정한 적이 없는 트레이너의 정원. 관리자 화면의 기본값과 같다. */
    private static final int DEFAULT_MAX_MEMBERS = 10;

    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final TrainerApplicationStore applications;
    private final AccountAuditStore audit;
    private final TrainerMemberships memberships;

    @Transactional(readOnly = true)
    public Page<AdminAccountSummary> search(String actorId, AdminAccountSearchRequest request) {
        trainerAccess.requireAdmin(actorId);
        String query = request.query() == null || request.query().isBlank() ? null : request.query().strip();
        if (query != null && request.queryType() == null) {
            throw AccountAccessException.badRequest("검색 방식을 선택해 주세요.");
        }
        PageRequest page = page(request.page(), request.size());
        return new PageImpl<>(
            accounts.search(request.queryType(), query, request.role(), request.status(),
                page.getPageSize(), page.getOffset(), trainerAccess.masterUserId().orElse(null)),
            page,
            accounts.countSearch(request.queryType(), query, request.role(), request.status()));
    }

    @Transactional(readOnly = true)
    public Page<AdminAuditLogResponse> listAudit(
        String actorId, AccountAuditAction action, String targetId, Integer pageNumber, Integer size) {
        trainerAccess.requireAdmin(actorId);
        String target = targetId == null || targetId.isBlank() ? null : targetId.strip();
        PageRequest page = page(pageNumber, size);
        return new PageImpl<>(
            audit.list(action, target, page.getPageSize(), page.getOffset()), page, audit.count(action, target));
    }

    /**
     * 소유자만 활성 계정의 역할을 바꾼다. 이미 같은 역할이면 아무것도 바꾸지 않는다.
     * 다만 위임 근거가 없는 ADMIN 은 아직 권한이 없으므로, ADMIN 으로 지정하면 새로 위임한다.
     *
     * <p>역할이 바뀌면 지금까지의 로그인, 동의, 연결, 공유가 모두 끝난다. 정원은 정한 적이 없을 때만 기본값으로 정한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void changeRole(String actorId, String accountId, AccountRole role) {
        if (role == null) throw AccountAccessException.badRequest("역할을 선택해 주세요.");
        AccountSnapshot before = lockRoleTarget(actorId, accountId);
        if (!before.active()) {
            throw AccountAccessException.invalidState();
        }
        if (before.role() == role && (role != AccountRole.ADMIN || trainerAccess.delegatedAdmin(before))) {
            return;
        }
        if (role != AccountRole.TRAINER) {
            applications.revokeApproved(before.userId(), null);
        }
        if (role == AccountRole.ADMIN) {
            applications.deletePending(before.userId());
        }
        change(actorId, before, role, before.status(), true, switch (role) {
            case ADMIN -> AccountAuditAction.ADMIN_GRANTED;
            case TRAINER -> AccountAuditAction.TRAINER_GRANTED;
            case MEMBER -> before.role() == AccountRole.ADMIN
                ? AccountAuditAction.ADMIN_REVOKED : AccountAuditAction.TRAINER_REVOKED;
        }, null);
        // 역할을 바꾼 뒤에 호출해야 대상이 트레이너인지 확인하는 쪽에서 새 역할이 보인다.
        if (role == AccountRole.TRAINER && memberships.capacity(before.userId()).maxMembers() == null) {
            memberships.setCapacity(actorId, before.userId(), DEFAULT_MAX_MEMBERS);
        }
    }

    /** 정지된 트레이너의 정원도 볼 수 있다. 정원을 정한 적이 없으면 maxMembers 는 null 이다. */
    @Transactional(readOnly = true)
    public Capacity capacity(String actorId, String accountId) {
        trainerAccess.requireAdmin(actorId);
        AccountSnapshot account = realAccount(accounts.find(accountId));
        if (account.role() != AccountRole.TRAINER) {
            throw AccountAccessException.invalidState();
        }
        return memberships.capacity(account.userId());
    }

    /**
     * 활성 트레이너의 정원만 바꾼다. 역할은 바꾸지 않는다. 현원 확인과 이력 기록은 TrainerMemberships 가 한다.
     * READ_COMMITTED: 잠금을 얻은 뒤 현원을 셀 때 방금 커밋된 회원 승인이 보여야 현원보다 작은 정원을 막을 수 있다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Capacity changeCapacity(String actorId, String accountId, AdminCapacityRequest request) {
        AccountSnapshot account = lockTarget(actorId, accountId);
        int maxMembers = memberLimit(request.maxMembers());
        if (!account.active() || account.role() != AccountRole.TRAINER) {
            throw AccountAccessException.invalidState();
        }
        memberships.setCapacity(actorId, account.userId(), maxMembers);
        return memberships.capacity(account.userId());
    }

    /** 역할 변경이므로 changeRole 과 같이 소유자만 할 수 있다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActionResponse revokeTrainer(String actorId, String accountId, AdminReasonCode reasonCode) {
        AccountSnapshot before = lockRoleTarget(actorId, accountId);
        if (before.role() != AccountRole.TRAINER) {
            return response(before, false);
        }
        applications.revokeApproved(before.userId(), reasonCode);
        return change(actorId, before, AccountRole.MEMBER, before.status(), true,
            AccountAuditAction.TRAINER_REVOKED, reasonCode);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActionResponse suspend(String actorId, String accountId, AdminReasonCode reasonCode) {
        AccountSnapshot before = lockTarget(actorId, accountId);
        if (before.status() == UserStatus.BANNED) {
            return response(before, false);
        }
        if (!before.active()) {
            throw AccountAccessException.invalidState();
        }
        applications.deletePending(before.userId());
        return change(actorId, before, before.role(), UserStatus.BANNED, true,
            AccountAuditAction.ACCOUNT_SUSPENDED, reasonCode);
    }

    /**
     * 로그인만 되살린다. 정지 전 토큰과 연결·초대·공유는 되살아나지 않고,
     * 트레이너 자격은 restoreTrainer 를 명시한 경우에만 유지한다. 자격을 없애는 복구는 역할 변경이므로 소유자만 할 수 있다.
     * 정지된 관리자는 회원으로 돌아온다. 다시 맡기려면 소유자가 새로 위임해야 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActionResponse restore(
        String actorId, String accountId, AdminReasonCode reasonCode, boolean restoreTrainer) {
        AccountSnapshot before = lockTarget(actorId, accountId);
        if (before.active()) {
            return response(before, false);
        }
        if (before.status() != UserStatus.BANNED) {
            throw AccountAccessException.invalidState();
        }
        AccountRole role = before.role();
        if (role == AccountRole.ADMIN || role == AccountRole.TRAINER && !restoreTrainer) {
            trainerAccess.requireOwner(actorId);
            applications.revokeApproved(before.userId(), reasonCode);
            role = AccountRole.MEMBER;
        }
        return change(actorId, before, role, UserStatus.ACTIVE, true, AccountAuditAction.ACCOUNT_RESTORED, reasonCode);
    }

    /** 역할을 바꿀 대상을 잠근다. 소유자만 할 수 있다. */
    private AccountSnapshot lockRoleTarget(String actorId, String accountId) {
        trainerAccess.requireOwner(actorId);
        AccountSnapshot target = lockTarget(actorId, accountId);
        trainerAccess.requireOwner(actorId);
        return target;
    }

    /**
     * 바꿀 대상을 잠근다. 본인과 소유자는 대상이 될 수 없고, 다른 관리자는 소유자만 대상으로 할 수 있다.
     *
     * <p>잠금을 기다리는 동안 권한이 취소됐을 수 있으므로 본인 행까지 잠근 뒤 다시 확인한다. 이때 최신 값이 보이도록
     * 호출하는 트랜잭션은 READ_COMMITTED 여야 한다. 관리자는 회원 다음에, 소유자는 그 다음에 잠겨 서로 교착되지 않는다.
     */
    private AccountSnapshot lockTarget(String actorId, String accountId) {
        trainerAccess.requireAdmin(actorId);
        if (actorId.equals(accountId)) {
            throw AccountAccessException.selfAction();
        }
        AccountSnapshot target = realAccount(accounts.lock(accountId));
        accounts.lock(actorId);
        trainerAccess.requireAdmin(actorId);
        // DB collation 에 따라 대소문자가 다른 ID 로도 본인 행이 잠길 수 있다.
        if (actorId.equals(target.userId())) {
            throw AccountAccessException.selfAction();
        }
        if (target.role() == AccountRole.ADMIN) {
            trainerAccess.requireOwner(actorId);
        }
        // 아직 관리자로 로그인하지 않아 ADMIN 이 아닌 소유자도 해당한다.
        if (trainerAccess.ownsMasterIdentity(target.userId())) {
            throw AccountAccessException.invalidState();
        }
        return target;
    }

    /** 소유자 샌드박스의 합성 계정은 샌드박스에서만 다룬다. 여기서는 없는 계정이다. */
    private AccountSnapshot realAccount(Optional<AccountSnapshot> account) {
        return account.filter(found -> accounts.sandboxOwner(found.userId()).isEmpty())
            .orElseThrow(AccountAccessException::accountNotFound);
    }

    private AdminActionResponse change(
        String actorId, AccountSnapshot before, AccountRole role, UserStatus status, boolean endSessions,
        AccountAuditAction action, AdminReasonCode reasonCode) {
        AccountSnapshot after = accounts.change(before, role, status, endSessions);
        audit.record(actorId, before.userId(), action, reasonCode, before.state(), after.state(), after.epoch());
        return response(after, true);
    }

    private static AdminActionResponse response(AccountSnapshot account, boolean changed) {
        return new AdminActionResponse(
            account.userId(), account.status(), account.role(), account.trainerStatus(), changed);
    }

    /** JSON 정수만 Integer 로 들어온다. 소수·문자열·int 범위를 넘는 수·누락은 다른 타입이거나 null 이다. */
    private static int memberLimit(Object value) {
        if (value instanceof Integer count && count >= 1 && count <= MAX_MEMBERS) {
            return count;
        }
        throw AccountAccessException.badRequest("최대 회원 수는 1~10000 사이의 정수로 입력해 주세요.");
    }

    private static PageRequest page(Integer page, Integer size) {
        return PageRequest.of(
            page == null ? 0 : Math.max(0, page),
            size == null ? DEFAULT_SIZE : Math.min(MAX_SIZE, Math.max(1, size)));
    }
}
