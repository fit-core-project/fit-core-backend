package com.fitcore.api.domain.trainer.link;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.exception.BusinessException;

/** fit.trainer.enabled is deliberately not set: the default must be off. Uses the real security filter chain. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerLinkGateTest {
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerLinkRepository linkRepository;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private ObjectProvider<TrainerAccess> accessProvider;
    @MockitoBean
    private TrainerAccess access;
    @MockitoBean
    private TrainerMemberships memberships;

    @Test
    void endpointsDoNotExistByDefaultAndStillRequireLogin() throws Exception {
        String token = tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user()), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);

        mockMvc.perform(get("/api/trainer/links")).andExpect(status().isUnauthorized());
        for (String path : List.of("/api/trainer/links", "/api/trainer/invites")) {
            mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
                .andExpect(status().isNotFound());
        }
        mockMvc.perform(post("/api/trainer/invites/preview").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"x\"}"))
            .andExpect(status().isNotFound());
    }

    @Test
    void storedLinksAreInertWhileTheFeatureIsOff() {
        when(access.activeTrainer(anyString())).thenReturn(true);
        when(access.activeMember(anyString())).thenReturn(true);
        when(access.epoch(anyString())).thenReturn(1L);
        when(memberships.approved(anyString())).thenReturn(true);
        TrainerLinkEntity link = linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(user().getUserId()).memberId(user().getUserId()).trainerEpoch(1).memberEpoch(1)
            .createdAt(LocalDateTime.of(2026, 12, 28, 0, 0)).build());

        assertThat(links.active(link.getId())).isFalse();
        assertThat(links.activeLinkIds(link.getMemberId())).isEmpty();
        assertThatThrownBy(() -> links.memberId(link.getId())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> links.trainerId(link.getId())).isInstanceOf(BusinessException.class);

        // Only "true" opens the API, so nothing else may open the links either.
        for (String value : List.of("", "false", "1", "on", "yes")) {
            assertThat(new TrainerLinks(linkRepository, accessProvider, memberships, value).active(link.getId()))
                .as(value).isFalse();
        }
        TrainerLinks open = new TrainerLinks(linkRepository, accessProvider, memberships, "true");
        assertThat(open.active(link.getId())).isTrue();

        // The switch alone is not enough: without the trainer's approval an open row stays inactive.
        when(memberships.approved(link.getId())).thenReturn(false);
        assertThat(open.active(link.getId())).isFalse();
        assertThat(open.activeLinkIds(link.getMemberId())).isEmpty();
    }

    private UserProfileEntity user() {
        return users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build());
    }
}
