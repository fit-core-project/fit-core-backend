package com.fitcore.api.acceptance;

import java.time.LocalDateTime;
import java.util.List;

import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "fit.trainer.analytics-enabled=true")
class TrainerPrivacyJourneyTest extends TrainerApprovalSupport {
    @Autowired JdbcTemplate jdbc;
    @Autowired WithdrawnUserDataPurger purger;

    private String seedConsentedCorrection(Actor user) throws Exception {
        for (ConsentPurpose purpose : ConsentPurpose.values()) {
            user.call(put("/api/trainer/privacy/consents/{purpose}", purpose)
                .contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
                    .put("version", purpose.version()).put("confirmed", true).toString()))
                .andExpect(status().isOk());
        }
        String key = jdbc.queryForObject("SELECT subject_key FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND purpose = 'QUALITY' AND granted = 1", String.class, user.id);
        jdbc.update("INSERT INTO trainer_privacy_corrections (subject_key, occurred_on, feature, correction_type)"
            + " VALUES (?, ?, 'ROUTINE', 'SET_COUNT_CHANGED')", key, today());
        return key;
    }

    private void assertRevoked(Actor user, String key) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections"
            + " WHERE subject_key = ?", Integer.class, key)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND (granted = 1 OR subject_key IS NOT NULL)", Integer.class, user.id)).isZero();
    }

    @Test
    void withdrawalErasesOnlyThisMembersQualityDataBeforeTheResponse() throws Exception {
        String mine = seedConsentedCorrection(member);
        String theirs = seedConsentedCorrection(otherMember);
        member.call(delete("/api/profile/me")).andExpect(status().isNoContent());
        assertRevoked(member, mine);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consent_audit WHERE user_id = ?",
            Integer.class, member.id)).isPositive();
        purger.purgeUser(member.id, LocalDateTime.of(2100, 1, 1, 0, 0));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consent_audit WHERE user_id = ?",
            Integer.class, member.id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents WHERE user_id = ?",
            Integer.class, member.id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections"
            + " WHERE subject_key = ?", Integer.class, theirs)).isOne();
    }

    @Test
    void suspensionClearsCorrectionsImmediatelyAndRestorationDoesNotReviveConsentOrOldLogin() throws Exception {
        String mine = seedConsentedCorrection(member);
        for (String action : List.of("suspend", "restore")) {
            owner.call(submit("/api/admin/accounts/" + member.id + "/" + action,
                json.createObjectNode().put("reasonCode", "OWNER_REQUEST"))).andExpect(status().isOk());
            member.call(get(ME)).andExpect(status().isUnauthorized());
            assertRevoked(member, mine);
        }
    }
}
