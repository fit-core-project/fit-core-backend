package com.fitcore.api.acceptance;

import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The coach helper's optional sharing between the synthetic accounts of one owner, driven through the owner's login. */
@TestPropertySource(properties = "fit.trainer.help.enabled=true")
class OwnerSandboxMetricGrantTest extends SandboxJourneySupport {
    private static final Grant NONE = new Grant(false, false, "");
    private static final String SHARING = "/api/trainer/help/sharing/{linkId}";

    @Autowired CoachMetricGrants grants;

    @Test
    void aSandboxMemberGrantsOnlyTheirOwnLinkToTheirOwnersTrainer() throws Exception {
        String link = onlyLink(first);
        first.call(get(SHARING, link)).andExpect(status().isOk()).andExpect(jsonPath("$.bodyTrend").value(false));
        first.call(save(link)).andExpect(status().isConflict());
        agreeToSensitive(first);

        first.call(save(link)).andExpect(status().isOk()).andExpect(jsonPath("$.bodyTrend").value(true))
            .andExpect(jsonPath("$.nutritionTargets").value(true)).andExpect(jsonPath("$.expiresAt").isNotEmpty());

        Grant grant = grants.lookup(coach.id, link);
        assertThat(grant).isEqualTo(new Grant(true, true, grant.revision()));
        assertThat(grant.revision()).isNotBlank();
        assertThat(grants.lookup(trainer.id, link)).isEqualTo(NONE);
        assertThat(grants.lookup(owner.id, link)).isEqualTo(NONE);
        assertThat(grants.lookup(coach.id, onlyLink(second))).isEqualTo(NONE);

        // Without the header the owner is an administrator, not this member.
        owner.call(get(SHARING, link)).andExpect(status().isForbidden());
        owner.call(save(link)).andExpect(status().isForbidden());
        coach.call(save(link)).andExpect(status().isForbidden());
        second.call(save(link)).andExpect(status().isNotFound());
        member.call(save(link)).andExpect(status().isNotFound());
        first.callWithOwnToken(get(SHARING, link)).andExpect(status().isUnauthorized());
        assertThat(grants.lookup(coach.id, link)).isEqualTo(grant);
    }

    @Test
    void resettingRemovesTheGrantAndTheNewLinkStartsOff() throws Exception {
        String old = grantedLink();
        reset().andExpect(status().isOk());

        assertThat(grants.lookup(coach.id, old)).isEqualTo(NONE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coach_metric_grants WHERE link_id = ?",
            Integer.class, old)).isZero();
        first.call(get(SHARING, old)).andExpect(status().isNotFound());

        String renewed = onlyLink(first);
        assertThat(renewed).isNotEqualTo(old);
        agreeToSensitive(first);
        assertThat(grants.lookup(coach.id, renewed)).isEqualTo(NONE);
        first.call(get(SHARING, renewed)).andExpect(status().isOk()).andExpect(jsonPath("$.bodyTrend").value(false))
            .andExpect(jsonPath("$.nutritionTargets").value(false)).andExpect(jsonPath("$.expiresAt").isEmpty());
    }

    /** The synthetic accounts do not change with their owner, so the owner's own generation is checked as well. */
    @Test
    void anOwnerWhoLostAccessClosesTheGrantAndReturningDoesNotReviveIt() throws Exception {
        String link = grantedLink();
        String change = "UPDATE user_profiles SET status = ?, access_epoch = access_epoch + 1 WHERE user_id = ?";

        jdbc.update(change, "BANNED", owner.id);
        assertThat(grants.lookup(coach.id, link)).isEqualTo(NONE);
        jdbc.update(change, "ACTIVE", owner.id);
        assertThat(grants.lookup(coach.id, link)).isEqualTo(NONE);
    }

    /** Even a row written past every other check does not let a grant cross the sandbox boundary. */
    @Test
    void aGrantNeverCrossesTheSandboxBoundary() throws Exception {
        String link = grantedLink();
        String mine = "UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?";

        jdbc.update(mine, null, null, coach.id);
        assertThat(grants.lookup(coach.id, link)).isEqualTo(NONE);
        jdbc.update(mine, otherMember.id, "TRAINER", coach.id);
        assertThat(grants.lookup(coach.id, link)).isEqualTo(NONE);
        jdbc.update(mine, owner.id, "TRAINER", coach.id);
        assertThat(grants.lookup(coach.id, link).bodyTrend()).isTrue();
    }

    @Test
    void realAccountsStillWorkBesideTheSandbox() throws Exception {
        String sandbox = grantedLink();
        String link = connect(trainer, member);
        agreeToSensitive(member);
        member.call(save(link)).andExpect(status().isOk());

        assertThat(grants.lookup(trainer.id, link).bodyTrend()).isTrue();
        assertThat(grants.lookup(coach.id, link)).isEqualTo(NONE);
        reset().andExpect(status().isOk());
        assertThat(grants.lookup(trainer.id, link).bodyTrend()).isTrue();
        assertThat(grants.lookup(coach.id, sandbox)).isEqualTo(NONE);
    }

    private String grantedLink() throws Exception {
        String link = onlyLink(first);
        agreeToSensitive(first);
        first.call(save(link)).andExpect(status().isOk());
        assertThat(grants.lookup(coach.id, link).bodyTrend()).isTrue();
        return link;
    }

    private void agreeToSensitive(Actor actor) throws Exception {
        actor.call(put("/api/trainer/privacy/consents/SENSITIVE").contentType(MediaType.APPLICATION_JSON)
            .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(ConsentPurpose.SENSITIVE.version())))
            .andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder save(String link) {
        return put(SHARING, link).contentType(MediaType.APPLICATION_JSON)
            .content("{\"version\":\"2026-12-29.1\",\"bodyTrend\":true,\"nutritionTargets\":true}");
    }
}
