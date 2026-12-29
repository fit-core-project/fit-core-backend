package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.context.ActiveProfiles;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/** 계정 통합으로 다른 계정이 관리자가 되는 길이 없는지 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
class OwnerLinkMasterGuardTest {
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private OwnerLinkStore store;
    @Autowired
    private AccountAccessStore accounts;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private OwnerLinkService configuredService;

    @Test
    void masterSubjectThatFollowsTheLoginIsNotMovable() {
        String owner = newUser();
        String old = newUser();
        String kakao = attach(owner, "kakao", owner);
        attach(old, "google", old);
        Authentication login = new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(userRepository.findById(owner).orElseThrow(), Map.of(), kakao), null, java.util.List.of());
        OwnerLinkIdentities identities =
            new OwnerLinkIdentities("kakao:" + owner + ":" + owner + ",google:" + old + ":" + old);

        assertThat(service(identities, new MasterIdentity(false, "", "", "")).providers(login)).containsExactly("google");
        assertThat(service(identities, new MasterIdentity(true, "google", old, "")).providers(login)).isEmpty();
        // 사용자까지 고정한 설정은 옮겨도 다른 계정에 권한을 주지 않는다.
        assertThat(service(identities, new MasterIdentity(true, "", "", "google:" + old + ":" + old)).providers(login))
            .containsExactly("google");
        assertThat(configuredService.providers(login)).isEmpty(); // 기본값은 꺼짐
    }

    private OwnerLinkService service(OwnerLinkIdentities identities, MasterIdentity master) {
        return new OwnerLinkService(identities, new OwnerLinkTickets(), store, accounts, master, userRepository);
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
}
