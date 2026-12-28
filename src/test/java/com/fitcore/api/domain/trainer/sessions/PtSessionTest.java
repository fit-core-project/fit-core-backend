package com.fitcore.api.domain.trainer.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments.Appointment;
import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments.Status;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.GlobalExceptionHandler;

/**
 * PT 횟수 원장을 공개 API 로 확인한다. 로그인 토큰, 역할, 승인된 연결, 동의, 철회, V25 테이블과 커밋은 모두 실제 코드와 H2 다.
 * V24 예약만 대역이다. 대역도 실제 테이블을 읽고 FOR UPDATE 로 잠근다. 모두 합성 자료다.
 *
 * <p>H2 는 InnoDB 의 인덱스 잠금과 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtSessionTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private NamedParameterJdbcTemplate namedJdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private PtSessionGate gate;
    @Autowired
    private PtSessionService sessions;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    /** 2026-12-29 는 화요일이다. 이번 주는 12-28(월)부터 2027-01-03(일)까지다. */
    @BeforeEach
    void connectTrainerAndMember() throws Exception {
        at("2026-12-29T09:00");
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainer, member);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------ 인수 예시

    @Test
    void theAcceptanceExampleRunsFromRegistrationToCorrection() throws Exception {
        JsonNode empty = summary(member);
        assertThat(fields(empty)).containsExactlyInAnyOrder("version", "registered", "completed", "deducted", "remaining",
            "futureConfirmed", "weekConfirmed", "weekPending", "nextAppointment", "unprocessed", "unprocessedCount");
        assertThat(empty.path("version").asLong()).isZero();
        assertThat(counts(empty)).isEqualTo("null/0/0/null");
        assertThat(empty.path("nextAppointment").isNull()).isTrue();

        // 10회 등록, 이번 주 2회 확정: 예약만으로는 줄지 않는다.
        assertThat(counts(ok(grant(0, 10)))).isEqualTo("10/0/0/10");
        String tuesday = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        String thursday = lesson("2026-12-31", "18:00", "19:00", "CONFIRMED");
        lesson("2027-01-02", "10:00", "11:00", "PENDING");
        lesson("2027-01-04", "10:00", "11:00", "CONFIRMED");
        lesson("2026-12-30", "10:00", "11:00", "CANCELLED");
        lesson("2026-12-30", "12:00", "13:00", "DECLINED");
        JsonNode booked = summary(trainer);
        assertThat(counts(booked)).isEqualTo("10/0/0/10");
        assertThat(schedule(booked)).isEqualTo("future=3 week=2/1 unprocessed=0");
        assertThat(booked.path("nextAppointment")).isEqualTo(json.readTree(("{\"id\":\"%s\",\"linkId\":\"%s\","
            + "\"date\":\"2026-12-29\",\"startTime\":\"10:00\",\"endTime\":\"11:00\",\"status\":\"CONFIRMED\","
            + "\"version\":0}").formatted(tuesday, link)));

        // 끝난 한 건을 완료해야 9 가 된다.
        at("2026-12-29T11:00");
        assertThat(schedule(summary(member))).isEqualTo("future=2 week=2/1 unprocessed=1");
        assertThat(summary(member).path("unprocessed").findValuesAsText("id")).containsExactly(tuesday);
        String completion = uuid();
        JsonNode completed = ok(outcome(completion, 1, tuesday, "COMPLETED"));
        assertThat(counts(completed)).isEqualTo("10/1/1/9");
        assertThat(schedule(completed)).isEqualTo("future=2 week=2/1 unprocessed=0");

        // 같은 요청을 다시 보내도 9.
        assertThat(ok(outcome(completion, 1, tuesday, "COMPLETED"))).isEqualTo(completed);
        assertThat(ok(outcome(completion.toUpperCase(), 1, tuesday, "COMPLETED"))).isEqualTo(completed);
        assertThat(events()).isEqualTo(2);

        // 다른 건 불참은 9 그대로.
        at("2026-12-31T19:00");
        assertThat(counts(ok(outcome(uuid(), 2, thursday, "NO_SHOW")))).isEqualTo("10/1/1/9");

        // 완료를 정정하면 10 으로 돌아가고 수업은 다시 미처리가 된다.
        String completionEvent = event("COMPLETED");
        JsonNode corrected = ok(reverse(uuid(), 3, completionEvent, "WRONG_OUTCOME"));
        assertThat(counts(corrected)).isEqualTo("10/0/0/10");
        assertThat(corrected.path("version").asLong()).isEqualTo(4);
        assertThat(corrected.path("unprocessed").findValuesAsText("id")).containsExactly(tuesday);
        assertThat(counts(ok(outcome(uuid(), 4, tuesday, "NO_SHOW")))).isEqualTo("10/0/0/10");
    }

    // ------------------------------------------------------------ 소급 차감, 연장, 소진

    @Test
    void lessonsFromBeforeRegistrationAreKeptButNeverChargedLater() throws Exception {
        String recorded = lesson("2026-12-28", "10:00", "11:00", "CONFIRMED");
        String forgotten = lesson("2026-12-28", "12:00", "13:00", "CONFIRMED");
        String running = lesson("2026-12-29", "08:30", "09:30", "CONFIRMED");
        assertThat(counts(ok(outcome(uuid(), 0, recorded, "COMPLETED")))).isEqualTo("null/1/0/null");

        assertThat(counts(ok(grant(1, 10)))).isEqualTo("10/1/0/10");
        // 등록 전에 끝난 수업은 등록 뒤에 처리하거나 정정하고 다시 처리해도 차감하지 않는다.
        assertThat(counts(ok(outcome(uuid(), 2, forgotten, "COMPLETED")))).isEqualTo("10/2/0/10");
        ok(reverse(uuid(), 3, event("COMPLETED"), "ENTRY_ERROR"));
        String reopened = summary(trainer).path("unprocessed").path(0).path("id").asText();
        assertThat(counts(ok(outcome(uuid(), 4, reopened, "COMPLETED")))).isEqualTo("10/2/0/10");

        // 등록한 뒤에 끝난 수업부터 차감한다.
        at("2026-12-29T09:30");
        assertThat(counts(ok(outcome(uuid(), 5, running, "COMPLETED")))).isEqualTo("10/3/1/9");
    }

    @Test
    void anExhaustedPackageRefusesUntilExtendedAndTheOldHistoryStays() throws Exception {
        ok(grant(0, 1));
        String first = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        String second = lesson("2026-12-29", "11:00", "12:00", "CONFIRMED");
        String third = lesson("2026-12-29", "12:00", "13:00", "CONFIRMED");
        at("2026-12-29T13:00");
        assertThat(counts(ok(outcome(uuid(), 1, first, "COMPLETED")))).isEqualTo("1/1/1/0");

        assertThat(outcome(uuid(), 2, second, "COMPLETED").getStatus()).isEqualTo(409);
        assertThat(counts(summary(member))).isEqualTo("1/1/1/0");
        // 불참은 차감이 없으므로 소진돼도 기록할 수 있다.
        assertThat(counts(ok(outcome(uuid(), 2, third, "NO_SHOW")))).isEqualTo("1/1/1/0");

        List<JsonNode> before = items(history(member, ""));
        assertThat(counts(ok(grant(3, 5)))).isEqualTo("6/1/1/5");
        assertThat(counts(ok(outcome(uuid(), 4, second, "COMPLETED")))).isEqualTo("6/2/2/4");
        List<JsonNode> after = items(history(member, ""));
        assertThat(after).hasSize(5);
        assertThat(after.subList(2, 5)).isEqualTo(before);
    }

    // ------------------------------------------------------------ 정정

    @Test
    void correctionsNeverPushTheRemainderBelowZeroAndHappenOnce() throws Exception {
        ok(grant(0, 2));
        String granted = event("GRANT");
        String lesson = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        at("2026-12-29T11:00");
        ok(outcome(uuid(), 1, lesson, "COMPLETED"));
        String completed = event("COMPLETED");

        assertThat(reverse(uuid(), 2, granted, "ENTRY_ERROR").getStatus()).isEqualTo(409);
        assertThat(counts(summary(trainer))).isEqualTo("2/1/1/1");
        ok(grant(2, 1));
        assertThat(counts(ok(reverse(uuid(), 3, granted, "ENTRY_ERROR")))).isEqualTo("1/1/1/0");

        assertThat(reverse(uuid(), 4, granted, "DUPLICATE").getStatus()).isEqualTo(409);
        assertThat(reverse(uuid(), 4, event("REVERSAL"), "ENTRY_ERROR").getStatus()).isEqualTo(409);
        assertThat(reverse(uuid(), 4, uuid(), "ENTRY_ERROR").getStatus()).isEqualTo(404);
        assertThat(counts(ok(reverse(uuid(), 4, completed, "DUPLICATE")))).isEqualTo("1/0/0/1");
        // 등록이 모두 정정되면 다시 미등록이다.
        assertThat(counts(ok(reverse(uuid(), 5, newest("GRANT"), "ENTRY_ERROR")))).isEqualTo("null/0/0/null");
        assertThat(events()).isEqualTo(6);
    }

    /** 등록을 정정해서 이미 차감한 수업을 나중 등록으로 떠넘기는 것도 소급 차감이다. */
    @Test
    void correctingARegistrationCannotMoveAChargeOntoALaterOne() throws Exception {
        ok(grant(0, 1));
        String first = event("GRANT");
        String lesson = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        at("2026-12-29T11:00");
        ok(outcome(uuid(), 1, lesson, "COMPLETED"));
        at("2026-12-29T11:01");
        ok(grant(2, 10));
        ok(grant(3, 10));
        // 수업 전의 등록이 남아 있으면 나중의 중복 등록은 정정할 수 있다.
        assertThat(counts(ok(reverse(uuid(), 4, newest("GRANT"), "DUPLICATE")))).isEqualTo("11/1/1/10");
        assertThat(reverse(uuid(), 5, first, "ENTRY_ERROR").getStatus()).isEqualTo(409);

        // 완료를 먼저 정정하면 된다. 다시 기록한 수업은 정정된 등록에도, 나중 등록에도 차감하지 않는다.
        ok(reverse(uuid(), 5, event("COMPLETED"), "ENTRY_ERROR"));
        assertThat(counts(ok(reverse(uuid(), 6, first, "ENTRY_ERROR")))).isEqualTo("10/0/0/10");
        assertThat(counts(ok(outcome(uuid(), 7, lesson, "COMPLETED")))).isEqualTo("10/1/0/10");
    }

    // ------------------------------------------------------------ 처리할 수 있는 예약

    @Test
    void onlyAnEndedConfirmedCurrentAppointmentOfThisLinkCanBeRecordedOnce() throws Exception {
        ok(grant(0, 10));
        at("2026-12-29T12:00");
        for (String status : List.of("PENDING", "DECLINED", "CANCELLED")) {
            String unconfirmed = lesson("2026-12-29", "10:00", "11:00", status);
            for (String result : List.of("COMPLETED", "NO_SHOW")) {
                assertThat(outcome(uuid(), 1, unconfirmed, result).getStatus()).as(status).isEqualTo(409);
            }
        }
        String notEnded = lesson("2026-12-29", "11:30", "12:01", "CONFIRMED");
        assertThat(outcome(uuid(), 1, notEnded, "COMPLETED").getStatus()).isEqualTo(409);
        assertThat(outcome(uuid(), 1, uuid(), "COMPLETED").getStatus()).isEqualTo(404);

        String otherLink = connect(user("TRAINER"), user("MEMBER"));
        String foreign = lesson(otherLink, "2026-12-29", "10:00", "11:00", "CONFIRMED");
        assertThat(outcome(uuid(), 1, foreign, "COMPLETED").getStatus()).isEqualTo(404);

        String lesson = lesson("2026-12-29", "09:00", "10:00", "CONFIRMED");
        reschedule(lesson, "2026-12-29", "10:00", "11:00");
        assertThat(outcome(uuid(), 1, lesson, "COMPLETED").getStatus()).as("오래된 예약 버전").isEqualTo(409);
        // 받아들이면 저장된 ID 와 요청의 ID 가 달라 같은 요청을 다시 보냈을 때 409 가 된다.
        assertThat(write(trainer, link, "/appointments/" + lesson.toUpperCase() + "/outcome",
            outcomeBody(uuid(), 1, 1, "COMPLETED")).getStatus()).as("대소문자만 다른 ID").isEqualTo(404);
        assertThat(counts(ok(write(trainer, link, "/appointments/" + lesson + "/outcome",
            outcomeBody(uuid(), 1, 1, "COMPLETED"))))).isEqualTo("10/1/1/9");

        // V24 가 막아야 하지만, 기록한 뒤 일정이 바뀌어도 같은 수업을 두 번 처리하지 않는다.
        reschedule(lesson, "2026-12-29", "11:00", "11:30");
        for (String result : List.of("COMPLETED", "NO_SHOW")) {
            assertThat(write(trainer, link, "/appointments/" + lesson + "/outcome", outcomeBody(uuid(), 2, 2, result))
                .getStatus()).isEqualTo(409);
        }
        assertThat(counts(summary(member))).isEqualTo("10/1/1/9");
        assertThat(events()).isEqualTo(2);
    }

    // ------------------------------------------------------------ 멱등과 입력

    @Test
    void anAlteredReplayOrAStaleVersionConflictsAndChangesNothing() throws Exception {
        String registration = uuid();
        JsonNode first = ok(grant(registration, 0, 10));
        assertThat(ok(grant(registration, 0, 10))).isEqualTo(first);
        assertThat(grant(registration, 0, 11).getStatus()).isEqualTo(409);
        assertThat(grant(registration, 1, 10).getStatus()).isEqualTo(409);
        for (long stale : new long[] {0, 2, 999}) {
            assertThat(grant(stale, 1).getStatus()).isEqualTo(409);
        }

        String lesson = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        String other = lesson("2026-12-29", "11:00", "12:00", "CONFIRMED");
        at("2026-12-29T12:00");
        String recording = uuid();
        ok(outcome(recording, 1, lesson, "COMPLETED"));
        assertThat(outcome(recording, 1, lesson, "NO_SHOW").getStatus()).isEqualTo(409);
        assertThat(outcome(recording, 1, other, "COMPLETED").getStatus()).isEqualTo(409);
        assertThat(write(trainer, link, "/appointments/" + lesson + "/outcome", outcomeBody(recording, 1, 7, "COMPLETED"))
            .getStatus()).isEqualTo(409);
        // 다른 종류의 요청에 같은 번호를 다시 써도 막는다.
        assertThat(outcome(registration, 0, other, "COMPLETED").getStatus()).isEqualTo(409);

        String correction = uuid();
        String completed = event("COMPLETED");
        JsonNode corrected = ok(reverse(correction, 2, completed, "ENTRY_ERROR"));
        assertThat(ok(reverse(correction, 2, completed, "ENTRY_ERROR"))).isEqualTo(corrected);
        assertThat(reverse(correction, 2, completed, "DUPLICATE").getStatus()).isEqualTo(409);
        assertThat(reverse(correction, 2, event("GRANT"), "ENTRY_ERROR").getStatus()).isEqualTo(409);
        assertThat(events()).isEqualTo(3);
    }

    @Test
    void malformedInputIsRefusedInsteadOfBeingRounded() throws Exception {
        String lesson = lesson("2026-12-28", "10:00", "11:00", "CONFIRMED");
        String grant = "{\"version\":0,\"requestId\":\"%s\",\"quantity\":10}".formatted(uuid());
        for (String quantity : List.of("0", "-1", "1.5", "null", "\"열\"", "10000000000", "1e400")) {
            assertRejected("/grants", grant.replace("\"quantity\":10", "\"quantity\":" + quantity));
        }
        for (String version : List.of("-1", "0.5", "null", "\"\"")) {
            assertRejected("/grants", grant.replace("\"version\":0", "\"version\":" + version));
        }
        assertRejected("/grants", grant.replaceAll("\"requestId\":\"[^\"]+\"", "\"requestId\":\"1\""));
        assertRejected("/grants", grant.replaceAll("\"requestId\":\"[^\"]+\",", ""));
        assertRejected("/grants", "");
        assertRejected("/grants", "[]");

        String outcomes = "/appointments/" + lesson + "/outcome";
        String outcome = outcomeBody(uuid(), 0, 0, "COMPLETED");
        assertRejected(outcomes, outcome.replace("\"COMPLETED\"", "\"CANCELLED\""));
        assertRejected(outcomes, outcome.replace("\"COMPLETED\"", "null"));
        assertRejected(outcomes, outcome.replace("\"COMPLETED\"", "0"));
        assertRejected(outcomes, outcome.replace("\"appointmentVersion\":0", "\"appointmentVersion\":null"));

        String reversal = "{\"version\":0,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"ENTRY_ERROR\"}"
            .formatted(uuid(), uuid());
        assertRejected("/reversals", reversal.replace("ENTRY_ERROR", "무릎 통증"));
        assertRejected("/reversals", reversal.replaceAll("\"eventId\":\"[^\"]+\"", "\"eventId\":\"1\""));

        for (String page : List.of("?page=-1", "?size=0", "?size=51", "?page=first")) {
            assertThat(history(member, page).getStatus()).as(page).isEqualTo(400);
        }
        assertThat(events()).isZero();
    }

    // ------------------------------------------------------------ 권한과 철회

    @Test
    void theMemberReadsTheTrainerWritesAndEveryoneElseSeesNothing() throws Exception {
        ok(grant(0, 10));
        String lesson = lesson("2026-12-29", "08:00", "09:00", "CONFIRMED");
        String granted = event("GRANT");
        assertThat(summary(member)).isEqualTo(summary(trainer));
        assertThat(items(history(member, ""))).isEqualTo(items(history(trainer, "")));

        String otherTrainer = user("TRAINER");
        String otherMember = user("MEMBER");
        connect(otherTrainer, otherMember);
        for (String actor : List.of(member, otherTrainer, otherMember, user("ADMIN"))) {
            int refused = actor.equals(member) ? 403 : 404;
            assertThat(write(actor, link, "/grants", grantBody(uuid(), 1, 5)).getStatus()).isEqualTo(refused);
            assertThat(write(actor, link, "/appointments/" + lesson + "/outcome", outcomeBody(uuid(), 1, 0, "COMPLETED"))
                .getStatus()).isEqualTo(refused);
            assertThat(write(actor, link, "/reversals", reversalBody(uuid(), 1, granted, "ENTRY_ERROR")).getStatus())
                .isEqualTo(refused);
            if (!actor.equals(member)) {
                assertThat(call(actor, get(api(link) + "/summary")).getStatus()).isEqualTo(404);
                assertThat(history(actor, "").getStatus()).isEqualTo(404);
            }
        }
        assertThat(mockMvc.perform(get(api(link) + "/summary")).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(events()).isEqualTo(1);
    }

    @Test
    void anEndedLinkIsClosedForGoodAndANewApprovalStartsEmpty() throws Exception {
        String registration = uuid();
        ok(grant(registration, 0, 10));
        String granted = event("GRANT");
        String lesson = lesson("2026-12-29", "08:00", "09:00", "CONFIRMED");
        String ended = link;

        privacy.withdraw(member, ConsentPurpose.SERVICE);
        assertClosed(ended, registration, lesson);
        privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        assertClosed(ended, registration, lesson);

        link = connect(trainer, member);
        assertClosed(ended, registration, lesson);
        JsonNode fresh = summary(member);
        assertThat(fresh.path("version").asLong()).isZero();
        assertThat(counts(fresh)).isEqualTo("null/0/0/null");
        assertThat(schedule(fresh)).isEqualTo("future=0 week=0/0 unprocessed=0");
        assertThat(items(history(trainer, ""))).isEmpty();
        // 예전 연결의 사건과 예약은 새 연결로도 건드릴 수 없다.
        assertThat(reverse(uuid(), 0, granted, "ENTRY_ERROR").getStatus()).isEqualTo(404);
        assertThat(outcome(uuid(), 0, lesson, "COMPLETED").getStatus()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, ended)).isEqualTo(1);
    }

    private enum Revocation { DISCONNECTED, TRAINER_SUSPENDED, SERVICE_WITHDRAWN }

    /** 첫 확인은 통과했지만 철회를 기다린 쓰기는 다시 확인해 404 로 끝나야 한다. */
    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aWriteThatMeetsAnUncommittedRevocationRecordsNothing(Revocation revocation) throws Exception {
        ok(grant(0, 10));
        String done = lesson("2026-12-29", "09:00", "10:00", "CONFIRMED");
        String open = lesson("2026-12-29", "10:00", "11:00", "CONFIRMED");
        at("2026-12-29T11:00");
        ok(outcome(uuid(), 1, done, "COMPLETED"));
        String completed = event("COMPLETED");
        List<Callable<MockHttpServletResponse>> writes = List.of(
            () -> grant(2, 5),
            () -> outcome(uuid(), 2, open, "COMPLETED"),
            () -> reverse(uuid(), 2, completed, "ENTRY_ERROR"));

        for (MockHttpServletResponse late : whileUncommitted(() -> revoke(revocation), writes)) {
            assertThat(late.getStatus()).isEqualTo(404);
        }
        assertThat(events()).isEqualTo(2);
    }

    // ------------------------------------------------------------ 동시성

    @Test
    void theLastRemainingSessionIsSpentOnlyOnce() throws Exception {
        ok(grant(0, 1));
        List<String> lessons = List.of(
            lesson("2026-12-29", "09:00", "10:00", "CONFIRMED"), lesson("2026-12-29", "10:00", "11:00", "CONFIRMED"),
            lesson("2026-12-29", "11:00", "12:00", "CONFIRMED"), lesson("2026-12-29", "12:00", "13:00", "CONFIRMED"));
        at("2026-12-29T13:00");

        assertThat(statuses(race(lessons.stream().<Callable<MockHttpServletResponse>>map(
            lesson -> () -> outcome(uuid(), 1, lesson, "COMPLETED")).toList()))).containsExactly(200, 409, 409, 409);

        JsonNode spent = summary(trainer);
        assertThat(counts(spent)).isEqualTo("1/1/1/0");
        // 최신 버전으로 다시 시도해도 음수가 되지 않는다.
        String left = spent.path("unprocessed").path(0).path("id").asText();
        assertThat(outcome(uuid(), 2, left, "COMPLETED").getStatus()).isEqualTo(409);
        assertThat(counts(summary(trainer))).isEqualTo("1/1/1/0");
    }

    @Test
    void simultaneousRetriesOfOneRequestPostOnce() throws Exception {
        String requestId = uuid();
        List<MockHttpServletResponse> same = race(Collections.nCopies(4, () -> grant(requestId, 0, 10)));
        assertThat(statuses(same)).containsExactly(200, 200, 200, 200);
        for (MockHttpServletResponse response : same) {
            assertThat(counts(ok(response))).isEqualTo("10/0/0/10");
        }
        assertThat(events()).isEqualTo(1);

        // 같은 수업을 서로 다른 요청이 동시에 처리하면 하나만 남는다.
        String lesson = lesson("2026-12-29", "09:00", "10:00", "CONFIRMED");
        at("2026-12-29T10:00");
        assertThat(statuses(race(Collections.nCopies(4, () -> outcome(uuid(), 1, lesson, "COMPLETED")))))
            .containsExactly(200, 409, 409, 409);
        assertThat(counts(summary(member))).isEqualTo("10/1/1/9");
    }

    @Test
    void linksOfTheSameTrainerDoNotDisturbEachOther() throws Exception {
        String otherMember = user("MEMBER");
        String otherLink = connect(trainer, otherMember);

        assertThat(statuses(race(List.of(
            () -> grant(0, 10), () -> write(trainer, otherLink, "/grants", grantBody(uuid(), 0, 3)))))).containsExactly(200, 200);

        assertThat(counts(summary(member))).isEqualTo("10/0/0/10");
        assertThat(counts(ok(call(otherMember, get(api(otherLink) + "/summary"))))).isEqualTo("3/0/0/3");
        assertThat(call(member, get(api(otherLink) + "/summary")).getStatus()).isEqualTo(404);
    }

    /** 버전을 올리지 않는 취소라도 잠금을 얻은 뒤의 상태를 봐야 한다. */
    @Test
    void anAppointmentCancelledWhileRecordingIsNotCharged() throws Exception {
        ok(grant(0, 10));
        String lesson = lesson("2026-12-29", "09:00", "10:00", "CONFIRMED");
        at("2026-12-29T10:00");

        List<MockHttpServletResponse> late = whileUncommitted(
            () -> jdbc.update("UPDATE synthetic_pt_appointments SET status = 'CANCELLED' WHERE appointment_id = ?", lesson),
            List.of(() -> outcome(uuid(), 1, lesson, "COMPLETED")));

        assertThat(statuses(late)).containsExactly(409);
        assertThat(counts(summary(member))).isEqualTo("10/0/0/10");
    }

    // ------------------------------------------------------------ KST 경계와 목록

    @Test
    void weeksAndLessonEndsFollowKstAcrossMidnightAndTheYearEnd() throws Exception {
        lesson("2026-12-27", "10:00", "11:00", "CONFIRMED");
        lesson("2026-12-28", "00:00", "01:00", "CONFIRMED");
        String lastOfTheYear = lesson("2026-12-31", "22:59", "23:59", "CONFIRMED");
        lesson("2027-01-01", "00:00", "01:00", "PENDING");
        lesson("2027-01-03", "22:00", "23:59", "CONFIRMED");
        String monday = lesson("2027-01-04", "00:00", "01:00", "CONFIRMED");
        lesson("2027-01-10", "10:00", "11:00", "PENDING");

        at("2026-12-31T23:58:59.999");
        assertThat(outcome(uuid(), 0, lastOfTheYear, "COMPLETED").getStatus()).isEqualTo(409);
        at("2026-12-31T23:59");
        assertThat(schedule(summary(member))).isEqualTo("future=2 week=3/1 unprocessed=3");
        at("2027-01-01T00:00");
        ok(outcome(uuid(), 0, lastOfTheYear, "COMPLETED"));
        assertThat(items(history(member, "")).getFirst().path("createdAt").asText()).isEqualTo("2027-01-01T00:00:00+09:00");

        // UTC 로는 아직 1월 3일이다. 시작한 수업은 향후 예약도, 끝난 수업도 아니다.
        at("2027-01-03T23:59:59");
        assertThat(schedule(summary(member))).isEqualTo("future=1 week=3/1 unprocessed=3");
        assertThat(summary(member).path("nextAppointment").path("id").asText()).isEqualTo(monday);
        at("2027-01-04T00:00");
        JsonNode started = summary(member);
        assertThat(schedule(started)).isEqualTo("future=0 week=1/1 unprocessed=3");
        assertThat(started.path("nextAppointment").isNull()).isTrue();
    }

    @Test
    void unprocessedLessonsAreBoundedNewestFirstAndCountedInFull() throws Exception {
        List<String> lessons = new ArrayList<>();
        for (int day = 1; day <= 23; day++) {
            lessons.add(lesson(LocalDate.of(2026, 12, day).toString(), "10:00", "11:00", "CONFIRMED"));
        }
        JsonNode summary = summary(trainer);
        assertThat(summary.path("unprocessedCount").asInt()).isEqualTo(23);
        Collections.reverse(lessons);
        assertThat(summary.path("unprocessed").findValuesAsText("id")).isEqualTo(lessons.subList(0, 20));
    }

    @Test
    void historyPagesNewestFirstWithTheContractFields() throws Exception {
        ok(grant(0, 10));
        String lesson = lesson("2026-12-29", "09:00", "10:00", "CONFIRMED");
        at("2026-12-29T10:00:01.5");
        ok(outcome(uuid(), 1, lesson, "COMPLETED"));
        ok(reverse(uuid(), 2, event("COMPLETED"), "WRONG_OUTCOME"));

        JsonNode first = ok(history(member, "?page=0&size=2"));
        assertThat(fields(first)).containsExactlyInAnyOrder("items", "hasNext");
        assertThat(first.path("hasNext").asBoolean()).isTrue();
        JsonNode second = ok(history(member, "?page=1&size=2"));
        assertThat(second.path("hasNext").asBoolean(true)).isFalse();
        assertThat(second.path("items")).hasSize(1);
        assertThat(ok(history(member, "?page=2147483647&size=50")).path("items")).isEmpty();
        JsonNode exact = ok(history(member, "?size=3"));
        assertThat(exact.path("hasNext").asBoolean(true)).isFalse();

        JsonNode reversal = exact.path("items").path(0);
        JsonNode completed = exact.path("items").path(1);
        JsonNode granted = exact.path("items").path(2);
        assertThat(fields(reversal)).containsExactlyInAnyOrder("id", "kind", "appointmentId", "reversesId", "quantity",
            "deducted", "reason", "createdAt");
        assertThat(describe(granted)).isEqualTo("GRANT null null 10 0 null 2026-12-29T09:00:00+09:00");
        assertThat(describe(completed)).isEqualTo("COMPLETED " + lesson + " null 1 1 null 2026-12-29T10:00:01.5+09:00");
        assertThat(describe(reversal)).isEqualTo("REVERSAL " + lesson + " " + completed.path("id").asText()
            + " -1 -1 WRONG_OUTCOME 2026-12-29T10:00:01.5+09:00");
    }

    @Test
    void historyReturnsTwentyItemsByDefault() throws Exception {
        for (int version = 0; version < 21; version++) {
            ok(grant(version, 1));
        }
        JsonNode page = ok(history(trainer, ""));
        assertThat(page.path("items")).hasSize(20);
        assertThat(page.path("hasNext").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------ 닫힘과 저장

    @Test
    void nothingIsRegisteredUnlessAllThreeFlagsAreTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(
            PtSessionController.class, PtSessionService.class, PtSessionGate.class);
        String trainerFlag = "fit.trainer.enabled=true";
        String ptFlag = "fit.trainer.pt.enabled=true";
        String sessionsFlag = "fit.trainer.pt.sessions.enabled=true";
        for (List<String> flags : List.of(List.<String>of(), List.of(trainerFlag, ptFlag), List.of(trainerFlag, sessionsFlag),
            List.of(ptFlag, sessionsFlag), List.of(trainerFlag, ptFlag, "fit.trainer.pt.sessions.enabled=false"))) {
            runner.withPropertyValues(flags.toArray(String[]::new)).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(Arrays.stream(context.getBeanDefinitionNames())
                    .filter(name -> name.toLowerCase().contains("ptsession"))).as(flags.toString()).isEmpty();
            });
        }
    }

    /** 운영에는 아직 구현이 없다. 없거나 둘 이상이면 읽기도 쓰기도 503 이고 아무것도 남지 않는다. */
    @Test
    void withoutExactlyOneAppointmentAdapterEveryRequestFailsClosed() throws Exception {
        DefaultListableBeanFactory missing = new DefaultListableBeanFactory();
        DefaultListableBeanFactory ambiguous = new DefaultListableBeanFactory();
        ambiguous.registerSingleton("first", new SyntheticAppointments(jdbc));
        ambiguous.registerSingleton("second", new SyntheticAppointments(jdbc));
        SecurityContextHolder.getContext().setAuthentication(login(trainer));

        for (DefaultListableBeanFactory beans : List.of(missing, ambiguous)) {
            MockMvc unplugged = MockMvcBuilders.standaloneSetup(new PtSessionController(new PtSessionService(
                    gate, beans.getBeanProvider(PtSessionAppointments.class), namedJdbc)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
            for (MockHttpServletRequestBuilder request : List.of(
                get(api(link) + "/summary"), get(api(link) + "/history"),
                post(api(link) + "/grants").content(grantBody(uuid(), 0, 10)),
                post(api(link) + "/appointments/" + uuid() + "/outcome").content(outcomeBody(uuid(), 0, 0, "COMPLETED")),
                post(api(link) + "/reversals").content(reversalBody(uuid(), 0, uuid(), "ENTRY_ERROR")))) {
                // 직접 만든 서비스에는 트랜잭션 프록시가 없어 바깥에서 연다.
                MockHttpServletResponse response = new TransactionTemplate(transactionManager).execute(status -> {
                    try {
                        return unplugged.perform(request.contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                assertThat(response.getStatus()).isEqualTo(503);
                assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            }
        }
        assertThat(events()).isZero();
    }

    @Test
    void theTableItselfRefusesDuplicatesAndContradictions() throws Exception {
        ok(grant(0, 10));
        String copy = "INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
            + " trainer_id, kind, quantity, deducted, created_at) SELECT ?, link_id, ledger_version + ?, ?, member_id,"
            + " trainer_id, kind, quantity * ?, deducted, created_at FROM trainer_pt_session_events WHERE link_id = ?";
        String requestId = jdbc.queryForObject("SELECT request_id FROM trainer_pt_session_events WHERE link_id = ?",
            String.class, link);
        assertThatThrownBy(() -> jdbc.update(copy, uuid(), 0, uuid(), 1, link)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(copy, uuid(), 1, requestId, 1, link)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(copy, uuid(), 1, uuid(), -1, link))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(events()).isEqualTo(1);

        // 탈퇴 정리가 계정을 지우면 원장도 함께 사라진다.
        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", member);
        assertThat(events()).isZero();
    }

    // ------------------------------------------------------------ 요청

    private MockHttpServletResponse grant(long version, int quantity) throws Exception {
        return grant(uuid(), version, quantity);
    }

    private MockHttpServletResponse grant(String requestId, long version, int quantity) throws Exception {
        return write(trainer, link, "/grants", grantBody(requestId, version, quantity));
    }

    private MockHttpServletResponse outcome(String requestId, long version, String lesson, String outcome)
        throws Exception {
        return write(trainer, link, "/appointments/" + lesson + "/outcome", outcomeBody(requestId, version, 0, outcome));
    }

    private MockHttpServletResponse reverse(String requestId, long version, String eventId, String reason)
        throws Exception {
        return write(trainer, link, "/reversals", reversalBody(requestId, version, eventId, reason));
    }

    private static String grantBody(String requestId, long version, int quantity) {
        return "{\"version\":%d,\"requestId\":\"%s\",\"quantity\":%d}".formatted(version, requestId, quantity);
    }

    private static String outcomeBody(String requestId, long version, long appointmentVersion, String outcome) {
        return "{\"version\":%d,\"requestId\":\"%s\",\"appointmentVersion\":%d,\"outcome\":\"%s\"}"
            .formatted(version, requestId, appointmentVersion, outcome);
    }

    private static String reversalBody(String requestId, long version, String eventId, String reason) {
        return "{\"version\":%d,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"%s\"}"
            .formatted(version, requestId, eventId, reason);
    }

    private JsonNode summary(String actor) throws Exception {
        return ok(call(actor, get(api(link) + "/summary")));
    }

    private MockHttpServletResponse history(String actor, String query) throws Exception {
        return call(actor, get(api(link) + "/history" + query));
    }

    private MockHttpServletResponse write(String actor, String linkId, String path, String body) throws Exception {
        return call(actor, post(api(linkId) + path).content(body));
    }

    private static String api(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/sessions";
    }

    /** 이 API 의 응답은 오류까지 모두 no-store 여야 한다. */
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

    // ------------------------------------------------------------ 확인

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return json.readTree(body);
    }

    private void assertRejected(String path, String body) throws Exception {
        assertThat(write(trainer, link, path, body).getStatus()).as(path + " " + body).isEqualTo(400);
    }

    private void assertClosed(String linkId, String requestId, String lesson) throws Exception {
        for (String actor : List.of(trainer, member)) {
            assertThat(call(actor, get(api(linkId) + "/summary")).getStatus()).isEqualTo(404);
            assertThat(call(actor, get(api(linkId) + "/history")).getStatus()).isEqualTo(404);
        }
        // 이미 저장된 요청을 똑같이 다시 보내는 것도 열람 경로다.
        assertThat(write(trainer, linkId, "/grants", grantBody(requestId, 0, 10)).getStatus()).isEqualTo(404);
        assertThat(write(trainer, linkId, "/appointments/" + lesson + "/outcome", outcomeBody(uuid(), 1, 0, "COMPLETED"))
            .getStatus()).isEqualTo(404);
    }

    /** 등록/완료/차감/잔여 */
    private static String counts(JsonNode summary) {
        return summary.path("registered") + "/" + summary.path("completed") + "/" + summary.path("deducted") + "/"
            + summary.path("remaining");
    }

    /** 향후 확정, 이번 주 확정/대기, 미처리 */
    private static String schedule(JsonNode summary) {
        return "future=" + summary.path("futureConfirmed") + " week=" + summary.path("weekConfirmed") + "/"
            + summary.path("weekPending") + " unprocessed=" + summary.path("unprocessedCount");
    }

    private static String describe(JsonNode event) {
        return String.join(" ", event.path("kind").asText(), event.path("appointmentId").asText(),
            event.path("reversesId").asText(), event.path("quantity").asText(), event.path("deducted").asText(),
            event.path("reason").asText(), event.path("createdAt").asText());
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private List<JsonNode> items(MockHttpServletResponse history) throws Exception {
        List<JsonNode> items = new ArrayList<>();
        ok(history).path("items").forEach(items::add);
        return items;
    }

    private int events() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, link);
        return count == null ? 0 : count;
    }

    /** 이 종류의 첫 사건. */
    private String event(String kind) {
        return eventIds(kind).getFirst();
    }

    private String newest(String kind) {
        return eventIds(kind).getLast();
    }

    private List<String> eventIds(String kind) {
        return jdbc.queryForList("SELECT event_id FROM trainer_pt_session_events WHERE link_id = ? AND kind = ?"
            + " ORDER BY ledger_version", String.class, link, kind);
    }

    // ------------------------------------------------------------ 동시 실행

    private static List<Integer> statuses(List<MockHttpServletResponse> responses) {
        return responses.stream().map(MockHttpServletResponse::getStatus).sorted().toList();
    }

    private static List<MockHttpServletResponse> race(List<Callable<MockHttpServletResponse>> requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> pending = new ArrayList<>();
        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            for (Callable<MockHttpServletResponse> request : requests) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            for (Future<MockHttpServletResponse> response : pending) {
                responses.add(response.get(20, TimeUnit.SECONDS));
            }
        }
        return responses;
    }

    /** change 를 커밋하기 전에 도착한 요청들이 기다리는지 보고, 커밋한 뒤의 응답을 모은다. */
    private List<MockHttpServletResponse> whileUncommitted(Runnable change,
        List<Callable<MockHttpServletResponse>> requests) throws Exception {
        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                change.run();
                requests.forEach(request -> late.add(pool.submit(request)));
                pause();
                assertThat(late).as("커밋 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> response : late) {
                responses.add(response.get(20, TimeUnit.SECONDS));
            }
        }
        return responses;
    }

    /** 잠그지 않는 쓰기라면 끝나고도 남을 시간. H2 의 잠금 대기 한도보다는 짧아야 한다. */
    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** 부르는 쪽 트랜잭션에서 실행돼 커밋 전까지 잠금을 쥐고 있다. */
    private void revoke(Revocation revocation) {
        switch (revocation) {
            case DISCONNECTED -> {
                try {
                    assertThat(call(member, delete("/api/trainer/links/" + link)).getStatus()).isEqualTo(204);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            case TRAINER_SUSPENDED -> jdbc.update("UPDATE user_profiles SET status = 'BANNED',"
                + " access_epoch = access_epoch + 1 WHERE user_id = ?", trainer);
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
        }
    }

    // ------------------------------------------------------------ 준비

    private void at(String kst) {
        ReflectionTestUtils.setField(sessions, "clock",
            Clock.fixed(LocalDateTime.parse(kst).atZone(KST).toInstant(), KST));
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?",
            role, userId);
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        }
        if (role.equals("MEMBER")) {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainerId, String memberId) throws Exception {
        String code = ok(call(trainerId, post("/api/trainer/members/code"))).path("code").asText();
        String application = ok(call(memberId, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code)))).path("applicationId").asText();
        return ok(call(trainerId, post("/api/trainer/members/{id}/approve", application))).path("linkId").asText();
    }

    private String lesson(String date, String start, String end, String status) {
        return lesson(link, date, start, end, status);
    }

    private String lesson(String linkId, String date, String start, String end, String status) {
        String id = uuid();
        jdbc.update("INSERT INTO synthetic_pt_appointments (appointment_id, link_id, lesson_date, start_time, end_time,"
            + " status, version) VALUES (?, ?, ?, ?, ?, ?, 0)", id, linkId, date, start, end, status);
        return id;
    }

    private void reschedule(String lesson, String date, String start, String end) {
        jdbc.update("UPDATE synthetic_pt_appointments SET lesson_date = ?, start_time = ?, end_time = ?,"
            + " version = version + 1 WHERE appointment_id = ?", date, start, end, lesson);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    // ------------------------------------------------------------ V24 대역

    @TestConfiguration
    static class SyntheticAdapter {
        @Bean
        PtSessionAppointments ptSessionAppointments(JdbcTemplate jdbc) {
            jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_pt_appointments (appointment_id VARCHAR(36) PRIMARY KEY,"
                + " link_id VARCHAR(36), lesson_date VARCHAR(10), start_time VARCHAR(5), end_time VARCHAR(5),"
                + " status VARCHAR(16), version BIGINT)");
            return new SyntheticAppointments(jdbc);
        }
    }

    /** V24 스키마가 아니라 이 시험만의 테이블이다. 포트의 약속(현재 트랜잭션, 행 잠금, 최신 값)만 지킨다. */
    private record SyntheticAppointments(JdbcTemplate jdbc) implements PtSessionAppointments {
        private static final RowMapper<Appointment> ROW = (rs, i) -> new Appointment(rs.getString("appointment_id"),
            rs.getString("link_id"), LocalDate.parse(rs.getString("lesson_date")),
            LocalTime.parse(rs.getString("start_time")), LocalTime.parse(rs.getString("end_time")),
            Status.valueOf(rs.getString("status")), rs.getLong("version"));

        @Override
        public List<Appointment> reserved(String linkId) {
            return jdbc.query("SELECT * FROM synthetic_pt_appointments WHERE link_id = ?"
                + " AND status IN ('PENDING', 'CONFIRMED')", ROW, linkId);
        }

        /** MariaDB 의 기본 collation 처럼 ID 의 대소문자를 구분하지 않고 찾는다. */
        @Override
        public Optional<Appointment> lock(String linkId, String appointmentId) {
            return jdbc.query("SELECT * FROM synthetic_pt_appointments WHERE link_id = ?"
                + " AND LOWER(appointment_id) = LOWER(?) FOR UPDATE", ROW, linkId, appointmentId).stream().findFirst();
        }
    }
}
