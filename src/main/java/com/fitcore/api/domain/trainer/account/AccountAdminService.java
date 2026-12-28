package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;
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
import com.fitcore.api.domain.trainer.account.AccountViews.AdminApplicationResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminApprovalRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAuditLogResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminCapacityRequest;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 소유자 관리자의 계정 관리. 모든 메서드가 먼저 requireAdmin 을 확인한다.
 * 회원의 운동·식단·신체 기록을 조회하는 기능은 두지 않는다.
 */
@Service
@RequiredArgsConstructor
public class AccountAdminService {
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;
    private static final int MAX_MEMBERS = 10_000;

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
                page.getPageSize(), page.getOffset()),
            page,
            accounts.countSearch(request.queryType(), query, request.role(), request.status()));
    }

    @Transactional(readOnly = true)
    public Page<AdminApplicationResponse> listApplications(
        String actorId, TrainerApplicationStatus status, Integer pageNumber, Integer size) {
        trainerAccess.requireAdmin(actorId);
        if (status == TrainerApplicationStatus.NONE) {
            throw AccountAccessException.badRequest("조회할 수 없는 신청 상태입니다.");
        }
        PageRequest page = page(pageNumber, size);
        List<TrainerApplicationStore.Row> rows = applications.list(status, page.getPageSize(), page.getOffset());
        List<String> userIds = rows.stream().map(TrainerApplicationStore.Row::userId).distinct().toList();
        Map<String, AdminAccountSummary> summaries = accounts.findSummaries(userIds);
        Map<String, List<String>> providers = accounts.findLinkedProviders(userIds);
        return new PageImpl<>(
            rows.stream().map(row -> new AdminApplicationResponse(
                row.toResponse(), summaries.get(row.userId()), providers.getOrDefault(row.userId(), List.of()))).toList(),
            page, applications.count(status));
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
     * 승인은 기존 로그인을 끊지 않는다. 역할은 매 요청 DB 에서 읽으므로 바로 적용된다.
     * 정원도 같은 트랜잭션에서 정하며, 정원 설정이 거부되면 승인 전체가 취소된다.
     * 이미 승인된 신청을 다시 승인해도 정원은 바뀌지 않는다. 변경은 changeCapacity 로만 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActionResponse approve(String actorId, long applicationId, AdminApprovalRequest request) {
        trainerAccess.requireAdmin(actorId);
        int maxMembers = memberLimit(request.maxMembers());
        AdminReasonCode reasonCode = request.reasonCode();
        TrainerApplicationStore.Row application = applications.find(applicationId)
            .orElseThrow(AccountAccessException::applicationNotFound);
        if (application.userId().equals(actorId)) {
            throw AccountAccessException.selfAction();
        }
        AccountSnapshot before = accounts.lock(application.userId()).orElseThrow(AccountAccessException::invalidState);
        if (application.status() == TrainerApplicationStatus.APPROVED) {
            return response(before, false);
        }
        if (!before.active() || before.role() != AccountRole.MEMBER
            || !applications.decide(applicationId, TrainerApplicationStatus.APPROVED, reasonCode)) {
            throw AccountAccessException.invalidState();
        }
        AdminActionResponse approved = change(actorId, before, AccountRole.TRAINER, before.status(), false,
            AccountAuditAction.APPLICATION_APPROVED, reasonCode);
        // 역할을 바꾼 뒤에 호출해야 대상이 트레이너인지 확인하는 쪽에서 새 역할이 보인다.
        memberships.setCapacity(actorId, before.userId(), maxMembers);
        return approved;
    }

    /** 정지된 트레이너의 정원도 볼 수 있다. 정원을 정한 적이 없으면 maxMembers 는 null 이다. */
    @Transactional(readOnly = true)
    public Capacity capacity(String actorId, String accountId) {
        trainerAccess.requireAdmin(actorId);
        AccountSnapshot account = accounts.find(accountId).orElseThrow(AccountAccessException::accountNotFound);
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

    /** 신청 뒤 탈퇴한 사용자의 신청도 거절해 목록에서 정리할 수 있다. */
    @Transactional
    public AdminActionResponse reject(String actorId, long applicationId, AdminReasonCode reasonCode) {
        trainerAccess.requireAdmin(actorId);
        TrainerApplicationStore.Row application = applications.find(applicationId)
            .orElseThrow(AccountAccessException::applicationNotFound);
        Optional<AccountSnapshot> account = accounts.lock(application.userId());
        boolean changed = application.status() != TrainerApplicationStatus.REJECTED;
        if (changed) {
            if (!applications.decide(applicationId, TrainerApplicationStatus.REJECTED, reasonCode)) {
                throw AccountAccessException.invalidState();
            }
            audit.record(actorId, application.userId(), AccountAuditAction.APPLICATION_REJECTED, reasonCode,
                TrainerApplicationStatus.PENDING.name(), TrainerApplicationStatus.REJECTED.name(), null);
        }
        return account.map(snapshot -> response(snapshot, changed))
            .orElseGet(() -> new AdminActionResponse(application.userId(), null, null, null, changed));
    }

    @Transactional
    public AdminActionResponse revokeTrainer(String actorId, String accountId, AdminReasonCode reasonCode) {
        AccountSnapshot before = lockTarget(actorId, accountId);
        if (before.role() != AccountRole.TRAINER) {
            return response(before, false);
        }
        applications.revokeApproved(before.userId(), reasonCode);
        return change(actorId, before, AccountRole.MEMBER, before.status(), true,
            AccountAuditAction.TRAINER_REVOKED, reasonCode);
    }

    @Transactional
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
     * 트레이너 자격은 restoreTrainer 를 명시한 경우에만 유지한다.
     */
    @Transactional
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
        if (role == AccountRole.TRAINER && !restoreTrainer) {
            applications.revokeApproved(before.userId(), reasonCode);
            role = AccountRole.MEMBER;
        }
        return change(actorId, before, role, UserStatus.ACTIVE, true, AccountAuditAction.ACCOUNT_RESTORED, reasonCode);
    }

    private AccountSnapshot lockTarget(String actorId, String accountId) {
        trainerAccess.requireAdmin(actorId);
        if (actorId.equals(accountId)) {
            throw AccountAccessException.selfAction();
        }
        AccountSnapshot target = accounts.lock(accountId).orElseThrow(AccountAccessException::accountNotFound);
        if (target.role() == AccountRole.ADMIN) {
            throw AccountAccessException.invalidState();
        }
        return target;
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
