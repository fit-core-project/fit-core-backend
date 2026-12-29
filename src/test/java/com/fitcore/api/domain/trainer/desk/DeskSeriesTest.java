package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.JsonNode;

/** 매주 반복하는 수업과 겹침. */
class DeskSeriesTest extends DeskTestSupport {
    private final LocalDate monday = today.plusDays(7).with(TemporalAdjusters.next(DayOfWeek.MONDAY));

    @Test
    void everyDateBecomesAnOrdinaryProposalThatTheMemberDecides() throws Exception {
        String request = request(uuid(), monday, 2, "\"THU\",\"MON\"", "19:00", "20:00", "");
        JsonNode preview = ok(preview(trainerA, linkAA, request), 200);
        List<String> dates = Stream.of(0, 3, 7, 10).map(offset -> monday.plusDays(offset).toString()).toList();
        assertThat(values(preview.path("occurrences"), "date")).isEqualTo(dates);
        assertThat(values(preview.path("occurrences"), "conflict")).containsOnly("null");
        assertThat(preview.path("conflictCount").asInt()).isZero();
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isZero();
        assertThat(count("trainer_desk_series", "link_id", linkAA)).isZero();

        JsonNode series = ok(create(trainerA, linkAA, request), 201);
        assertThat(series.path("linkId").asText()).isEqualTo(linkAA);
        assertThat(values(series.path("lessons"), "date")).isEqualTo(dates);
        assertThat(values(series.path("lessons"), "status")).containsOnly("PENDING");
        assertThat(values(series.path("lessons"), "startTime")).containsOnly("19:00");
        assertThat(values(series.path("lessons"), "endTime")).containsOnly("20:00");

        JsonNode accepted = decide(memberA, series.path("lessons").get(0), "accept");
        decide(memberA, series.path("lessons").get(1), "decline");
        decide(trainerA, series.path("lessons").get(2), "cancel");
        assertThat(accepted.path("status").asText()).isEqualTo("CONFIRMED");

        JsonNode seen = overview(trainerA, monday, monday.plusDays(13)).path("lessons");
        assertThat(values(seen, "date")).containsExactly(dates.get(0), dates.get(3));
        assertThat(values(seen, "seriesId")).containsOnly(series.path("seriesId").asText());
        // 같은 요청을 다시 보내면 새로 만들지 않고 지금 상태를 돌려준다.
        JsonNode again = ok(create(trainerA, linkAA, request), 201);
        assertThat(again.path("seriesId")).isEqualTo(series.path("seriesId"));
        assertThat(values(again.path("lessons"), "id")).isEqualTo(values(series.path("lessons"), "id"));
        assertThat(values(again.path("lessons"), "status"))
            .containsExactly("CONFIRMED", "DECLINED", "CANCELLED", "PENDING");
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isEqualTo(4);
    }

    @Test
    void oneTakenDateBooksNothingUntilTheTrainerLeavesItOut() throws Exception {
        // 다른 회원에게 한 제안, 다른 회원의 확정된 수업, 이 연결의 기존 수업이 하루씩 막는다.
        propose(trainerA, linkAB, monday, "19:30", "20:30");
        confirmed(trainerA, memberB, linkAB, monday.plusWeeks(1), "18:30", "19:01");
        propose(trainerA, linkAA, monday.plusWeeks(2), "19:10", "19:20");
        // 다른 트레이너와 그 회원의 같은 시각 수업, 맞닿은 수업, 끝난 제안은 막지 않는다.
        confirmed(trainerB, memberC, linkBC, monday.plusWeeks(3), "19:00", "20:00");
        propose(trainerA, linkAB, monday.plusWeeks(3), "18:00", "19:00");
        propose(trainerA, linkAB, monday.plusWeeks(3), "20:00", "21:00");
        decide(trainerA, propose(trainerA, linkAB, monday.plusWeeks(3), "19:00", "20:00"), "cancel");
        int before = count("trainer_pt_appointments", "trainer_id", trainerA);

        String all = request(uuid(), monday, 4, "\"MON\"", "19:00", "20:00", "");
        JsonNode preview = ok(preview(trainerA, linkAA, all), 200);
        assertThat(values(preview.path("occurrences"), "conflict")).containsExactly("OVERLAP", "OVERLAP", "OVERLAP", "null");
        assertThat(preview.path("conflictCount").asInt()).isEqualTo(3);
        assertThat(preview.toString()).doesNotContain(linkAB, linkBC);
        refused(create(trainerA, linkAA, all), 409, "DESK_SERIES_CONFLICT");

        // 겹치는 날짜가 마지막에 있어도 앞에서 만든 수업이 남지 않는다.
        String lastTaken = request(uuid(), monday.minusWeeks(1), 2, "\"MON\"", "19:00", "20:00", "");
        refused(create(trainerA, linkAA, lastTaken), 409, "DESK_SERIES_CONFLICT");
        assertThat(count("trainer_pt_appointments", "trainer_id", trainerA)).isEqualTo(before);
        assertThat(count("trainer_desk_series", "link_id", linkAA)).isZero();

        String skipped = Stream.of(0, 1, 2).map(week -> "\"" + monday.plusWeeks(week) + "\"").collect(Collectors.joining(","));
        String rest = request(uuid(), monday, 4, "\"MON\"", "19:00", "20:00", skipped);
        assertThat(ok(preview(trainerA, linkAA, rest), 200).path("conflictCount").asInt()).isZero();
        assertThat(values(ok(create(trainerA, linkAA, rest), 201).path("lessons"), "date"))
            .containsExactly(monday.plusWeeks(3).toString());
    }

    @Test
    void lessonsLeftOnAnEndedLinkDoNotHoldTheTime() throws Exception {
        propose(trainerA, linkAB, monday, "19:00", "20:00");
        String request = request(uuid(), monday, 1, "\"MON\"", "19:00", "20:00", "");
        assertThat(ok(preview(trainerA, linkAA, request), 200).path("conflictCount").asInt()).isEqualTo(1);

        disconnect(memberB, linkAB);
        assertThat(ok(preview(trainerA, linkAA, request), 200).path("conflictCount").asInt()).isZero();
        ok(create(trainerA, linkAA, request), 201);
    }

    @Test
    void aRequestNumberCannotCarryAnotherPlan() throws Exception {
        String id = uuid();
        ok(create(trainerA, linkAA, request(id, monday, 1, "\"MON\"", "19:00", "20:00", "")), 201);
        refused(create(trainerA, linkAA, request(id, monday, 1, "\"MON\"", "20:00", "21:00", "")), 409, "DESK_REQUEST_REUSED");
        refused(create(trainerA, linkAA, request(id, monday, 2, "\"MON\"", "19:00", "20:00", "")), 409, "DESK_REQUEST_REUSED");
        // 번호는 연결마다 따로다. 대문자로 적어도 같은 번호다.
        ok(create(trainerA, linkAB, request(id, monday, 1, "\"MON\"", "20:00", "21:00", "")), 201);
        ok(create(trainerA, linkAA, request(id.toUpperCase(), monday, 1, "\"MON\"", "19:00", "20:00", "")), 201);
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isEqualTo(1);
    }

    @RepeatedTest(3)
    void theSameRequestSentTogetherBooksOnce() throws Exception {
        String request = request(uuid(), monday, 3, "\"MON\",\"WED\"", "19:00", "20:00", "");
        Callable<MockHttpServletResponse> call = () -> create(trainerA, linkAA, request);
        List<String> ids = new ArrayList<>();
        for (MockHttpServletResponse response : race(List.of(call, call, call, call))) {
            ids.add(ok(response, 201).path("seriesId").asText());
        }
        assertThat(ids.stream().distinct()).hasSize(1);
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isEqualTo(6);
    }

    /** 같은 트레이너를 두고 두 회원이 겨룬다. 진 쪽은 하나도 남기지 않고, 같은 시각의 다른 트레이너 예약은 그대로 된다. */
    @RepeatedTest(3)
    void overlappingSeriesSentTogetherLeaveExactlyOneWhole() throws Exception {
        List<MockHttpServletResponse> responses = race(List.of(
            () -> create(trainerA, linkAA, request(uuid(), monday, 3, "\"MON\",\"WED\"", "19:00", "20:00", "")),
            () -> create(trainerB, linkBC, request(uuid(), monday, 3, "\"WED\",\"MON\"", "19:30", "20:30", "")),
            () -> create(trainerA, linkAB, request(uuid(), monday.plusDays(14), 1, "\"WED\"", "18:30", "19:30", ""))));
        List<Integer> booked = List.of(count("trainer_pt_appointments", "link_id", linkAA),
            count("trainer_pt_appointments", "link_id", linkBC), count("trainer_pt_appointments", "link_id", linkAB));
        // linkAA 와 linkAB 는 트레이너가 같아 하나만 된다. linkBC 는 linkAA 와 시각이 겹쳐도 두 사람이 모두 달라 늘 된다.
        assertThat(booked).isIn(List.of(6, 6, 0), List.of(0, 6, 1));
        for (int i = 0; i < 3; i++) {
            if (booked.get(i) > 0) {
                assertThat(responses.get(i).getStatus()).isEqualTo(201);
            } else {
                refused(responses.get(i), 409, "DESK_SERIES_CONFLICT");
            }
        }
    }

    @Test
    void aTimeThatHasPassedIsShownAndNeverBooked() throws Exception {
        at(monday.atTime(19, 0));
        String request = request(uuid(), monday, 2, "\"MON\"", "19:00", "20:00", "");
        assertThat(values(ok(preview(trainerA, linkAA, request), 200).path("occurrences"), "conflict"))
            .containsExactly("PAST", "null");
        refused(create(trainerA, linkAA, request), 400, "DESK_INVALID");
        ok(create(trainerA, linkAA, request(uuid(), monday, 2, "\"MON\"", "19:00", "20:00", "\"" + monday + "\"")), 201);

        at(monday.atTime(18, 59));
        String tonight = request(uuid(), monday, 1, "\"MON\"", "19:00", "20:00", "");
        JsonNode booked = ok(create(trainerA, linkAA, tonight), 201);
        // 자정을 넘겨 다시 온 같은 요청도 처음 결과를 받는다.
        at(monday.plusDays(1).atTime(0, 1));
        assertThat(ok(create(trainerA, linkAA, tonight), 201)).isEqualTo(booked);
        refused(preview(trainerA, linkAA, tonight), 400, "DESK_INVALID");
    }

    static Stream<String> badPlans() {
        LocalDate day = LocalDate.now(KST).plusDays(7).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        String good = request(uuid(), day, 2, "\"MON\"", "19:00", "20:00", "");
        return Stream.of(
            "{}",
            good.replace("\"weeks\":2", "\"weeks\":0"), good.replace("\"weeks\":2", "\"weeks\":13"),
            good.replace("\"weeks\":2", "\"weeks\":\"2\""), good.replace("\"weeks\":2", "\"weeks\":2.0"),
            good.replace("[\"MON\"]", "[]"), good.replace("[\"MON\"]", "null"), good.replace("[\"MON\"]", "[null]"),
            good.replace("[\"MON\"]", "[\"mon\"]"), good.replace("[\"MON\"]", "[\"MONDAY\"]"),
            good.replace("\"20:00\"", "\"19:00\""), good.replace("\"20:00\"", "\"18:00\""),
            good.replace("\"20:00\"", "\"24:00\""), good.replace("\"19:00\"", "\"19:00:00\""),
            // 반복에 없는 날짜, 같은 날짜 두 번, 모두 제외
            request(uuid(), day, 2, "\"MON\"", "19:00", "20:00", "\"" + day.plusDays(1) + "\""),
            request(uuid(), day, 2, "\"MON\"", "19:00", "20:00", "\"" + day + "\",\"" + day + "\""),
            request(uuid(), day, 1, "\"MON\"", "19:00", "20:00", "\"" + day + "\""),
            request(uuid(), day, 2, "\"MON\"", "19:00", "20:00", "null"),
            // 37번 이상, 고른 요일이 기간에 없음, 지난 시작일, 너무 먼 시작일
            request(uuid(), day, 12, "\"MON\",\"TUE\",\"WED\",\"THU\"", "19:00", "20:00", ""),
            request(uuid(), LocalDate.now(KST).minusDays(1), 2, "\"MON\"", "19:00", "20:00", ""),
            request(uuid(), LocalDate.now(KST).plusDays(181), 2, "\"MON\"", "19:00", "20:00", ""),
            request(uuid(), LocalDate.of(9999, 12, 31), 12, "\"MON\"", "19:00", "20:00", ""));
    }

    @ParameterizedTest
    @MethodSource("badPlans")
    void aBadPlanIsRefusedAndStoresNothing(String plan) throws Exception {
        refused(preview(trainerA, linkAA, plan), 400, "DESK_INVALID");
        refused(create(trainerA, linkAA, plan), 400, "DESK_INVALID");
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isZero();
        assertThat(count("trainer_desk_series", "link_id", linkAA)).isZero();
    }

    @Test
    void theRequestNumberIsNeededToBook() throws Exception {
        for (String id : List.of("", "x", "null", uuid() + "0")) {
            String plan = request(id, monday, 1, "\"MON\"", "19:00", "20:00", "");
            ok(preview(trainerA, linkAA, plan), 200);
            refused(create(trainerA, linkAA, plan), 400, "DESK_INVALID");
        }
        assertThat(create(trainerA, linkAA, "{").getStatus()).isEqualTo(400);
        assertThat(create(trainerA, linkAA, "null").getStatus()).isEqualTo(400);
    }

    @Test
    void onlyTheTrainerOfALiveLinkCanPlanOrBook() throws Exception {
        String plan = request(uuid(), monday, 1, "\"MON\"", "19:00", "20:00", "");
        refused(preview(memberA, linkAA, plan), 403, "DESK_FORBIDDEN");
        refused(create(memberA, linkAA, plan), 403, "DESK_FORBIDDEN");
        for (String outsider : List.of(memberB, trainerB, user("ADMIN", "관리자"))) {
            // 잘못된 요청이어도 연결이 있는지는 알 수 없다.
            for (String body : List.of(plan, "{}")) {
                refused(preview(outsider, linkAA, body), 404, "DESK_NOT_FOUND");
                refused(create(outsider, linkAA, body), 404, "DESK_NOT_FOUND");
            }
        }
        for (String unknown : List.of(uuid(), "x", linkAA.toUpperCase())) {
            refused(create(trainerA, unknown, plan), 404, "DESK_NOT_FOUND");
        }
        disconnect(trainerA, linkAA);
        refused(preview(trainerA, linkAA, plan), 404, "DESK_NOT_FOUND");
        refused(create(trainerA, linkAA, plan), 404, "DESK_NOT_FOUND");
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isZero();
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aBookingThatMeetsAnUncommittedRevocationStoresNothing(Revocation revocation) throws Exception {
        refusedAfterUncommitted(revocation, List.of(
            () -> create(trainerA, linkAA, request(uuid(), monday, 3, "\"MON\"", "19:00", "20:00", ""))));
        assertThat(count("trainer_pt_appointments", "link_id", linkAA)).isZero();
        assertThat(count("trainer_desk_series", "link_id", linkAA)).isZero();
    }

    private static String request(String id, LocalDate start, int weeks, String days, String from, String to, String skip) {
        return ("{\"requestId\":\"%s\",\"startDate\":\"%s\",\"weeks\":%d,\"daysOfWeek\":[%s],\"startTime\":\"%s\","
            + "\"endTime\":\"%s\",\"skipDates\":[%s]}").formatted(id, start, weeks, days, from, to, skip);
    }

    private MockHttpServletResponse preview(String userId, String link, String body) throws Exception {
        return send(userId, post(DESK + "/links/{link}/series/preview", link), body);
    }

    private MockHttpServletResponse create(String userId, String link, String body) throws Exception {
        return send(userId, post(DESK + "/links/{link}/series", link), body);
    }
}
