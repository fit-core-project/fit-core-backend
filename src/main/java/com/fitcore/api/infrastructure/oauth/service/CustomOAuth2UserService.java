package com.fitcore.api.infrastructure.oauth.service;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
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
import com.fitcore.api.global.common.util.NetworkUtil;
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;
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

    @Autowired
    void setOwnerLinks(OwnerLinkService ownerLinks) {
        this.ownerLinks = ownerLinks;
    }

    @Override
    @Transactional
    public OAuth2User loadUser(OAuth2UserRequest userRequest) throws OAuth2AuthenticationException {
        // 이후 단계가 실패해도 다음 로그인에 남지 않도록 연동 모드를 가장 먼저 꺼내 지운다.
        Optional<OAuthLinkSession.Link> link = OAuthLinkSession.consume(request.getSession());
        Optional<String> ownerLink = OwnerLinkSession.consume(request);

        OAuth2User oAuth2User = fetchOAuth2User(userRequest);
        String provider = userRequest.getClientRegistration().getRegistrationId();
        OAuth2UserInfo userInfo = OAuth2UserInfoFactory.get(provider, oAuth2User.getAttributes());
        if (ownerLink.isPresent()) {
            // [소유자 계정 통합 확인] 본인 확인만 한다. 가입·연동·관리자 부여·토큰 발급으로 이어지지 않는다.
            if (!ownerLinks.verify(ownerLink.get(), provider, userInfo.getProviderId())) {
                throw new OAuth2AuthenticationException("owner_link_failed");
            }
            return new OwnerLinkSession.Proof();
        }
        String email = userInfo.getEmail();
        String providerId = userInfo.getProviderId(); // 이게 고유 ID입니다.

        if (email == null) {
            throw new OAuth2AuthenticationException("이메일 정보를 불러올 수 없습니다.");
        }

        String clientIp = NetworkUtil.getClientIp(request);
        UserProfileEntity user;
        SocialAccountEntity socialAccount;

        if (link.isPresent()) {
            // [연동 모드]
            // 사용자 행을 먼저 잠가 읽어야 동시에 처리된 정지·권한 취소가 보인다.
            user = userRepository.findForUpdateByUserId(link.get().userId())
                .orElseThrow(() -> new OAuth2AuthenticationException("유저를 찾을 수 없습니다."));
            if (user.getStatus() != UserStatus.ACTIVE || user.getAccessEpoch() != link.get().epoch()) {
                throw new OAuth2AuthenticationException("link_session_expired");
            }
            request.setAttribute(OAuthLinkSession.MODE_ATTRIBUTE, "link");

            Optional<SocialAccountEntity> linked = findSocialAccount(provider, providerId);
            if (linked.isPresent()) {
                if (!linked.get().getUser().getUserId().equals(user.getUserId())) {
                    throw new OAuth2AuthenticationException("이미 다른 계정에 연동된 소셜입니다.");
                }
                socialAccount = linked.get();
            } else {
                // 소유자 관리자 식별자는 다른 계정에 연동하지 않는다.
                if (masterBootstrapService.isMasterIdentity(provider, providerId)) {
                    throw new OAuth2AuthenticationException("explicit_account_required");
                }
                // 연동 정보 저장
                socialAccount = saveSocialAccount(user, provider, providerId, clientIp);
            }
        } else {
            // [일반 로그인 모드]
            // 소셜 계정 고유 ID로 이미 등록된 계정이 있는지 먼저 확인
            Optional<SocialAccountEntity> registered = findSocialAccount(provider, providerId);
            if (registered.isPresent()) {
                // 이미 소셜 계정이 존재 -> 기존 유저 가져오기
                socialAccount = registered.get();
                user = socialAccount.getUser();
                user.setUpdatedIp(clientIp);
            } else {
                // 소셜 계정이 없음 -> 이메일로 기존 유저 확인
                Optional<UserProfileEntity> sameEmailUser = userRepository.findByEmail(email);
                if (sameEmailUser.isPresent()) {
                    user = sameEmailUser.get();
                    // 이메일 일치만으로 트레이너·관리자 계정이나 소유자 식별자를 연결하지 않는다.
                    if (!masterBootstrapService.mayLinkByEmail(user.getUserId(), provider, providerId)) {
                        throw new OAuth2AuthenticationException("explicit_link_required");
                    }
                    user.setUpdatedIp(clientIp);
                } else {
                    // 완전히 신규 유저 생성
                    UserProfileEntity newUser = UserProfileEntity.builder()
                        .email(email)
                        .name(userInfo.getName())
                        .profileImageUrl(userInfo.getImageUrl())
                        .status(UserStatus.ACTIVE)
                        .build();
                    newUser.setCreatedIp(clientIp);
                    newUser.setUpdatedIp(clientIp);
                    user = userRepository.save(newUser);
                }

                // 찾은 유저(또는 생성된 유저)와 소셜 계정 연결
                socialAccount = saveSocialAccount(user, provider, providerId, clientIp);
            }
        }

        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new OAuth2AuthenticationException("inactive_account");
        }
        if (link.isEmpty()) {
            masterBootstrapService.onVerifiedLogin(socialAccount);
        }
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

    private SocialAccountEntity saveSocialAccount(
        UserProfileEntity user, String provider, String providerId, String ip) {
        SocialAccountEntity newSocial = SocialAccountEntity.builder()
            .provider(provider)
            .providerId(providerId)
            .user(user)
            .build();
        newSocial.setCreatedIp(ip);
        newSocial.setUpdatedIp(ip);
        return socialAccountRepository.save(newSocial);
    }
}
