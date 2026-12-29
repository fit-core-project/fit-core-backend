package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.context.ActiveProfiles;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/** 소유자 관리자 식별자가 연결·해제로 다른 계정에 넘어가거나 떨어져 나가는 길이 없는지 확인한다. */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + OwnerLinkMasterGuardTest.ANCHOR
})
@ActiveProfiles("test")
class OwnerLinkMasterGuardTest {
    static final String ANCHOR = "Synthetic-Owner-Anchor";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private OwnerLinkService ownerLinks;

    @BeforeEach
    void removeAnchor() {
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", ANCHOR);
    }

    @Test
    void unregisteredAnchorIsNeverAttachedToAnAccount() {
        String user = newUser();
        Authentication login = login(user, attach(user, "google", user));

        assertRejected(() -> link(login, "kakao", ANCHOR), "LINK_CONFLICT");
        assertThat(socialCount(user)).isEqualTo(1);
    }

    /** 관리자 승격 전(MEMBER)이라 비어 보이는 계정이어도 소유자 식별자는 옮기지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"MEMBER", "ADMIN"})
    void anchorStaysOnItsAccount(String ownerRole) {
        String empty = newUser();
        String populated = newUser();
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", populated, populated);
        String owner = newUser();
        attach(owner, "kakao", ANCHOR);
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", ownerRole, owner);

        Authentication emptyLogin = login(empty, attach(empty, "google", empty));
        Authentication populatedLogin = login(populated, attach(populated, "naver", populated));
        assertRejected(() -> link(emptyLogin, "kakao", ANCHOR), "REVERSE_REQUIRED");
        assertRejected(() -> link(populatedLogin, "kakao", ANCHOR), "LINK_CONFLICT");
        assertThat(ownerOf(ANCHOR)).isEqualTo(owner);
    }

    @Test
    void ownerLinksAndUnlinksOtherLoginsButKeepsTheAnchorAndRole() {
        String owner = newUser();
        String anchorId = attach(owner, "kakao", ANCHOR);
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", owner);
        Authentication anchorLogin = login(owner, anchorId);

        link(anchorLogin, "google", "g-" + owner);
        link(anchorLogin, "naver", "n-" + owner);
        assertThat(ownerLinks.providers(anchorLogin))
            .isEqualTo(new OwnerLinkService.Providers(List.of(), "kakao", List.of("google", "kakao", "naver"), true));

        // 다른 로그인으로 들어와도 소유자 식별자는 해제할 수 없다.
        Authentication googleLogin = login(owner, socialId("g-" + owner));
        assertRejected(() -> ownerLinks.unlink(googleLogin, "kakao"), "UNLINK_FORBIDDEN");
        assertRejected(() -> ownerLinks.unlink(anchorLogin, "kakao"), "UNLINK_FORBIDDEN");
        assertThatCode(() -> ownerLinks.unlink(googleLogin, "naver")).doesNotThrowAnyException();

        assertThat(ownerOf(ANCHOR)).isEqualTo(owner);
        assertThat(jdbc.queryForObject("SELECT CONCAT(role, account_role, access_epoch) FROM user_profiles"
            + " WHERE user_id = ?", String.class, owner)).isEqualTo("ROLE_USERADMIN0");
    }

    /** 제공자 확인까지 끝난 상태를 만들고 확정한다. 실제 OAuth 콜백은 OwnerLinkFlowTest 가 다룬다. */
    private void link(Authentication login, String provider, String subject) {
        String ticket = ownerLinks.start(login, provider);
        assertThat(ownerLinks.verify(ownerLinks.open(ticket).marker(), provider, subject)).isTrue();
        ownerLinks.confirm(login, provider, ticket);
    }

    private static void assertRejected(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(OwnerLinkException.class,
            e -> assertThat(e.getCode()).isEqualTo(code));
    }

    private Authentication login(String userId, String socialAccountId) {
        return new UsernamePasswordAuthenticationToken(new PrincipalDetails(
            userRepository.findById(userId).orElseThrow(), Map.of(), socialAccountId) {
            @Override
            public boolean hasFreshLogin() {
                return true;
            }
        }, null, List.of());
    }

    private String newUser() {
        return userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("synthetic").build()).getUserId();
    }

    private String attach(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    private int socialCount(String userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM social_accounts WHERE user_id = ?", Integer.class, userId);
    }

    private String socialId(String subject) {
        return jdbc.queryForObject("SELECT id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }

    private String ownerOf(String subject) {
        return jdbc.queryForObject("SELECT user_id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }
}
