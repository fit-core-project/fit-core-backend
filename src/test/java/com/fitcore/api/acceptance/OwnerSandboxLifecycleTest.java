package com.fitcore.api.acceptance;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** With the trainer feature flag at its default (off): the sandbox works, does not turn the feature on, and ends with its owner. */
@TestPropertySource(properties = {"app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + OwnerSandboxLifecycleTest.SUBJECT})
class OwnerSandboxLifecycleTest extends TrainerJourneySupport {
    static final String SUBJECT = "synthetic-owner-trainer-off";
    private static final String SANDBOX = "/api/v1/admin/sandbox";

    @Autowired MasterBootstrapService bootstrap;
    @Autowired WithdrawnUserDataPurger purger;
    @Autowired JdbcTemplate jdbc;

    private Actor verified;

    @BeforeEach
    void signInOwner() throws Exception {
        jdbc.update("UPDATE user_profiles SET email = CONCAT('former+', user_id) WHERE email = ?", SUBJECT + "@fitcore.test");
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", SUBJECT);
        register("operator", SUBJECT);
        var login = socialAccounts.findByProviderAndProviderId("kakao", SUBJECT).orElseThrow();
        bootstrap.onVerifiedLogin(login);
        verified = new Actor(users.findById(login.getUser().getUserId()).orElseThrow(), login.getId());
        verified.call(post(SANDBOX)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
    }

    @Test
    void theSandboxWorksWithoutTheTrainerFeature() throws Exception {
        verified.call(post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true}"))
            .andExpect(status().isOk());
        verified.call(get("/api/profile/me").header(SandboxFilter.HEADER, "MEMBER_1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.nickname").value("샌드박스 회원 1"));
        verified.call(get("/api/trainer/links").header(SandboxFilter.HEADER, "MEMBER_1")).andExpect(status().isNotFound());
    }

    @Test
    void purgingAWithdrawnOwnerRetiresTheirSandboxAndNobodyElse() throws Exception {
        LocalDateTime cutoff = LocalDateTime.of(2001, 2, 1, 0, 0);
        List<String> personas = jdbc.queryForList("SELECT user_id FROM user_profiles WHERE sandbox_owner_id = ?",
            String.class, verified.id);
        assertThat(personas).hasSize(11);
        // Not yet due: nothing happens to the sandbox.
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?", cutoff.plusDays(1), verified.id);
        assertThat(purger.purgeUser(verified.id, cutoff)).isEmpty();
        assertThat(purger.findExpiredUserIds(cutoff, 100)).isEmpty();

        jdbc.update("UPDATE user_profiles SET deleted_at = ? WHERE user_id = ?", cutoff.minusDays(1), verified.id);
        assertThat(purger.purgeUser(verified.id, cutoff)).containsEntry("sandbox_accounts", 11);
        assertThat(purger.findExpiredUserIds(cutoff, 100)).containsExactlyInAnyOrderElementsOf(personas);
        for (String persona : personas) {
            assertThat(purger.purgeUser(persona, cutoff)).containsEntry("user_profiles", 1);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles WHERE sandbox_owner_id = ? OR user_id = ?",
            Integer.class, verified.id, verified.id)).isZero();
        assertThat(purger.purgeUser(UUID.randomUUID().toString(), cutoff)).isEmpty();
        for (Actor real : List.of(member, otherMember, trainer)) {
            real.call(get("/api/profile/me")).andExpect(status().isOk());
        }
    }
}
