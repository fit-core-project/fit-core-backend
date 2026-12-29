package com.fitcore.api.domain.trainer;

import static org.assertj.core.api.Assertions.assertThat;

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

    /**
     * An approved link of a member who had several trainers before V38. The API no longer makes a second one, but the rows
     * that exist are kept and must go on working. The member's SERVICE consent has to be there already.
     */
    public static String earlierTrainer(JdbcTemplate jdbc, String trainerId, String memberId) {
        String linkId = UUID.randomUUID().toString();
        assertThat(jdbc.update("""
            INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)
            SELECT ?, t.user_id, m.user_id, t.access_epoch, m.access_epoch, '2026-12-01 00:00:00'
            FROM user_profiles t CROSS JOIN user_profiles m WHERE t.user_id = ? AND m.user_id = ?
            """, linkId, trainerId, memberId)).isOne();
        approve(jdbc, linkId);
        return linkId;
    }
}
