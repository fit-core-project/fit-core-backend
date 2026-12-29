package com.fitcore.api.domain.weight.trainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 트레이너 기능이 꺼진 기본 설정. 다른 모듈이 부르는 빈은 있고, 모두 막히지만 끄는 일은 된다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightPrescriptionDisabledTest {
    private static final String OFF = "{\"enabled\":false,\"trainerId\":null}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private WeightPrescriptionService prescriptions;

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void aStoredPermissionOpensNothingAndCanStillBeTurnedOff() throws Exception {
        String member = user("MEMBER");
        String trainer = user("TRAINER");
        storePermission(member, trainer);

        assertThat(call(member, get("/api/weight/sharing")).getContentAsString()).isEqualTo(OFF);
        assertThat(call(member, get("/api/weight/prescriptions")).getContentAsString()).isEqualTo("[]");
        assertThat(call(trainer, get("/api/weight/members/" + member + "/prescriptions")).getStatus()).isEqualTo(404);
        SecurityContextHolder.getContext().setAuthentication(login(member));
        assertThat(prescriptions.current("47")).isEmpty();
        SecurityContextHolder.getContext().setAuthentication(login(trainer));
        assertThatThrownBy(() -> prescriptions.requireTrainerRead(member)).isInstanceOf(ResponseStatusException.class);
        SecurityContextHolder.clearContext();

        assertThat(call(member, put("/api/weight/sharing").content("{\"enabled\":true}")).getStatus()).isEqualTo(404);
        assertThat(stored(member)).isEqualTo(1);
        MockHttpServletResponse off = call(member, put("/api/weight/sharing").content("{\"enabled\":false}"));
        assertThat(off.getStatus()).isEqualTo(200);
        assertThat(off.getContentAsString()).isEqualTo(OFF);
        assertThat(stored(member)).isZero();
    }

    private int stored(String member) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM weight_trainer_permissions WHERE member_id = ?",
            Integer.class, member);
        return count == null ? 0 : count;
    }

    private void storePermission(String member, String trainer) {
        String link = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.of(2026, 12, 29, 0, 0);
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " VALUES (?, ?, ?, 0, 0, ?)", link, trainer, member, now);
        String permission = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_trainer_permissions (member_id, permission_id, trainer_id, link_id,"
            + " share_consent_id, granted_at) VALUES (?, ?, ?, ?, ?, ?)", member, permission, trainer, link,
            UUID.randomUUID().toString(), now);
        jdbc.update("INSERT INTO weight_trainer_prescriptions (permission_id, exercise_id, weight_kg, updated_at)"
            + " VALUES (?, '47', 60, ?)", permission, now);
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build())
            .getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private MockHttpServletResponse call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.createToken(login(actor), null)))
            .andReturn().getResponse();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return response;
    }

    private UsernamePasswordAuthenticationToken login(String actor) {
        return new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(actor).orElseThrow()), null, List.of());
    }
}
