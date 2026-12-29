package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.util.Optional;
import java.util.function.Predicate;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

/**
 * 트레이너 기능의 권한 판단. 요청이나 토큰에 적힌 역할은 보지 않고 호출할 때마다 DB 를 읽는다.
 *
 * <p>연결·초대·공유는 만들 때 양쪽의 epoch 를 저장하고, 매 요청 역할과 sameEpoch 를 함께 확인한다.
 * 정지·취소·복구마다 epoch 가 오르므로 한 번 어긋난 연결은 다시 유효해지지 않는다.
 * epoch 를 먼저 읽고 require 를 나중에 호출해야 그 사이의 변경이 안전한 쪽(무효)으로 처리된다.
 *
 * <p>관리자는 소유자 한 명과 소유자가 직접 위임한 관리자뿐이다. 역할은 소유자만 바꿀 수 있다.
 * 소유자만은 역할이 ADMIN 인 채로 트레이너로도 일한다. 연결, 정원, 동의, 공유는 다른 트레이너와 똑같이 확인한다.
 */
@Component
@RequiredArgsConstructor
public class TrainerAccess {
    /** 없거나 탈퇴한 사용자의 epoch. 저장하면 안 되는 값이며 sameEpoch 는 항상 false 를 준다. */
    public static final long NO_EPOCH = -1L;

    private final AccountAccessStore accounts;
    private final AccountAuditStore audit;
    private final MasterIdentity masterIdentity;

    public void requireTrainer(String userId) {
        if (!activeTrainer(userId)) {
            throw AccountAccessException.denied();
        }
    }

    public void requireMember(String userId) {
        if (!activeMember(userId)) {
            throw AccountAccessException.denied();
        }
    }

    /** 현재 로그인한 본인이 소유자이거나 위임받은 관리자인지 확인한다. 로그인 문맥이 없거나 다른 사용자면 거부한다. */
    public void requireAdmin(String userId) {
        requireCurrentLogin(userId, this::activeAdmin);
    }

    /** 현재 로그인한 본인이 소유자인지 확인한다. 위임받은 관리자는 거부한다. */
    public void requireOwner(String userId) {
        requireCurrentLogin(userId, this::activeOwner);
    }

    /** 활성 TRAINER 이거나 {@link #ownerTrainerId} 의 소유자. 위임받은 관리자와 개별 권한(V41)만 있는 계정은 아니다. */
    public boolean activeTrainer(String userId) {
        return activeAccount(userId, AccountRole.TRAINER).isPresent()
            || userId != null && ownerTrainerId().filter(userId::equals).isPresent();
    }

    public boolean activeMember(String userId) {
        return activeAccount(userId, AccountRole.MEMBER).isPresent();
    }

    /**
     * 소유자 또는 소유자가 직접 위임한 관리자의 로그인인지. 기존 ROLE_ADMIN 이나 account_role 값만으로는 통과하지 않는다.
     * 소유자를 확인할 수 없으면 위임도 모두 멈춘다.
     */
    public boolean activeAdmin(Authentication authentication) {
        return adminLogin(authentication)
            .filter(admin -> ownsMasterIdentity(admin.userId()) || delegatedAdmin(admin))
            .isPresent();
    }

    /**
     * 소유자의 로그인인지. 설정된 카카오 계정이 지금 이 사용자에게 연결돼 있어야 한다.
     * 명시적으로 연결한 google·naver 로그인도 같은 권한을 갖고, 연결이 끊기면 바로 잃는다.
     */
    public boolean activeOwner(Authentication authentication) {
        return adminLogin(authentication).filter(admin -> ownsMasterIdentity(admin.userId())).isPresent();
    }

    /** 로그인에 쓴 소셜 계정이 지금도 이 사용자의 것인지. 역할이나 상태는 보지 않으며 모든 토큰 인증에서 확인한다. */
    public boolean linkedLogin(String userId, String socialAccountId) {
        return userId != null && socialAccountId != null && accounts.hasSocialAccount(userId, socialAccountId);
    }

    /** 이 로그인으로 만든 이 사용자의 세션이 살아 있는지. 세션을 만든 적이 없으면 비어 있다. 모든 토큰 인증에서 확인한다. */
    public Optional<Boolean> loginSessionActive(String userId, String loginId) {
        return accounts.loginSessionActive(userId, loginId);
    }

    /**
     * 지금의 소유자가 직접 준 ADMIN 이 그 뒤로 바뀌지 않았는지. 소유자 본인에게는 false 다.
     * 정지·복구·역할 변경은 모두 epoch 를 올리고 이력을 남기므로, 한 번 끝난 위임은 역할 값만 되돌려도 살아나지 않는다.
     */
    boolean delegatedAdmin(AccountSnapshot account) {
        return account.active() && account.role() == AccountRole.ADMIN
            && masterUserId()
                .filter(ownerId -> activeAccount(ownerId, AccountRole.ADMIN).isPresent())
                .filter(ownerId -> audit.lastChangeGrantedAdmin(ownerId, account))
                .isPresent();
    }

    /** 설정된 카카오 계정이 지금 이 사용자에게 연결돼 있는지. 역할이나 상태는 보지 않으며 설정이 꺼져 있으면 항상 false. */
    boolean ownsMasterIdentity(String userId) {
        return masterUserId().filter(ownerId -> ownerId.equals(userId)).isPresent();
    }

    /** 설정된 카카오 계정이 지금 연결된 사용자. 역할이나 상태는 보지 않는다. */
    Optional<String> masterUserId() {
        return masterIdentity.subject()
            .flatMap(subject -> accounts.findSocialIdentity(MasterIdentity.PROVIDER, subject))
            .map(AccountAccessStore.SocialIdentity::userId);
    }

    /**
     * 지금 트레이너로도 일할 수 있는 소유자. 설정된 카카오 계정이 연결된 활성 ADMIN 한 명뿐이며, ADMIN 이라는 역할 값만으로는
     * 나오지 않는다. 소유자가 보낸 요청이면 그 로그인도 activeOwner 와 같이 확인한다. 회원의 요청이나 예약 작업에서는 계정만 본다.
     *
     * <p>역할을 SQL 로 확인하는 곳은 이 ID 의 ADMIN 만 TRAINER 와 같게 본다. 결과를 저장해 두지 말고 조회할 때마다 부른다.
     */
    public Optional<String> ownerTrainerId() {
        return masterUserId()
            .filter(ownerId -> activeAccount(ownerId, AccountRole.ADMIN).isPresent())
            .filter(ownerId -> !unverifiedLoginOf(ownerId));
    }

    /** 역할이나 상태가 바뀔 때마다 증가한다. 없거나 탈퇴한 사용자는 NO_EPOCH. */
    public long epoch(String userId) {
        return userId == null ? NO_EPOCH : accounts.find(userId).map(AccountSnapshot::epoch).orElse(NO_EPOCH);
    }

    /**
     * 저장해 둔 epoch 가 아직 유효한지. 값을 직접 비교하면 탈퇴자의 -1 끼리 같아질 수 있으므로 이 메서드를 쓴다.
     * 없거나 탈퇴·정지된 사용자와 음수 값은 항상 false.
     */
    public boolean sameEpoch(String userId, long storedEpoch) {
        return userId != null && storedEpoch >= 0 && accounts.find(userId)
            .filter(account -> account.active() && account.epoch() == storedEpoch)
            .isPresent();
    }

    /** 한쪽만 소유자 샌드박스의 합성 계정이거나 서로 다른 샌드박스인지. 이런 두 계정은 어떤 방법으로도 이어지면 안 된다. */
    public boolean separatedBySandbox(String userId, String otherId) {
        return !accounts.sandboxOwner(userId).equals(accounts.sandboxOwner(otherId));
    }

    /**
     * 이 트레이너로 지금 요청을 처리하면 안 되는지. 실제 계정은 샌드박스가 아닌 요청에서만, 합성 트레이너는 소유자가 자기
     * 샌드박스에서 바로 그 계정을 고른 요청에서만 쓸 수 있다. 합성 계정의 보통 로그인, 다른 소유자의 계정, 초기화 전에 시작한
     * 요청, 그 사이 소유자 권한을 잃은 요청은 모두 true 다. 역할과 연결은 보지 않으므로 requireTrainer 와 함께 쓴다.
     */
    public boolean outsideOwnSandbox(String trainerId) {
        Optional<String> ownerId = accounts.sandboxOwner(trainerId);
        SandboxPrincipal sandbox = SandboxPrincipal.current();
        if (sandbox == null) {
            return ownerId.isPresent();
        }
        return !sandbox.ownedTrainer()
            || !sandbox.getUser().getUserId().equals(trainerId)
            || !ownerId.equals(Optional.of(sandbox.getOwnerId()))
            || !sameEpoch(trainerId, sandbox.getUser().getAccessEpoch())
            || !ownsMasterIdentity(sandbox.getOwnerId())
            || activeAccount(sandbox.getOwnerId(), AccountRole.ADMIN).isEmpty();
    }

    /**
     * 지금 확인된 소유자가 자기 샌드박스의 합성 트레이너를 골라 보낸 요청이고, userId 가 바로 그 트레이너인지. 본인 AI 한도를
     * 적용하지 않는 근거라 부를 때마다 DB 로 다시 확인한다. 실제 트레이너, 합성 회원, 합성 계정의 보통 로그인은 모두 false 다.
     */
    public boolean ownSandboxTrainer(String userId) {
        return SandboxPrincipal.active() && !outsideOwnSandbox(userId) && activeTrainer(userId);
    }

    /**
     * ownSandboxTrainer 와 같은 확인을 합성 회원 열에게 한다. 본인 AI 한도에만 쓴다. 트레이너 기능을 여는 outsideOwnSandbox 는
     * 합성 회원에게 여전히 true 이며, 이 메서드로 대신하면 안 된다.
     */
    public boolean ownSandboxMember(String userId) {
        SandboxPrincipal sandbox = SandboxPrincipal.current();
        return sandbox != null && sandbox.ownedMember()
            && sandbox.getUser().getUserId().equals(userId)
            && accounts.sandboxOwner(userId).equals(Optional.of(sandbox.getOwnerId()))
            && sameEpoch(userId, sandbox.getUser().getAccessEpoch())
            && activeSandboxOwner()
            && activeMember(userId);
    }

    /** 이 샌드박스 요청을 보낸 사람이 지금도 확인된 소유자인지. 요청을 시작한 뒤 권한을 잃었거나 샌드박스 요청이 아니면 false. */
    public boolean activeSandboxOwner() {
        SandboxPrincipal sandbox = SandboxPrincipal.current();
        return sandbox != null && ownsMasterIdentity(sandbox.getOwnerId())
            && activeAccount(sandbox.getOwnerId(), AccountRole.ADMIN).isPresent();
    }

    private static void requireCurrentLogin(String userId, Predicate<Authentication> privilege) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (userId == null || !privilege.test(authentication)
            || !(authentication.getPrincipal() instanceof PrincipalDetails details)
            || !userId.equals(details.getUser().getUserId())) {
            throw AccountAccessException.denied();
        }
    }

    /** 이 관리자가 보낸 요청인데 어느 소셜 로그인인지 확인되지 않는지. 다른 사람의 요청이거나 로그인 문맥이 없으면 false. */
    private boolean unverifiedLoginOf(String adminId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof PrincipalDetails details
            && details.getUser() != null && adminId.equals(details.getUser().getUserId())
            && adminLogin(authentication).isEmpty();
    }

    /** 활성 ADMIN 계정의 로그인이고, 이번 로그인에 쓴 소셜 계정이 지금도 이 계정의 것일 때만 돌려준다. 이것만으로는 권한이 없다. */
    private Optional<AccountSnapshot> adminLogin(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
            || !(authentication.getPrincipal() instanceof PrincipalDetails details)
            || details.getUser() == null || details.getSocialAccountId() == null) {
            return Optional.empty();
        }
        String userId = details.getUser().getUserId();
        return activeAccount(userId, AccountRole.ADMIN)
            .filter(admin -> accounts.hasSocialAccount(userId, details.getSocialAccountId()));
    }

    private Optional<AccountSnapshot> activeAccount(String userId, AccountRole role) {
        return userId == null ? Optional.empty()
            : accounts.find(userId).filter(account -> account.active() && account.role() == role);
    }
}
