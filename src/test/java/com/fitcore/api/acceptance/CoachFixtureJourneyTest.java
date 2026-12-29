package com.fitcore.api.acceptance;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The signed owner token is used only to request sandbox creation and its seed.
 * All answers go through the same short-lived trainer login and HTTP route as the UI. */
@TestPropertySource(properties = {
    "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.help.planner-enabled=false", "fit.trainer.sharing-sweep-ms=86400000"})
class CoachFixtureJourneyTest extends SandboxJourneySupport {
    static final String SEED = SANDBOX + "/seed";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** A Tuesday. Never later than the real date: CoachNutritionFixture compares it with the system clock. */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 29);
    private static final Clock NOW = Clock.fixed(TODAY.atTime(15, 0).atZone(KST).toInstant(), KST);
    /** The seed and every answer below read the date from these. By name, as some of the classes are package-private. */
    private static final List<String> CLOCKS = List.of("ownerSandboxSeedService", "coachPtFixture", "ptSessionService",
        "coachRosterTools", "coachHealthTools", "coachRankingTools", "coachInquiryService");

    @Autowired ApplicationContext context;
    private final Map<String, Object> realClocks = new HashMap<>();

    @Override
    boolean switchesAccount() {
        return true;
    }

    @BeforeEach
    void freezeClocks() {
        for (String bean : CLOCKS) {
            realClocks.put(bean, ReflectionTestUtils.getField(context.getBean(bean), "clock"));
            setClock(bean, NOW);
        }
    }

    /** The context is shared with other tests. */
    @AfterEach
    void restoreClocks() {
        realClocks.forEach(this::setClock);
    }

    private void setClock(String bean, Object clock) {
        ReflectionTestUtils.setField(context.getBean(bean), "clock", clock);
    }

    @Test
    void ownerOnlyAndIdempotent() throws Exception {
        for (Actor actor : List.of(first, coach, member, trainer)) {
            actor.call(post(SEED)).andExpect(status().is4xxClientError());
        }
        for (Persona p : List.of(coach, first, second)) {
            String draft = java.util.UUID.randomUUID().toString();
            jdbc.update("INSERT INTO routine_drafts (routine_draft_id,user_id,source_profile_version,target_split_label,"
                + "generation_status,status_reason_code,is_fallback,request_payload_snapshot,response_payload_snapshot,"
                + "rationale_summary) VALUES (?,?,1,'demo','SUCCESS','OK',0,'{}','{}','saved')", draft, p.id);
            jdbc.update("INSERT INTO routine_finals (routine_final_id,routine_draft_id,user_id,target_split_label,"
                + "final_routine_payload,saved_at) VALUES (?,?,?,'demo','{}',CURRENT_TIMESTAMP)",
                java.util.UUID.randomUUID().toString(), draft, p.id);
        }
        var originals = jdbc.queryForList("SELECT * FROM routine_finals ORDER BY routine_final_id");
        assertThat(originals).hasSizeGreaterThanOrEqualTo(3);
        var sandboxIds = jdbc.queryForList("SELECT user_id FROM user_profiles WHERE sandbox_owner_id = ?", String.class, owner.id);
        assertThat(sandboxIds).hasSize(11);
        var before = rows(List.of(owner.id), true);
        before.remove("USER_PROFILES");
        var ownerBefore = jdbc.queryForMap("SELECT * FROM user_profiles WHERE user_id = ?", owner.id);
        JsonNode created = body(owner.call(post(SEED)).andExpect(status().isOk()));
        assertThat(created.path("status").asText()).isEqualTo("CREATED");
        assertThat(created.path("members").asInt()).isEqualTo(10);
        assertThat(created.path("baseDate").asText()).isEqualTo(TODAY.toString());
        assertThat(created.path("version").asText()).isEqualTo("coach-1");
        assertThat(created.toString()).doesNotContain(owner.id, coach.id, member.id);
        var after = rows(List.of(owner.id), true);
        after.remove("USER_PROFILES");
        assertThat(after).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT * FROM user_profiles WHERE user_id = ?", owner.id)).isEqualTo(ownerBefore);
        assertThat(jdbc.queryForList("SELECT * FROM routine_finals ORDER BY routine_final_id"))
            .isEqualTo(originals);
        var all = allRows();
        JsonNode again = body(owner.call(post(SEED)).andExpect(status().isOk()));
        assertThat(again.path("status").asText()).isEqualTo("EXISTS");
        assertThat(allRows()).isEqualTo(all);

        int[] left = {9, 2, 4, 13, 1, 0, 10, 22, 6, 7};
        for (int i = 1; i <= 10; i++) {
            var person = new Persona(SandboxPersona.valueOf("MEMBER_" + i));
            String link = onlyLink(person);
            assertThat(query("PT 몇 회 남았어?", link, "PT_BALANCE")).contains("남은 PT는 " + left[i - 1] + "회");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?",
                Integer.class, person.id)).isPositive();
            if (i > 8) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares WHERE link_id = ?",
                    Integer.class, link)).isZero();
            }
        }

        String monday = query("다음주 월요일에 잡혀 있는 PT 수업 좀 보여줄래?", null, "AGENDA");
        assertThat(monday).contains("10:00", "11:00", TODAY.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).toString());
        assertThat(query("최근 3개월 벤치프레스 정체인지 알려줘", onlyLink(second), "PLATEAU")).contains("정체");
        assertThat(query("최근 중량이 정체된 회원 찾아줘", null, "ROSTER_PLATEAU")).contains("샌드박스 회원 2", "샌드박스 회원 3").doesNotContain("샌드박스 회원 9");
        assertThat(query("최근 2주 미활동 회원 목록 알려줘", null, "INACTIVE")).contains("샌드박스 회원 4", "샌드박스 회원 5").doesNotContain("샌드박스 회원 10");
        assertThat(query("다음 주 PT 안 잡힌 회원 알려줘", null, "PT_UNSCHEDULED")).contains("샌드박스 회원 5", "샌드박스 회원 6");
        String attendance = query("이번달 출석률 가장 낮은 회원", null, "LOW_ATTENDANCE");
        assertThat(attendance).contains("샌드박스 회원 3");
        assertThat(query("최근 3개월 체중 변화 알려줘", onlyLink(first), "BODY_TREND")).contains("kg");
        assertThat(query("이번 주 단백질 목표 달성 알려줘", onlyLink(first), "PROTEIN_GOAL")).contains("g");
        assertThat(query("이번 주 칼로리 적자 알려줘", onlyLink(first), "CALORIE_DEFICIT")).contains("kcal");
        reset().andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_sandbox_coach_fixture", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?",
            Integer.class, first.id)).isZero();
    }

    @Test
    void preservesAnExistingManualWorkoutAndDoesNotSeedOthers() throws Exception {
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date) VALUES (?, ?, ?)",
            java.util.UUID.randomUUID().toString(), second.id, TODAY);
        var original = allRows();
        owner.call(post(SEED)).andExpect(status().isConflict());
        assertThat(allRows()).isEqualTo(original);
        reset().andExpect(status().isOk());
    }

    /** The base date is read just before midnight in Korea and the PT records are written just after it. */
    @Test
    void crossingMidnightChangesNothingAndCanBeRetried() throws Exception {
        Instant midnight = TODAY.atStartOfDay(KST).toInstant();
        Clock crossing = mock(Clock.class);
        when(crossing.getZone()).thenReturn(KST);
        when(crossing.instant()).thenReturn(midnight.minusSeconds(1), midnight);
        setClock("ownerSandboxSeedService", crossing);
        var original = allRows();
        JsonNode refused = body(owner.call(post(SEED)).andExpect(status().isConflict()));
        assertThat(refused.path("code").asText()).isEqualTo("SANDBOX_BUSY");
        assertThat(allRows()).isEqualTo(original);

        setClock("ownerSandboxSeedService", NOW);
        JsonNode created = body(owner.call(post(SEED)).andExpect(status().isOk()));
        assertThat(created.path("status").asText()).isEqualTo("CREATED");
        assertThat(created.path("baseDate").asText()).isEqualTo(TODAY.toString());
        reset().andExpect(status().isOk());
    }

    @Test
    void preserveLegacyRegistrationAndOnlyCreatePtForTheOthers() throws Exception {
        String link = onlyLink(first);
        String event = java.util.UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id,"
            + " member_id, trainer_id, kind, quantity, deducted, created_at)"
            + " VALUES (?, ?, 1, ?, ?, ?, 'GRANT', 10, 0, CURRENT_TIMESTAMP)", event, link,
            java.util.UUID.randomUUID().toString(), first.id, coach.id);
        var original = jdbc.queryForList("SELECT * FROM trainer_pt_session_events WHERE link_id = ?", link);
        owner.call(post(SEED)).andExpect(status().isOk());
        owner.call(post(SEED)).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT * FROM trainer_pt_session_events WHERE link_id = ?", link))
            .isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_appointments WHERE member_id = ?",
            Integer.class, first.id)).isZero();
        assertThat(query("PT 몇 회 남았어?", link, "PT_BALANCE")).contains("남은 PT는 10회");
        assertThat(query("PT 몇 회 남았어?", onlyLink(second), "PT_BALANCE")).contains("남은 PT는 2회");
        assertThat(query("다음주 월요일에 잡혀 있는 PT 수업 좀 보여줄래?", null, "AGENDA"))
            .contains("11:00").doesNotContain("10:00");
        assertThat(query("최근 3개월 체중 변화 알려줘", link, "BODY_TREND")).contains("74.2kg");
        assertThat(query("이번 주 단백질 목표 달성 알려줘", link, "PROTEIN_GOAL")).contains("110g");
        assertThat(query("최근 3개월 벤치프레스 정체인지 알려줘", link, "PLATEAU")).contains("72.5kg");
        reset().andExpect(status().isOk());
    }

    private String query(String question, String link, String expectedTopic) throws Exception {
        JsonNode response = body(coach.call(submit("/api/trainer/help/ask", json.createObjectNode()
            .put("question", question).put("linkId", link))).andExpect(status().isOk()));
        assertThat(response.path("mode").asText()).as(question).isEqualTo("LOCAL");
        assertThat(response.path("topic").asText()).as(question).isEqualTo(expectedTopic);
        assertThat(response.toString()).doesNotContain(owner.id, first.id, coach.id, member.id);
        return response.toString();
    }
}
