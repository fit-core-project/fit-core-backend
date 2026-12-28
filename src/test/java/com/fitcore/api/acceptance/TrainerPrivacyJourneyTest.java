package com.fitcore.api.acceptance;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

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
    @Autowired RoutineDraftRepository drafts;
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
    void qualityOptOutStopsCollectionButKeepsRoutineFinalizationAndTheOtherMembersData() throws Exception {
        String mine = seedConsentedCorrection(member);
        String theirs = seedConsentedCorrection(otherMember);
        confirmEditedDraft(member);
        awaitReplacement(mine);

        member.call(delete("/api/trainer/privacy/consents/QUALITY")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND granted = 1 AND purpose IN ('SERVICE', 'SENSITIVE')",
            Integer.class, member.id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND purpose = 'QUALITY' AND granted = 0 AND subject_key IS NULL",
            Integer.class, member.id)).isOne();
        confirmEditedDraft(member);
        confirmEditedDraft(otherMember);
        // 다른 회원의 저장은 같은 단일 작업 큐에서 철회한 회원의 저장보다 뒤에 처리된다.
        awaitReplacement(theirs);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections"
            + " WHERE subject_key = ?", Integer.class, mine)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections"
            + " WHERE subject_key = ?", Integer.class, theirs)).isEqualTo(2);
    }

    private void confirmEditedDraft(Actor user) throws Exception {
        RoutineBlock block = new RoutineBlock();
        block.setExerciseId("30");
        AiRoutineResponse response = new AiRoutineResponse();
        response.setRoutineBlocks(List.of(block));
        var draft = drafts.saveAndFlush(RoutineDraftEntity.builder()
            .userId(user.id).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).adapterRequestSnapshot(Map.of("synthetic", true))
            .responsePayloadSnapshot(response).rationaleSummary(List.of()).build());
        String savedId = finalizeRoutine(user, draft.getId());
        user.call(get(FINAL, savedId)).andExpect(status().isOk());
    }

    private void awaitReplacement(String key) throws InterruptedException {
        for (int retry = 0; retry < 100; retry++) {
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections"
                + " WHERE subject_key = ? AND correction_type = 'EXERCISE_REPLACED'", Integer.class, key);
            if (Integer.valueOf(1).equals(count)) return;
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for the consented synthetic edit");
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
