package com.fitcore.api.infrastructure.oauth.service;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Locale;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.email.EmailAddress;
import com.fitcore.api.global.auth.email.SocialSignupSession;
import com.fitcore.api.global.auth.email.SocialSignups;
import com.fitcore.api.global.auth.invitation.SignupInvitationException;
import com.fitcore.api.global.common.util.NetworkUtil;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;
import com.fitcore.api.infrastructure.oauth.userinfo.OAuth2UserInfo;
import com.fitcore.api.infrastructure.oauth.userinfo.OAuth2UserInfoFactory;

@Service
@RequiredArgsConstructor
public class CustomOAuth2UserService extends DefaultOAuth2UserService {
    private final HttpServletRequest request;
    private final UserRepository userRepository;
    private final SocialAccountRepository socialAccountRepository;
    private final MasterBootstrapService masterBootstrapService;
    private OwnerLinkService ownerLinks;
    private SocialSignups socialSignups;

    @Autowired
    void setOwnerLinks(OwnerLinkService ownerLinks) {
        this.ownerLinks = ownerLinks;
    }

    @Autowired
    void setSocialSignups(SocialSignups socialSignups) {
        this.socialSignups = socialSignups;
    }

    @Override
    @Transactional
    public OAuth2User loadUser(OAuth2UserRequest userRequest) throws OAuth2AuthenticationException {
        // 이후 단계가 실패해도 다음 로그인에 남지 않도록 연결 확인과 초대 가입 표시를 가장 먼저 꺼내 지운다.
        Optional<String> ownerLink = OwnerLinkSession.consume(request);
        Optional<String> invitedSignup = SocialSignupSession.consume(request);

        OAuth2User oAuth2User = fetchOAuth2User(userRequest);
        String provider = userRequest.getClientRegistration().getRegistrationId();
        OAuth2UserInfo userInfo = OAuth2UserInfoFactory.get(provider, oAuth2User.getAttributes());
        String providerId = userInfo.getProviderId(); // 이게 고유 ID입니다.
        // KakaoUserInfo 는 id 가 없으면 문자열 "null" 을 돌려준다. 여러 사람이 한 계정으로 묶이지 않게 거부한다.
        if (providerId == null || providerId.isBlank() || "null".equals(providerId)) {
            throw new OAuth2AuthenticationException("invalid_identity");
        }

        if (ownerLink.isPresent()) {
            // [연결할 소셜 확인] 본인 확인만 한다. 가입·연결·관리자 부여·토큰 발급으로 이어지지 않는다.
            if (!ownerLinks.verify(ownerLink.get(), provider, providerId)) {
                throw new OAuth2AuthenticationException("owner_link_failed");
            }
            return new OwnerLinkSession.Proof();
        }

        String email = userInfo.getEmail();
        if (email == null) {
            throw new OAuth2AuthenticationException("이메일 정보를 불러올 수 없습니다.");
        }

        String clientIp = NetworkUtil.getClientIp(request);
        Optional<SocialAccountEntity> registered = findSocialAccount(provider, providerId);
        // 이메일은 본인 확인 수단이 아니다. 같은 이메일의 계정이 있으면 원래 로그인으로 들어가 직접 연결해야 한다.
        if (registered.isEmpty() && (userRepository.findByEmail(email).isPresent() || hasEmailLogin(email))) {
            throw new OAuth2AuthenticationException("explicit_link_required");
        }
        SocialAccountEntity socialAccount = registered.orElseGet(
            () -> signUpInvited(invitedSignup, userInfo, email, provider, providerId, clientIp));
        UserProfileEntity user = socialAccount.getUser();
        user.setUpdatedIp(clientIp);

        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new OAuth2AuthenticationException("inactive_account");
        }
        masterBootstrapService.onVerifiedLogin(socialAccount);
        return new PrincipalDetails(user, oAuth2User.getAttributes(), socialAccount.getId());
    }

    /** 소셜 제공자에서 사용자 정보를 받아 온다. 테스트에서 외부 호출을 대체할 수 있게 분리했다. */
    protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
        return super.loadUser(userRequest);
    }

    /** DB collation 이 대소문자를 구분하지 않아도 고유 ID가 정확히 같은 계정만 인정한다. */
    private Optional<SocialAccountEntity> findSocialAccount(String provider, String providerId) {
        return socialAccountRepository.findByProviderAndProviderId(provider, providerId)
            .filter(account -> account.getProviderId().equals(providerId));
    }

    /** 다른 주소로 가입한 계정에 이 주소의 이메일 로그인이 연결돼 있는지. */
    private boolean hasEmailLogin(String email) {
        return EmailAddress.normalize(email)
            .flatMap(address -> findSocialAccount(OwnerLinkService.EMAIL, address)).isPresent();
    }

    /**
     * 초대 코드로 시작한 로그인만 새 회원이 된다. 초대는 같은 트랜잭션에서 쓰므로 거절되면 회원도 남지 않는다.
     * 설정된 소유자만 예외다. 데이터를 초기화한 뒤에는 소유자를 초대해 줄 사람이 없다.
     */
    private SocialAccountEntity signUpInvited(Optional<String> invitedSignup, OAuth2UserInfo userInfo, String email,
        String provider, String providerId, String ip) {
        if (masterBootstrapService.isMasterIdentity(provider, providerId)) {
            return signUp(userInfo, email, provider, providerId, ip);
        }
        try {
            String invitation = socialSignups.redeem(invitedSignup, provider);
            SocialAccountEntity created = signUp(userInfo, email, provider, providerId, ip);
            socialSignups.claim(invitation, created.getUser().getUserId());
            return created;
        } catch (SignupInvitationException e) {
            throw new OAuth2AuthenticationException(new OAuth2Error(e.getCode().toLowerCase(Locale.ROOT)), e);
        } catch (ConcurrencyFailureException e) {
            throw new OAuth2AuthenticationException(new OAuth2Error("signup_failed"), e);
        }
    }

    /** 새 일반 회원과 소셜 계정을 함께 만든다. */
    private SocialAccountEntity signUp(
        OAuth2UserInfo userInfo, String email, String provider, String providerId, String ip) {
        UserProfileEntity newUser = UserProfileEntity.builder()
            .email(email)
            .name(userInfo.getName())
            .profileImageUrl(userInfo.getImageUrl())
            .status(UserStatus.ACTIVE)
            .build();
        newUser.setCreatedIp(ip);
        newUser.setUpdatedIp(ip);

        SocialAccountEntity newSocial = SocialAccountEntity.builder()
            .provider(provider)
            .providerId(providerId)
            .user(newUser)
            .build();
        newSocial.setCreatedIp(ip);
        newSocial.setUpdatedIp(ip);
        try {
            userRepository.save(newUser);
            return socialAccountRepository.saveAndFlush(newSocial);
        } catch (DataIntegrityViolationException e) {
            // 동시에 온 첫 로그인이 먼저 가입했다. 이 요청은 모두 되돌리고, 다시 로그인하면 그 계정으로 들어간다.
            throw new OAuth2AuthenticationException(new OAuth2Error("signup_failed"), e);
        }
    }
}
