package com.fitcore.api.domain.trainer.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.inquiry.CoachInquiryService;
import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * V24 예약, V25 횟수 원장, 도우미의 PT 질문이 대역 없이 이어지는지 공개 API 와 H2 로 확인한다. 모두 합성 자료다.
 *
 * <p>V24 는 미래 일정만 받는다. 그래서 먼저 예약하고 V24 와 V25 의 시계를 함께 수업이 끝난 뒤로 옮긴다.
 * <br>H2 는 InnoDB 의 공유 잠금, 인덱스 잠금, 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.help.enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtBridgeTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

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
    @Autowired
    private ObjectProvider<PtSessionAppointments> sessionAdapters;
    @Autowired
    private ObjectProvider<PtScheduleReader> scheduleReaders;

    private final ObjectMapper json = new ObjectMapper();
    private final LocalDate today = LocalDate.now(KST);
    private final LocalDate monday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));

    private String trainer;
    private String member;
    private String link;
    private String otherMember;
    private String otherLink;

    private enum Revocation { DISCONNECTED, TRAINER_SUSPENDED, SERVICE_WITHDRAWN }

    @BeforeEach
    void setUp() throws Exception {
        at(today, "00:00");
        askedOn(today);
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

    // ------------------------------------------------------------ 등록, 예약, 완료, 재전송, 정정

    @Test
    void theAcceptanceExampleRunsOnRealAppointments() throws Exception {
        assertThat(counts(ok(grant(0, 10)))).isEqualTo("10/0/0/10");
        JsonNode first = confirmed(link, member, monday, "10:00", "11:00");
        JsonNode second = confirmed(link, member, monday.plusDays(3), "18:00", "19:00");
        proposed(link, monday.plusDays(5), "10:00", "11:00");
        confirmed(link, member, monday.plusDays(7), "10:00", "11:00");
        ok(act(member, link, proposed(link, monday.plusDays(1), "10:00", "11:00"), "decline"));
        ok(act(trainer, link, confirmed(link, member, monday.plusDays(2), "10:00", "11:00"), "cancel"));

        at(monday, "09:59");
        JsonNode booked = summary(member);
        assertThat(counts(booked)).isEqualTo("10/0/0/10");
        assertThat(schedule(booked)).isEqualTo("future=3 week=2/1 unprocessed=0");
        // 예약은 V24 가 답한 그대로 나온다.
        assertThat(booked.path("nextAppointment")).isEqualTo(first);

        at(monday, "10:59");
        assertThat(outcome(uuid(), 1, first, "COMPLETED").getStatus()).as("아직 끝나지 않은 수업").isEqualTo(409);
        at(monday, "11:00");
        assertThat(summary(trainer).path("unprocessed")).containsExactly(first);
        String completion = uuid();
        JsonNode completed = ok(outcome(completion, 1, first, "COMPLETED"));
        assertThat(counts(completed)).isEqualTo("10/1/1/9");

        // 같은 요청은 다시 세지 않고, 같은 수업을 새 요청으로 처리할 수도 없다.
        assertThat(ok(outcome(completion, 1, first, "COMPLETED"))).isEqualTo(completed);
        for (String result : List.of("COMPLETED", "NO_SHOW")) {
            assertThat(outcome(uuid(), 2, first, result).getStatus()).isEqualTo(409);
        }

        at(monday.plusDays(3), "19:00");
        assertThat(counts(ok(outcome(uuid(), 2, second, "NO_SHOW")))).isEqualTo("10/1/1/9");

        String completedEvent = jdbc.queryForObject("SELECT event_id FROM trainer_pt_session_events"
            + " WHERE link_id = ? AND kind = 'COMPLETED'", String.class, link);
        String correction = "{\"version\":3,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"WRONG_OUTCOME\"}"
            .formatted(uuid(), completedEvent);
        JsonNode corrected = ok(call(trainer, post(sessions(link) + "/reversals").content(correction)));
        assertThat(counts(corrected)).isEqualTo("10/0/0/10");
        assertThat(corrected.path("unprocessed")).containsExactly(first);
        assertThat(ok(call(trainer, post(sessions(link) + "/reversals").content(correction)))).isEqualTo(corrected);
        assertThat(counts(ok(outcome(uuid(), 4, first, "COMPLETED")))).isEqualTo("10/1/1/9");
        assertThat(events(link)).isEqualTo(5);
    }

    // ------------------------------------------------------------ 처리할 수 있는 예약

    @Test
    void onlyTheCurrentConfirmedAppointmentOfThisLinkIsRecorded() throws Exception {
        ok(grant(0, 10));
        JsonNode pending = proposed(link, monday, "08:00", "09:00");
        JsonNode declined = ok(act(member, link, proposed(link, monday, "09:00", "10:00"), "decline"));
        JsonNode cancelled = ok(act(member, link, confirmed(link, member, monday, "10:00", "11:00"), "cancel"));
        JsonNode stale = confirmed(link, member, monday, "11:00", "12:00");
        JsonNode moved = ok(reschedule(stale, monday, "12:00", "13:00"));
        JsonNode foreign = confirmed(otherLink, otherMember, monday, "14:00", "15:00");
        JsonNode before = confirmed(link, member, monday, "06:00", "07:00");
        JsonNode current = ok(act(member, link, ok(reschedule(before, monday, "07:00", "08:00")), "accept"));

        at(monday, "16:00");
        for (String result : List.of("COMPLETED", "NO_SHOW")) {
            for (JsonNode refused : List.of(pending, declined, cancelled, stale, moved, before)) {
                assertThat(outcome(uuid(), 1, refused, result).getStatus()).as(refused.path("status").asText())
                    .isEqualTo(409);
            }
            // 같은 트레이너의 다른 회원 예약은 없는 예약과 똑같이 보인다.
            assertThat(outcome(uuid(), 1, foreign, result).getStatus()).isEqualTo(404);
            assertThat(outcome(uuid(), 1, ((ObjectNode) foreign.deepCopy()).put("id", uuid()), result).getStatus())
                .isEqualTo(404);
        }
        assertThat(events(link)).isEqualTo(1);

        assertThat(decided(act(member, link, moved, "accept"))).as("끝난 뒤의 수락").isEqualTo(409);
        assertThat(outcome(uuid(), 1, before, "COMPLETED").getStatus()).as("바뀌기 전의 예약 버전").isEqualTo(409);
        assertThat(counts(ok(outcome(uuid(), 1, current, "COMPLETED")))).isEqualTo("10/1/1/9");
        assertThat(ok(call(otherMember, get(sessions(otherLink) + "/summary"))).path("unprocessed"))
            .containsExactly(foreign);
    }

    /**
     * 끝난 확정 수업은 결과를 기록하기 전, 완료한 뒤, 정정한 뒤, 다시 완료한 뒤 어느 때도 양쪽 모두 취소하거나 옮길 수 없다.
     * 거절된 시도는 버전도 남기지 않으므로 처음 본 버전으로 한 번만 완료되고 한 번만 차감된다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11:00", "23:59"})
    void anEndedLessonCannotBeCancelledOrMovedToEscapeItsOutcome(String now) throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");

        at(monday, now);
        assertFrozen(lesson);
        assertUnprocessed(summary(member), lesson);

        assertThat(counts(ok(outcome(uuid(), 1, lesson, "COMPLETED")))).isEqualTo("10/1/1/9");
        assertFrozen(lesson);
        assertRecordedOnce(2, lesson);

        JsonNode corrected = ok(reverse(uuid(), 2, completedEvent(), "WRONG_OUTCOME"));
        assertUnprocessed(corrected, lesson);
        assertFrozen(lesson);
        assertUnprocessed(summary(trainer), lesson);

        assertThat(counts(ok(outcome(uuid(), 3, lesson, "COMPLETED")))).isEqualTo("10/1/1/9");
        assertFrozen(lesson);
        assertRecordedOnce(4, lesson);
        assertThat(events(link)).isEqualTo(4);
        // 도우미도 거절된 변경의 흔적 없이 같은 예약을 센다.
        assertThat(helperCounts(link)).isEqualTo("1/0");
    }

    /** 확정되지 않은 채 끝난 제안은 취소·변경·수락할 수 없고 수업도 되지 않는다. 회원이 거절해 치우는 것만 된다. */
    @Test
    void aProposalStillPendingAtItsEndNeverBecomesALesson() throws Exception {
        ok(grant(0, 10));
        JsonNode pending = proposed(link, monday, "10:00", "11:00");

        at(monday, "11:00");
        assertThat(decided(act(member, link, pending, "accept"))).isEqualTo(409);
        assertFrozen(pending);
        assertThat(outcome(uuid(), 1, pending, "COMPLETED").getStatus()).isEqualTo(409);

        JsonNode declined = ok(act(member, link, pending, "decline"));
        assertFrozen(declined);
        for (JsonNode seen : List.of(pending, declined)) {
            for (String result : List.of("COMPLETED", "NO_SHOW")) {
                assertThat(outcome(uuid(), 1, seen, result).getStatus()).isEqualTo(409);
            }
        }
        JsonNode after = summary(member);
        assertThat(counts(after)).isEqualTo("10/0/0/10");
        assertThat(after.path("unprocessedCount").asInt(-1)).isZero();
        assertThat(events(link)).isEqualTo(1);
    }

    /** 캘린더 조회 한도(42일)보다 오래된 수업도 처리할 수 있고, 차감한 뒤에는 되돌아오거나 두 번 처리되지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"cancel", "reschedule"})
    void aChargedLessonStaysChargedWhateverHappensToItsAppointment(String change) throws Exception {
        LocalDate longAgo = today.minusDays(60);
        at(longAgo, "09:00");
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, longAgo, "10:00", "11:00");
        at(today, "00:00");
        assertThat(summary(member).path("unprocessed")).containsExactly(lesson);
        assertThat(counts(ok(outcome(uuid(), 1, lesson, "COMPLETED")))).isEqualTo("10/1/1/9");

        MockHttpServletResponse changed = change.equals("cancel") ? act(trainer, link, lesson, "cancel")
            : reschedule(lesson, monday, "10:00", "11:00");
        assertThat(decided(changed)).isEqualTo(409);
        assertFrozen(lesson);

        at(monday, "11:00");
        assertRecordedOnce(2, lesson);
        JsonNode after = summary(member);
        assertThat(counts(after)).isEqualTo("10/1/1/9");
        assertThat(after.path("unprocessedCount").asInt(-1)).isZero();
        assertThat(events(link)).isEqualTo(2);
    }

    // ------------------------------------------------------------ 잠금

    /** 예약 행만 잠가도 캘린더의 변경은 커밋까지 기다린다. 트랜잭션 없이 부르면 잠금이 바로 풀리므로 거절한다. */
    @Test
    void theAppointmentLockIsHeldUntilTheCallersTransactionEnds() throws Exception {
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");
        PtSessionAppointments adapter = sessionAdapters.getIfUnique();
        assertThat(adapter).isNotNull();
        assertThatThrownBy(() -> adapter.lock(link, id(lesson))).isInstanceOf(IllegalTransactionStateException.class);

        MockHttpServletResponse late = whileUncommitted(
            () -> assertThat(adapter.lock(link, id(lesson))).isPresent(), () -> act(member, link, lesson, "cancel"));

        assertThat(ok(late).path("status").asText()).isEqualTo("CANCELLED");
    }

    /** 버전도 올리지 않고 다른 잠금도 쥐지 않은 변경이라, 예약 행을 기다린 뒤의 값을 봐야만 거절할 수 있다. */
    @Test
    void recordingWaitsForAnUncommittedChangeAndSeesTheCommittedState() throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");
        at(monday, "11:00");

        MockHttpServletResponse late = whileUncommitted(
            () -> jdbc.update("UPDATE trainer_pt_appointments SET status = 'CANCELLED' WHERE appointment_id = ?", id(lesson)),
            () -> outcome(uuid(), 1, lesson, "COMPLETED"));

        assertThat(late.getStatus()).isEqualTo(409);
        assertThat(counts(summary(member))).isEqualTo("10/0/0/10");
    }

    /** 캘린더와 원장이 같은 순서로 잠그면 어느 쪽도 교착이나 시간 초과로 끝나지 않는다. 끝난 뒤에는 기록만 성공한다. */
    @RepeatedTest(5)
    void afterTheEndOnlyRecordingWinsTheRaceForALesson() throws Exception {
        assertThat(raceForOneLesson("11:00")).containsExactly(200, 409, 409, 201);
        assertThat(counts(summary(trainer))).isEqualTo("10/1/1/9");
    }

    /** 끝나기 전에는 반대로 캘린더의 변경 하나만 성공하고, 그 예약은 끝난 뒤에도 미처리 수업으로 나타나지 않는다. */
    @RepeatedTest(5)
    void beforeTheEndOnlyOneCalendarChangeWinsTheRaceForALesson() throws Exception {
        List<Integer> statuses = raceForOneLesson("10:59");
        assertThat(statuses.get(0)).isEqualTo(409);
        assertThat(statuses.subList(1, 3)).containsExactlyInAnyOrder(200, 409);
        assertThat(statuses.get(3)).isEqualTo(201);

        at(monday, "11:00");
        JsonNode after = summary(trainer);
        assertThat(counts(after)).isEqualTo("10/0/0/10");
        assertThat(after.path("unprocessedCount").asInt(-1)).isZero();
    }

    /** 완료, 취소, 변경, 같은 트레이너의 다른 예약. */
    private List<Integer> raceForOneLesson(String now) throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");
        at(monday, now);
        return race(List.of(
            () -> outcome(uuid(), 1, lesson, "COMPLETED"),
            () -> act(member, link, lesson, "cancel"),
            () -> reschedule(lesson, monday, "15:00", "16:00"),
            () -> create(otherLink, monday, "12:00", "13:00")));
    }

    // ------------------------------------------------------------ 철회

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aRevokedLinkStopsRecordingAndReadingAndANewApprovalStartsEmpty(Revocation revocation) throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");
        assertThat(helperCounts(link)).isEqualTo("1/0");
        at(monday, "11:00");

        assertThat(whileUncommitted(() -> revoke(revocation), () -> outcome(uuid(), 1, lesson, "COMPLETED")).getStatus())
            .isEqualTo(404);
        assertThat(events(link)).isEqualTo(1);
        assertThat(call(member, get(sessions(link) + "/summary")).getStatus()).isEqualTo(404);
        if (revocation != Revocation.TRAINER_SUSPENDED) {
            assertThat(ask(trainer, link).getStatus()).isEqualTo(404);
        } else {
            // 정지된 본인은 인증 필터에서 먼저 막힐 수 있다.
            assertThat(ask(trainer, link).getStatus()).isIn(401, 403, 404);
            account(trainer, "TRAINER", "ACTIVE");
        }
        if (revocation == Revocation.SERVICE_WITHDRAWN) {
            privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }

        String ended = link;
        link = connect(trainer, member);
        assertThat(ask(trainer, ended).getStatus()).isEqualTo(404);
        assertThat(call(trainer, get(sessions(ended) + "/summary")).getStatus()).isEqualTo(404);
        JsonNode fresh = summary(member);
        assertThat(counts(fresh)).isEqualTo("null/0/0/null");
        assertThat(schedule(fresh)).isEqualTo("future=0 week=0/0 unprocessed=0");
        assertThat(helperCounts(link)).isEqualTo("0/0");
        assertThat(outcome(uuid(), 0, lesson, "COMPLETED").getStatus()).as("예전 연결의 예약").isEqualTo(404);
    }

    /** 담당이 바뀌면 예전 수업은 새 트레이너에게도, 예전 연결을 아는 누구에게도 열리지 않는다. */
    @Test
    void aLessonDoesNotFollowTheMemberToANewTrainer() throws Exception {
        ok(grant(0, 10));
        JsonNode lesson = confirmed(link, member, monday, "10:00", "11:00");
        at(monday, "11:00");
        String formerTrainer = trainer;
        String ended = link;
        assertThat(call(member, delete("/api/trainer/links/" + ended)).getStatus()).isEqualTo(204);
        trainer = user("TRAINER");
        link = connect(trainer, member);

        for (String result : List.of("COMPLETED", "NO_SHOW")) {
            assertThat(outcome(uuid(), 0, lesson, result).getStatus()).isEqualTo(404);
        }
        assertThat(reschedule(lesson, monday.plusDays(2), "10:00", "11:00").getStatus()).isEqualTo(404);
        for (String actor : List.of(trainer, member)) {
            assertThat(act(actor, link, lesson, "cancel").getStatus()).isEqualTo(404);
        }
        for (String actor : List.of(formerTrainer, trainer, member)) {
            assertThat(act(actor, ended, lesson, "cancel").getStatus()).isEqualTo(404);
            assertThat(call(actor, get(sessions(ended) + "/summary")).getStatus()).isEqualTo(404);
        }
        assertThat(ask(formerTrainer, ended).getStatus()).isEqualTo(404);
        JsonNode fresh = summary(member);
        assertThat(counts(fresh)).isEqualTo("null/0/0/null");
        assertThat(schedule(fresh)).isEqualTo("future=0 week=0/0 unprocessed=0");
        assertThat(events(ended)).isEqualTo(1);
    }

    // ------------------------------------------------------------ 도우미의 다음 주 PT

    @Test
    void theHelperCountsOnlyNextWeeksAppointmentsOfTheChosenLink() throws Exception {
        confirmed(link, member, monday, "00:00", "01:00");
        confirmed(link, member, monday.plusDays(6), "22:00", "23:59");
        proposed(link, monday.plusDays(6), "20:00", "21:00");
        ok(act(member, link, proposed(link, monday.plusDays(1), "10:00", "11:00"), "decline"));
        ok(act(trainer, link, proposed(link, monday.plusDays(2), "10:00", "11:00"), "cancel"));
        proposed(link, monday.plusDays(7), "00:00", "01:00");
        confirmed(otherLink, otherMember, monday, "12:00", "13:00");

        JsonNode answer = ok(ask(trainer, link));
        assertThat(answer.path("available").asBoolean()).isTrue();
        assertThat(answer.path("confirmed").asInt(-1)).isEqualTo(2);
        assertThat(answer.path("pending").asInt(-1)).isEqualTo(1);
        assertThat(answer.path("from").asText()).isEqualTo(monday.toString());
        assertThat(answer.path("to").asText()).isEqualTo(monday.plusDays(6).toString());
        assertThat(answer.path("dates").toString()).isEqualTo("[\"%s\",\"%s\"]".formatted(monday, monday.plusDays(6)));
        assertThat(helperCounts(otherLink)).isEqualTo("1/0");
        askedOn(monday);
        assertThat(helperCounts(link)).isEqualTo("0/1");

        // 회원은 물을 수 없고, 어댑터를 직접 불러도 당사자가 아니면 빈 목록이 아니라 예외다.
        assertThat(ask(member, link).getStatus()).isEqualTo(403);
        PtScheduleReader reader = scheduleReaders.getIfUnique();
        assertThat(reader).isNotNull();
        for (String outsider : List.of(otherMember, user("TRAINER"))) {
            assertThat(ask(outsider, link).getStatus()).isIn(403, 404);
            SecurityContextHolder.getContext().setAuthentication(login(outsider));
            assertThatThrownBy(() -> reader.list(link, monday, monday.plusDays(6))).isInstanceOf(RuntimeException.class);
            SecurityContextHolder.clearContext();
        }
    }

    // ------------------------------------------------------------ 플래그

    /** 켜지 않은 플래그는 아예 설정하지 않는다. 기본값이 꺼짐인지도 함께 본다. */
    @Test
    void eachAdapterExistsOnlyWhenEveryFlagItNeedsIsTrue() {
        List<String> flags = List.of("fit.trainer.enabled=true", "fit.trainer.pt.enabled=true",
            "fit.trainer.pt.sessions.enabled=true", "fit.trainer.help.enabled=true");
        for (int mask = 0; mask < 1 << flags.size(); mask++) {
            List<String> on = new ArrayList<>();
            for (int i = 0; i < flags.size(); i++) {
                if ((mask >> i & 1) == 1) on.add(flags.get(i));
            }
            boolean calendar = on.containsAll(flags.subList(0, 2));
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                TestPropertyValues.of(on).applyTo(context);
                context.registerBean(PtAppointmentService.class, () -> mock(PtAppointmentService.class));
                context.registerBean(NamedParameterJdbcTemplate.class, () -> mock(NamedParameterJdbcTemplate.class));
                context.scan(PtBridgeTest.class.getPackageName());
                context.refresh();
                assertThat(context.getBeansOfType(PtSessionAppointments.class)).as("%s", on)
                    .hasSize(calendar && on.contains(flags.get(2)) ? 1 : 0);
                assertThat(context.getBeansOfType(PtScheduleReader.class)).as("%s", on)
                    .hasSize(calendar && on.contains(flags.get(3)) ? 1 : 0);
            }
        }
    }

    // ------------------------------------------------------------ V24 요청

    private MockHttpServletResponse create(String linkId, LocalDate date, String start, String end) throws Exception {
        return call(trainer, post(calendar(linkId)).content(
            "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(date, start, end)));
    }

    private JsonNode proposed(String linkId, LocalDate date, String start, String end) throws Exception {
        return body(create(linkId, date, start, end), 201);
    }

    private JsonNode confirmed(String linkId, String memberId, LocalDate date, String start, String end) throws Exception {
        return ok(act(memberId, linkId, proposed(linkId, date, start, end), "accept"));
    }

    private MockHttpServletResponse act(String actor, String linkId, JsonNode appointment, String action) throws Exception {
        return call(actor, post(calendar(linkId) + "/" + id(appointment) + "/" + action)
            .content("{\"version\":" + appointment.path("version") + "}"));
    }

    private MockHttpServletResponse reschedule(JsonNode appointment, LocalDate date, String start, String end)
        throws Exception {
        return reschedule(trainer, appointment, date, start, end);
    }

    private MockHttpServletResponse reschedule(String actor, JsonNode appointment, LocalDate date, String start,
                                               String end) throws Exception {
        return call(actor, post(calendar(link) + "/" + id(appointment) + "/reschedule").content(
            "{\"version\":%s,\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}"
                .formatted(appointment.path("version"), date, start, end)));
    }

    private static String calendar(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/appointments";
    }

    // ------------------------------------------------------------ V25 와 도우미 요청

    private MockHttpServletResponse grant(long version, int quantity) throws Exception {
        return call(trainer, post(sessions(link) + "/grants").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"quantity\":%d}".formatted(version, uuid(), quantity)));
    }

    private MockHttpServletResponse outcome(String requestId, long version, JsonNode appointment, String outcome)
        throws Exception {
        return call(trainer, post(sessions(link) + "/appointments/" + id(appointment) + "/outcome").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"appointmentVersion\":%s,\"outcome\":\"%s\"}"
                .formatted(version, requestId, appointment.path("version"), outcome)));
    }

    private MockHttpServletResponse reverse(String requestId, long version, String eventId, String reason)
        throws Exception {
        return call(trainer, post(sessions(link) + "/reversals").content(
            "{\"version\":%d,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"%s\"}"
                .formatted(version, requestId, eventId, reason)));
    }

    private JsonNode summary(String actor) throws Exception {
        return ok(call(actor, get(sessions(link) + "/summary")));
    }

    private static String sessions(String linkId) {
        return "/api/trainer/pt/links/" + linkId + "/sessions";
    }

    private MockHttpServletResponse ask(String actor, String linkId) throws Exception {
        return call(actor, post("/api/trainer/help/links/" + linkId + "/insights").content("{\"topic\":\"PT_NEXT_WEEK\"}"));
    }

    /** 다음 주 확정/대기. 확인하지 못했으면 null/null 이다. */
    private String helperCounts(String linkId) throws Exception {
        JsonNode answer = ok(ask(trainer, linkId));
        return answer.path("confirmed") + "/" + answer.path("pending");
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

    /** 잠금 실패도 409 라서, 시각이나 상태를 실제로 보고 내린 답인지 구분한다. */
    private static int decided(MockHttpServletResponse response) {
        assertThat(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
            .doesNotContain("TRAINER_PT_BUSY");
        return response.getStatus();
    }

    /** 끝난 예약은 양쪽 모두 취소할 수 없고 빈 미래 시간으로도 옮길 수 없다. 저장된 값은 버전까지 본 그대로다. */
    private void assertFrozen(JsonNode ended) throws Exception {
        for (String actor : List.of(trainer, member)) {
            assertThat(decided(act(actor, link, ended, "cancel"))).as("끝난 뒤의 취소").isEqualTo(409);
        }
        LocalDate free = monday.plusDays(2);
        assertThat(decided(reschedule(ended, free, "10:00", "11:00"))).as("끝난 뒤의 변경").isEqualTo(409);
        assertThat(decided(reschedule(member, ended, free, "10:00", "11:00"))).as("회원의 변경").isEqualTo(403);
        String date = ended.path("date").asText();
        assertThat(ok(call(member, get(calendar(link)).param("from", date).param("to", date)))).containsExactly(ended);
    }

    /** 아직 아무것도 차감하지 않았고 이 수업만 처리를 기다린다. */
    private static void assertUnprocessed(JsonNode summary, JsonNode lesson) {
        assertThat(counts(summary)).isEqualTo("10/0/0/10");
        assertThat(summary.path("unprocessed")).containsExactly(lesson);
        assertThat(summary.path("unprocessedCount").asInt(-1)).isEqualTo(1);
    }

    /** 새 요청으로는 어떤 결과도 더 기록되지 않고, 한 번 차감한 그대로다. */
    private void assertRecordedOnce(long version, JsonNode lesson) throws Exception {
        for (String result : List.of("COMPLETED", "NO_SHOW")) {
            assertThat(outcome(uuid(), version, lesson, result).getStatus()).isEqualTo(409);
        }
        JsonNode after = summary(member);
        assertThat(counts(after)).isEqualTo("10/1/1/9");
        assertThat(after.path("unprocessedCount").asInt(-1)).isZero();
    }

    /** 이 연결에서 마지막으로 기록한 완료. */
    private String completedEvent() {
        return jdbc.queryForList("SELECT event_id FROM trainer_pt_session_events WHERE link_id = ?"
            + " AND kind = 'COMPLETED' ORDER BY ledger_version", String.class, link).getLast();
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

    private int events(String linkId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, linkId);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------ 동시 실행

    /** change 를 커밋하기 전에 도착한 요청이 기다리는지 보고, 커밋한 뒤의 응답을 돌려준다. */
    private MockHttpServletResponse whileUncommitted(Runnable change, Callable<MockHttpServletResponse> request)
        throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<MockHttpServletResponse> late = new TransactionTemplate(transactionManager).execute(status -> {
                change.run();
                Future<MockHttpServletResponse> waiting = pool.submit(request);
                pause();
                assertThat(waiting.isDone()).as("커밋 전에 끝나면 안 된다").isFalse();
                return waiting;
            });
            return late.get(20, TimeUnit.SECONDS);
        }
    }

    /** 잠그지 않는 쓰기라면 끝나고도 남을 시간. H2 의 잠금 대기 한도보다는 짧아야 한다. */
    private static void pause() {
        try {
            Thread.sleep(400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** 요청한 순서대로의 상태 코드. */
    private static List<Integer> race(List<Callable<MockHttpServletResponse>> requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> pending = new ArrayList<>();
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            for (Callable<MockHttpServletResponse> request : requests) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            for (Future<MockHttpServletResponse> response : pending) {
                statuses.add(decided(response.get(20, TimeUnit.SECONDS)));
            }
        }
        return statuses;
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
            case TRAINER_SUSPENDED -> account(trainer, "TRAINER", "BANNED");
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
        }
    }

    // ------------------------------------------------------------ 준비

    /** 운영처럼 V24 와 V25 가 같은 시각을 본다. 한쪽만 옮기면 이미 끝난 수업이 캘린더에서는 미래라 취소된다. */
    private void at(LocalDate date, String time) {
        Clock now = fixed(date, time);
        ReflectionTestUtils.setField(calendar, "clock", now);
        ReflectionTestUtils.setField(sessions, "clock", now);
    }

    private void askedOn(LocalDate date) {
        ReflectionTestUtils.setField(inquiry, "clock", fixed(date, "12:00"));
    }

    private static Clock fixed(LocalDate date, String time) {
        return Clock.fixed(date.atTime(LocalTime.parse(time)).atZone(KST).toInstant(), KST);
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
