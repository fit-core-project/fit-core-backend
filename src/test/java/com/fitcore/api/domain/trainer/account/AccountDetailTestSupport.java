package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 실제 보안 필터 체인과 H2 를 쓰는 계정 상세 테스트의 공통 준비. 소유자 설정은 켜 두고 모든 식별자는 합성 값이다. */
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
    "app.trainer.master.subject=" + AccountDetailTestSupport.MASTER_SUBJECT,
    "app.trainer.applications-enabled=true"
})
abstract class AccountDetailTestSupport {
    static final String MASTER_SUBJECT = "synthetic-master-account-detail";
    static final String REASON = "{\"reasonCode\":\"OTHER\"}";
    static final LocalDateTime LINKED_AT = LocalDateTime.of(2026, 12, 1, 3, 4, 5);

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    com.fitcore.api.domain.trainer.privacy.PrivacyConsentService privacy;
    @Autowired
    TokenProvider tokenProvider;
    @Autowired
    UserRepository userRepository;
    @Autowired
    SocialAccountRepository socialAccountRepository;
    @Autowired
    MasterBootstrapService masterBootstrapService;
    @Autowired
    TrainerAccess trainerAccess;
    @Autowired
    TrainerLinkRepository linkRepository;

    Login master;
    String masterToken;
    private final ObjectMapper json = new ObjectMapper();

    record Login(String userId, String socialAccountId) {
    }

    @BeforeEach
    void signInMaster() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'google' AND provider_id = ?", MASTER_SUBJECT);
        master = newLogin("google", MASTER_SUBJECT);
        masterBootstrapService.onVerifiedLogin(
            socialAccountRepository.findById(master.socialAccountId()).orElseThrow());
        masterToken = token(master);
    }

    Login newMember() {
        return newLogin("kakao", "k-" + UUID.randomUUID());
    }

    /** 실제 신청과 승인을 거친다. */
    Login newTrainer() throws Exception {
        Login applicant = newMember();
        write("/api/trainer-applications",
            "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true}", token(applicant))
            .andExpect(status().isCreated());
        Long applicationId = jdbc.queryForObject(
            "SELECT MAX(application_id) FROM trainer_applications WHERE user_id = ?", Long.class, applicant.userId());
        write("/api/admin/trainer-applications/" + applicationId + "/approve", "{\"reasonCode\":\"OTHER\",\"maxMembers\":10}", masterToken)
            .andExpect(status().isOk());
        assertThat(trainerAccess.activeTrainer(applicant.userId())).isTrue();
        return applicant;
    }

    /** 지금의 양쪽 epoch 로 연결한다. */
    String link(Login trainer, Login member) {
        var service = com.fitcore.api.domain.trainer.privacy.ConsentPurpose.SERVICE;
        privacy.grant(member.userId(), service, service.version());
        String id = linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(trainer.userId())
            .memberId(member.userId())
            .trainerEpoch(trainerAccess.epoch(trainer.userId()))
            .memberEpoch(trainerAccess.epoch(member.userId()))
            .createdAt(LINKED_AT)
            .build()).getId();
        com.fitcore.api.domain.trainer.ApprovedLinkFixture.approve(jdbc, id);
        return id;
    }

    String attachIdentity(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    String token(Login login) {
        return token(login, login.socialAccountId());
    }

    String token(Login login, String socialAccountId) {
        return tokenProvider.createToken(signedIn(login, socialAccountId), null);
    }

    UsernamePasswordAuthenticationToken signedIn(Login login, String socialAccountId) {
        UserProfileEntity user = userRepository.findById(login.userId()).orElseThrow();
        return new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), socialAccountId), null, List.of());
    }

    static String path(String accountId) {
        return "/api/admin/accounts/" + accountId;
    }

    ResultActions read(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token));
    }

    ResultActions write(String path, String body, String token) throws Exception {
        return mockMvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 소유자 관리자가 본 상세. */
    JsonNode detail(Login account) throws Exception {
        return json.readTree(read(path(account.userId()), masterToken).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
    }

    private Login newLogin(String provider, String subject) {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .name("SECRET-real-name")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build());
        return new Login(user.getUserId(), attachIdentity(user.getUserId(), provider, subject));
    }
}
