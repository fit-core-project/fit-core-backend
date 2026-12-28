package com.fitcore.api.domain.trainer.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.inquiry.CoachInquiryService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 수강권 하나의 일생을 끊지 않고 따라간다: 등록, 예약, 동시 완료, 불참, 정정, 연장, 남의 접근, 해제, 재연결, 철회와 재동의.
 * 캘린더, 횟수, 도우미, 연결, 동의는 모두 실제 컨트롤러와 H2 다. 하나의 시계를 셋이 함께 쓴다. 모두 합성 자료다.
 *
 * <p>동시 요청은 잠든 시간으로 짐작하지 않고, 정말 잠금을 기다리는지 H2 의 세션 표로 확인한 뒤 놓아준다. 그동안 시간 초과가
 * 나지 않게 잠금 대기 한도를 늘리고, 기본 격리 수준은 MariaDB 처럼 REPEATABLE READ 로 맞춘다.
 * <br>H2 는 InnoDB 의 공유 잠금, 인덱스 잠금, 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.help.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
    "spring.datasource.hikari.maximum-pool-size=16",
    "spring.datasource.hikari.connection-init-sql=SET LOCK_TIMEOUT 5000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtAcceptanceTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate MONDAY = LocalDate.of(2027, 3, 1);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);
    private static final LocalDate THURSDAY = MONDAY.plusDays(3);
    private static final LocalDate FRIDAY = MONDAY.plusDays(4);
    private static final LocalDate NEXT_MONDAY = MONDAY.plusDays(7);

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
    private CoachInquiryService inquiry;

    private final ObjectMapper json = new ObjectMapper();
    private final MovableClock clock = new MovableClock();

    private String trainer;
    private String member;
    private String link;
    private String otherTrainer;
    private String otherLink;

    @BeforeEach
    void setUp() throws Exception {
        clock.set(MONDAY, "08:00");
        for (Object service : List.of(calendar, sessions, inquiry)) {
            ReflectionTestUtils.setField(service, "clock", clock);
        }
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainer, member);
        otherTrainer = user("TRAINER");
        otherLink = connect(otherTrainer, user("MEMBER"));
    }

    @AfterEach
    void restore() {
        SecurityContextHolder.clearContext();
        ReflectionTestUtils.setField(sessions, "clock", Clock.systemUTC());
        ReflectionTestUtils.setField(calendar, "clock", Clock.system(KST));
        ReflectionTestUtils.setField(inquiry, "clock", Clock.system(KST));
    }

    @Test
    void onePackageRunsFromRegistrationThroughRevocationToAFreshStart() throws Exception {
        // ---- 등록 10회. 등록하기 전에 끝난 수업이 하나 있다.
        JsonNode beforeRegistration = confirmed(MONDAY, "09:00", "10:00");
        clock.set(MONDAY, "10:30");
        assertThat(counts(ok(grant(uuid(), 0, 10)))).isEqualTo("10/0/0/10");

        // ---- 확정 2건. 예약만으로는 줄지 않는다.
        JsonNode tuesday = confirmed(TUESDAY, "10:00", "11:00");
        JsonNode thursday = confirmed(THURSDAY, "18:00", "19:00");
        for (String party : List.of(trainer, member)) {
            JsonNode booked = summary(party);
            assertThat(counts(booked)).isEqualTo("10/0/0/10");
            assertThat(schedule(booked)).isEqualTo("future=2 week=3/0 unprocessed=1");
            assertThat(booked.path("nextAppointment")).isEqualTo(tuesday);
        }

        // ---- 수업이 끝난 뒤 같은 수업의 완료가 한꺼번에 온다: 같은 요청 셋, 다른 번호 하나, 오래된 버전의 다른 번호 하나.
        clock.set(TUESDAY, "11:00");
        String sent = uuid();
        String rival = uuid();
        List<MockHttpServletResponse> raced = whileQueued(List.of(
            () -> outcome(sent, 1, tuesday, "COMPLETED"), () -> outcome(sent, 1, tuesday, "COMPLETED"),
            () -> outcome(sent, 1, tuesday, "COMPLETED"), () -> outcome(rival, 1, tuesday, "COMPLETED"),
            () -> outcome(uuid(), 0, tuesday, "COMPLETED")), () -> { });
        // 누가 먼저 잠금을 얻을지는 정해져 있지 않다. 어느 쪽이든 이긴 번호만 200 이다.
        assertThat(statuses(raced)).isIn(List.of(200, 200, 200, 409, 409), List.of(409, 409, 409, 200, 409));
        for (MockHttpServletResponse response : raced) {
            if (response.getStatus() == 200) assertThat(counts(ok(response))).isEqualTo("10/1/1/9");
        }
        boolean sentWon = raced.getFirst().getStatus() == 200;
        assertThat(ok(outcome(sentWon ? sent : rival, 1, tuesday, "COMPLETED"))).isEqualTo(summary(member));
        assertThat(outcome(sentWon ? rival : sent, 1, tuesday, "COMPLETED").getStatus()).isEqualTo(409);
        assertThat(posted()).containsExactly("GRANT 10 0", "COMPLETED 1 1");

        // ---- 불참은 차감이 없고, 완료를 정정하면 되돌아온다.
        clock.set(THURSDAY, "19:00");
        assertThat(counts(ok(outcome(uuid(), 2, thursday, "NO_SHOW")))).isEqualTo("10/1/1/9");
        String completed = eventId("COMPLETED");
        String correction = uuid();
        JsonNode corrected = ok(reverse(correction, 3, completed));
        assertThat(counts(corrected)).isEqualTo("10/0/0/10");
        assertThat(corrected.path("unprocessed")).containsExactly(tuesday, beforeRegistration);
        assertThat(ok(reverse(correction, 3, completed))).isEqualTo(corrected);

        // ---- 연장은 이전 기록을 고치지 않고, 이미 끝난 수업에도 소급하지 않는다.
        List<JsonNode> before = history(member);
        String registration = eventId("GRANT");
        String renewal = uuid();
        assertThat(counts(ok(grant(renewal, 4, 5)))).isEqualTo("15/0/0/15");
        assertThat(history(member).subList(1, 5)).isEqualTo(before);
        assertThat(counts(ok(outcome(uuid(), 5, beforeRegistration, "COMPLETED")))).isEqualTo("15/1/0/15");
        assertThat(counts(ok(outcome(uuid(), 6, tuesday, "COMPLETED")))).isEqualTo("15/2/1/14");
        // 처음 등록을 지우면 화요일의 차감이 나중에 한 연장으로 넘어간다.
        assertThat(reverse(uuid(), 7, registration).getStatus()).isEqualTo(409);

        JsonNode friday = confirmed(FRIDAY, "10:00", "11:00");
        JsonNode upcoming = confirmed(NEXT_MONDAY, "10:00", "11:00");
        clock.set(FRIDAY, "11:00");
        JsonNode current = summary(trainer);
        assertThat(current).isEqualTo(summary(member));
        assertThat(current.path("version").asLong()).isEqualTo(7);
        assertThat(counts(current)).isEqualTo("15/2/1/14");
        assertThat(current.path("unprocessed")).containsExactly(friday);
        assertThat(current.path("nextAppointment")).isEqualTo(upcoming);
        assertThat(helperCounts()).isEqualTo("1/0");

        // ---- 담당이 아닌 트레이너는 주소를 알아도 볼 수도 쓸 수도 없고, 자기 연결로 끌어올 수도 없다. 회원은 읽기만 한다.
        for (MockHttpServletRequestBuilder request : List.of(get(sessions(link) + "/summary"),
            get(sessions(link) + "/history"), insight(link), grantRequest(link, uuid(), 7, 5),
            grantRequest(link, renewal, 4, 5), outcomeRequest(link, uuid(), 7, friday, "COMPLETED"),
            reversalRequest(link, uuid(), 7, completed), outcomeRequest(otherLink, uuid(), 0, friday, "COMPLETED"),
            reversalRequest(otherLink, uuid(), 0, completed))) {
            assertHidden(call(otherTrainer, request), 404);
        }
        assertHidden(call(member, grantRequest(link, uuid(), 7, 5)), 403);
        assertHidden(call(member, outcomeRequest(link, uuid(), 7, friday, "COMPLETED")), 403);
        assertThat(summary(trainer)).isEqualTo(current);

        // ---- 해제가 커밋된 뒤, 이미 권한 확인을 통과한 쓰기 넷이 아직 줄을 선 채로 모든 읽기가 동시에 온다.
        assertThat(ok(grant(renewal, 4, 5))).as("해제 전에는 재전송이 요약을 돌려준다").isEqualTo(current);
        String ended = link;
        List<MockHttpServletResponse> late = whileQueued(List.of(
            () -> outcome(uuid(), 7, friday, "COMPLETED"), () -> grant(uuid(), 7, 5),
            () -> reverse(uuid(), 7, eventId(ended, "NO_SHOW")), () -> grant(renewal, 4, 5)), () -> {
            assertThat(statuses(race(List.of(() -> call(member, delete("/api/trainer/links/" + ended))))))
                .containsExactly(204);
            List<MockHttpServletResponse> reads = race(List.of(
                () -> call(trainer, get(sessions(ended) + "/summary")), () -> call(member, get(sessions(ended) + "/summary")),
                () -> call(trainer, get(sessions(ended) + "/history")), () -> call(member, get(sessions(ended) + "/history")),
                () -> call(trainer, insight(ended))));
            for (MockHttpServletResponse read : reads) assertHidden(read, 404);
        });
        for (MockHttpServletResponse write : late) assertHidden(write, 404);
        assertThat(events(ended)).isEqualTo(7);

        // ---- 다시 연결하면 새 원장이다. 예전 번호로 예전 수업이나 사건을 끌어올 수 없다.
        link = connect(trainer, member);
        assertStartsEmpty();
        assertHidden(outcome(uuid(), 0, friday, "COMPLETED"), 404);
        assertHidden(reverse(uuid(), 0, completed), 404);
        assertClosed(ended, renewal);
        String fresh = uuid();
        assertThat(counts(ok(grant(fresh, 0, 3)))).isEqualTo("3/0/0/3");
        assertThat(posted()).containsExactly("GRANT 3 0");

        // ---- 서비스 동의를 철회했다가 되돌려도 두 원장 모두 닫힌 채고, 새 승인은 또 비어 있다.
        String second = link;
        ok(call(member, delete("/api/trainer/privacy/consents/SERVICE")));
        assertClosed(second, fresh);
        ok(call(member, put("/api/trainer/privacy/consents/SERVICE").content(
            "{\"version\":\"%s\",\"confirmed\":true}".formatted(ConsentPurpose.SERVICE.version()))));
        assertClosed(second, fresh);
        assertClosed(ended, renewal);
        link = connect(trainer, member);
        assertStartsEmpty();
        assertClosed(second, fresh);
        assertClosed(ended, renewal);
        assertThat(events(ended)).isEqualTo(7);
        assertThat(events(second)).isEqualTo(1);
    }

    /**
     * 일정 변경이나 정지가 오래 걸려 잠금을 끝내 얻지 못한 쓰기. 저장된 것이 없으므로 캘린더처럼 409 로 답하고, 같은 번호로 다시
     * 보내면 한 번만 기록해야 한다. 하나는 JDBC 로 잠그는 예약 행에서, 하나는 JPA 로 잠그는 계정 행에서 막힌다.
     */
    @Test
    void aWriteThatNeverGetsItsLockIsAConflictAndTheSameRequestCanBeSentAgain() throws Exception {
        ok(grant(uuid(), 0, 10));
        JsonNode lesson = confirmed(TUESDAY, "10:00", "11:00");
        clock.set(TUESDAY, "11:00");
        String completion = uuid();
        String registration = uuid();

        List<MockHttpServletResponse> blocked = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForList("SELECT appointment_id FROM trainer_pt_appointments"
                    + " WHERE appointment_id = ? FOR UPDATE", String.class, id(lesson))).hasSize(1);
                holdAccount(otherTrainer);
                List<Future<MockHttpServletResponse>> waiting = List.of(
                    pool.submit(() -> outcome(completion, 1, lesson, "COMPLETED")),
                    pool.submit(() -> call(otherTrainer, grantRequest(otherLink, registration, 0, 5))));
                waiting.forEach(write -> blocked.add(finished(write)));
            });
        }

        assertThat(statuses(blocked)).containsExactly(409, 409);
        for (MockHttpServletResponse response : blocked) assertHidden(response, 409);
        assertThat(events(link)).isEqualTo(1);
        assertThat(events(otherLink)).isZero();

        JsonNode recorded = ok(outcome(completion, 1, lesson, "COMPLETED"));
        assertThat(counts(recorded)).isEqualTo("10/1/1/9");
        assertThat(ok(outcome(completion, 1, lesson, "COMPLETED"))).isEqualTo(recorded);
        assertThat(counts(ok(call(otherTrainer, grantRequest(otherLink, registration, 0, 5))))).isEqualTo("5/0/0/5");
        assertThat(events(link)).isEqualTo(2);
    }

    // ------------------------------------------------------------ 확인

    /** 새 연결은 이전 원장, 예약, 도우미 집계 중 무엇도 물려받지 않는다. */
    private void assertStartsEmpty() throws Exception {
        for (String party : List.of(trainer, member)) {
            JsonNode empty = summary(party);
            assertThat(empty.path("version").asLong(-1)).isZero();
            assertThat(counts(empty)).isEqualTo("null/0/0/null");
            assertThat(schedule(empty)).isEqualTo("future=0 week=0/0 unprocessed=0");
            assertThat(empty.path("nextAppointment").isNull()).isTrue();
            assertThat(history(party)).isEmpty();
            assertThat(ok(call(party, get(calendar(link)).param("from", MONDAY.toString())
                .param("to", NEXT_MONDAY.toString())))).isEmpty();
        }
        assertThat(helperCounts()).isEqualTo("0/0");
    }

    /** 읽기와, 이미 저장된 요청의 재전송까지 모두 없는 연결처럼 보인다. */
    private void assertClosed(String linkId, String storedRequest) throws Exception {
        for (String party : List.of(trainer, member)) {
            assertHidden(call(party, get(sessions(linkId) + "/summary")), 404);
            assertHidden(call(party, get(sessions(linkId) + "/history")), 404);
        }
        assertHidden(call(trainer, insight(linkId)), 404);
        assertHidden(call(trainer, grantRequest(linkId, storedRequest, 0, 3)), 404);
        assertHidden(call(trainer, grantRequest(linkId, storedRequest, 4, 5)), 404);
    }

    /** 거부 응답에는 숫자도, 누구의 어느 연결인지도 없다. */
    private void assertHidden(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(text(response)).doesNotContain(link, otherLink, trainer, member, otherTrainer, "remaining", "items",
            "confirmed", MONDAY.toString(), FRIDAY.toString(), NEXT_MONDAY.toString());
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

    /** 회원이 보는 사건을 기록한 순서대로. */
    private List<String> posted() throws Exception {
        return history(member).reversed().stream().map(event -> event.path("kind").asText() + " "
            + event.path("quantity") + " " + event.path("deducted")).toList();
    }

    private int events(String linkId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, linkId);
        return count == null ? 0 : count;
    }

    private String eventId(String kind) {
        return eventId(link, kind);
    }

    /** 이 종류의 첫 사건. */
    private String eventId(String linkId, String kind) {
        return jdbc.queryForList("SELECT event_id FROM trainer_pt_session_events WHERE link_id = ? AND kind = ?"
            + " ORDER BY ledger_version", String.class, linkId, kind).getFirst();
    }

    private static String id(JsonNode appointment) {
        return appointment.path("id").asText();
    }

    private static List<Integer> statuses(List<MockHttpServletResponse> responses) {
        return responses.stream().map(MockHttpServletResponse::getStatus).toList();
    }

    // ------------------------------------------------------------ 동시 실행

    private interface Step {
        void run() throws Exception;
    }

    /**
     * 쓰기가 모두 첫 권한 확인을 지나 트레이너 계정 잠금 뒤에 줄을 섰을 때 meanwhile 을 하고, 그때까지 하나도 끝나지 않았으면
     * 놓아준다. 보낸 순서대로의 응답.
     */
    private List<MockHttpServletResponse> whileQueued(List<Callable<MockHttpServletResponse>> writes, Step meanwhile)
        throws Exception {
        List<Future<MockHttpServletResponse>> queued = new ArrayList<>();
        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(writes.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                holdAccount(trainer);
                writes.forEach(write -> queued.add(pool.submit(write)));
                awaitWaitingSessions(writes.size());
                try {
                    meanwhile.run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                assertThat(queued).as("아직 줄을 서 있어야 한다").noneMatch(Future::isDone);
                assertThat(waitingSessions()).isEqualTo(writes.size());
            });
            queued.forEach(write -> responses.add(finished(write)));
        }
        return responses;
    }

    private void holdAccount(String userId) {
        assertThat(jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", String.class,
            userId)).hasSize(1);
    }

    private void awaitWaitingSessions(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (waitingSessions() < expected) {
            assertThat(System.nanoTime()).as("잠금을 기다리는 요청이 %d건이 되지 않았다", expected).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
    }

    /** 다른 트랜잭션에 막혀 있는 H2 세션 수. */
    private int waitingSessions() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL",
            Integer.class);
        return count == null ? 0 : count;
    }

    /** 요청한 순서대로의 응답. */
    private static List<MockHttpServletResponse> race(List<Callable<MockHttpServletResponse>> requests) {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> pending = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            for (Callable<MockHttpServletResponse> request : requests) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            return pending.stream().map(PtAcceptanceTest::finished).toList();
        }
    }

    private static MockHttpServletResponse finished(Future<MockHttpServletResponse> response) {
        try {
            return response.get(40, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------ 요청

    private JsonNode confirmed(LocalDate date, String start, String end) throws Exception {
        JsonNode proposed = body(call(trainer, post(calendar(link)).content(
            "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(date, start, end))), 201);
        return ok(call(member, post(calendar(link) + "/" + id(proposed) + "/accept")
            .content("{\"version\":" + proposed.path("version") + "}")));
    }

    private MockHttpServletResponse grant(String requestId, long version, int quantity) throws Exception {
        return call(trainer, grantRequest(link, requestId, version, quantity));
    }

    private MockHttpServletResponse outcome(String requestId, long version, JsonNode lesson, String outcome)
        throws Exception {
        return call(trainer, outcomeRequest(link, requestId, version, lesson, outcome));
    }

    private MockHttpServletResponse reverse(String requestId, long version, String eventId) throws Exception {
        return call(trainer, reversalRequest(link, requestId, version, eventId));
    }

    private static MockHttpServletRequestBuilder grantRequest(String linkId, String requestId, long version, int quantity) {
        return post(sessions(linkId) + "/grants").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"quantity\":%d}".formatted(version, requestId, quantity));
    }

    private static MockHttpServletRequestBuilder outcomeRequest(String linkId, String requestId, long version,
                                                                JsonNode lesson, String outcome) {
        return post(sessions(linkId) + "/appointments/" + id(lesson) + "/outcome").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"appointmentVersion\":%s,\"outcome\":\"%s\"}"
                .formatted(version, requestId, lesson.path("version"), outcome));
    }

    private static MockHttpServletRequestBuilder reversalRequest(String linkId, String requestId, long version,
                                                                 String eventId) {
        return post(sessions(linkId) + "/reversals").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"WRONG_OUTCOME\"}"
                .formatted(version, requestId, eventId));
    }

    private static MockHttpServletRequestBuilder insight(String linkId) {
        return post("/api/trainer/help/links/" + linkId + "/insights").content("{\"topic\":\"PT_NEXT_WEEK\"}");
    }

    private JsonNode summary(String actor) throws Exception {
        return ok(call(actor, get(sessions(link) + "/summary")));
    }

    /** 최신순. */
    private List<JsonNode> history(String actor) throws Exception {
        List<JsonNode> items = new ArrayList<>();
        ok(call(actor, get(sessions(link) + "/history"))).path("items").forEach(items::add);
        return items;
    }

    /** 도우미가 답한 다음 주 확정/대기. */
    private String helperCounts() throws Exception {
        JsonNode answer = ok(call(trainer, insight(link)));
        return answer.path("confirmed") + "/" + answer.path("pending");
    }

    private static String calendar(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/appointments";
    }

    private static String sessions(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/sessions";
    }

    /** 어떤 응답도 5xx 가 아니고 저장되지 않아야 한다. */
    private MockHttpServletResponse call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.createToken(login(actor), null)))
            .andReturn().getResponse();
        assertThat(response.getStatus()).as(text(response)).isLessThan(500);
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
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(text(response));
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ 준비

    /** 캘린더, 횟수, 도우미만 이 시각을 쓴다. 토큰, 연결, 동의는 실제 시계를 그대로 쓴다. */
    private static final class MovableClock extends Clock {
        private volatile Instant now;

        void set(LocalDate date, String time) {
            now = date.atTime(LocalTime.parse(time)).atZone(KST).toInstant();
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return KST;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = 'ACTIVE', access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, userId);
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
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

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
