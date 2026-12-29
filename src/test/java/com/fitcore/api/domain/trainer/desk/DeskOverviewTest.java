package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.fasterxml.jackson.databind.JsonNode;

/** 회원 전체 일정, 대기 중인 제안, 결과 미입력. */
class DeskOverviewTest extends DeskTestSupport {
    private final LocalDate day = today.plusDays(7);

    @Test
    void showsLessonsOfEveryMemberAndTellsMembersWithTheSameNameApart() throws Exception {
        JsonNode first = confirmed(trainerA, memberA, linkAA, day, "10:00", "11:00");
        JsonNode second = propose(trainerA, linkAB, day, "09:00", "09:50");
        propose(trainerB, linkBC, day, "15:00", "16:00");

        JsonNode seen = overview(trainerA, day, day);
        assertThat(seen.path("today").asText()).isEqualTo(today.toString());
        assertThat(seen.path("ptEnabled").asBoolean()).isTrue();
        assertThat(seen.path("outcomesEnabled").asBoolean()).isTrue();
        assertThat(values(seen.path("members"), "linkId")).containsExactlyInAnyOrder(linkAA, linkAB);
        for (JsonNode member : seen.path("members")) {
            assertThat(member.path("name").asText()).isEqualTo("민지");
            assertThat(member.path("sameName").asBoolean()).isTrue();
            assertThat(member.path("appliedOn").asText()).isEqualTo(today.toString());
            assertThat(member.path("ledgerVersion").isIntegralNumber()).isTrue();
            assertThat(member.path("ledgerVersion").asLong()).isZero();
        }
        // 다른 트레이너의 수업은 이름이 같은 회원의 것이라도 보이지 않는다.
        assertThat(values(seen.path("lessons"), "id"))
            .containsExactly(second.path("id").asText(), first.path("id").asText());
        JsonNode lesson = seen.path("lessons").get(1);
        assertThat(lesson.path("linkId").asText()).isEqualTo(linkAA);
        assertThat(lesson.path("date").asText()).isEqualTo(day.toString());
        assertThat(lesson.path("startTime").asText()).isEqualTo("10:00");
        assertThat(lesson.path("endTime").asText()).isEqualTo("11:00");
        assertThat(lesson.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(lesson.path("version")).isEqualTo(first.path("version"));
        assertThat(lesson.path("expired").asBoolean()).isFalse();
        assertThat(lesson.path("outcome").isNull()).isTrue();
        assertThat(lesson.path("seriesId").isNull()).isTrue();
        assertThat(seen.toString()).doesNotContain("SECRET", "@fitcore.test", trainerA, trainerB, memberA, memberB, memberC,
            linkBC);

        assertThat(values(overview(trainerB, day, day).path("members"), "sameName")).containsExactly("false");
        // 끝난 상태의 일정은 시간표에 없다.
        decide(trainerA, second, "cancel");
        assertThat(values(overview(trainerA, day, day).path("lessons"), "id")).containsExactly(first.path("id").asText());
    }

    /** 화면이 받은 값만으로 기존 결과 기록 API 를 부를 수 있어야 한다. */
    @Test
    void anEndedLessonStaysMissingUntilItsResultIsRecordedAndComesBackWhenReversed() throws Exception {
        JsonNode done = confirmed(trainerA, memberA, linkAA, day, "10:00", "11:00");
        JsonNode later = confirmed(trainerA, memberB, linkAB, day, "11:00", "12:00");

        at(day.atTime(10, 59));
        assertThat(missing(day.plusDays(30))).isEmpty();
        // 끝 시각이 되면 바로 결과를 넣을 수 있다. 보고 있는 기간과는 관계없다.
        at(day.atTime(11, 0));
        assertThat(missing(day.plusDays(30))).containsExactly(done.path("id").asText());
        at(day.plusDays(1).atTime(9, 0));
        assertThat(missing(day.plusDays(30))).containsExactly(later.path("id").asText(), done.path("id").asText());

        JsonNode seen = overview(trainerA, day, day);
        JsonNode lesson = seen.path("missingOutcomes").path("items").get(1);
        String outcomes = "/api/trainer/pt/links/{link}/sessions";
        JsonNode summary = ok(send(trainerA, post(outcomes + "/appointments/{id}/outcome", linkAA, lesson.path("id").asText()),
            "{\"version\":%s,\"requestId\":\"%s\",\"appointmentVersion\":%s,\"outcome\":\"NO_SHOW\"}".formatted(
                ledgerVersion(seen, linkAA), uuid(), lesson.path("version").asText())), 200);

        JsonNode after = overview(trainerA, day, day);
        assertThat(after.path("missingOutcomes").path("count").asInt()).isEqualTo(1);
        assertThat(values(after.path("missingOutcomes").path("items"), "id")).containsExactly(later.path("id").asText());
        assertThat(after.path("lessons").get(0).path("outcome").asText()).isEqualTo("NO_SHOW");
        assertThat(ledgerVersion(after, linkAA)).isEqualTo(summary.path("version").asText()).isEqualTo("1");
        assertThat(ledgerVersion(after, linkAB)).isEqualTo("0");

        String event = jdbc.queryForObject("SELECT event_id FROM trainer_pt_session_events WHERE link_id = ?",
            String.class, linkAA);
        ok(send(trainerA, post(outcomes + "/reversals", linkAA),
            "{\"version\":1,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"WRONG_OUTCOME\"}".formatted(uuid(), event)), 200);
        JsonNode reversed = overview(trainerA, day, day);
        assertThat(reversed.path("missingOutcomes").path("count").asInt()).isEqualTo(2);
        assertThat(reversed.path("lessons").get(0).path("outcome").isNull()).isTrue();
        assertThat(ledgerVersion(reversed, linkAA)).isEqualTo("2");
    }

    @Test
    void onlyProposalsThatCanStillBeAcceptedArePending() throws Exception {
        JsonNode soon = propose(trainerA, linkAA, day, "10:00", "11:00");
        JsonNode far = propose(trainerA, linkAB, day.plusDays(60), "10:00", "11:00");

        JsonNode before = overview(trainerA, today, today);
        assertThat(before.path("lessons")).isEmpty();
        assertThat(before.path("pendingProposals").path("count").asInt()).isEqualTo(2);
        assertThat(values(before.path("pendingProposals").path("items"), "id"))
            .containsExactly(soon.path("id").asText(), far.path("id").asText());

        at(day.atTime(10, 0));
        JsonNode started = overview(trainerA, day, day);
        assertThat(values(started.path("pendingProposals").path("items"), "id")).containsExactly(far.path("id").asText());
        assertThat(values(started.path("lessons"), "expired")).containsExactly("true");
        // 확정된 적 없는 제안에는 결과를 넣지 않는다.
        at(day.plusDays(1).atTime(10, 0));
        assertThat(missing(day)).isEmpty();
    }

    @Test
    void theCountIsCompleteEvenWhenTheListIsCut() throws Exception {
        int total = DeskOverviewService.MAX_ITEMS + 1;
        for (int i = 0; i < total; i++) {
            jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                    + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 1, ?, ?)", uuid(), linkAA, trainerA, memberA,
                day.plusDays(i), LocalTime.of(10, 0), LocalTime.of(11, 0), utcNow(), utcNow());
        }
        JsonNode pending = overview(trainerA, today, today).path("pendingProposals");
        assertThat(pending.path("count").asInt()).isEqualTo(total);
        assertThat(pending.path("items")).hasSize(DeskOverviewService.MAX_ITEMS);
        assertThat(pending.path("items").get(0).path("date").asText()).isEqualTo(day.toString());
    }

    @Test
    void onlyATrainerCanOpenIt() throws Exception {
        refused(send(memberA, get(DESK), ""), 403, "DESK_FORBIDDEN");
        refused(send(user("ADMIN", "관리자"), get(DESK), ""), 403, "DESK_FORBIDDEN");
        assertThat(mockMvc.perform(get(DESK)).andReturn().getResponse().getStatus()).isEqualTo(401);

        JsonNode empty = ok(send(user("TRAINER", "새 코치"), get(DESK), ""), 200);
        assertThat(empty.path("members")).isEmpty();
        assertThat(empty.path("lessons")).isEmpty();
        assertThat(empty.path("pendingProposals").path("count").asInt()).isZero();
        assertThat(empty.path("missingOutcomes").path("count").asInt()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Revocation.class, names = "TRAINER_SUSPENDED", mode = EnumSource.Mode.EXCLUDE)
    void anEndedLinkDisappearsWithItsLessonsAtOnce(Revocation revocation) throws Exception {
        confirmed(trainerA, memberA, linkAA, day, "10:00", "11:00");
        propose(trainerA, linkAA, day, "12:00", "13:00");
        JsonNode kept = propose(trainerA, linkAB, day, "14:00", "15:00");

        revoke(revocation);
        at(day.atTime(11, 30));
        JsonNode seen = overview(trainerA, day, day);
        assertThat(values(seen.path("members"), "linkId")).containsExactly(linkAB);
        assertThat(values(seen.path("members"), "sameName")).containsExactly("false");
        assertThat(values(seen.path("lessons"), "id")).containsExactly(kept.path("id").asText());
        assertThat(seen.path("pendingProposals").path("count").asInt()).isEqualTo(1);
        assertThat(seen.path("missingOutcomes").path("count").asInt()).isZero();
        assertThat(seen.toString()).doesNotContain(linkAA);
    }

    @Test
    void withoutDatesItShowsThisWeek() throws Exception {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        JsonNode seen = ok(send(trainerA, get(DESK), ""), 200);
        assertThat(seen.path("from").asText()).isEqualTo(monday.toString());
        assertThat(seen.path("to").asText()).isEqualTo(monday.plusDays(6).toString());
        assertThat(overview(trainerA, today, today.plusDays(41)).path("lessons")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"2027-01-01,-", "-,2027-01-01", "2027-01-02,2027-01-01", "2027-01-01,2027-02-12",
        "2027-1-1,2027-01-02", "2027-02-30,2027-03-01", "+12027-01-01,2027-01-02", "'',''", "x,x"})
    void aBadRangeIsRefused(String from, String to) throws Exception {
        var request = get(DESK);
        if (from != null) request.param("from", from);
        if (to != null) request.param("to", to);
        refused(send(trainerA, request, ""), 400, "DESK_INVALID");
    }

    private List<String> missing(LocalDate viewed) throws Exception {
        JsonNode missing = overview(trainerA, viewed, viewed).path("missingOutcomes");
        assertThat(missing.path("count").asInt()).isEqualTo(missing.path("items").size());
        return values(missing.path("items"), "id");
    }

    private static String ledgerVersion(JsonNode overview, String linkId) {
        for (JsonNode member : overview.path("members")) {
            if (member.path("linkId").asText().equals(linkId)) return member.path("ledgerVersion").asText();
        }
        throw new AssertionError("member not listed");
    }
}
