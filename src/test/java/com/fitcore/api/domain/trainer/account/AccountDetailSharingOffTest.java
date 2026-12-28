package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import com.fasterxml.jackson.databind.JsonNode;

/** 공유 기능을 끈 설치. 연결은 보이고 저장된 공유는 세지 않는다. */
@SpringBootTest(properties = "fit.trainer.enabled=true")
class AccountDetailSharingOffTest extends AccountDetailTestSupport {

    @Test
    void linksAreShownAndStoredSharesCountAsZero() throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        String linkId = link(trainer, member);
        String consentId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_share_consents (consent_id, link_id, active_link_id, member_id, trainer_id,"
                + " member_epoch, trainer_epoch, sensitive_epoch, notice_version, granted_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'v', ?)",
            consentId, linkId, linkId, member.userId(), trainer.userId(),
            trainerAccess.epoch(member.userId()), trainerAccess.epoch(trainer.userId()), LINKED_AT);
        jdbc.update("INSERT INTO trainer_shares (share_id, consent_id, link_id, item_type, item_id, content_hash,"
                + " approved_at, expires_at) VALUES (?, ?, ?, 'DIET', ?, ?, ?, ?)",
            UUID.randomUUID().toString(), consentId, linkId, UUID.randomUUID().toString(), "0".repeat(64),
            LINKED_AT, LocalDateTime.of(2100, 1, 1, 0, 0));

        JsonNode detail = detail(member);
        assertThat(detail.get("activeLinkCount").asInt()).isEqualTo(1);
        assertThat(detail.get("links").get(0).get("linkId").asText()).isEqualTo(linkId);
        assertThat(detail.get("links").get(0).get("activeShareCount").asInt()).isZero();
    }
}
