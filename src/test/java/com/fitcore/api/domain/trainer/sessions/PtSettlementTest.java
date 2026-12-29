package com.fitcore.api.domain.trainer.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.pt.PtLessonCancellation;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 멈춘 연결의 정산과 남은 예약 취소. 공개 API 와 H2 로 확인하고 모두 합성 자료다.
 *
 * <p>paused_at 은 V38 이 만든다. 여기서 더하지 않으므로 V38 이 빠지면 이 시험이 실패한다.
 * <br>H2 는 InnoDB 의 공유 잠금, 인덱스 잠금, 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtSettlementTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String LIST = "/api/trainer/links/pt-settlements";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private PtAppointmentService calendar;
    @Autowired
    private PtSessionService sessions;
    @Autowired
    private PtSettlementService settlements;
    @Autowired
    private PtLessonCancellation cancellation;

    private final ObjectMapper json = new ObjectMapper();
    /** 정산은 실제 시각을 쓰므로 수업은 며칠 전에 있었던 것으로 만든다. */
    private final LocalDate day = LocalDate.now(KST).minusDays(3);

    private String trainer;
    private String member;
    private String link;
    private String otherMember;
    private String otherLink;

    private enum Stop { PAUSED, ENDED }

    @BeforeEach
    void setUp() throws Exception {
        at(day, "08:00");
        ReflectionTestUtils.setField(settlements, "clock", Clock.systemUTC());
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainer, member);
        otherMember = user("MEMBER");
        otherLink = connect(trainer, otherMember);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------ 한 번만 하는 정산

    /** 실제 해제 API 로 끊는다. 기존 PT API 는 계속 닫혀 있고 정산만 열린다. */
    @Test
    void anEndedLessonIsSettledOnceAfterARealDisconnect() throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed("10:00", "11:00");
        assertThat(call(member, delete("/api/trainer/links/" + link)).getStatus()).isEqualTo(204);
        for (String actor : List.of(trainer, member)) {
            assertThat(call(actor, get(sessions(link) + "/summary")).getStatus()).isEqualTo(404);
        }

        JsonNode open = ok(call(member, get(settlement(link))));
        assertThat(open).isEqualTo(ok(call(trainer, get(settlement(link)))));
        assertThat(open.path("state").asText()).isEqualTo("ENDED");
        assertThat(counts(open)).isEqualTo("10/0/0/10");
        assertThat(open.path("unprocessed")).containsExactly(lesson);

        String request = uuid();
        JsonNode settled = ok(settle(request, 1, lesson, "COMPLETED"));
        assertThat(counts(settled)).isEqualTo("10/1/1/9");
        assertThat(settled.path("unprocessedCount").asInt(-1)).isZero();
        assertThat(ok(settle(request, 1, lesson, "COMPLETED"))).as("응답을 잃은 재요청").isEqualTo(settled);
        assertThat(settle(request, 1, lesson, "NO_SHOW").getStatus()).as("같은 번호, 다른 내용").isEqualTo(409);
        for (String outcome : List.of("COMPLETED", "NO_SHOW")) {
            assertThat(settle(uuid(), 2, lesson, outcome).getStatus()).isEqualTo(409);
        }
        assertThat(events(link)).isEqualTo(2);
        assertThat(ok(call(member, get(settlement(link))))).isEqualTo(settled);
    }

    /** 재개하면 정산은 닫히고, 정산한 결과는 평소의 횟수에 그대로 이어진다. */
    @Test
    void aPauseIsSettledTheSameWayAndTheCountsContinueAfterResuming() throws Exception {
        ok(grant(0, 10));
        JsonNode first = confirmed("10:00", "11:00");
        JsonNode second = confirmed("12:00", "13:00");
        stop(Stop.PAUSED, "14:00");

        JsonNode open = ok(call(trainer, get(settlement(link))));
        assertThat(open.path("state").asText()).isEqualTo("PAUSED");
        assertThat(open.path("stoppedAt").asText()).isEqualTo(day + "T14:00:00+09:00");
        assertThat(open.path("unprocessed")).containsExactly(second, first);
        assertThat(counts(ok(settle(uuid(), 1, second, "NO_SHOW")))).isEqualTo("10/0/0/10");

        jdbc.update("UPDATE trainer_links SET paused_at = NULL WHERE link_id = ?", link);
        assertThat(call(trainer, get(settlement(link))).getStatus()).isEqualTo(409);
        assertThat(settle(uuid(), 2, first, "COMPLETED").getStatus()).isEqualTo(409);
        at(day, "15:00");
        JsonNode resumed = ok(call(member, get(sessions(link) + "/summary")));
        assertThat(resumed.path("version").asLong()).isEqualTo(2);
        assertThat(resumed.path("unprocessed")).containsExactly(first);
    }

    /**
     * 일시정지 중에는 평소의 정정도 404 이고 재개해야 정정할 수 있다. 멈춘 뒤에 정산한 결과는 정정해도 같은 멈춘 시각으로는
     * 되풀이할 수 없다. 실제로 다시 멈추면 새 시각이 저장되므로, 같은 시각으로 되돌리는 것은 이 규칙만 보려는 합성 상태다.
     */
    @Test
    void aSettledLessonStaysSettledEvenAfterItsResultIsReversed() throws Exception {
        ok(grant(0, 10));
        JsonNode reversedBefore = confirmed("09:00", "10:00");
        JsonNode lesson = confirmed("10:00", "11:00");
        at(day, "11:30");
        ok(outcome(1, reversedBefore, "COMPLETED"));
        ok(reverse(2));
        stop(Stop.PAUSED, "12:00");
        ok(settle(uuid(), 3, lesson, "COMPLETED"));
        assertThat(reverse(4).getStatus()).as("일시정지 중의 정정").isEqualTo(404);
        assertThat(events(link)).isEqualTo(4);

        jdbc.update("UPDATE trainer_links SET paused_at = NULL WHERE link_id = ?", link);
        ok(reverse(4));
        stop(Stop.PAUSED, "12:00");

        JsonNode after = ok(call(trainer, get(settlement(link))));
        assertThat(counts(after)).isEqualTo("10/0/0/10");
        // 멈추기 전에 정정한 수업은 멈출 때 미처리였으므로 한 번 기록할 수 있다.
        assertThat(after.path("unprocessed")).containsExactly(reversedBefore);
        assertThat(settle(uuid(), 5, lesson, "NO_SHOW").getStatus()).isEqualTo(409);
        assertThat(counts(ok(settle(uuid(), 5, reversedBefore, "COMPLETED")))).isEqualTo("10/1/1/9");
    }

    @Test
    void theNormalChargingRuleApplies() throws Exception {
        JsonNode beforeRegistration = confirmed("09:00", "10:00");
        JsonNode charged = confirmed("11:00", "12:00");
        JsonNode exhausted = confirmed("13:00", "14:00");
        at(day, "10:30");
        ok(grant(0, 1));
        stop(Stop.ENDED, "15:00");

        assertThat(counts(ok(settle(uuid(), 1, beforeRegistration, "COMPLETED")))).isEqualTo("1/1/0/1");
        assertThat(counts(ok(settle(uuid(), 2, charged, "COMPLETED")))).isEqualTo("1/2/1/0");
        assertThat(settle(uuid(), 3, exhausted, "COMPLETED").getStatus()).as("남은 횟수가 없다").isEqualTo(409);
        assertThat(counts(ok(settle(uuid(), 3, exhausted, "NO_SHOW")))).isEqualTo("1/2/1/0");
    }

    @Test
    void anUnregisteredLinkIsSettledWithoutInventingACount() throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        assertThat(counts(ok(settle(uuid(), 0, lesson, "COMPLETED")))).isEqualTo("null/1/0/null");
    }

    // ------------------------------------------------------------ 정산할 수 있는 수업

    @ParameterizedTest
    @EnumSource(Stop.class)
    void onlyConfirmedLessonsThatHadEndedAreSettled(Stop stop) throws Exception {
        ok(grant(0, 10));
        JsonNode atTheEnd = confirmed("10:00", "11:00");
        JsonNode inProgress = confirmed("11:00", "12:00");
        JsonNode future = confirmed("13:00", "14:00");
        JsonNode pending = proposed(link, day, "09:00", "09:30");
        JsonNode declined = ok(act(member, link, proposed(link, day, "09:30", "10:00"), "decline"));
        JsonNode cancelled = ok(act(member, link, confirmed("08:30", "09:00"), "cancel"));
        JsonNode foreign = confirmed(otherLink, otherMember, day, "15:00", "16:00");
        stop(stop, "11:00");

        for (String outcome : List.of("COMPLETED", "NO_SHOW")) {
            for (JsonNode refused : List.of(inProgress, future, pending, declined, cancelled)) {
                assertThat(settle(uuid(), 1, refused, outcome).getStatus()).isEqualTo(409);
            }
            assertThat(settle(uuid(), 1, foreign, outcome).getStatus()).isEqualTo(404);
        }
        assertThat(settle(uuid(), 0, atTheEnd, "COMPLETED").getStatus()).as("예전 원장 버전").isEqualTo(409);
        assertThat(call(trainer, post(settle(link, atTheEnd.path("id").asText()))
            .content(body(uuid(), 1, atTheEnd.path("version").asLong() + 1, "COMPLETED"))).getStatus())
            .as("다른 예약 버전").isEqualTo(409);
        assertThat(events(link)).isEqualTo(1);

        assertThat(ok(call(member, get(settlement(link)))).path("unprocessed")).containsExactly(atTheEnd);
        assertThat(ok(call(member, get(settlement(link) + "/lessons"))).toString())
            .isEqualTo("{\"items\":[{\"lesson\":%s,\"outcome\":null}],\"hasNext\":false}".formatted(atTheEnd));
        assertThat(counts(ok(settle(uuid(), 1, atTheEnd, "COMPLETED")))).isEqualTo("10/1/1/9");
    }

    /** 일시정지한 뒤에 해제해도 기준은 처음 멈춘 시각이다. */
    @Test
    void disconnectingAPausedLinkDoesNotOpenLaterLessons() throws Exception {
        JsonNode before = confirmed("10:00", "11:00");
        JsonNode after = confirmed("13:00", "14:00");
        stop(Stop.PAUSED, "12:00");
        stop(Stop.ENDED, "18:00");

        JsonNode open = ok(call(trainer, get(settlement(link))));
        assertThat(open.path("state").asText()).isEqualTo("ENDED");
        assertThat(open.path("stoppedAt").asText()).isEqualTo(day + "T12:00:00+09:00");
        assertThat(open.path("unprocessed")).containsExactly(before);
        assertThat(settle(uuid(), 0, after, "NO_SHOW").getStatus()).isEqualTo(409);
    }

    @Test
    void aStopTimeStoredInTheFutureOpensNoLessonThatHasNotEnded() throws Exception {
        LocalDate tomorrow = LocalDate.now(KST).plusDays(1);
        JsonNode lesson = confirmed(link, member, tomorrow, "10:00", "11:00");
        stop(Stop.PAUSED, tomorrow, "12:00");
        assertThat(ok(call(trainer, get(settlement(link)))).path("unprocessedCount").asInt(-1)).isZero();
        assertThat(settle(uuid(), 0, lesson, "COMPLETED").getStatus()).isEqualTo(409);
    }

    // ------------------------------------------------------------ 권한

    @Test
    void onlyTheMemberAndTheTrainerOfTheLinkSeeItAndOnlyTheTrainerWrites() throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        assertThat(call(trainer, get(settlement(link))).getStatus()).as("멈추지 않은 연결").isEqualTo(409);
        assertThat(settle(uuid(), 0, lesson, "COMPLETED").getStatus()).isEqualTo(409);
        stop(Stop.ENDED, "12:00");
        String newTrainer = user("TRAINER");
        connect(newTrainer, member);

        for (String outsider : List.of(otherMember, newTrainer, user("MEMBER"))) {
            for (MockHttpServletRequestBuilder request : List.of(get(settlement(link)), get(settlement(link) + "/lessons"),
                post(settle(link, id(lesson))).content(body(uuid(), 0, 2, "COMPLETED")))) {
                assertThat(call(outsider, request).getStatus()).isEqualTo(404);
            }
            assertThat(ok(call(outsider, get(LIST))).path("items")).isEmpty();
        }
        assertThat(call(member, post(settle(link, id(lesson))).content(body(uuid(), 0, 2, "COMPLETED"))).getStatus())
            .isEqualTo(403);
        for (String unknown : List.of(uuid(), link.toUpperCase(), "x")) {
            assertThat(call(trainer, get(settlement(unknown))).getStatus()).as(unknown).isIn(404, 409);
        }
        assertThat(call(trainer, get(settlement(link.toUpperCase()))).getStatus()).isEqualTo(404);
        assertThat(mockMvc.perform(get(settlement(link))).andReturn().getResponse().getStatus()).isIn(401, 403);

        // 데모 계정은 역할과 관계없이 막는다.
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
        assertThatThrownBy(() -> settlements.settlement(link)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("403");
        assertThatThrownBy(() -> settlements.list(0, 20)).hasMessageContaining("403");
        SecurityContextHolder.clearContext();
        assertThat(events(link)).isZero();
    }

    private enum Broken { TRAINER_SUSPENDED, TRAINER_RESTORED, MEMBER_CHANGED, CONSENT_WITHDRAWN, CONSENT_GIVEN_AGAIN,
        NOT_APPROVED, OTHER_SANDBOX }

    @ParameterizedTest
    @EnumSource(Broken.class)
    void anyBreakInTheApprovalClosesTheSettlementForBoth(Broken broken) throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        assertThat(call(trainer, get(settlement(link))).getStatus()).isEqualTo(200);

        switch (broken) {
            case TRAINER_SUSPENDED -> account(trainer, "TRAINER", "BANNED");
            case TRAINER_RESTORED -> {
                account(trainer, "TRAINER", "BANNED");
                account(trainer, "TRAINER", "ACTIVE");
            }
            case MEMBER_CHANGED -> account(member, "MEMBER", "ACTIVE");
            case CONSENT_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case CONSENT_GIVEN_AGAIN -> {
                privacy.withdraw(member, ConsentPurpose.SERVICE);
                privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
                // approved_at 은 초까지만 저장된다. 테스트는 한 초 안에 끝나므로 승인을 실제처럼 앞선 시각으로 옮긴다.
                jdbc.update("UPDATE trainer_memberships SET approved_at = ? WHERE link_id = ?", utc(day, "08:00"), link);
            }
            case NOT_APPROVED -> jdbc.update("UPDATE trainer_memberships SET link_id = NULL WHERE link_id = ?", link);
            case OTHER_SANDBOX -> jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'MEMBER_1'"
                + " WHERE user_id = ?", uuid(), member);
        }

        SecurityContextHolder.clearContext();
        for (String actor : List.of(trainer, member)) {
            // 토큰 필터가 정지된 계정과 합성 계정을 먼저 막을 수 있어 서비스도 직접 부른다.
            assertThat(call(actor, get(settlement(link))).getStatus()).isIn(401, 403, 404);
            SecurityContextHolder.getContext().setAuthentication(login(actor));
            assertThatThrownBy(() -> settlements.settlement(link)).hasMessageContaining("404");
            assertThatThrownBy(() -> settlements.lessons(link, 0, 20)).hasMessageContaining("404");
            assertThat(settlements.list(0, 20).items()).isEmpty();
            SecurityContextHolder.clearContext();
        }
        assertThat(settle(uuid(), 0, lesson, "COMPLETED").getStatus()).isIn(401, 403, 404);
        assertThat(events(link)).isZero();
    }

    /** 다시 신청하면 예전 신청은 RELEASED 가 되지만, 동의가 이어졌으므로 예전 정산은 남는다. 새 연결과 섞이지도 않는다. */
    @Test
    void aNewLinkOfTheSamePairNeitherClosesNorInheritsTheOldSettlement() throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        String renewed = connect(trainer, member);

        assertThat(counts(ok(call(trainer, get(sessions(renewed) + "/summary"))))).isEqualTo("null/0/0/null");
        assertThat(call(trainer, post(settle(renewed, id(lesson))).content(body(uuid(), 0, 2, "COMPLETED"))).getStatus())
            .isEqualTo(409);
        assertThat(counts(ok(settle(uuid(), 1, lesson, "COMPLETED")))).isEqualTo("10/1/1/9");
        assertThat(events(renewed)).isZero();
    }

    // ------------------------------------------------------------ 목록과 입력

    /** 08:30 KST 는 UTC 로 전날이다. 연결한 시각 말고는 응답에 더해진 것이 없다. */
    @ParameterizedTest
    @EnumSource(Stop.class)
    void theListAndTheDetailShowWhenTheLinkWasMade(Stop stop) throws Exception {
        jdbc.update("UPDATE trainer_links SET created_at = ? WHERE link_id = ?", utc(day, "08:30"), link);
        stop(stop, "12:00");

        for (String actor : List.of(trainer, member)) {
            JsonNode detail = ok(call(actor, get(settlement(link))));
            assertThat(detail.path("linkedAt").asText()).isEqualTo(day + "T08:30:00+09:00");
            assertThat(detail.path("stoppedAt").asText()).isEqualTo(day + "T12:00:00+09:00");
            List<String> fields = new ArrayList<>();
            detail.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactlyInAnyOrder("linkId", "applicationId", "state", "linkedAt", "stoppedAt",
                "version", "registered", "completed", "deducted", "remaining", "unprocessed", "unprocessedCount");
            assertThat(ok(call(actor, get(LIST))).path("items")).containsExactly(detail);
        }
    }

    @Test
    void stoppedLinksAndPastLessonsArePaged() throws Exception {
        ok(grant(0, 10));
        JsonNode first = confirmed("09:00", "10:00");
        JsonNode second = confirmed("10:00", "11:00");
        JsonNode third = confirmed("11:00", "12:00");
        assertThat(ok(call(trainer, get(LIST))).path("items")).as("활성 연결은 나오지 않는다").isEmpty();
        stop(Stop.ENDED, "13:00");
        ok(settle(uuid(), 1, first, "COMPLETED"));
        JsonNode settled = ok(settle(uuid(), 2, second, "NO_SHOW"));
        jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE link_id = ?", utc(day, "13:00"), otherLink);

        JsonNode lessons = ok(call(member, get(settlement(link) + "/lessons?page=0&size=2")));
        assertThat(lessons.path("hasNext").asBoolean()).isTrue();
        assertThat(lessons.path("items").path(0).path("lesson")).isEqualTo(third);
        assertThat(lessons.path("items").path(0).path("outcome").isNull()).isTrue();
        assertThat(lessons.path("items").path(1).path("outcome").asText()).isEqualTo("NO_SHOW");
        JsonNode rest = ok(call(member, get(settlement(link) + "/lessons?page=1&size=2")));
        assertThat(rest.path("hasNext").asBoolean(true)).isFalse();
        assertThat(rest.path("items")).hasSize(1);
        assertThat(rest.path("items").path(0).path("outcome").asText()).isEqualTo("COMPLETED");

        assertThat(ok(call(member, get(LIST))).path("items")).containsExactly(settled);
        JsonNode both = ok(call(trainer, get(LIST)));
        assertThat(both.path("items")).hasSize(2).contains(settled);
        assertThat(ok(call(trainer, get(LIST + "?size=1"))).path("hasNext").asBoolean()).isTrue();
        String applications = ok(call(member, get("/api/trainer/members/applications"))).toString();
        assertThat(applications).contains(settled.path("applicationId").asText()).doesNotContain(link);

        for (String page : List.of("?page=-1", "?size=0", "?size=51", "?page=x")) {
            assertThat(call(member, get(LIST + page)).getStatus()).as(page).isEqualTo(400);
            assertThat(call(member, get(settlement(link) + "/lessons" + page)).getStatus()).as(page).isEqualTo(400);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"version\":0,\"requestId\":\"x\",\"appointmentVersion\":2,\"outcome\":\"COMPLETED\"}",
        "{\"version\":0.5,\"requestId\":\"00000000-0000-0000-0000-000000000001\",\"appointmentVersion\":2,\"outcome\":\"COMPLETED\"}",
        "{\"version\":0,\"requestId\":\"00000000-0000-0000-0000-000000000001\",\"appointmentVersion\":2,\"outcome\":\"GRANT\"}",
        "{\"version\":0,\"requestId\":\"00000000-0000-0000-0000-000000000001\",\"outcome\":\"COMPLETED\"}"})
    void malformedRequestsAreRefused(String body) throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        assertThat(call(trainer, post(settle(link, id(lesson))).content(body)).getStatus()).isEqualTo(400);
        assertThat(events(link)).isZero();
    }

    // ------------------------------------------------------------ 남은 예약 취소

    /** 어느 시각에 멈춰도 확정 수업은 취소되거나 정산할 수 있거나 둘 중 정확히 하나다. */
    @ParameterizedTest
    @CsvSource({"09:59:59,CANCELLED", "10:00:00,CANCELLED", "10:59:59.999999,CANCELLED", "11:00:00,CONFIRMED",
        "11:00:00.000001,CONFIRMED", "23:00:00,CONFIRMED"})
    void everyConfirmedLessonIsEitherCancelledOrSettled(String time, String status) throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        int cancelled = stopAndCancel(link, day, time);

        assertThat(cancelled).isEqualTo(status.equals("CANCELLED") ? 1 : 0);
        assertThat(stored(lesson)).isEqualTo(status + "/" + (lesson.path("version").asLong() + cancelled));
        assertThat(ok(call(trainer, get(settlement(link)))).path("unprocessedCount").asInt()).isEqualTo(1 - cancelled);
    }

    @Test
    void stoppingCancelsOnlyWhatWasStillBookedAndDeletesNothing() throws Exception {
        JsonNode ended = confirmed("09:00", "10:00");
        JsonNode endedProposal = proposed(link, day, "10:00", "10:30");
        JsonNode inProgress = confirmed("11:30", "12:30");
        JsonNode proposal = proposed(link, day.plusDays(1), "08:00", "09:00");
        JsonNode future = confirmed(link, member, day.plusDays(40), "00:00", "01:00");
        JsonNode declined = ok(act(member, link, proposed(link, day.plusDays(2), "10:00", "11:00"), "decline"));
        JsonNode foreign = confirmed(otherLink, otherMember, day.plusDays(1), "10:00", "11:00");
        int rows = appointments();

        assertThat(stopAndCancel(link, day, "12:00")).isEqualTo(3);
        for (JsonNode changed : List.of(inProgress, proposal, future)) {
            assertThat(stored(changed)).isEqualTo("CANCELLED/" + (changed.path("version").asLong() + 1));
        }
        for (JsonNode kept : List.of(ended, endedProposal, declined, foreign)) {
            assertThat(stored(kept)).isEqualTo(kept.path("status").asText() + "/" + kept.path("version"));
        }
        assertThat(stopAndCancel(link, day, "12:00")).as("다시 불러도 바뀌지 않는다").isZero();
        assertThat(stored(future)).isEqualTo("CANCELLED/" + (future.path("version").asLong() + 1));
        assertThat(appointments()).isEqualTo(rows);
    }

    @Test
    void theCancellationBelongsToTheCallersTransaction() throws Exception {
        JsonNode future = confirmed("10:00", "11:00");
        Instant stopped = utc(day, "09:00").toInstant(ZoneOffset.UTC);
        assertThatThrownBy(() -> cancellation.cancelUnfinished(link, stopped))
            .isInstanceOf(IllegalTransactionStateException.class);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(cancellation.cancelUnfinished(link, stopped)).isEqualTo(1);
            status.setRollbackOnly();
        });
        assertThat(stored(future)).isEqualTo("CONFIRMED/" + future.path("version"));
    }

    /** 멈추는 중에 들어온 수락은 커밋을 기다린 뒤 거절되고, 취소를 되돌리지 못한다. */
    @Test
    void anAcceptanceCannotSlipInWhileALinkIsBeingEnded() throws Exception {
        JsonNode proposal = proposed(link, day, "10:00", "11:00");
        MockHttpServletResponse late = whileUncommitted(() -> {
            mark(Stop.ENDED, day, "09:00");
            assertThat(cancellation.cancelUnfinished(link, utc(day, "09:00").toInstant(ZoneOffset.UTC))).isEqualTo(1);
        }, () -> act(member, link, proposal, "accept"));
        assertThat(late.getStatus()).isEqualTo(404);
        assertThat(stored(proposal)).isEqualTo("CANCELLED/" + (proposal.path("version").asLong() + 1));
    }

    // ------------------------------------------------------------ 동시 실행

    @RepeatedTest(5)
    void twoSettlementsOfOneLessonRecordItOnce() throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> pending = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            for (String outcome : List.of("COMPLETED", "NO_SHOW")) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return settle(uuid(), 1, lesson, outcome);
                }));
            }
            start.countDown();
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<MockHttpServletResponse> response : pending) statuses.add(response.get(20, TimeUnit.SECONDS).getStatus());
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(events(link)).isEqualTo(2);
    }

    @Test
    void settlingWaitsForAResumeOrAWithdrawalAndSeesItsResult() throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.PAUSED, "12:00");
        assertThat(whileUncommitted(() -> jdbc.update("UPDATE trainer_links SET paused_at = NULL WHERE link_id = ?", link),
            () -> settle(uuid(), 0, lesson, "COMPLETED")).getStatus()).isEqualTo(409);
        stop(Stop.ENDED, "12:00");
        assertThat(whileUncommitted(() -> privacy.withdraw(member, ConsentPurpose.SERVICE),
            () -> settle(uuid(), 0, lesson, "COMPLETED")).getStatus()).isEqualTo(404);
        assertThat(events(link)).isZero();
    }

    /** H2 의 진짜 잠금 시간 초과. 저장된 것이 없고 같은 번호로 다시 보내면 한 번 기록된다. */
    @Test
    void aLockTimeoutIsBusyAndCanBeRetried() throws Exception {
        JsonNode lesson = confirmed("10:00", "11:00");
        stop(Stop.ENDED, "12:00");
        String request = uuid();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            MockHttpServletResponse busy = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.queryForList("SELECT link_id FROM trainer_links WHERE link_id = ? FOR UPDATE", link);
                try {
                    return pool.submit(() -> settle(request, 0, lesson, "NO_SHOW")).get(60, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(body(busy, 409).path("code").asText()).isEqualTo("TRAINER_PT_BUSY");
        }
        assertThat(events(link)).isZero();
        ok(settle(request, 0, lesson, "NO_SHOW"));
        assertThat(events(link)).isEqualTo(1);
    }

    // ------------------------------------------------------------ 플래그

    @Test
    void nothingIsRegisteredUnlessEveryFlagIsTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(
            PtSettlementService.class, PtSettlementGate.class, PtLessonCancellation.class, PtSettlementController.class);
        for (String[] flags : new String[][] {{}, {"fit.trainer.enabled=true"},
            {"fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true"},
            {"fit.trainer.enabled=true", "fit.trainer.pt.sessions.enabled=true"}}) {
            runner.withPropertyValues(flags).run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean(PtSettlementService.class)
                    .doesNotHaveBean(PtSettlementGate.class).doesNotHaveBean(PtLessonCancellation.class);
                // 컨트롤러는 남아도 서비스가 없으면 404 다.
                context.getBeansOfType(PtSettlementController.class).values().forEach(controller -> {
                    assertThatThrownBy(() -> controller.list(0, 20)).hasMessageContaining("404");
                    assertThatThrownBy(() -> controller.settlement(uuid())).hasMessageContaining("404");
                });
            });
        }
    }

    // ------------------------------------------------------------ 요청

    private MockHttpServletResponse settle(String requestId, long version, JsonNode lesson, String outcome)
        throws Exception {
        return call(trainer, post(settle(link, id(lesson)))
            .content(body(requestId, version, lesson.path("version").asLong(), outcome)));
    }

    private static String body(String requestId, long version, long appointmentVersion, String outcome) {
        return "{\"version\":%d,\"requestId\":\"%s\",\"appointmentVersion\":%d,\"outcome\":\"%s\"}"
            .formatted(version, requestId, appointmentVersion, outcome);
    }

    private static String settlement(String linkId) {
        return "/api/trainer/links/" + linkId + "/pt-settlement";
    }

    private static String settle(String linkId, String appointmentId) {
        return settlement(linkId) + "/lessons/" + appointmentId + "/outcome";
    }

    private static String sessions(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/sessions";
    }

    private MockHttpServletResponse grant(long version, int quantity) throws Exception {
        return call(trainer, post(sessions(link) + "/grants").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"quantity\":%d}".formatted(version, uuid(), quantity)));
    }

    private MockHttpServletResponse outcome(long version, JsonNode lesson, String outcome) throws Exception {
        return call(trainer, post(sessions(link) + "/appointments/" + id(lesson) + "/outcome")
            .content(body(uuid(), version, lesson.path("version").asLong(), outcome)));
    }

    /** 이 연결의 마지막 결과를 평소의 API 로 정정한다. */
    private MockHttpServletResponse reverse(long version) throws Exception {
        String event = jdbc.queryForList("SELECT event_id FROM trainer_pt_session_events WHERE link_id = ?"
            + " AND kind = 'COMPLETED' ORDER BY ledger_version", String.class, link).getLast();
        return call(trainer, post(sessions(link) + "/reversals").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"WRONG_OUTCOME\"}"
                .formatted(version, uuid(), event)));
    }

    private JsonNode proposed(String linkId, LocalDate date, String start, String end) throws Exception {
        return body(call(trainer, post("/api/trainer/pt/links/" + linkId + "/appointments").content(
            "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(date, start, end))), 201);
    }

    private JsonNode confirmed(String start, String end) throws Exception {
        return confirmed(link, member, day, start, end);
    }

    private JsonNode confirmed(String linkId, String memberId, LocalDate date, String start, String end) throws Exception {
        return ok(act(memberId, linkId, proposed(linkId, date, start, end), "accept"));
    }

    private MockHttpServletResponse act(String actor, String linkId, JsonNode appointment, String action) throws Exception {
        return call(actor, post("/api/trainer/pt/links/" + linkId + "/appointments/" + id(appointment) + "/" + action)
            .content("{\"version\":" + appointment.path("version") + "}"));
    }

    /** 이 기능들의 응답은 오류까지 모두 no-store 여야 한다. */
    private MockHttpServletResponse call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.createToken(login(actor), null)))
            .andReturn().getResponse();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return response;
    }

    private UsernamePasswordAuthenticationToken login(String actor) {
        return new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(actor).orElseThrow()), null, List.of());
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        return body(response, 200);
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(status);
        return json.readTree(body);
    }

    // ------------------------------------------------------------ 확인

    private static String id(JsonNode appointment) {
        return appointment.path("id").asText();
    }

    /** 등록/완료/차감/잔여 */
    private static String counts(JsonNode state) {
        return state.path("registered") + "/" + state.path("completed") + "/" + state.path("deducted") + "/"
            + state.path("remaining");
    }

    /** 상태/버전 */
    private String stored(JsonNode appointment) {
        return jdbc.queryForObject("SELECT status, version FROM trainer_pt_appointments WHERE appointment_id = ?",
            (rs, row) -> rs.getString("status") + "/" + rs.getLong("version"), id(appointment));
    }

    private int appointments() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_appointments", Integer.class);
    }

    private int events(String linkId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?", Integer.class, linkId);
    }

    // ------------------------------------------------------------ 멈추기와 준비

    private void stop(Stop stop, String time) {
        stop(stop, day, time);
    }

    private void stop(Stop stop, LocalDate date, String time) {
        assertThat(mark(stop, date, time)).isEqualTo(1);
    }

    /** 일시정지는 V38 의 약속대로 active_marker 를 1 로 둔다. */
    private int mark(Stop stop, LocalDate date, String time) {
        return jdbc.update(stop == Stop.PAUSED ? "UPDATE trainer_links SET paused_at = ? WHERE link_id = ?"
            : "UPDATE trainer_links SET revoked_at = ?, active_marker = NULL WHERE link_id = ?", utc(date, time), link);
    }

    /** settlement.md 의 순서대로 멈추고 취소한다. */
    private int stopAndCancel(String linkId, LocalDate date, String time) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForList("SELECT link_id FROM trainer_links WHERE link_id = ? FOR UPDATE", linkId);
            jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE link_id = ?", utc(date, time), linkId);
            return cancellation.cancelUnfinished(linkId, utc(date, time).toInstant(ZoneOffset.UTC));
        });
    }

    private static LocalDateTime utc(LocalDate date, String time) {
        return LocalDateTime.ofInstant(date.atTime(LocalTime.parse(time)).atZone(KST).toInstant(), ZoneOffset.UTC);
    }

    /** change 를 커밋하기 전에 도착한 요청이 기다리는지 보고, 커밋한 뒤의 응답을 돌려준다. */
    private MockHttpServletResponse whileUncommitted(Runnable change, Callable<MockHttpServletResponse> request)
        throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<MockHttpServletResponse> late = new TransactionTemplate(transactionManager).execute(status -> {
                change.run();
                Future<MockHttpServletResponse> waiting = pool.submit(request);
                try {
                    // H2 의 잠금 대기 한도보다 짧아야 한다.
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                assertThat(waiting.isDone()).as("커밋 전에 끝나면 안 된다").isFalse();
                return waiting;
            });
            return late.get(20, TimeUnit.SECONDS);
        }
    }

    private void at(LocalDate date, String time) {
        Clock now = Clock.fixed(date.atTime(LocalTime.parse(time)).atZone(KST).toInstant(), KST);
        ReflectionTestUtils.setField(calendar, "clock", now);
        ReflectionTestUtils.setField(sessions, "clock", now);
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        account(userId, role, "ACTIVE");
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    /** 정지와 복구는 모두 epoch 를 올린다. */
    private void account(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainerId, String memberId) throws Exception {
        String code = ok(call(trainerId, post("/api/trainer/members/code"))).path("code").asText();
        String application = ok(call(memberId, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code)))).path("applicationId").asText();
        return ok(call(trainerId, post("/api/trainer/members/{id}/approve", application))).path("linkId").asText();
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
