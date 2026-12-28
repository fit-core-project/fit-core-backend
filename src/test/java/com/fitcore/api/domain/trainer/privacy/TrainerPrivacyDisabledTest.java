package com.fitcore.api.domain.trainer.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/** 플래그를 켜지 않은 기본 상태. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerPrivacyDisabledTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private TrainerConsent trainerConsent;
    @Autowired
    private PrivacyConsentService consentService;
    @Autowired
    private AiQualityHook hook;
    @Autowired
    private QualityReportService reportService;
    @MockitoBean
    private PrivacyAccess access;

    @Test
    void storedConsentHasNoEffectWhileTheFeatureIsOff() {
        String user = UUID.randomUUID().toString();
        when(access.activeMember(anyString())).thenReturn(true);
        consentService.grant(user, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        consentService.grant(user, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());

        assertThat(trainerConsent.serviceAllowed(user)).isFalse();
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(trainerConsent.sensitiveEpoch(user)).isEmpty();

        jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ?", user);
        jdbc.update("DELETE FROM trainer_privacy_consent_audit WHERE user_id = ?", user);
    }

    @Test
    void nothingIsCollectedOrReportedWhileTheFeatureIsOff() throws Exception {
        jdbc.update("DELETE FROM trainer_privacy_ai_daily");
        hook.recordCall(UUID.randomUUID().toString(), AiFeature.ROUTINE, GenerationStatus.success,
            StatusReasonCode.none, 10);
        Thread.sleep(300);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_ai_daily", Integer.class)).isZero();
        assertThat(reportService.createReport(LocalDate.of(2027, 1, 6))).isFalse();
    }

    @Test
    void endpointsDoNotExistWhileTheFeatureIsOff() throws Exception {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email("privacy-off-" + UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String token = "Bearer " + tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);
        for (String path : List.of("/api/trainer/privacy/consents", "/api/trainer/privacy/reports")) {
            mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, token)).andExpect(status().isNotFound());
        }
    }
}
