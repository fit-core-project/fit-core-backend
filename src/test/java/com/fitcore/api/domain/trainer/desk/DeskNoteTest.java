package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;

/** 트레이너만 보는 메모. */
class DeskNoteTest extends DeskTestSupport {
    private static final String PRIVATE = "SECRET 무릎 통증 주의";

    @Autowired
    private WithdrawnUserDataPurger purger;

    @Test
    void theTrainerCanAddChangeAndDelete() throws Exception {
        JsonNode first = ok(add(linkAA, uuid(), "  첫 줄\r\n둘째 줄\\u0000\t끝  "), 201);
        assertThat(first.path("body").asText()).isEqualTo("첫 줄\n둘째 줄\t끝");
        assertThat(first.path("version").asLong()).isEqualTo(1);
        assertThat(first.path("createdAt").asText()).endsWith("Z");
        JsonNode second = ok(add(linkAA, uuid(), "두 번째"), 201);

        JsonNode changed = ok(change(linkAA, first, 1, "고친 메모"), 200);
        assertThat(changed.path("id")).isEqualTo(first.path("id"));
        assertThat(changed.path("version").asLong()).isEqualTo(2);
        assertThat(changed.path("createdAt")).isEqualTo(first.path("createdAt"));
        assertThat(notes(linkAA)).containsExactlyInAnyOrder("고친 메모", "두 번째");
        assertThat(notes(linkAB)).isEmpty();

        // 먼저 본 내용으로 덮어쓰거나 지우지 못한다.
        refused(change(linkAA, first, 1, "늦은 수정"), 409, "DESK_CONFLICT");
        refused(remove(linkAA, first, "1"), 409, "DESK_CONFLICT");
        assertThat(remove(linkAA, first, "2").getStatus()).isEqualTo(204);
        refused(remove(linkAA, first, "2"), 404, "DESK_NOT_FOUND");
        refused(change(linkAA, first, 2, "없는 메모"), 404, "DESK_NOT_FOUND");
        assertThat(notes(linkAA)).containsExactly(second.path("body").asText());
    }

    @Test
    void theMemberCannotTellWhetherThereAreNotes() throws Exception {
        List<String> before = refusalsForMember(uuid());
        JsonNode note = ok(add(linkAA, uuid(), PRIVATE), 201);
        assertThat(refusalsForMember(note.path("id").asText())).isEqualTo(before);

        // 회원이 볼 수 있는 이 연결의 다른 응답에도 없다.
        LocalDate day = today.plusDays(7);
        propose(trainerA, linkAA, day, "10:00", "11:00");
        for (var request : List.of(get(DESK + "/links/{link}/deliveries/inbox", linkAA), get("/api/trainer/links"),
            get("/api/trainer/members/applications"), get("/api/trainer/coaching/notices"),
            get("/api/trainer/pt/links/{link}/sessions/summary", linkAA),
            get("/api/trainer/pt/links/{link}/appointments", linkAA).param("from", day.toString()).param("to", day.toString()))) {
            assertThat(text(send(memberA, request, ""))).doesNotContain("무릎", note.path("id").asText());
        }
        assertThat(overview(trainerA, day, day).toString()).doesNotContain("무릎", note.path("id").asText());
        assertThat(count("trainer_coaching_notices", "recipient_id", memberA)).isZero();
        assertThat(notes(linkAA)).containsExactly(PRIVATE);
    }

    /** 시각을 뺀 응답 전체. */
    private List<String> refusalsForMember(String noteId) throws Exception {
        String base = DESK + "/links/" + linkAA + "/notes";
        List<MockHttpServletResponse> responses = List.of(send(memberA, get(base), ""),
            send(memberA, post(base), body(uuid(), "x")), send(memberA, put(base + "/" + noteId), "{\"version\":1,\"body\":\"x\"}"),
            send(memberA, delete(base + "/" + noteId).param("version", "1"), ""));
        List<String> answers = new ArrayList<>();
        for (MockHttpServletResponse response : responses) {
            refused(response, 403, "DESK_FORBIDDEN");
            answers.add(text(response));
        }
        return answers;
    }

    @Test
    void anotherTrainerOrMemberGetsTheSameAnswerAsForAnUnknownLink() throws Exception {
        JsonNode note = ok(add(linkAA, uuid(), PRIVATE), 201);
        for (String outsider : List.of(trainerB, memberB, user("ADMIN", "관리자"))) {
            for (String link : List.of(linkAA, uuid())) {
                String base = DESK + "/links/" + link + "/notes";
                refused(send(outsider, get(base), ""), 404, "DESK_NOT_FOUND");
                refused(send(outsider, post(base), body(uuid(), "x")), 404, "DESK_NOT_FOUND");
                refused(send(outsider, put(base + "/" + note.path("id").asText()), "{\"version\":1,\"body\":\"x\"}"),
                    404, "DESK_NOT_FOUND");
                refused(send(outsider, delete(base + "/" + note.path("id").asText()).param("version", "1"), ""),
                    404, "DESK_NOT_FOUND");
            }
        }
        // 같은 트레이너라도 다른 회원의 주소로는 다룰 수 없다.
        refused(change(linkAB, note, 1, "x"), 404, "DESK_NOT_FOUND");
        refused(remove(linkAB, note, "1"), 404, "DESK_NOT_FOUND");
        assertThat(mockMvc.perform(get(DESK + "/links/{link}/notes", linkAA)).andReturn().getResponse().getStatus())
            .isEqualTo(401);
        assertThat(notes(linkAA)).containsExactly(PRIVATE);
    }

    @Test
    void badInputIsRefused() throws Exception {
        assertThat(ok(add(linkAA, uuid(), "가".repeat(2000)), 201).path("body").asText()).hasSize(2000);
        JsonNode note = ok(add(linkAA, uuid(), "메모"), 201);
        for (String bad : List.of("", "  \\n ", "가".repeat(2001), "\\u0000\\u0007")) {
            refused(add(linkAA, uuid(), bad), 400, "DESK_INVALID");
            refused(change(linkAA, note, 1, bad), 400, "DESK_INVALID");
        }
        for (String body : List.of("{}", "{\"requestId\":\"%s\"}".formatted(uuid()), "{\"requestId\":\"x\",\"body\":\"x\"}")) {
            refused(send(trainerA, post(DESK + "/links/{link}/notes", linkAA), body), 400, "DESK_INVALID");
        }
        for (String version : List.of("", "x", "-1", "1.0", "9".repeat(19))) {
            refused(remove(linkAA, note, version), 400, "DESK_INVALID");
        }
        assertThat(count("trainer_desk_notes", "link_id", linkAA)).isEqualTo(2);
    }

    @RepeatedTest(3)
    void retriesAndSimultaneousChangesKeepOneResult() throws Exception {
        String id = uuid();
        Callable<MockHttpServletResponse> add = () -> add(linkAA, id, "메모");
        List<JsonNode> added = new ArrayList<>();
        for (MockHttpServletResponse response : race(List.of(add, add, add))) added.add(ok(response, 201));
        assertThat(added.stream().distinct()).hasSize(1);
        refused(add(linkAA, id, "다른 메모"), 409, "DESK_REQUEST_REUSED");

        List<MockHttpServletResponse> changes = race(List.of(() -> change(linkAA, added.getFirst(), 1, "가"),
            () -> change(linkAA, added.getFirst(), 1, "나"), () -> change(linkAA, added.getFirst(), 1, "다")));
        assertThat(changes.stream().map(MockHttpServletResponse::getStatus)).containsExactlyInAnyOrder(200, 409, 409);
        JsonNode winner = ok(changes.stream().filter(response -> response.getStatus() == 200).findFirst().orElseThrow(), 200);
        assertThat(notes(linkAA)).containsExactly(winner.path("body").asText());
    }

    @Test
    void notesAreLimited() throws Exception {
        for (int i = 0; i < DeskNoteService.MAX_NOTES; i++) {
            jdbc.update("INSERT INTO trainer_desk_notes (note_id, link_id, request_id, body, version, created_at, updated_at)"
                + " VALUES (?, ?, ?, '메모', 1, ?, ?)", uuid(), linkAA, uuid(), utcNow(), utcNow());
        }
        refused(add(linkAA, uuid(), "하나 더"), 409, "DESK_LIMIT");
        ok(add(linkAB, uuid(), "다른 회원"), 201);
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void anEndedLinkHidesItsNotesForGood(Revocation revocation) throws Exception {
        JsonNode note = ok(add(linkAA, uuid(), PRIVATE), 201);
        refusedAfterUncommitted(revocation, List.of(() -> add(linkAA, uuid(), "늦은 메모"),
            () -> change(linkAA, note, 1, "늦은 수정"), () -> remove(linkAA, note, "1")));
        assertThat(jdbc.queryForList("SELECT body FROM trainer_desk_notes WHERE link_id = ?", String.class, linkAA))
            .containsExactly(PRIVATE);
        if (revocation == Revocation.TRAINER_SUSPENDED) setAccount(trainerA, "TRAINER", "ACTIVE");
        if (revocation == Revocation.SERVICE_WITHDRAWN) {
            privacy.grant(memberA, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        refused(send(trainerA, get(DESK + "/links/{link}/notes", linkAA), ""), 404, "DESK_NOT_FOUND");
        String fresh = connect(trainerA, memberA);
        assertThat(notes(fresh)).isEmpty();
        refused(change(fresh, note, 1, "x"), 404, "DESK_NOT_FOUND");
    }

    /** 새 테이블은 모두 연결의 FK 를 따라 지워진다. 남은 회원의 것은 그대로다. */
    @ParameterizedTest
    @EnumSource(Purged.class)
    void theWithdrawalPurgeRemovesEveryDeskRow(Purged purged) throws Exception {
        LocalDate day = today.plusDays(7);
        for (String link : List.of(linkAA, linkAB)) {
            ok(add(link, uuid(), PRIVATE), 201);
            ok(send(trainerA, post(DESK + "/links/{link}/deliveries", link), "{\"requestId\":\"%s\",\"routineFinalId\":\"%s\"}"
                .formatted(uuid(), routine(trainerA, "Bench Press"))), 201);
            // skipDates 는 보내지 않아도 된다.
            ok(send(trainerA, post(DESK + "/links/{link}/series", link), ("{\"requestId\":\"%s\",\"startDate\":\"%s\","
                + "\"weeks\":1,\"daysOfWeek\":[\"%s\"],\"startTime\":\"%s\",\"endTime\":\"%s\"}").formatted(uuid(), day,
                day.getDayOfWeek().name().substring(0, 3), link.equals(linkAA) ? "10:00" : "11:00",
                link.equals(linkAA) ? "11:00" : "12:00")), 201);
        }
        String gone = purged == Purged.MEMBER ? memberA : trainerA;
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), gone);
        // H2 는 REPEATABLE READ 에서 연쇄 삭제를 하다 내부 오류를 낸다 (PtAppointmentTest).
        TransactionTemplate readCommitted = new TransactionTemplate(transactionManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Map<String, Integer> counts =
            readCommitted.execute(status -> purger.purgeUser(gone, LocalDateTime.of(2100, 1, 1, 0, 0)));
        assertThat(counts).containsEntry("user_profiles", 1);

        int left = purged == Purged.MEMBER ? 1 : 0;
        for (String table : List.of("trainer_desk_notes", "trainer_desk_deliveries", "trainer_desk_series")) {
            assertThat(count(table, "link_id", linkAA)).as(table).isZero();
            assertThat(count(table, "link_id", linkAB)).as(table).isEqualTo(left);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_desk_series_lessons l WHERE NOT EXISTS"
            + " (SELECT 1 FROM trainer_pt_appointments a WHERE a.appointment_id = l.appointment_id)", Integer.class)).isZero();
    }

    private enum Purged { MEMBER, TRAINER }

    private List<String> notes(String link) throws Exception {
        return values(ok(send(trainerA, get(DESK + "/links/{link}/notes", link), ""), 200).path("notes"), "body");
    }

    /** text 는 JSON 이스케이프를 그대로 담는다. */
    private static String body(String requestId, String text) {
        return "{\"requestId\":\"%s\",\"body\":\"%s\"}".formatted(requestId, escaped(text));
    }

    private static String escaped(String text) {
        return text.replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
    }

    private MockHttpServletResponse add(String link, String requestId, String text) throws Exception {
        return send(trainerA, post(DESK + "/links/{link}/notes", link), body(requestId, text));
    }

    private MockHttpServletResponse change(String link, JsonNode note, long version, String text) throws Exception {
        return send(trainerA, put(DESK + "/links/{link}/notes/{id}", link, note.path("id").asText()),
            "{\"version\":%d,\"body\":\"%s\"}".formatted(version, escaped(text)));
    }

    private MockHttpServletResponse remove(String link, JsonNode note, String version) throws Exception {
        return send(trainerA, delete(DESK + "/links/{link}/notes/{id}", link, note.path("id").asText())
            .param("version", version), "");
    }
}
