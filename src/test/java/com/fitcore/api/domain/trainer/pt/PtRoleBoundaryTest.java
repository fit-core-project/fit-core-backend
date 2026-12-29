package com.fitcore.api.domain.trainer.pt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.CreateRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.DecisionRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.RescheduleRequest;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 역할, 계정 상태, 연결이 바뀐 뒤의 PT 일정 권한 경계. PtAppointmentTest 가 다루지 않는 강등, 승격, 회원 정지, 탈퇴와
 * 다른 연결의 일정 번호를 섞는 경우를 본다. 모두 합성 자료다.
 *
 * <p>설정을 PtAppointmentTest 와 똑같이 두어 같은 Spring 컨텍스트를 다시 쓴다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtRoleBoundaryTest {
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
    private PtAppointmentService service;

    private final ObjectMapper json = new ObjectMapper();
    private final LocalDate day = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(7);

    private String trainerA;
    private String trainerB;
    private String memberA;
    private String memberB;
    private String linkAA;
    private String linkAB;
    private String linkBA;
    private String linkBB;

    /** linkAA 의 한쪽 계정에 생기는 변화. LEFT 는 탈퇴로, 역할과 상태는 그대로 둔 채 삭제 표시만 한다. */
    private enum Change {
        TRAINER_DEMOTED(true, "MEMBER", "ACTIVE"),
        TRAINER_MADE_ADMIN(true, "ADMIN", "ACTIVE"),
        TRAINER_LEFT(true, null, null),
        MEMBER_PROMOTED(false, "TRAINER", "ACTIVE"),
        MEMBER_MADE_ADMIN(false, "ADMIN", "ACTIVE"),
        MEMBER_SUSPENDED(false, "MEMBER", "BANNED"),
        MEMBER_LEFT(false, null, null);

        private final boolean trainer;
        private final String role;
        private final String status;

        Change(boolean trainer, String role, String status) {
            this.trainer = trainer;
            this.role = role;
            this.status = status;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        trainerA = user("TRAINER");
        trainerB = user("TRAINER");
        memberA = user("MEMBER");
        memberB = user("MEMBER");
        linkAA = connect(trainerA, memberA);
        linkAB = connect(trainerA, memberB);
        // 회원마다 트레이너 한 명이라는 규칙(V38) 전에 만들어진 둘째 연결. 예전 자료는 그대로 쓸 수 있어야 한다.
        linkBA = ApprovedLinkFixture.earlierTrainer(jdbc, trainerB, memberA);
        linkBB = ApprovedLinkFixture.earlierTrainer(jdbc, trainerB, memberB);
    }

    /** 새로 승인받으려면 다른 트레이너와의 연결을 먼저 끝내야 한다. */
    private String reconnectAfterLeavingTheOtherTrainer() throws Exception {
        assertThat(send(token(memberA), delete("/api/trainer/links/{id}", linkBA), "").getStatus()).isEqualTo(204);
        return connect(trainerA, memberA);
    }

    // ---------------------------------------------------------------- 역할과 계정 상태

    /** 바뀐 사람뿐 아니라 그대로인 상대방에게도 닫히고, 남은 일정은 상대방의 시간을 막지 않는다. */
    @ParameterizedTest
    @EnumSource(Change.class)
    void anAccountChangeClosesTheCalendarForBothPartiesAndFreesTheSlots(Change change) throws Exception {
        JsonNode confirmed = confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        JsonNode pending = body(create(token(trainerA), linkAA, "12:00", "13:00"), 201);
        String changed = change.trainer ? trainerA : memberA;
        String oldToken = token(changed);
        String counterpart = token(change.trainer ? memberA : trainerA);
        List<PrincipalDetails> before = List.of(principal(trainerA), principal(memberA));

        apply(change);

        for (MockHttpServletResponse response : everyCall(counterpart, linkAA, confirmed, pending)) {
            assertRefused(response, 404);
        }
        // 바뀌기 전에 받은 토큰은 인증 필터에서 먼저 막힐 수 있다.
        for (MockHttpServletResponse response : everyCall(oldToken, linkAA, confirmed, pending)) {
            assertThat(response.getStatus()).as(text(response)).isIn(401, 403, 404);
            assertThat(text(response)).doesNotContain("SECRET", "10:00", "12:00");
        }
        if ("ACTIVE".equals(change.status)) {
            for (MockHttpServletResponse response : everyCall(token(changed), linkAA, confirmed, pending)) {
                assertRefused(response, 404);
            }
        }
        // 필터를 거치지 않는 다른 모듈의 호출이나 이미 필터를 통과한 요청도 서비스가 직접 막는다.
        for (PrincipalDetails stale : before) assertServiceRefuses(stale, confirmed, pending);
        assertUnchanged(confirmed);
        assertUnchanged(pending);
        assertThat(appointments(linkAA)).isEqualTo(2);

        String free = change.trainer ? linkBA : linkAB;
        String booker = token(change.trainer ? trainerB : trainerA);
        body(create(booker, free, "10:00", "11:00"), 201);
        body(create(booker, free, "12:00", "13:00"), 201);
    }

    /** 원래 역할과 상태로 돌아와도 예전 연결은 닫혀 있고, 새 연결에서는 예전 일정을 볼 수도 바꿀 수도 없다. */
    @ParameterizedTest
    @EnumSource(value = Change.class, mode = EnumSource.Mode.EXCLUDE, names = {"TRAINER_LEFT", "MEMBER_LEFT"})
    void returningToTheOldRoleNeedsANewLinkThatStartsEmpty(Change change) throws Exception {
        JsonNode confirmed = confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        JsonNode pending = body(create(token(trainerA), linkAA, "12:00", "13:00"), 201);

        apply(change);
        setAccount(change.trainer ? trainerA : memberA, change.trainer ? "TRAINER" : "MEMBER", "ACTIVE");
        assertClosed(linkAA, confirmed, pending);
        assertUnchanged(confirmed);
        assertUnchanged(pending);

        // 회원 계정이 바뀌면 SERVICE 동의도 끝나서 다시 동의해야 신청할 수 있다. 재동의만으로 예전 연결이 열리지도 않는다.
        // 재동의는 남아 있던 예전 연결을 끝내므로 그 일정도 이때 취소된다.
        if (!change.trainer) {
            privacy.grant(memberA, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
            assertClosed(linkAA, confirmed, pending);
            assertCancelled(confirmed);
            assertCancelled(pending);
        }
        String fresh = reconnectAfterLeavingTheOtherTrainer();
        assertThat(fresh).isNotEqualTo(linkAA);
        assertClosed(linkAA, confirmed, pending);
        for (JsonNode old : List.of(confirmed, pending)) {
            assertRefused(reschedule(token(trainerA), fresh, old, "16:00", "17:00"), 404);
            assertRefused(act(token(trainerA), fresh, old, "cancel"), 404);
            for (String action : List.of("accept", "decline", "cancel")) {
                assertRefused(act(token(memberA), fresh, old, action), 404);
            }
        }
        for (String party : List.of(trainerA, memberA)) {
            assertThat(body(list(token(party), fresh), 200)).isEmpty();
        }
        JsonNode renewed = confirmed(trainerA, memberA, fresh, "10:00", "11:00");
        assertThat(body(list(token(memberA), fresh), 200)).containsExactly(renewed);
        // 트레이너가 바뀐 경우에는 새 승인이 예전 연결을 끝내며 취소한다. 어느 경우든 한 번만 취소되고 이력은 남는다.
        assertCancelled(confirmed);
        assertCancelled(pending);
        assertThat(appointments(linkAA)).isEqualTo(2);
        assertUnchanged(renewed);
    }

    /** 첫 확인을 통과한 뒤 잠금을 기다리는 사이에 계정이 바뀐 쓰기도 저장되지 않는다. */
    @ParameterizedTest
    @EnumSource(Change.class)
    void aWriteThatMeetsAnUncommittedAccountChangeIsRefused(Change change) throws Exception {
        JsonNode pending = body(create(token(trainerA), linkAA, "10:00", "11:00"), 201);
        String trainer = token(trainerA);
        String member = token(memberA);
        List<Callable<MockHttpServletResponse>> writes = List.of(
            () -> create(trainer, linkAA, "12:00", "13:00"),
            () -> reschedule(trainer, linkAA, pending, "14:00", "15:00"),
            () -> act(member, linkAA, pending, "accept"),
            () -> act(member, linkAA, pending, "decline"),
            () -> act(member, linkAA, pending, "cancel"));
        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(writes.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                apply(change);
                writes.forEach(write -> late.add(pool.submit(write)));
                pause();
                assertThat(late).as("변경이 커밋되기 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> write : late) {
                assertRefused(write.get(10, TimeUnit.SECONDS), 404);
            }
        }
        assertUnchanged(pending);
        assertThat(appointments(linkAA)).isEqualTo(1);
    }

    /** 역할, 상태, epoch 를 각각 확인한다. 하나만 어긋나도 유효한 토큰을 가진 상대방에게 닫혀야 한다. */
    @ParameterizedTest
    @CsvSource({
        "true, account_role = 'MEMBER'", "true, status = 'BANNED'", "true, access_epoch = access_epoch + 1",
        "false, account_role = 'TRAINER'", "false, status = 'BANNED'", "false, access_epoch = access_epoch + 1"})
    void roleStatusAndEpochAreEachEnoughToCloseTheLink(boolean trainerChanges, String assignment) throws Exception {
        JsonNode confirmed = confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        JsonNode pending = body(create(token(trainerA), linkAA, "12:00", "13:00"), 201);
        String counterpart = token(trainerChanges ? memberA : trainerA);

        assertThat(jdbc.update("UPDATE user_profiles SET " + assignment + " WHERE user_id = ?",
            trainerChanges ? trainerA : memberA)).isEqualTo(1);

        for (MockHttpServletResponse response : everyCall(counterpart, linkAA, confirmed, pending)) {
            assertRefused(response, 404);
        }
        assertUnchanged(confirmed);
        assertUnchanged(pending);
        body(create(token(trainerChanges ? trainerB : trainerA), trainerChanges ? linkBA : linkAB,
            "10:00", "11:00"), 201);
    }

    /** 같은 사람이 트레이너에서 회원으로, 다시 트레이너로 바뀌어도 앞선 역할의 권한과 예약은 따라오지 않는다. */
    @Test
    void aFormerTrainerWhoBecomesAMemberCarriesNothingOver() throws Exception {
        JsonNode taught = confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        setAccount(trainerA, "MEMBER", "ACTIVE");
        privacy.grant(trainerA, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        String asMember = connect(trainerB, trainerA);

        JsonNode proposed = body(create(token(trainerB), asMember, "10:00", "11:00"), 201);
        assertThat(body(list(token(trainerA), asMember), 200)).containsExactly(proposed);
        assertRefused(create(token(trainerA), asMember, "16:00", "17:00"), 403);
        assertRefused(reschedule(token(trainerA), asMember, proposed, "16:00", "17:00"), 403);
        assertRefused(act(token(trainerB), asMember, proposed, "accept"), 403);
        assertRefused(act(token(trainerA), asMember, taught, "cancel"), 404);
        JsonNode attended = body(act(token(trainerA), asMember, proposed, "accept"), 200);
        assertClosed(linkAA, taught, taught);

        setAccount(trainerA, "TRAINER", "ACTIVE");
        for (String party : List.of(trainerA, trainerB)) {
            assertRefused(list(token(party), asMember), 404);
            assertRefused(act(token(party), asMember, attended, "cancel"), 404);
        }
        assertUnchanged(taught);
        // 회원으로 확정했던 시간도 끝난 연결의 것이라 두 사람 모두 다시 쓸 수 있다.
        body(create(token(trainerA), reconnectAfterLeavingTheOtherTrainer(), "10:00", "11:00"), 201);
        body(create(token(trainerB), linkBB, "10:00", "11:00"), 201);
        // 새 승인이 대신한 예전 연결의 일정만 취소된다. 다른 사람과의 연결에 남은 일정은 그대로다.
        assertCancelled(taught);
        assertUnchanged(attended);
    }

    // ---------------------------------------------------------------- 다른 연결과 요청 값

    /** 다른 연결의 일정 번호는 없는 번호와 똑같이 답한다. 버전이 틀려도 409 로 존재를 알려 주지 않는다. */
    @Test
    void anAppointmentIsUnknownUnderEveryOtherLink() throws Exception {
        JsonNode pending = body(create(token(trainerA), linkAA, "10:00", "11:00"), 201);
        JsonNode confirmed = confirmed(trainerA, memberA, linkAA, "12:00", "13:00");
        List<JsonNode> foreign = List.of(pending, confirmed, reference(pending.path("id").asText(), 99));
        JsonNode unknown = reference(uuid(), 1);

        for (List<String> other : List.of(List.of(linkAB, trainerA, memberB), List.of(linkBA, trainerB, memberA),
            List.of(linkBB, trainerB, memberB))) {
            String link = other.get(0);
            String trainer = token(other.get(1));
            String member = token(other.get(2));
            String missing = text(act(member, link, unknown, "cancel"));
            for (JsonNode target : foreign) {
                List<MockHttpServletResponse> allowedForRole = List.of(
                    reschedule(trainer, link, target, "16:00", "17:00"), act(trainer, link, target, "cancel"),
                    act(member, link, target, "accept"), act(member, link, target, "decline"),
                    act(member, link, target, "cancel"));
                for (MockHttpServletResponse response : allowedForRole) {
                    assertRefused(response, 404);
                    assertThat(text(response)).isEqualTo(missing);
                }
                // 역할이 틀리면 번호가 있든 없든 403 이다.
                assertRefused(act(trainer, link, target, "accept"), 403);
                assertRefused(act(trainer, link, unknown, "accept"), 403);
                assertRefused(reschedule(member, link, target, "16:00", "17:00"), 403);
                assertRefused(reschedule(member, link, unknown, "16:00", "17:00"), 403);
            }
            assertThat(body(list(trainer, link), 200)).isEmpty();
            assertThat(body(list(member, link), 200)).isEmpty();
        }
        assertUnchanged(pending);
        assertUnchanged(confirmed);
        body(act(token(memberA), linkAA, pending, "accept"), 200);
    }

    /** 응답으로 준 표기의 번호만 같은 일정이다. DB 가 같은 값으로 보는 다른 표기도 없는 번호와 똑같이 답한다. */
    @ParameterizedTest
    @ValueSource(strings = {"UPPERCASE", "TRAILING_SPACE", "LEADING_SPACE", "NOT_A_UUID"})
    void onlyTheExactAppointmentIdIsAccepted(String spelling) throws Exception {
        JsonNode pending = body(create(token(trainerA), linkAA, "10:00", "11:00"), 201);
        String id = pending.path("id").asText();
        JsonNode alias = reference(switch (spelling) {
            case "UPPERCASE" -> id.toUpperCase();
            case "TRAILING_SPACE" -> id + " ";
            case "LEADING_SPACE" -> " " + id;
            default -> "x";
        }, pending.path("version").asLong());
        String missing = text(act(token(memberA), linkAA, reference(uuid(), 1), "accept"));

        for (MockHttpServletResponse response : List.of(
            act(token(memberA), linkAA, alias, "accept"), act(token(memberA), linkAA, alias, "decline"),
            act(token(memberA), linkAA, alias, "cancel"), act(token(trainerA), linkAA, alias, "cancel"),
            reschedule(token(trainerA), linkAA, alias, "16:00", "17:00"))) {
            assertRefused(response, 404);
            assertThat(text(response)).isEqualTo(missing);
        }
        // 역할이 틀리면 번호의 표기와 관계없이 403 이다.
        assertRefused(act(token(trainerA), linkAA, alias, "accept"), 403);
        assertUnchanged(pending);
        body(act(token(memberA), linkAA, pending, "accept"), 200);
    }

    /** 역할과 당사자는 토큰과 연결로만 정한다. 요청에 적어 보낸 값은 권한을 바꾸지 못한다. */
    @Test
    void identityAndRoleInTheRequestAreIgnored() throws Exception {
        JsonNode pending = body(create(token(trainerA), linkAA, "10:00", "11:00"), 201);
        String claims = "\"role\":\"%s\",\"userId\":\"%s\",\"trainerId\":\"%s\",\"memberId\":\"%s\"";
        String accept = base(linkAA) + "/" + pending.path("id").asText() + "/accept";

        String asMember = claims.formatted("MEMBER", memberA, trainerA, memberA);
        assertRefused(send(token(trainerA), post(accept).param("role", "MEMBER").param("userId", memberA),
            "{\"version\":1," + asMember + "}"), 403);
        assertRefused(send(token(memberB), post(accept).param("userId", memberA),
            "{\"version\":1," + asMember + "}"), 404);
        String asTrainer = claims.formatted("TRAINER", trainerA, trainerA, memberA);
        assertRefused(send(token(memberA), post(base(linkAA)).param("role", "TRAINER"),
            slot("16:00", "17:00").replaceFirst("\\{", "{" + asTrainer + ",")), 403);
        assertUnchanged(pending);
        assertThat(appointments(linkAA)).isEqualTo(1);
    }

    /** 회원이 본 시간과 다른 시간이 확정되면 안 된다. 옮긴 뒤에는 예전 동의도, 예전 버전의 응답도 쓸 수 없다. */
    @Test
    void aRescheduleVoidsEveryAnswerToTheEarlierTime() throws Exception {
        JsonNode proposed = body(create(token(trainerA), linkAA, "10:00", "11:00"), 201);
        JsonNode moved = body(reschedule(token(trainerA), linkAA, proposed, "14:00", "15:00"), 200);
        assertRefused(act(token(memberA), linkAA, proposed, "accept"), 409);
        assertRefused(act(token(memberA), linkAA, proposed, "decline"), 409);
        assertUnchanged(moved);

        JsonNode confirmed = body(act(token(memberA), linkAA, moved, "accept"), 200);
        JsonNode movedAgain = body(reschedule(token(trainerA), linkAA, confirmed, "18:00", "19:00"), 200);
        assertThat(movedAgain.path("status").asText()).isEqualTo("PENDING");
        assertRefused(act(token(trainerA), linkAA, movedAgain, "accept"), 403);
        assertRefused(act(token(memberA), linkAA, confirmed, "accept"), 409);
        assertThat(body(list(token(memberA), linkAA), 200)).containsExactly(movedAgain);
    }

    // ---------------------------------------------------------------- 확인

    private List<MockHttpServletResponse> everyCall(String token, String link, JsonNode confirmed, JsonNode pending)
        throws Exception {
        return List.of(list(token, link), create(token, link, "16:00", "17:00"),
            reschedule(token, link, confirmed, "16:00", "17:00"), reschedule(token, link, pending, "16:00", "17:00"),
            act(token, link, pending, "accept"), act(token, link, pending, "decline"),
            act(token, link, pending, "cancel"), act(token, link, confirmed, "cancel"));
    }

    private void assertClosed(String link, JsonNode confirmed, JsonNode pending) throws Exception {
        for (String party : List.of(trainerA, memberA)) {
            for (MockHttpServletResponse response : everyCall(token(party), link, confirmed, pending)) {
                assertRefused(response, 404);
            }
        }
    }

    private void assertServiceRefuses(PrincipalDetails principal, JsonNode confirmed, JsonNode pending) {
        String id = pending.path("id").asText();
        Object version = pending.path("version").asLong();
        DecisionRequest decision = new DecisionRequest(version);
        List<ThrowingCallable> calls = List.of(
            () -> service.list(linkAA, day, day),
            () -> service.create(linkAA, new CreateRequest(day.toString(), "16:00", "17:00")),
            () -> service.reschedule(linkAA, id, new RescheduleRequest(version, day.toString(), "16:00", "17:00")),
            () -> service.accept(linkAA, id, decision),
            () -> service.decline(linkAA, id, decision),
            () -> service.cancel(linkAA, id, decision),
            () -> service.cancel(linkAA, confirmed.path("id").asText(),
                new DecisionRequest(confirmed.path("version").asLong())));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        try {
            for (ThrowingCallable call : calls) {
                ResponseStatusException refused = catchThrowableOfType(ResponseStatusException.class, call);
                assertThat(refused).isNotNull();
                assertThat(refused.getStatusCode().value()).isEqualTo(404);
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 거부 응답은 캐시되지 않고, 누구의 어떤 일정 때문인지 알려 주지 않는다. */
    private void assertRefused(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(text(response)).doesNotContain("SECRET", "@fitcore.test", "TRAINER_PT_BUSY", trainerA, trainerB,
            memberA, memberB, linkAA, linkAB, linkBA, linkBB, day.toString(), "10:00", "12:00");
    }

    private void assertUnchanged(JsonNode appointment) {
        assertThat(jdbc.queryForObject("SELECT CONCAT(status, ':', version) FROM trainer_pt_appointments"
            + " WHERE appointment_id = ?", String.class, appointment.path("id").asText()))
            .isEqualTo(appointment.path("status").asText() + ":" + appointment.path("version").asText());
    }

    /** 연결이 끝나며 자동으로 취소된 일정. 버전은 한 번만 오르고 행, 연결, 시간은 이력으로 그대로 남는다. */
    private void assertCancelled(JsonNode before) {
        String row = jdbc.queryForObject("SELECT link_id, appointment_date, start_time, end_time, status, version"
                + " FROM trainer_pt_appointments WHERE appointment_id = ?",
            (rs, n) -> String.join(" ", rs.getString("link_id"),
                rs.getObject("appointment_date", LocalDate.class).toString(),
                rs.getObject("start_time", LocalTime.class).toString(),
                rs.getObject("end_time", LocalTime.class).toString(), rs.getString("status"), rs.getString("version")),
            before.path("id").asText());
        assertThat(row).isEqualTo(String.join(" ", before.path("linkId").asText(), before.path("date").asText(),
            before.path("startTime").asText(), before.path("endTime").asText(), "CANCELLED",
            String.valueOf(before.path("version").asLong() + 1)));
    }

    private int appointments(String link) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_appointments WHERE link_id = ?",
            Integer.class, link);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 준비

    private void apply(Change change) {
        String userId = change.trainer ? trainerA : memberA;
        if (change.role != null) {
            setAccount(userId, change.role, change.status);
        } else {
            jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
                LocalDateTime.of(2026, 12, 29, 0, 0), userId);
        }
    }

    /** AccountAccessStore.change 처럼 역할, 상태, epoch 를 함께 바꾼다. */
    private void setAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").name("SECRET name").nickname("SECRET" + uuid().substring(0, 4)).build())
            .getUserId();
        setAccount(userId, role, "ACTIVE");
        if ("TRAINER".equals(role)) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainer, String member) throws Exception {
        String code = body(send(token(trainer), post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String application = body(send(token(member), post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        return body(send(token(trainer), post("/api/trainer/members/{id}/approve", application), ""), 200)
            .path("linkId").asText();
    }

    private JsonNode confirmed(String trainer, String member, String link, String start, String end) throws Exception {
        return body(act(token(member), link, body(create(token(trainer), link, start, end), 201), "accept"), 200);
    }

    private JsonNode reference(String id, long version) {
        return json.createObjectNode().put("id", id).put("version", version);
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

    // ---------------------------------------------------------------- HTTP

    private PrincipalDetails principal(String userId) {
        return new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), null);
    }

    /** 지금 계정 상태로 발급한 토큰. 미리 받아 두면 변경 전 토큰이 된다. */
    private String token(String userId) {
        return tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
    }

    private static String base(String link) {
        return "/api/trainer/pt/links/" + link + "/appointments";
    }

    private String slot(String start, String end) {
        return "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(day, start, end);
    }

    private MockHttpServletResponse list(String token, String link) throws Exception {
        return send(token, get(base(link)).param("from", day.toString()).param("to", day.toString()), "");
    }

    private MockHttpServletResponse create(String token, String link, String start, String end) throws Exception {
        return send(token, post(base(link)), slot(start, end));
    }

    private MockHttpServletResponse reschedule(String token, String link, JsonNode appointment, String start,
                                               String end) throws Exception {
        return send(token, post(base(link) + "/" + appointment.path("id").asText() + "/reschedule"),
            slot(start, end).replaceFirst("\\{", "{\"version\":" + appointment.path("version").asText() + ","));
    }

    private MockHttpServletResponse act(String token, String link, JsonNode appointment, String action)
        throws Exception {
        return send(token, post(base(link) + "/" + appointment.path("id").asText() + "/" + action),
            "{\"version\":" + appointment.path("version").asText() + "}");
    }

    private MockHttpServletResponse send(String token, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return json.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
