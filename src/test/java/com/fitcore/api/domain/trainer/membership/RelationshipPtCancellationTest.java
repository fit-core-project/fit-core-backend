package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 연결을 멈추는 모든 경로가 끝나지 않은 PT 예약을 같은 트랜잭션에서 취소하는지, 재개해도 예약이 겹치지 않는지, 어떤 경로로도
 * 회원의 활동 중인 트레이너가 둘이 되지 않는지 실제 API 와 H2 로 확인한다. 모두 합성 자료다.
 *
 * <p>기본 격리 수준을 MariaDB 처럼 REPEATABLE READ 로 맞춘다. H2 는 InnoDB 의 공유 잠금, 인덱스 잠금, 교착을 재현하지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
    "spring.datasource.hikari.connection-init-sql=SET LOCK_TIMEOUT 10000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RelationshipPtCancellationTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String API = "/api/trainer/relationships";
    private static final String MEMBERS = "/api/trainer/members";
    private static final String LINKS = "/api/trainer/links/";
    private static final String INVITATIONS = "/api/v1/invitations";
    private static final String CONSENT = "/api/trainer/privacy/consents/SERVICE";
    private static final String NOTICE = ConsentPurpose.SERVICE.version();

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
    private TrainerLinks links;
    @Autowired
    private TrainerMemberships memberships;

    private final ObjectMapper json = new ObjectMapper();
    /** 실제 시각을 쓰므로 자정이 지나도 끝났는지가 바뀌지 않는 날을 고른다. */
    private final LocalDate past = LocalDate.now(KST).minusDays(2);
    private final LocalDate future = LocalDate.now(KST).plusDays(7);

    private String trainerA;
    private String trainerB;
    private String member;
    private String link;

    /** 연결이 멈추는 경로 전부 */
    private enum Stop {
        PAUSE, END, DISCONNECT, TRANSFER, CONSENT_WITHDRAWN, CONSENT_RESTARTED, MEMBER_SUSPENDED, TRAINER_DEMOTED
    }

    @BeforeEach
    void setUp() throws Exception {
        trainerA = user("TRAINER");
        trainerB = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainerA, member);
    }

    // ---------------------------------------------------------------- 멈추면 취소한다

    @ParameterizedTest
    @EnumSource(Stop.class)
    void everyWayOfStoppingCancelsWhatHasNotEndedAndNothingElse(Stop stop) throws Exception {
        String otherMember = user("MEMBER");
        String otherLink = connect(trainerA, otherMember);
        String ended = book(link, past, "10:00", "CONFIRMED");
        String endedProposal = book(link, past, "12:00", "PENDING");
        String declined = book(link, future, "08:00", "DECLINED");
        String confirmed = book(link, future, "10:00", "CONFIRMED");
        String proposal = book(link, future, "12:00", "PENDING");
        String foreign = book(otherLink, future, "14:00", "CONFIRMED");

        assertThat(stopping(stop).call()).isBetween(200, 299);

        assertThat(links.active(link)).isFalse();
        assertThat(stored(confirmed)).isEqualTo("CANCELLED/2");
        assertThat(stored(proposal)).isEqualTo("CANCELLED/2");
        assertThat(stored(ended)).isEqualTo("CONFIRMED/1");
        assertThat(stored(endedProposal)).isEqualTo("PENDING/1");
        assertThat(stored(declined)).isEqualTo("DECLINED/1");
        // 자격을 잃은 트레이너만 다른 회원과의 연결도 모두 끝난다.
        assertThat(stored(foreign)).isEqualTo(stop == Stop.TRAINER_DEMOTED ? "CANCELLED/2" : "CONFIRMED/1");
        assertThat(links.active(otherLink)).isEqualTo(stop != Stop.TRAINER_DEMOTED);
    }

    /** 취소와 정산은 저장된 같은 시각으로 나뉜다. 끝난 수업은 취소되지 않고 정산에 남는다. */
    @ParameterizedTest
    @EnumSource(value = Stop.class, names = {"PAUSE", "END", "DISCONNECT", "TRANSFER"})
    void whatHadEndedIsLeftToTheSettlement(Stop stop) throws Exception {
        String ended = book(link, past, "10:00", "CONFIRMED");
        book(link, future, "10:00", "CONFIRMED");
        stopping(stop).call();

        JsonNode settlement = body(call(trainerA, get(LINKS + "{id}/pt-settlement", link)), 200);
        assertThat(settlement.path("state").asText()).isEqualTo(stop == Stop.PAUSE ? "PAUSED" : "ENDED");
        assertThat(settlement.path("unprocessed").findValuesAsText("id")).containsExactly(ended);
    }

    @Test
    void stoppingAgainChangesNoAppointmentTwice() throws Exception {
        String confirmed = book(link, future, "10:00", "CONFIRMED");
        for (String action : List.of("pause", "pause", "end", "end")) {
            body(call(member, post(API + "/{id}/" + action, link)), 200);
            assertThat(stored(confirmed)).as(action).isEqualTo("CANCELLED/2");
        }
        assertThat(call(trainerA, delete(LINKS + "{id}", link)).getStatus()).isEqualTo(204);
        assertThat(stored(confirmed)).isEqualTo("CANCELLED/2");
    }

    /** PT 를 꺼 둔 동안 중지했으면 예약이 남는다. 끝낼 때의 시각이 아니라 처음 멈춘 시각으로 나눠야 정산과 맞는다. */
    @Test
    void endingAPausedLinkCancelsFromTheFirstStop() throws Exception {
        String before = book(link, past.minusDays(2), "10:00", "CONFIRMED");
        String between = book(link, past, "10:00", "CONFIRMED");
        jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE link_id = ?", past.minusDays(1).atStartOfDay(), link);

        body(call(member, post(API + "/{id}/end", link)), 200);

        assertThat(stored(before)).isEqualTo("CONFIRMED/1");
        assertThat(stored(between)).isEqualTo("CANCELLED/2");
        assertThat(body(call(trainerA, get(LINKS + "{id}/pt-settlement", link)), 200).path("unprocessed")
            .findValuesAsText("id")).containsExactly(before);
    }

    /** 승인 없이 열려 있던 예전 연결을 새 연결로 바꿀 때도 그 예약을 남기지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacingALinkFromBeforeApprovalsCancelsItsAppointments(boolean invited) throws Exception {
        String someone = user("MEMBER");
        String old = uuid();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " VALUES (?, ?, ?, 0, 0, '2026-12-01 00:00:00')", old, trainerA, someone);
        String confirmed = book(old, future, "10:00", "CONFIRMED");

        if (invited) {
            body(claim(someone, invitation(trainerA)), 200);
        } else {
            connect(trainerA, someone);
        }

        assertThat(stored(confirmed)).isEqualTo("CANCELLED/2");
        assertThat(open(old)).isFalse();
        assertThat(memberships.approvedTrainerIds(someone)).containsExactly(trainerA);
    }

    // ---------------------------------------------------------------- 같은 트랜잭션, 잠근 뒤의 시각

    /** 취소가 실패하면 멈추는 일도 함께 되돌린다. 올릴 수 없는 버전으로 취소 UPDATE 만 실패하게 한다. */
    @ParameterizedTest
    @EnumSource(Stop.class)
    void aFailedCancellationUndoesTheStopItself(Stop stop) throws Exception {
        String stuck = book(link, future, "10:00", "CONFIRMED");
        jdbc.update("UPDATE trainer_pt_appointments SET version = ? WHERE appointment_id = ?", Long.MAX_VALUE, stuck);
        Callable<Integer> request = stopping(stop);
        String before = relationship();

        int status;
        try {
            status = request.call();
        } catch (RuntimeException e) {
            status = 500;
        }

        assertThat(status).isEqualTo(500);
        assertThat(relationship()).isEqualTo(before);
        assertThat(open(link)).isTrue();
        assertThat(stored(stuck)).isEqualTo("CONFIRMED/" + Long.MAX_VALUE);
        if (stop != Stop.CONSENT_RESTARTED) {
            assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerA);
        }
    }

    /** 잠금을 기다리는 동안 수업이 끝나고 결과까지 기록될 수 있으므로 멈춘 시각은 잠근 뒤의 시각이어야 한다. */
    @ParameterizedTest
    @EnumSource(Stop.class)
    void theStopTimeIsTakenAfterTheLinkIsLocked(Stop stop) throws Exception {
        String confirmed = book(link, future, "10:00", "CONFIRMED");
        Callable<Integer> request = stopping(stop);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            LocalDateTime[] released = new LocalDateTime[1];
            Future<Integer> waiting = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.queryForList("SELECT link_id FROM trainer_links WHERE link_id = ? FOR UPDATE", link);
                Future<Integer> sent = pool.submit(request);
                awaitBlockedSession();
                // 초까지만 저장하는 경로도 잠그기 전의 시각이면 드러나게 한다.
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1_100));
                assertThat(sent.isDone()).isFalse();
                released[0] = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
                return sent;
            });
            assertThat(waiting.get(20, TimeUnit.SECONDS)).isBetween(200, 299);
            assertThat(jdbc.queryForObject("SELECT COALESCE(paused_at, revoked_at) FROM trainer_links WHERE link_id = ?",
                LocalDateTime.class, link)).isAfterOrEqualTo(released[0]);
        }
        assertThat(stored(confirmed)).isEqualTo("CANCELLED/2");
    }

    @Test
    void bookingAndPausingAtOnceLeavesNothingBooked() throws Exception {
        for (int round = 0; round < 5; round++) {
            String time = "1" + round + ":00";
            List<Integer> statuses = race(() -> propose(link, time).getStatus(),
                () -> call(member, post(API + "/{id}/pause", link)).getStatus());
            assertThat(statuses.get(0)).isIn(201, 404);
            assertThat(statuses.get(1)).isEqualTo(200);
            assertThat(live(link)).isZero();
            resume(member, link, 200);
        }
    }

    @Test
    void theHookNeedsTheCallersTransactionAndLeavesAnActiveLinkAlone() {
        String confirmed = book(link, future, "10:00", "CONFIRMED");
        assertThatThrownBy(() -> memberships.cancelLessons(link)).isInstanceOf(IllegalTransactionStateException.class);
        committed(() -> memberships.cancelLessons(link));
        assertThat(stored(confirmed)).isEqualTo("CONFIRMED/1");
    }

    // ---------------------------------------------------------------- 재개해도 겹치지 않는다

    /**
     * @param leftover PT 를 꺼 둔 동안 중지해 예약이 취소되지 않고 남았을 때
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumingNeverBringsBackASlotTheTrainerGaveToSomeoneElse(boolean leftover) throws Exception {
        String other = user("MEMBER");
        String otherLink = connect(trainerA, other);
        String mine = accepted(member, link, "10:00");
        assertThat(propose(otherLink, "10:00").getStatus()).isEqualTo(409);

        body(call(member, post(API + "/{id}/pause", link)), 200);
        assertThat(stored(mine)).isEqualTo("CANCELLED/3");
        if (leftover) {
            jdbc.update("UPDATE trainer_pt_appointments SET status = 'CONFIRMED' WHERE appointment_id = ?", mine);
        }
        String theirs = accepted(other, otherLink, "10:00");
        resume(member, link, 200);

        assertThat(links.active(link)).isTrue();
        assertThat(stored(mine)).isEqualTo(leftover ? "CANCELLED/4" : "CANCELLED/3");
        assertThat(stored(theirs)).isEqualTo("CONFIRMED/2");
        assertThat(live(link)).isZero();
        assertThat(propose(link, "10:30").getStatus()).isEqualTo(409);
        assertThat(propose(link, "11:00").getStatus()).isEqualTo(201);
    }

    // ---------------------------------------------------------------- 중지한 회원은 누구의 AI 대상도 아니다

    @Test
    void aPausedMemberIsNotCountedForTheTrainerWhoPaysForTheAi() throws Exception {
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerA);
        for (String party : List.of(trainerA, member)) {
            body(call(party, post(API + "/{id}/pause", link)), 200);
            assertThat(memberships.approvedTrainerIds(member)).isEmpty();
            assertThat(memberships.capacity(trainerA).activeCount()).isZero();
            resume(member, link, 200);
            assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerA);
        }
        // 예전부터 트레이너가 둘이면 중지한 쪽만 빠진다.
        String second = ApprovedLinkFixture.earlierTrainer(jdbc, trainerB, member);
        body(call(member, post(API + "/{id}/pause", link)), 200);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerB);
        body(call(member, post(API + "/{id}/pause", second)), 200);
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
    }

    // ---------------------------------------------------------------- 활동 중인 트레이너는 한 명

    @Test
    void earlierDuplicatesResumedAtOnceLeaveOneActiveTrainer() throws Exception {
        for (int round = 0; round < 3; round++) {
            String someone = user("MEMBER");
            String first = ApprovedLinkFixture.earlierTrainer(jdbc, trainerA, someone);
            String second = ApprovedLinkFixture.earlierTrainer(jdbc, trainerB, someone);
            for (String each : List.of(first, second)) body(call(someone, post(API + "/{id}/pause", each)), 200);

            assertThat(race(() -> resumed(someone, first).getStatus(), () -> resumed(someone, second).getStatus()))
                .containsExactlyInAnyOrder(200, 409);
            assertThat(memberships.approvedTrainerIds(someone)).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInvitationCannotAddASecondTrainer(boolean paused) throws Exception {
        if (paused) body(call(member, post(API + "/{id}/pause", link)), 200);
        String code = invitation(trainerB);

        assertThat(body(claim(member, code), 409).path("code").asText()).isEqualTo("TRAINER_MEMBER_HAS_TRAINER");

        assertThat(open(link)).isTrue();
        assertThat(rows("trainer_links WHERE member_id = ?", member)).isOne();
        assertThat(rows("trainer_memberships WHERE member_id = ?", member)).isOne();
        // 거절된 코드는 쓰지 않은 상태로 남아, 연결을 끝낸 뒤에 쓸 수 있다.
        body(call(member, post(API + "/{id}/end", link)), 200);
        body(claim(member, code), 200);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerB);
    }

    /** 초대로 새 연결을 만들면 회원의 확인 없이 다시 시작한 셈이 되고, 예전 연결의 정산도 볼 수 없게 된다. */
    @Test
    void anInvitationFromThePausedTrainerDoesNotReplaceTheResume() throws Exception {
        String ended = book(link, past, "10:00", "CONFIRMED");
        body(call(member, post(API + "/{id}/pause", link)), 200);
        String code = invitation(trainerA);

        assertThat(body(claim(member, code), 409).path("code").asText()).isEqualTo("TRAINER_RELATIONSHIP_PAUSED");

        assertThat(open(link)).isTrue();
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertThat(body(call(trainerA, get(LINKS + "{id}/pt-settlement", link)), 200).path("unprocessed")
            .findValuesAsText("id")).containsExactly(ended);
        resume(member, link, 200);
        assertThat(body(claim(member, code), 200).at("/membership/linkId").asText()).isEqualTo(link);
    }

    @Test
    void anInvitationAndAnApprovalAtOnceLeaveOneTrainer() throws Exception {
        for (int round = 0; round < 3; round++) {
            String someone = user("MEMBER");
            String application = apply(trainerA, someone);
            String code = invitation(trainerB);
            assertThat(race(() -> call(trainerA, post(MEMBERS + "/{id}/approve", application)).getStatus(),
                () -> claim(someone, code).getStatus())).containsExactlyInAnyOrder(200, 409);
            assertThat(memberships.approvedTrainerIds(someone)).hasSize(1);
        }
    }

    // ---------------------------------------------------------------- 멈추기

    /** 준비를 마치고, 실제로 멈추는 요청만 돌려준다. */
    private Callable<Integer> stopping(Stop stop) throws Exception {
        return switch (stop) {
            case PAUSE -> () -> call(trainerA, post(API + "/{id}/pause", link)).getStatus();
            case END -> () -> call(member, post(API + "/{id}/end", link)).getStatus();
            case DISCONNECT -> () -> call(trainerA, delete(LINKS + "{id}", link)).getStatus();
            case TRANSFER -> {
                String application = apply(trainerB, member);
                body(call(member, post(API + "/transfers").content(
                    "{\"applicationId\":\"%s\",\"fromLinkId\":\"%s\",\"confirmed\":true}".formatted(application, link))), 200);
                yield () -> call(trainerB, post(MEMBERS + "/{id}/approve", application)).getStatus();
            }
            case CONSENT_WITHDRAWN -> () -> call(member, delete(CONSENT)).getStatus();
            case CONSENT_RESTARTED -> {
                // 철회 처리를 거치지 않고 효력만 잃은 동의. 새로 동의할 때 남은 연결을 닫는다.
                jdbc.update("UPDATE trainer_privacy_consents SET granted = 0 WHERE user_id = ?", member);
                yield () -> call(member, put(CONSENT)
                    .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(NOTICE))).getStatus();
            }
            case MEMBER_SUSPENDED -> () -> endAccess(member, "MEMBER", "BANNED");
            case TRAINER_DEMOTED -> () -> endAccess(trainerA, "MEMBER", "ACTIVE");
        };
    }

    /** AccountAccessStore.change 와 같은 순서 */
    private int endAccess(String userId, String role, String status) {
        committed(() -> {
            account(userId, role, status);
            privacy.withdrawAll(userId);
        });
        return 200;
    }

    // ---------------------------------------------------------------- 요청

    private String connect(String trainer, String someone) throws Exception {
        return body(call(trainer, post(MEMBERS + "/{id}/approve", apply(trainer, someone))), 200).path("linkId").asText();
    }

    private String apply(String trainer, String someone) throws Exception {
        String code = body(call(trainer, post(MEMBERS + "/code")), 200).path("code").asText();
        return body(call(someone, post(MEMBERS + "/applications").content("{\"code\":\"%s\"}".formatted(code))), 200)
            .path("applicationId").asText();
    }

    private String invitation(String trainer) throws Exception {
        return body(call(trainer, post(INVITATIONS).content("{\"kind\":\"MEMBER\"}")), 201).path("code").asText();
    }

    private MockHttpServletResponse claim(String someone, String code) throws Exception {
        return call(someone, post(INVITATIONS + "/claim").content("{\"code\":\"%s\"}".formatted(code)));
    }

    private void resume(String someone, String linkId, int status) throws Exception {
        body(resumed(someone, linkId), status);
    }

    private MockHttpServletResponse resumed(String someone, String linkId) throws Exception {
        return call(someone, post(API + "/{id}/resume", linkId)
            .content("{\"confirmed\":true,\"noticeVersion\":\"%s\"}".formatted(NOTICE)));
    }

    /** 한 시간짜리 수업을 실제 API 로 제안한다. */
    private MockHttpServletResponse propose(String linkId, String start) throws Exception {
        return call(trainerA, post("/api/trainer/pt/links/{id}/appointments", linkId).content(
            "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(future, start, anHourAfter(start))));
    }

    private String accepted(String someone, String linkId, String start) throws Exception {
        String id = body(propose(linkId, start), 201).path("id").asText();
        body(call(someone, post("/api/trainer/pt/links/{link}/appointments/{id}/accept", linkId, id)
            .content("{\"version\":1}")), 200);
        return id;
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        String text = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        return json.readTree(text);
    }

    @SafeVarargs
    private static List<Integer> race(Callable<Integer>... tasks) throws Exception {
        CyclicBarrier start = new CyclicBarrier(tasks.length);
        List<Future<Integer>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.length)) {
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> each : futures) statuses.add(each.get());
        return statuses;
    }

    // ---------------------------------------------------------------- 확인

    /** 상태/버전 */
    private String stored(String appointmentId) {
        return jdbc.queryForObject("SELECT status, version FROM trainer_pt_appointments WHERE appointment_id = ?",
            (rs, row) -> rs.getString("status") + "/" + rs.getLong("version"), appointmentId);
    }

    /** 자리를 차지하는 예약 */
    private int live(String linkId) {
        return rows("trainer_pt_appointments WHERE link_id = ? AND status IN ('PENDING', 'CONFIRMED')", linkId);
    }

    private boolean open(String linkId) {
        return rows("trainer_links WHERE link_id = ? AND active_marker = 1 AND revoked_at IS NULL", linkId) == 1;
    }

    /** 이 회원의 계정, 동의, 신청, 연결 행 전부 */
    private String relationship() {
        return List.of("trainer_links", "trainer_memberships").stream().map(table ->
            jdbc.queryForList("SELECT * FROM " + table + " WHERE member_id = ? ORDER BY created_at", member).toString()).toList()
            + jdbc.queryForList("SELECT account_role, status, access_epoch FROM user_profiles WHERE user_id IN (?, ?)"
                + " ORDER BY user_id", member, trainerA).toString()
            + jdbc.queryForList("SELECT granted, generation FROM trainer_privacy_consents WHERE user_id = ?"
                + " ORDER BY purpose", member);
    }

    private int rows(String fromWhere, String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class, id);
    }

    /** 다른 트랜잭션에 막혀 있는 H2 세션이 생길 때까지 기다린다. */
    private void awaitBlockedSession() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL",
            Integer.class) == 0) {
            assertThat(System.nanoTime()).as("잠금을 기다리는 요청이 없다").isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    // ---------------------------------------------------------------- 준비

    /** 지난 수업도 만들 수 있게 API 를 거치지 않고 한 시간짜리 예약을 넣는다. */
    private String book(String linkId, LocalDate date, String start, String status) {
        String id = uuid();
        assertThat(jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
            + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
            + " SELECT ?, link_id, trainer_id, member_id, ?, ?, ?, ?, 1, created_at, created_at FROM trainer_links"
            + " WHERE link_id = ?", id, date, start, anHourAfter(start), status, linkId)).isOne();
        return id;
    }

    private static String anHourAfter(String start) {
        return LocalTime.parse(start).plusHours(1).toString();
    }

    private void committed(Runnable work) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(status -> work.run());
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        account(userId, role, "ACTIVE");
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 20, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
            privacy.grant(userId, ConsentPurpose.SERVICE, NOTICE);
        }
        return userId;
    }

    private void account(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
