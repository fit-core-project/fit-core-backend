package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.JsonNode;

/** 연결된 회원에게 코드 없이 보내는 루틴과 회원의 저장. */
class DeskDeliveryTest extends DeskTestSupport {
    private String routine;

    @BeforeEach
    void ownRoutine() {
        routine = routine(trainerA, "Bench Press");
    }

    @Test
    void nothingIsAddedToTheMembersRoutinesUntilTheySaveIt() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        assertThat(sent.path("status").asText()).isEqualTo("PENDING");
        assertThat(sent.path("routineFinalId").asText()).isEqualTo(routine);
        assertThat(sent.path("exerciseCount").asInt()).isEqualTo(1);
        assertThat(sent.path("totalEstimatedTime").asInt()).isEqualTo(45);
        assertThat(sent.path("sentAt").asText()).endsWith("Z");
        assertThat(sent.path("decidedAt").isNull()).isTrue();
        assertThat(count("routine_finals", "user_id", memberA)).isZero();
        assertThat(count("routine_drafts", "user_id", memberA)).isZero();

        JsonNode inbox = ok(inbox(memberA, linkAA), 200);
        assertThat(inbox.path("deliveries")).hasSize(1);
        JsonNode item = inbox.path("deliveries").get(0);
        assertThat(item.path("id")).isEqualTo(sent.path("id"));
        assertThat(item.path("version")).isEqualTo(sent.path("version"));
        assertThat(item.path("routineBlocks").get(0).path("exerciseName").asText()).isEqualTo("Bench Press");
        assertNothingPrivate(inbox);
        // 같은 트레이너의 다른 회원에게도, 다른 트레이너의 회원에게도 나타나지 않는다.
        assertThat(ok(inbox(memberB, linkAB), 200).path("deliveries")).isEmpty();
        assertThat(ok(inbox(memberC, linkBC), 200).path("deliveries")).isEmpty();
        refused(inbox(memberA, linkBC), 404, "DESK_NOT_FOUND");

        JsonNode accepted = ok(act(memberA, linkAA, item, "accept"), 200);
        assertThat(accepted.path("deliveryId")).isEqualTo(sent.path("id"));
        JsonNode copy = accepted.path("routine");
        assertThat(copy.path("userId").asText()).isEqualTo(memberA);
        assertThat(copy.path("finalRoutinePayload").path("routineBlocks")).isEqualTo(item.path("routineBlocks"));
        assertThat(copy.path("finalRoutinePayload").path("totalEstimatedTime").asInt()).isEqualTo(45);
        assertNothingPrivate(accepted);
        assertThat(ok(send(memberA, get("/api/routines/finals/{id}", copy.path("routineFinalId").asText()), ""), 200, false)
            .toString()).contains("Bench Press");

        assertThat(ok(inbox(memberA, linkAA), 200).path("deliveries")).isEmpty();
        JsonNode after = ok(send(trainerA, get(base(linkAA)), ""), 200).path("deliveries");
        assertThat(values(after, "status")).containsExactly("ACCEPTED");
        assertThat(after.get(0).path("decidedAt").asText()).endsWith("Z");
        // 회원이 만든 사본의 번호는 트레이너에게 주지 않는다.
        assertThat(after.toString()).doesNotContain(copy.path("routineFinalId").asText(), memberA);
    }

    @RepeatedTest(3)
    void savingTwiceOrTogetherMakesOneCopy() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        Callable<MockHttpServletResponse> accept = () -> act(memberA, linkAA, sent, "accept");
        JsonNode first = null;
        for (MockHttpServletResponse response : race(List.of(accept, accept, accept, accept))) {
            JsonNode copy = ok(response, 200);
            if (first == null) first = copy;
            assertThat(copy).isEqualTo(first);
        }
        assertThat(ok(accept.call(), 200)).isEqualTo(first);
        assertThat(count("routine_finals", "user_id", memberA)).isEqualTo(1);
        assertThat(count("routine_drafts", "user_id", memberA)).isEqualTo(1);

        // 회원이 지운 사본을 되살리지 않는다.
        jdbc.update("DELETE FROM routine_finals WHERE user_id = ?", memberA);
        refused(accept.call(), 404, "DESK_NOT_FOUND");
        assertThat(count("routine_finals", "user_id", memberA)).isZero();
    }

    @Test
    void theMemberSavesWhatTheySawEvenIfTheOriginalIsGone() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        JsonNode seen = ok(inbox(memberA, linkAA), 200).path("deliveries").get(0).path("routineBlocks");
        jdbc.update("DELETE FROM routine_finals WHERE routine_final_id = ?", routine);

        assertThat(ok(inbox(memberA, linkAA), 200).path("deliveries").get(0).path("routineBlocks")).isEqualTo(seen);
        assertThat(ok(act(memberA, linkAA, sent, "accept"), 200).path("routine").path("finalRoutinePayload")
            .path("routineBlocks")).isEqualTo(seen);
    }

    @Test
    void aDecidedDeliveryCannotChange() throws Exception {
        JsonNode declined = ok(deliver(linkAA, uuid(), routine), 201);
        assertThat(act(memberA, linkAA, declined, "decline").getStatus()).isEqualTo(204);
        JsonNode withdrawn = ok(deliver(linkAA, uuid(), routine), 201);
        JsonNode result = ok(act(trainerA, linkAA, withdrawn, "withdraw"), 200);
        assertThat(result.path("status").asText()).isEqualTo("WITHDRAWN");
        assertThat(result.path("version").asLong()).isEqualTo(2);
        JsonNode accepted = ok(deliver(linkAA, uuid(), routine), 201);
        ok(act(memberA, linkAA, accepted, "accept"), 200);

        assertThat(ok(inbox(memberA, linkAA), 200).path("deliveries")).isEmpty();
        for (JsonNode decided : List.of(declined, withdrawn, accepted)) {
            for (String body : List.of("{\"version\":1}", "{\"version\":2}")) {
                refused(act(memberA, linkAA, decided, "decline", body), 409, "DESK_CONFLICT");
                refused(act(trainerA, linkAA, decided, "withdraw", body), 409, "DESK_CONFLICT");
                if (decided != accepted) refused(act(memberA, linkAA, decided, "accept", body), 409, "DESK_CONFLICT");
            }
        }
        refused(act(memberA, linkAA, accepted, "accept", "{\"version\":2}"), 409, "DESK_CONFLICT");
        assertThat(count("routine_finals", "user_id", memberA)).isEqualTo(1);

        JsonNode pending = ok(deliver(linkAA, uuid(), routine), 201);
        refused(act(memberA, linkAA, pending, "accept", "{\"version\":2}"), 409, "DESK_CONFLICT");
        for (String body : List.of("{}", "{\"version\":\"1\"}", "{\"version\":1.0}", "{\"version\":null}")) {
            refused(act(memberA, linkAA, pending, "accept", body), 400, "DESK_INVALID");
        }
        assertThat(count("routine_finals", "user_id", memberA)).isEqualTo(1);
    }

    @RepeatedTest(3)
    void savingAndWithdrawingTogetherHaveOneWinner() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        List<MockHttpServletResponse> responses = race(List.of(
            () -> act(memberA, linkAA, sent, "accept"), () -> act(trainerA, linkAA, sent, "withdraw")));
        boolean saved = responses.get(0).getStatus() == 200;
        ok(responses.get(saved ? 0 : 1), 200);
        refused(responses.get(saved ? 1 : 0), 409, "DESK_CONFLICT");
        assertThat(count("routine_finals", "user_id", memberA)).isEqualTo(saved ? 1 : 0);
    }

    @Test
    void theSameRequestSendsOnce() throws Exception {
        String id = uuid();
        Callable<MockHttpServletResponse> call = () -> deliver(linkAA, id, routine);
        for (MockHttpServletResponse response : race(List.of(call, call, call))) ok(response, 201);
        assertThat(count("trainer_desk_deliveries", "link_id", linkAA)).isEqualTo(1);
        refused(deliver(linkAA, id, routine(trainerA, "Squat")), 409, "DESK_REQUEST_REUSED");
        // 회원이 저장한 뒤에 온 재요청은 지금 상태를 돌려준다.
        JsonNode sent = ok(call.call(), 201);
        ok(act(memberA, linkAA, sent, "accept"), 200);
        assertThat(ok(call.call(), 201).path("status").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    void undecidedDeliveriesAreLimited() throws Exception {
        JsonNode first = ok(deliver(linkAA, uuid(), routine), 201);
        for (int i = 1; i < DeskDeliveryService.MAX_PENDING; i++) ok(deliver(linkAA, uuid(), routine), 201);
        refused(deliver(linkAA, uuid(), routine), 409, "DESK_LIMIT");
        ok(deliver(linkAB, uuid(), routine), 201);
        ok(act(trainerA, linkAA, first, "withdraw"), 200);
        ok(deliver(linkAA, uuid(), routine), 201);
    }

    @Test
    void onlyTheTrainersOwnPlayableRoutineCanBeSent() throws Exception {
        for (String foreign : List.of(routine(trainerB, "Row"), routine(memberA, "Row"), uuid(), "x")) {
            refused(deliver(linkAA, uuid(), foreign), 404, "DESK_NOT_FOUND");
        }
        jdbc.update("UPDATE routine_finals SET final_routine_payload = '{}' WHERE routine_final_id = ?", routine);
        refused(deliver(linkAA, uuid(), routine), 400, "DESK_INVALID");
        for (String body : List.of("{}", "{\"requestId\":\"%s\"}".formatted(uuid()),
            "{\"requestId\":\"x\",\"routineFinalId\":\"%s\"}".formatted(routine),
            "{\"requestId\":\"%s\",\"routineFinalId\":\"%s\"}".formatted(uuid(), "x".repeat(37)))) {
            refused(send(trainerA, post(base(linkAA)), body), 400, "DESK_INVALID");
        }
        assertThat(count("trainer_desk_deliveries", "link_id", linkAA)).isZero();
    }

    @Test
    void eachSideCanOnlyDoItsOwnPart() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        refused(send(memberA, post(base(linkAA)), sendBody(uuid(), routine)), 403, "DESK_FORBIDDEN");
        refused(send(memberA, get(base(linkAA)), ""), 403, "DESK_FORBIDDEN");
        refused(act(memberA, linkAA, sent, "withdraw"), 403, "DESK_FORBIDDEN");
        refused(inbox(trainerA, linkAA), 403, "DESK_FORBIDDEN");
        refused(act(trainerA, linkAA, sent, "accept"), 403, "DESK_FORBIDDEN");
        refused(act(trainerA, linkAA, sent, "decline"), 403, "DESK_FORBIDDEN");

        for (String outsider : List.of(memberB, trainerB, user("ADMIN", "관리자"))) {
            refused(send(outsider, get(base(linkAA)), ""), 404, "DESK_NOT_FOUND");
            refused(inbox(outsider, linkAA), 404, "DESK_NOT_FOUND");
            for (String action : List.of("accept", "decline", "withdraw")) {
                refused(act(outsider, linkAA, sent, action), 404, "DESK_NOT_FOUND");
            }
        }
        // 자기 연결의 주소에 남의 것을 붙여도 열리지 않는다.
        refused(act(memberB, linkAB, sent, "accept"), 404, "DESK_NOT_FOUND");
        refused(act(trainerA, linkAB, sent, "withdraw"), 404, "DESK_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT CONCAT(status, version) FROM trainer_desk_deliveries WHERE delivery_id = ?",
            String.class, sent.path("id").asText())).isEqualTo("PENDING1");
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aWriteThatMeetsAnUncommittedRevocationChangesNothing(Revocation revocation) throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        refusedAfterUncommitted(revocation, List.of(() -> deliver(linkAA, uuid(), routine),
            () -> act(memberA, linkAA, sent, "accept"), () -> act(trainerA, linkAA, sent, "withdraw")));
        assertThat(count("trainer_desk_deliveries", "link_id", linkAA)).isEqualTo(1);
        assertThat(count("routine_finals", "user_id", memberA)).isZero();
        refused(inbox(memberA, linkAA), 404, "DESK_NOT_FOUND");
    }

    @Test
    void aDeliveryDoesNotFollowTheMemberToANewLink() throws Exception {
        JsonNode sent = ok(deliver(linkAA, uuid(), routine), 201);
        disconnect(memberA, linkAA);
        String fresh = connect(trainerA, memberA);
        assertThat(ok(inbox(memberA, fresh), 200).path("deliveries")).isEmpty();
        refused(act(memberA, fresh, sent, "accept"), 404, "DESK_NOT_FOUND");
        refused(act(memberA, linkAA, sent, "accept"), 404, "DESK_NOT_FOUND");
    }

    private void assertNothingPrivate(JsonNode seenByMember) {
        assertThat(seenByMember.toString()).doesNotContain("SECRET", "97.5", trainerA, routine);
    }

    private static String base(String link) {
        return DESK + "/links/" + link + "/deliveries";
    }

    private static String sendBody(String requestId, String routineId) {
        return "{\"requestId\":\"%s\",\"routineFinalId\":\"%s\"}".formatted(requestId, routineId);
    }

    private MockHttpServletResponse deliver(String link, String requestId, String routineId) throws Exception {
        return send(trainerA, post(base(link)), sendBody(requestId, routineId));
    }

    private MockHttpServletResponse inbox(String userId, String link) throws Exception {
        return send(userId, get(base(link) + "/inbox"), "");
    }

    private MockHttpServletResponse act(String userId, String link, JsonNode delivery, String action) throws Exception {
        return act(userId, link, delivery, action, version(delivery));
    }

    private MockHttpServletResponse act(String userId, String link, JsonNode delivery, String action, String body)
        throws Exception {
        return send(userId, post(base(link) + "/{id}/{action}", delivery.path("id").asText(), action), body);
    }

    /** 다른 모듈의 응답이라 캐시 머리글은 보지 않는다. */
    private JsonNode ok(MockHttpServletResponse response, int status, boolean noStore) throws Exception {
        if (noStore) return ok(response, status);
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }
}
