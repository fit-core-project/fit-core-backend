package com.fitcore.api.domain.trainer;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/** Complete a synthetic link fixture with the matching V20 approval. Legacy links alone are inactive. */
public final class ApprovedLinkFixture {
    private ApprovedLinkFixture() {}

    public static void approve(JdbcTemplate jdbc, String linkId) {
        jdbc.update("""
            INSERT INTO trainer_memberships
                (application_id, trainer_id, member_id, trainer_epoch, member_epoch, status,
                 code_hash, link_id, created_at, approved_at)
            SELECT ?, trainer_id, member_id, trainer_epoch, member_epoch, 'ACTIVE', ?, link_id, created_at, created_at
            FROM trainer_links WHERE link_id = ?
            """, UUID.randomUUID().toString(), UUID.randomUUID().toString().replace("-", "").repeat(2), linkId);
    }
}
