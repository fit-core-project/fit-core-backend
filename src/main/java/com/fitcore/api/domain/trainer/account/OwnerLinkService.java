package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountAccessStore.SocialIdentity;
import com.fitcore.api.domain.trainer.account.OwnerLinkStore.Social;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.Gender;
import com.fitcore.api.domain.user.enums.UserRole;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 로그인한 본인이 다른 소셜 로그인을 자기 계정에 직접 연결하거나 해제한다.
 *
 * <p>연결할 소셜은 제공자가 방금 확인한 고유 ID로만 정하고 이메일은 비교하지 않는다. 역할·권한·기록은 옮기지 않는다.
 * 이미 가입된 소셜은 그 계정이 비어 있을 때만 옮겨 오며, 남은 계정과 데이터는 그대로 둔다.
 * 소유자 관리자 식별자(MasterBootstrapService)는 어느 방향으로도 옮기거나 해제하지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OwnerLinkService {
    /** 응답에 나가는 순서이기도 하다. */
    private static final List<String> PROVIDERS = List.of("google", "kakao", "naver");
    /** 이메일 로그인의 제공자 이름. 고유 ID 는 소문자로 바꾼 주소다. 메일로 확인하므로 소셜 티켓으로는 연결하지 않는다. */
    public static final String EMAIL = "email";

    private final OwnerLinkTickets tickets;
    private final OwnerLinkStore store;
    private final AccountAccessStore accounts;
    private final MasterBootstrapService master;
    private final UserRepository userRepository;
    private final TrainerAccess trainerAccess;

    /**
     * @param providers 아직 연결하지 않은 제공자
     * @param currentProvider 이번 로그인에 쓴 제공자. 예전 토큰처럼 알 수 없으면 null
     * @param linkedProviders 이미 연결한 제공자
     * @param owner 이번 로그인이 소유자의 로그인인지. 위임받은 관리자는 false
     */
    public record Providers(
        List<String> providers, String currentProvider, List<String> linkedProviders, boolean owner) {
    }

    /** 연결을 시작한 로그인. 확정할 때 같은 로그인인지, 그 사이 계정이 바뀌지 않았는지 확인하는 데 쓴다. */
    public record Requester(String userId, String socialAccountId, long epoch) {
    }

    /** @param marker 세션에 두는 값. 티켓으로는 쓸 수 없다. */
    public record Opened(String provider, String marker) {
    }

    @Transactional(readOnly = true)
    public Providers providers(Authentication authentication) {
        PrincipalDetails login = requireLogin(authentication);
        List<Social> socials = store.findSocials(requireActive(login).userId());
        return new Providers(
            PROVIDERS.stream().filter(provider -> !linked(socials, provider)).toList(),
            socials.stream().filter(social -> social.id().equals(login.getSocialAccountId()))
                .map(Social::provider).findFirst().orElse(null),
            PROVIDERS.stream().filter(provider -> linked(socials, provider)).toList(),
            trainerAccess.activeOwner(authentication));
    }

    @Transactional(readOnly = true)
    public String start(Authentication authentication, String provider) {
        PrincipalDetails login = requireFreshLogin(authentication);
        requireSupported(provider);
        Requester requester = requireLinkable(login, provider);
        return tickets.issue(provider, requester.userId(), requester.epoch(), requester.socialAccountId());
    }

    /** 티켓을 가진 브라우저가 소셜 로그인을 시작한다. 티켓은 다시 열 수 없다. */
    public Opened open(String ticket) {
        OwnerLinkTickets.Ticket opened = tickets.open(ticket);
        return new Opened(opened.provider(), opened.id());
    }

    /** 소셜 제공자가 방금 확인한 고유 ID를 티켓에 적어 둔다. 여기서는 아무것도 연결하지 않는다. */
    public boolean verify(String marker, String provider, String subject) {
        return tickets.verify(marker, provider, subject);
    }

    /** 확인이 끝난 소셜 로그인을 연결한다. 조건은 관련 계정을 잠근 뒤 처음부터 다시 확인한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void confirm(Authentication authentication, String provider, String rawTicket) {
        PrincipalDetails login = requireFreshLogin(authentication);
        requireSupported(provider);
        OwnerLinkTickets.Ticket ticket =
            tickets.take(rawTicket, provider, login.getUser().getUserId(), login.getSocialAccountId());
        link(login, provider, ticket.subject(), ticket.epoch());
    }

    /** 이 계정에 연결된 이메일 로그인의 주소. 없으면 비어 있다. */
    @Transactional(readOnly = true)
    public Optional<String> linkedEmail(Authentication authentication) {
        return store.findSocials(requireActive(requireLogin(authentication)).userId()).stream()
            .filter(social -> EMAIL.equals(social.provider())).map(Social::subject).findFirst();
    }

    /** 이메일 로그인을 연결할 수 있는 방금 한 로그인인지 확인한다. 이미 이메일 로그인이 있으면 거부한다. */
    @Transactional(readOnly = true)
    public Requester requireEmailLinkable(Authentication authentication) {
        return requireLinkable(requireFreshLogin(authentication), EMAIL);
    }

    /**
     * 메일함을 방금 확인한 주소를 소셜 로그인과 똑같은 조건으로 연결한다. 비밀번호는 부르는 쪽이 같은 트랜잭션에서 정한다.
     *
     * @param email 확인이 끝난 주소. 요청에서 받은 값을 그대로 넘기면 안 된다.
     * @param epoch 연결을 시작할 때의 계정 epoch
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void linkVerifiedEmail(Authentication authentication, String email, long epoch) {
        link(requireFreshLogin(authentication), EMAIL, email, epoch);
    }

    private Requester requireLinkable(PrincipalDetails login, String provider) {
        AccountSnapshot account = requireActive(login);
        List<Social> socials = store.findSocials(account.userId());
        requireLinkedLogin(socials, login);
        if (linked(socials, provider)) {
            throw AccountAccessException.invalidState();
        }
        return new Requester(account.userId(), login.getSocialAccountId(), account.epoch());
    }

    /** 지금 로그인과 연결할 로그인의 확인이 모두 끝난 다음 부른다. */
    private void link(PrincipalDetails login, String provider, String subject, long epoch) {
        String targetId = login.getUser().getUserId();
        String sourceId = accounts.findSocialIdentity(provider, subject).map(SocialIdentity::userId).orElse(null);

        // 다른 모듈과 같은 순서(ID 순)로 사용자 행을 잠근 다음 소셜 행을 잠근다.
        Map<String, AccountSnapshot> locked = new HashMap<>();
        Stream.of(targetId, sourceId).filter(Objects::nonNull).distinct().sorted().forEach(userId ->
            PtSessionLocks.acquire(() -> accounts.lock(userId)).ifPresent(account -> locked.put(userId, account)));
        AccountSnapshot target = locked.get(targetId);
        List<Social> targetSocials = store.lockSocials(targetId);

        if (target == null || !target.active() || target.epoch() != epoch) {
            throw AccountAccessException.invalidState();
        }
        requireLinkedLogin(targetSocials, login);
        if (linked(targetSocials, provider)) {
            throw AccountAccessException.invalidState();
        }

        if (sourceId == null) {
            attach(targetId, provider, subject);
        } else {
            move(target, targetSocials, locked.get(sourceId), store.lockSocials(sourceId), provider, subject);
        }
        log.info("event=social_link_confirmed provider={} moved={}", provider, sourceId != null);
    }

    /**
     * 지금 로그인에 쓴 소셜은 해제할 수 없으므로 로그인 수단이 하나도 남지 않는 일은 없다.
     * 권한이 바뀌는 것은 아니라 epoch 를 올리지 않는다. 해제한 로그인의 토큰은 소셜 계정 행이 없어진 것으로 구분한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unlink(Authentication authentication, String provider) {
        PrincipalDetails login = requireFreshLogin(authentication);
        requireSupported(provider);
        unlink(login, provider);
    }

    /** 이메일 로그인을 해제한다. 조건은 소셜 로그인과 같고 비밀번호 해시도 함께 지워진다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unlinkEmail(Authentication authentication) {
        unlink(requireFreshLogin(authentication), EMAIL);
    }

    private void unlink(PrincipalDetails login, String provider) {
        String userId = login.getUser().getUserId();
        PtSessionLocks.acquire(() -> accounts.lock(userId)).filter(AccountSnapshot::active)
            .orElseThrow(AccountAccessException::denied);
        List<Social> socials = store.lockSocials(userId);
        requireLinkedLogin(socials, login);

        List<Social> removed = socials.stream().filter(social -> provider.equals(social.provider())).toList();
        if (removed.isEmpty()) {
            throw AccountAccessException.invalidState();
        }
        if (removed.stream().anyMatch(social -> social.id().equals(login.getSocialAccountId()) || ownerAnchor(social))) {
            throw OwnerLinkException.unlinkForbidden();
        }
        removed.forEach(store::detach);
        log.info("event=social_link_removed provider={}", provider);
    }

    private void attach(String userId, String provider, String subject) {
        // 로그인만 하면 관리자가 되는 식별자이므로 본인이 확인했더라도 다른 계정에 붙이지 않는다.
        if (master.isMasterIdentity(provider, subject)) {
            throw OwnerLinkException.conflict();
        }
        try {
            store.attach(userId, provider, subject);
        } catch (DataIntegrityViolationException e) {
            throw OwnerLinkException.conflict(); // 확인하는 사이에 다른 계정에 먼저 등록됐다.
        }
    }

    private void move(AccountSnapshot target, List<Social> targetSocials,
        AccountSnapshot source, List<Social> sourceSocials, String provider, String subject) {
        Social social = sourceSocials.stream().filter(each -> each.is(provider, subject)).findFirst()
            .orElseThrow(AccountAccessException::invalidState); // 잠그기 전에 다른 계정으로 옮겨졌다.

        boolean targetEmpty = empty(target, targetSocials);
        boolean keepSource = !empty(source, sourceSocials)
            || targetEmpty && createdAt(source).isBefore(createdAt(target));
        if (keepSource) {
            // 반대로 연결할 수 있을 때만 그 계정으로 로그인하라고 안내한다.
            boolean reversible = targetEmpty && source != null && source.active()
                && !linked(sourceSocials, targetSocials.getFirst().provider());
            throw reversible ? OwnerLinkException.reverseRequired() : OwnerLinkException.conflict();
        }
        if (!store.move(social, target.userId())) {
            throw AccountAccessException.invalidState();
        }
        // 로그인 수단이 없어진 예전 계정만 끝낸다. 유지하는 계정은 권한이 그대로라 epoch 를 올리지 않는다.
        // 올리면 epoch 로 묶인 트레이너 연결과 공유가 끊긴다.
        store.invalidate(source);
    }

    /** 로그인을 떼어 내도 잃을 것이 없는 일반 회원 계정인지. 로그인이 둘 이상이면 남는 쪽이 있으므로 비어 있다고 보지 않는다. */
    private boolean empty(AccountSnapshot account, List<Social> socials) {
        return account != null && account.active() && account.role() == AccountRole.MEMBER
            && socials.size() == 1 && !ownerAnchor(socials.getFirst())
            && userRepository.findById(account.userId()).filter(OwnerLinkService::untouched).isPresent()
            && !store.hasRecords(account.userId());
    }

    private LocalDateTime createdAt(AccountSnapshot account) {
        return userRepository.findById(account.userId()).orElseThrow(AccountAccessException::invalidState).getCreatedAt();
    }

    private boolean ownerAnchor(Social social) {
        return master.isMasterIdentity(social.provider(), social.subject());
    }

    private static PrincipalDetails requireLogin(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
            || !(authentication.getPrincipal() instanceof PrincipalDetails login) || login.getUser() == null) {
            throw AccountAccessException.denied();
        }
        return login;
    }

    private static PrincipalDetails requireFreshLogin(Authentication authentication) {
        PrincipalDetails login = requireLogin(authentication);
        if (login.getSocialAccountId() == null || !login.hasFreshLogin()) {
            throw OwnerLinkException.reauthRequired();
        }
        return login;
    }

    /** 해제되거나 옮겨진 소셜로 만든 토큰은 만료 전이라도 쓸 수 없다. */
    private static void requireLinkedLogin(List<Social> socials, PrincipalDetails login) {
        if (socials.stream().noneMatch(social -> social.id().equals(login.getSocialAccountId()))) {
            throw OwnerLinkException.reauthRequired();
        }
    }

    private static void requireSupported(String provider) {
        if (!PROVIDERS.contains(provider)) {
            throw AccountAccessException.denied();
        }
    }

    private AccountSnapshot requireActive(PrincipalDetails login) {
        return accounts.find(login.getUser().getUserId()).filter(AccountSnapshot::active)
            .orElseThrow(AccountAccessException::denied);
    }

    private static boolean linked(List<Social> socials, String provider) {
        return socials.stream().anyMatch(social -> provider.equals(social.provider()));
    }

    /** 가입할 때 들어가는 기본값 말고는 아무것도 입력하지 않은 프로필인지. */
    private static boolean untouched(UserProfileEntity user) {
        return user.getRole() == UserRole.ROLE_USER
            && Objects.equals(user.getProfileVersion(), 1)
            && user.getEffectiveTimeAvailable() == UserProfileEntity.DEFAULT_TIME_AVAILABLE
            && user.getEffectiveTrainingDaysPerWeek() == UserProfileEntity.DEFAULT_TRAINING_DAYS_PER_WEEK
            && user.getEffectiveGoalType() == UserProfileEntity.DEFAULT_GOAL_TYPE
            && (user.getGender() == null || user.getGender() == Gender.NONE)
            && Stream.of(user.getNickname(), user.getBirthDate(), user.getNotes(), user.getSplitType(),
                user.getSplitLabel(), user.getExperienceLevel(), user.getBodyWeightKg(), user.getBodyFatPct())
                .allMatch(Objects::isNull)
            && Stream.<Collection<?>>of(user.getAvailableDays(), user.getEquipmentAccess(),
                user.getUnpreferredExerciseIds(), user.getPreferredExerciseIds(), user.getPainAreas(), user.getDoms(),
                user.getStrengthBaseline(), user.getBodyCompositionSnapshot())
                .allMatch(values -> values == null || values.isEmpty());
    }
}
