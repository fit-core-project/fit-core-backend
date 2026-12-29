package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.OwnerLinkIdentities.Identity;
import com.fitcore.api.domain.trainer.account.OwnerLinkStore.Social;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.Gender;
import com.fitcore.api.domain.user.enums.UserRole;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 설정에 적힌 카카오 로그인만 예전에 따로 만들어진 본인의 빈 google/naver 계정에서 소셜 로그인을 옮겨 올 수 있다.
 * 역할이나 권한은 바꾸지 않으며, 이메일은 비교하지 않는다. 옮기고 남은 계정과 데이터는 그대로 둔다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OwnerLinkService {
    private final OwnerLinkIdentities identities;
    private final OwnerLinkTickets tickets;
    private final OwnerLinkStore store;
    private final AccountAccessStore accounts;
    private final MasterIdentity masterIdentity;
    private final UserRepository userRepository;

    /** @param marker 세션에 두는 값. 티켓으로는 쓸 수 없다. */
    public record Opened(String provider, String marker) {
    }

    /** 지금 옮겨 올 수 있는 제공자. 설정에 적힌 카카오 로그인이 아니면 항상 비어 있다. */
    @Transactional(readOnly = true)
    public List<String> providers(Authentication authentication) {
        Identity owner = identities.owner().orElse(null);
        PrincipalDetails login = login(authentication);
        if (!namesOwner(owner, login) || !accounts.find(owner.userId()).filter(AccountSnapshot::active).isPresent()) {
            return List.of();
        }
        List<Social> ownerSocials = store.findSocials(owner.userId());
        if (!loggedInWith(ownerSocials, owner, login)) {
            return List.of();
        }
        return OwnerLinkIdentities.CANDIDATE_PROVIDERS.stream()
            .filter(provider -> identities.candidate(provider)
                .filter(candidate -> movable(ownerSocials, candidate, accounts.find(candidate.userId()).orElse(null),
                    store.findSocials(candidate.userId())))
                .isPresent())
            .toList();
    }

    @Transactional(readOnly = true)
    public String start(Authentication authentication, String provider) {
        PrincipalDetails login = requireOwnerLogin(authentication);
        String userId = login.getUser().getUserId();
        identities.candidate(provider).orElseThrow(AccountAccessException::denied);
        AccountSnapshot owner = accounts.find(userId).filter(AccountSnapshot::active)
            .orElseThrow(AccountAccessException::denied);
        if (!loggedInWith(store.findSocials(userId), identities.owner().orElseThrow(), login)) {
            throw AccountAccessException.denied();
        }
        if (!providers(authentication).contains(provider)) {
            throw AccountAccessException.invalidState();
        }
        return tickets.issue(provider, userId, owner.epoch(), login.getSocialAccountId());
    }

    /** 티켓을 가진 브라우저가 소셜 로그인을 시작한다. 티켓은 다시 열 수 없다. */
    public Opened open(String ticket) {
        OwnerLinkTickets.Ticket opened = tickets.open(ticket);
        return new Opened(opened.provider(), opened.id());
    }

    /** 소셜 제공자가 방금 확인한 계정이 설정에 적힌 계정과 정확히 같은지. 여기서는 아무것도 옮기지 않는다. */
    public boolean verify(String marker, String provider, String subject) {
        boolean sameIdentity = identities.candidate(provider)
            .filter(candidate -> candidate.subject().equals(subject)).isPresent();
        return tickets.verify(marker, provider, sameIdentity);
    }

    /** 확인이 끝난 소셜 로그인을 옮긴다. 조건은 두 계정을 잠근 뒤 처음부터 다시 확인한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void confirm(Authentication authentication, String provider, String rawTicket) {
        PrincipalDetails login = requireOwnerLogin(authentication);
        Identity owner = identities.owner().orElseThrow(AccountAccessException::denied);
        Identity candidate = identities.candidate(provider).orElseThrow(AccountAccessException::denied);
        OwnerLinkTickets.Ticket ticket =
            tickets.take(rawTicket, provider, owner.userId(), login.getSocialAccountId());

        // 다른 모듈과 같은 순서(ID 순)로 사용자 행을 잠근 다음 소셜 행을 잠근다.
        Map<String, AccountSnapshot> locked = new HashMap<>();
        Stream.of(owner.userId(), candidate.userId()).sorted().forEach(userId ->
            PtSessionLocks.acquire(() -> accounts.lock(userId)).ifPresent(account -> locked.put(userId, account)));
        AccountSnapshot target = locked.get(owner.userId());
        AccountSnapshot source = locked.get(candidate.userId());
        List<Social> targetSocials = store.lockSocials(owner.userId());
        List<Social> sourceSocials = store.lockSocials(candidate.userId());

        if (target == null || !target.active() || target.epoch() != ticket.epoch()
            || !loggedInWith(targetSocials, owner, login)
            || !movable(targetSocials, candidate, source, sourceSocials)
            || !store.move(sourceSocials.getFirst(), owner.userId())) {
            throw AccountAccessException.invalidState();
        }
        // 로그인 수단이 없어진 예전 계정만 끝낸다. 카카오 계정은 권한이 그대로라 epoch 를 올리지 않는다.
        // 올리면 epoch 로 묶인 트레이너 연결과 공유가 끊긴다.
        store.invalidate(source);
        log.info("event=owner_link_confirmed provider={}", provider);
    }

    private PrincipalDetails requireOwnerLogin(Authentication authentication) {
        PrincipalDetails login = login(authentication);
        if (!namesOwner(identities.owner().orElse(null), login)) {
            throw AccountAccessException.denied();
        }
        return login;
    }

    private static PrincipalDetails login(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
            && authentication.getPrincipal() instanceof PrincipalDetails details
            && details.getUser() != null && details.getSocialAccountId() != null ? details : null;
    }

    private static boolean namesOwner(Identity owner, PrincipalDetails login) {
        return owner != null && login != null && owner.userId().equals(login.getUser().getUserId());
    }

    /** 같은 사용자라도 설정에 적힌 카카오 계정으로 한 로그인이어야 한다. */
    private static boolean loggedInWith(List<Social> socials, Identity owner, PrincipalDetails login) {
        return socials.stream().anyMatch(social -> social.is(owner) && social.id().equals(login.getSocialAccountId()));
    }

    private boolean movable(
        List<Social> ownerSocials, Identity candidate, AccountSnapshot source, List<Social> sourceSocials) {
        // 사용자를 고정하지 않는 관리자 설정의 식별자를 옮기면 다음 로그인 때 다른 계정이 관리자가 된다.
        boolean carriesAdmin = !masterIdentity.userBound()
            && masterIdentity.matches(candidate.provider(), candidate.subject());
        return !carriesAdmin
            && ownerSocials.stream().noneMatch(social -> candidate.provider().equals(social.provider()))
            && source != null && source.active() && source.role() == AccountRole.MEMBER
            && sourceSocials.size() == 1 && sourceSocials.getFirst().is(candidate)
            && userRepository.findById(candidate.userId()).filter(OwnerLinkService::untouched).isPresent()
            && !store.hasRecords(candidate.userId());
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
