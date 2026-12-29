package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;

/** 새 표가 생기면 초기화가 지울지 남길지 정해야 한다. 정하지 않으면 여기서 실패한다. */
@SpringBootTest
@ActiveProfiles("test")
class SandboxResetCoverageTest {
    /** 지워지는 표의 FK 로 함께 지워진다. */
    private static final Set<String> CHILDREN = Set.of(
        "trainer_shares", "trainer_privacy_corrections", "trainer_coaching_schedule_days",
        "weight_feedback", "weight_trainer_prescriptions", "trainer_coach_metric_grants",
        "trainer_sandbox_coach_fixture", "trainer_desk_series", "trainer_desk_series_lessons",
        "trainer_desk_deliveries", "trainer_desk_notes");
    /** 초기화가 절대 지우지 않는다. */
    private static final Set<String> KEPT = Set.of(
        // 계정과 로그인, 관리 이력
        "user_profiles", "social_accounts", "login_sessions", "account_audit_logs",
        // 합성 계정은 초대를 만들거나 쓸 수 없어 지울 행이 없다 (InvitationIntegrationTest).
        "invitations", "invitation_qr_signups",
        // 소유자가 실제 계정에 준 권한. 합성 계정은 로그인할 수 없어 여기에 행이 생기지 않는다.
        "delegation_invites", "delegation_grants", "delegation_mfa", "delegation_audit", "auth_login_states",
        "email_credentials", "email_challenges",
        // 실제 AI 사용량과 금액
        "ai_request_limits", "ai_budget_lock", "ai_budget_cycles", "ai_budget_reservations", "ai_dispatch_claims",
        // 실제 트레이너의 크레딧. 합성 계정의 행은 생기지 않는다.
        "trainer_credit_accounts", "trainer_credit_adjustments", "trainer_credit_charges",
        // 사용자를 가리키지 않는 집계와 기준 자료
        "trainer_privacy_ai_daily", "trainer_privacy_ai_contributors", "trainer_privacy_reports",
        "weight_feedback_weekly", "exercise_tier", "flyway_schema_history", "research_reports", "operations_evidence",
        // 합성 계정은 연구에 동의할 수 없어 행이 생기지 않는다(ResearchConsentApiTest)
        "research_consents");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private WithdrawnUserDataPurger purger;

    @Test
    void everyTableIsEitherResetOrKnowinglyKept() {
        Set<String> cleared = new HashSet<>(purger.deleteRecords(UUID.randomUUID().toString()).keySet());
        cleared.addAll(OwnerSandboxStore.CASCADING_RECORDS.stream().map(Map.Entry::getKey).toList());
        cleared.addAll(CHILDREN);
        assertThat(cleared).doesNotContainAnyElementsOf(KEPT);

        Set<String> known = new HashSet<>(cleared);
        known.addAll(KEPT);
        List<String> tables = jdbc.queryForList("SELECT LOWER(table_name) FROM information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE'", String.class);
        assertThat(tables).containsExactlyInAnyOrderElementsOf(known);
        assertThat(jdbc.queryForList("SELECT DISTINCT LOWER(child.table_name)"
            + " FROM information_schema.referential_constraints r"
            + " JOIN information_schema.table_constraints child ON child.constraint_name = r.constraint_name"
            + " WHERE r.delete_rule = 'CASCADE'", String.class)).containsAll(CHILDREN);
    }
}
