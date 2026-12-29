package com.fitcore.api.domain.trainer.pt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.link.service.TrainerLinkService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 트레이너 둘과 회원 둘로 PT 일정 API 를 실제 보안 필터, 역할·승인·동의 판단, V24 스키마와 함께 확인한다.
 * 정지는 AccountAccessStore.change 와 같은 계정 행을 SQL 로 바꿔 흉내 낸다. 모두 합성 자료다.
 *
 * <p>H2 는 InnoDB 의 공유 잠금과 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다. 기본 격리 수준만은 MariaDB 처럼
 * REPEATABLE READ 로 맞춘다. H2 기본값에서는 쓰기의 READ_COMMITTED 를 빠뜨려도 경합 테스트가 통과한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtAppointmentTest {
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
    private TrainerLinkService linkService;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private PtAppointmentService service;

    private final ObjectMapper json = new ObjectMapper();
    private final LocalDate today = LocalDate.now(KST);
    private final LocalDate day = today.plusDays(7);

    private String trainerA;
    private String trainerB;
    private String memberA;
    private String memberB;
    private String linkAA;
    private String linkAB;
    private String linkBA;
    private String linkBB;

    private enum Revocation { DISCONNECTED, TRAINER_SUSPENDED, SERVICE_WITHDRAWN }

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

    // ---------------------------------------------------------------- 상태와 응답 모양

    @Test
    void everyChangeNeedsTheMembersConfirmationAndBothSidesSeeTheSameState() throws Exception {
        JsonNode created = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        List<String> fields = new ArrayList<>();
        created.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("id", "linkId", "date", "startTime", "endTime", "status", "version");
        assertThat(created.path("id").isTextual()).isTrue();
        assertThat(created.path("version").isIntegralNumber()).isTrue();
        assertThat(created.path("linkId").asText()).isEqualTo(linkAA);
        assertThat(created.path("date").asText()).isEqualTo(day.toString());
        assertThat(created.path("startTime").asText()).isEqualTo("10:00");
        assertThat(created.path("endTime").asText()).isEqualTo("11:00");
        assertThat(created.path("status").asText()).isEqualTo("PENDING");

        JsonNode accepted = body(act(memberA, linkAA, created, "accept"), 200);
        assertChanged(created, accepted, "CONFIRMED");
        JsonNode moved = body(reschedule(trainerA, linkAA, accepted, day.plusDays(1), "18:30", "19:20"), 200);
        assertChanged(accepted, moved, "PENDING");
        assertThat(moved.path("date").asText()).isEqualTo(day.plusDays(1).toString());
        assertThat(moved.path("startTime").asText()).isEqualTo("18:30");
        assertThat(moved.path("endTime").asText()).isEqualTo("19:20");
        // 대기 중인 제안도 다시 바꿀 수 있고, 자기 자신과는 겹치지 않는다.
        JsonNode again = body(reschedule(trainerA, linkAA, moved, day.plusDays(1), "18:40", "19:30"), 200);
        assertChanged(moved, again, "PENDING");
        JsonNode confirmed = body(act(memberA, linkAA, again, "accept"), 200);

        for (String party : List.of(trainerA, memberA)) {
            assertThat(body(list(party, linkAA, day, day.plusDays(6)), 200)).containsExactly(confirmed);
            assertThat(body(list(party, linkAA, day, day), 200)).isEmpty();
        }
        assertChanged(confirmed, body(act(memberA, linkAA, confirmed, "cancel"), 200), "CANCELLED");

        JsonNode second = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        assertChanged(second, body(act(trainerA, linkAA, second, "cancel"), 200), "CANCELLED");
        JsonNode third = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        assertChanged(third, body(act(memberA, linkAA, third, "decline"), 200), "DECLINED");
    }

    @Test
    void terminalStatesInvalidTransitionsAndStaleVersionsAreConflicts() throws Exception {
        JsonNode created = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        JsonNode confirmed = body(act(memberA, linkAA, created, "accept"), 200);

        // 예전 버전으로는 아무 동작도 할 수 없다.
        assertRefused(act(memberA, linkAA, created, "cancel"), 409);
        assertRefused(act(trainerA, linkAA, created, "cancel"), 409);
        assertRefused(reschedule(trainerA, linkAA, created, day, "12:00", "13:00"), 409);
        // 확정된 일정은 다시 수락하거나 거절할 수 없다.
        assertRefused(act(memberA, linkAA, confirmed, "accept"), 409);
        assertRefused(act(memberA, linkAA, confirmed, "decline"), 409);
        assertThat(stored(confirmed)).isEqualTo("CONFIRMED:" + confirmed.path("version").asText());

        JsonNode cancelled = body(act(memberA, linkAA, confirmed, "cancel"), 200);
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        JsonNode declined = body(act(memberA, linkAA, pending, "decline"), 200);
        for (JsonNode ended : List.of(cancelled, declined)) {
            for (String action : List.of("accept", "decline", "cancel")) {
                assertRefused(act(memberA, linkAA, ended, action), 409);
            }
            assertRefused(act(trainerA, linkAA, ended, "cancel"), 409);
            assertRefused(reschedule(trainerA, linkAA, ended, day, "12:00", "13:00"), 409);
            assertThat(stored(ended)).isEqualTo(ended.path("status").asText() + ":" + ended.path("version").asText());
        }
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheRightPartyOfThisLinkCanReadOrAct() throws Exception {
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);

        assertRefused(create(memberA, linkAA, day, "12:00", "13:00"), 403);
        assertRefused(reschedule(memberA, linkAA, pending, day, "12:00", "13:00"), 403);
        assertRefused(act(trainerA, linkAA, pending, "accept"), 403);
        assertRefused(act(trainerA, linkAA, pending, "decline"), 403);

        // 다른 회원·트레이너에게는 없는 연결과 똑같이 보인다. 관리자 역할도 예외가 아니다.
        String admin = user("ADMIN");
        for (String outsider : List.of(memberB, trainerB, admin)) {
            assertRefused(list(outsider, linkAA, day, day), 404);
            assertRefused(create(outsider, linkAA, day, "12:00", "13:00"), 404);
            assertRefused(reschedule(outsider, linkAA, pending, day, "12:00", "13:00"), 404);
            for (String action : List.of("accept", "decline", "cancel")) {
                assertRefused(act(outsider, linkAA, pending, action), 404);
            }
        }
        for (String unknown : List.of(uuid(), "x", linkAA.toUpperCase())) {
            assertRefused(list(trainerA, unknown, day, day), 404);
        }
        // 같은 트레이너라도 다른 연결의 주소로는 이 일정을 다룰 수 없다.
        assertRefused(act(trainerA, linkAB, pending, "cancel"), 404);
        assertRefused(reschedule(trainerA, linkAB, pending, day, "12:00", "13:00"), 404);
        assertRefused(act(memberB, linkAB, pending, "accept"), 404);
        assertThat(body(list(memberB, linkAB, day, day), 200)).isEmpty();
        assertThat(stored(pending)).isEqualTo("PENDING:" + pending.path("version").asText());
        assertThat(appointments(linkAA)).isEqualTo(1);

        assertThat(mockMvc.perform(get(base(linkAA)).param("from", day.toString()).param("to", day.toString()))
            .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    // ---------------------------------------------------------------- 입력

    @Test
    void malformedOrPastInputIsRejectedAndNothingIsStored() throws Exception {
        List<String> slots = new ArrayList<>(List.of("{", "null", "{}",
            slot("2027-2-3", "10:00", "11:00"), slot("2027-02-30", "10:00", "11:00"), slot("+12027-02-03", "10:00", "11:00"),
            slot(day + "T00:00", "10:00", "11:00"), slot(day.toString(), "9:00", "11:00"),
            slot(day.toString(), "10:00:00", "11:00"), slot(day.toString(), "10:00", "24:00"),
            slot(day.toString(), "10:60", "11:00"), slot(day.toString(), " 10:00", "11:00"),
            slot(day.toString(), "10:00", "10:00"), slot(day.toString(), "11:00", "10:00"),
            slot(today.minusDays(1).toString(), "10:00", "11:00"), slot(today.toString(), "00:00", "23:59")));
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        for (String invalid : slots) {
            assertRefused(send(trainerA, post(base(linkAA)), invalid), 400);
            assertRefused(send(trainerA, post(base(linkAA) + "/" + pending.path("id").asText() + "/reschedule"),
                invalid.replaceFirst("^\\{(?=\")", "{\"version\":" + pending.path("version").asText() + ",")), 400);
        }
        for (String version : List.of("null", "\"1\"", "1.0", "true", "[1]", "99999999999999999999")) {
            for (String action : List.of("accept", "decline", "cancel")) {
                assertRefused(send(memberA, post(base(linkAA) + "/" + pending.path("id").asText() + "/" + action),
                    "{\"version\":" + version + "}"), 400);
            }
        }
        assertThat(stored(pending)).isEqualTo("PENDING:" + pending.path("version").asText());
        assertThat(appointments(linkAA)).isEqualTo(1);
    }

    @Test
    void theRangeIsInclusiveAndAtMostFortyTwoDays() throws Exception {
        JsonNode first = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        JsonNode last = body(create(trainerA, linkAA, day.plusDays(41), "09:00", "10:00"), 201);
        JsonNode earlier = body(create(trainerA, linkAA, day, "08:00", "09:00"), 201);
        body(create(trainerA, linkAA, day.plusDays(42), "09:00", "10:00"), 201);

        assertThat(body(list(memberA, linkAA, day, day.plusDays(41)), 200)).containsExactly(earlier, first, last);
        assertRefused(list(memberA, linkAA, day, day.plusDays(42)), 400);
        assertRefused(list(memberA, linkAA, day, day.minusDays(1)), 400);
        for (String query : List.of("", "?from=" + day, "?to=" + day, "?from=&to=", "?from=2027-02-30&to=2027-03-01")) {
            assertRefused(send(memberA, get(base(linkAA) + query), ""), 400);
        }
    }

    // ---------------------------------------------------------------- 플래그와 다른 모듈

    @Test
    void nothingIsRegisteredUnlessBothFlagsAreTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(
            PtAppointmentController.class, PtAppointmentService.class, PtAppointmentStore.class);
        for (String[] flags : new String[][] {{}, {"fit.trainer.enabled=true"}, {"fit.trainer.pt.enabled=true"},
            {"fit.trainer.enabled=true", "fit.trainer.pt.enabled=false"},
            {"fit.trainer.enabled=false", "fit.trainer.pt.enabled=true"},
            {"fit.trainer.enabled=true", "fit.trainer.pt.enabled="},
            {"fit.trainer.enabled=true", "fit.trainer.pt.enabled=1"}}) {
            runner.withPropertyValues(flags).run(context -> assertThat(context).as(String.join(",", flags))
                .hasNotFailed().doesNotHaveBean(PtAppointmentController.class)
                .doesNotHaveBean(PtAppointmentService.class).doesNotHaveBean(PtAppointmentStore.class));
        }
    }

    /** 회원 질문 모듈은 이 메서드로 다음 주의 확정과 대기를 따로 센다. 같은 권한 확인을 거쳐야 한다. */
    @Test
    void otherModulesReadTheSameAuthorizedListInJava() throws Exception {
        assertThat(PtAppointmentView.class.getRecordComponents())
            .extracting(component -> component.getType().getSimpleName() + " " + component.getName())
            .containsExactly("String id", "String linkId", "String date", "String startTime", "String endTime",
                "String status", "long version");
        LocalDate monday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        JsonNode confirmed = body(act(memberA, linkAA,
            body(create(trainerA, linkAA, monday, "10:00", "11:00"), 201), "accept"), 200);
        JsonNode pending = body(create(trainerA, linkAA, monday.plusDays(6), "10:00", "11:00"), 201);
        body(create(trainerA, linkAA, monday.plusDays(7), "10:00", "11:00"), 201);

        signedIn(trainerA, () -> {
            List<PtAppointmentView> week = service.list(linkAA, monday, monday.plusDays(6));
            assertThat(week).containsExactly(
                new PtAppointmentView(confirmed.path("id").asText(), linkAA, monday.toString(), "10:00", "11:00",
                    "CONFIRMED", confirmed.path("version").asLong()),
                new PtAppointmentView(pending.path("id").asText(), linkAA, monday.plusDays(6).toString(), "10:00",
                    "11:00", "PENDING", pending.path("version").asLong()));
            // 응답 본문은 디버그 로그에 남지 않는다.
            assertThat(week.toString()).doesNotContain(linkAA, "10:00", "CONFIRMED");
        });
        for (String outsider : List.of(trainerB, memberB)) {
            signedIn(outsider, () -> assertThatThrownBy(() -> service.list(linkAA, monday, monday.plusDays(6)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404"));
        }
        revoke(Revocation.DISCONNECTED);
        signedIn(trainerA, () -> assertThatThrownBy(() -> service.list(linkAA, monday, monday.plusDays(6)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404"));
    }

    /** 상태 코드만 같고 본문이 다르면, 연결 번호를 아는 외부인이 그 연결이 살아 있는지 알아낼 수 있다. */
    @Test
    void foreignUnknownAndEndedLinksGiveTheSameAnswer() throws Exception {
        List<String> answers = new ArrayList<>();
        for (String link : List.of(linkAA, uuid(), "x")) {
            answers.add(text(list(trainerB, link, day, day)));
            answers.add(text(create(trainerB, link, day, "10:00", "11:00")));
        }
        revoke(Revocation.DISCONNECTED);
        for (String person : List.of(trainerB, trainerA, memberA)) {
            answers.add(text(list(person, linkAA, day, day)));
        }
        assertThat(answers).containsOnly(answers.getFirst());
    }

    // ---------------------------------------------------------------- 중복 예약

    @Test
    void activeAppointmentsReserveHalfOpenTimeForBothPeopleAcrossLinks() throws Exception {
        JsonNode first = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);

        // 대기든 확정이든 같은 트레이너의 다른 회원, 같은 회원의 다른 트레이너, 같은 연결을 모두 막는다.
        for (int i = 0; i < 2; i++) {
            assertRefused(create(trainerA, linkAB, day, "10:59", "12:00"), 409);
            assertRefused(create(trainerB, linkBA, day, "09:00", "10:01"), 409);
            assertRefused(create(trainerA, linkAA, day, "10:15", "10:45"), 409);
            assertRefused(create(trainerB, linkBA, day, "09:00", "12:00"), 409);
            if (i == 0) first = body(act(memberA, linkAA, first, "accept"), 200);
        }
        // 두 사람 모두와 관계없는 연결, 맞닿은 시간, 다른 날은 막지 않는다.
        body(create(trainerB, linkBB, day, "10:00", "11:00"), 201);
        JsonNode after = body(create(trainerA, linkAB, day, "11:00", "12:00"), 201);
        body(create(trainerB, linkBA, day, "09:00", "10:00"), 201);
        body(create(trainerA, linkAA, day.plusDays(1), "10:00", "11:00"), 201);

        assertRefused(reschedule(trainerA, linkAB, after, day, "10:30", "11:30"), 409);
        assertThat(stored(after)).isEqualTo("PENDING:" + after.path("version").asText());
        body(act(memberA, linkAA, first, "cancel"), 200);
        body(reschedule(trainerA, linkAB, after, day.plusDays(2), "10:00", "11:00"), 200);
        // 취소되거나 옮겨 간 자리는 바로 비워진다.
        body(create(trainerA, linkAA, day, "10:00", "12:00"), 201);
    }

    @Test
    void acceptingChecksTheClockAndTheReservationAgain() throws Exception {
        JsonNode expired = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        jdbc.update("UPDATE trainer_pt_appointments SET appointment_date = ? WHERE appointment_id = ?",
            today.minusDays(1), expired.path("id").asText());
        assertRefused(act(memberA, linkAA, expired, "accept"), 409);
        assertThat(stored(expired)).isEqualTo("PENDING:" + expired.path("version").asText());

        // 정상 경로에서는 생기지 않는 겹친 행을 직접 넣어도 확정되지 않는다.
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        insert(linkAB, trainerA, memberB, "10:30", "11:30");
        assertRefused(act(memberA, linkAA, pending, "accept"), 409);
        assertThat(stored(pending)).isEqualTo("PENDING:" + pending.path("version").asText());
    }

    // ---------------------------------------------------------------- 끝난 수업

    /** 끝 시각은 수업에 포함되지 않으므로 정각부터 끝난 수업이다. 옮길 시간이 미래여도, 수업 기록이 없어도 마찬가지다. */
    @ParameterizedTest
    @ValueSource(strings = {"11:00:00", "11:00:00.000000001", "23:59:59"})
    void anEndedAppointmentCannotBeRescheduledOrCancelled(String now) throws Exception {
        JsonNode confirmed = confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        JsonNode pending = body(create(trainerB, linkBB, day, "10:00", "11:00"), 201);

        clockAt(day.atTime(LocalTime.parse(now)));
        assertRefused(act(trainerA, linkAA, confirmed, "cancel"), 409);
        assertRefused(act(memberA, linkAA, confirmed, "cancel"), 409);
        assertRefused(reschedule(trainerA, linkAA, confirmed, day.plusDays(2), "10:00", "11:00"), 409);
        // 옮길 시간까지 지났더라도 답은 이미 끝난 수업이라는 것이다.
        assertRefused(reschedule(trainerA, linkAA, confirmed, day.minusDays(1), "10:00", "11:00"), 409);
        assertRefused(act(trainerB, linkBB, pending, "cancel"), 409);
        assertRefused(act(memberB, linkBB, pending, "cancel"), 409);
        assertRefused(reschedule(trainerB, linkBB, pending, day.plusDays(2), "10:00", "11:00"), 409);
        assertUnchanged(confirmed);
        assertUnchanged(pending);
    }

    /** 확정된 적이 없어 수업 기록의 대상이 될 수 없다. 그래서 회원이 거절해 정리하는 것만 허용한다. */
    @Test
    void anExpiredProposalCanOnlyBeDeclinedAndNeverBecomesALesson() throws Exception {
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);

        MovableClock clock = clockAt(day.atTime(11, 0));
        assertRefused(act(memberA, linkAA, pending, "accept"), 409);
        assertRefused(act(memberA, linkAA, pending, "cancel"), 409);
        assertUnchanged(pending);
        assertThat(recordable(clock, pending)).isFalse();

        JsonNode declined = body(act(memberA, linkAA, pending, "decline"), 200);
        assertChanged(pending, declined, "DECLINED");
        assertThat(recordable(clock, pending)).isFalse();
        assertThat(recordable(clock, declined)).isFalse();
        assertRefused(act(memberA, linkAA, declined, "accept"), 409);
        assertRefused(reschedule(trainerA, linkAA, declined, day.plusDays(2), "10:00", "11:00"), 409);
    }

    /** 끝나기 직전까지 바꾼 일정은 어느 버전으로도 수업 기록이 되지 않고, 기록할 수 있게 된 수업은 더 바꿀 수 없다. */
    @Test
    void aLessonIsEitherChangedBeforeItsEndOrRecordableAfterItButNeverBoth() throws Exception {
        JsonNode proposed = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        JsonNode kept = body(act(memberA, linkAA, proposed, "accept"), 200);
        JsonNode toCancel = confirmed(trainerA, memberB, linkAB, "09:00", "10:00");
        JsonNode toMove = confirmed(trainerB, memberA, linkBA, "09:00", "10:00");

        // 시작했지만 끝나지 않은 수업은 지금처럼 취소하고 옮길 수 있다.
        MovableClock clock = clockAt(day.atTime(10, 0).minusNanos(1));
        JsonNode cancelled = body(act(memberB, linkAB, toCancel, "cancel"), 200);
        JsonNode moved = body(reschedule(trainerB, linkBA, toMove, day, "11:00", "12:00"), 200);

        clock.set(day.atTime(23, 0));
        for (JsonNode changed : List.of(toCancel, cancelled, toMove, moved)) {
            assertThat(recordable(clock, changed)).isFalse();
        }
        assertThat(recordable(clock, kept)).isTrue();
        assertThat(recordable(clock, proposed)).isFalse();
        for (JsonNode seen : List.of(proposed, kept)) {
            assertRefused(act(memberA, linkAA, seen, "cancel"), 409);
            assertRefused(act(trainerA, linkAA, seen, "cancel"), 409);
            assertRefused(reschedule(trainerA, linkAA, seen, day.plusDays(2), "10:00", "11:00"), 409);
        }
        assertUnchanged(kept);
        assertThat(recordable(clock, kept)).isTrue();
    }

    /**
     * 끝나기 전에 도착했어도 잠금을 기다리는 사이 끝났으면 거부한다. 일정 행만 잠근 경우는 수업 기록이 먼저 그 행을 쥔 상황이다.
     */
    @ParameterizedTest
    @CsvSource({"PARTICIPANT, cancel", "PARTICIPANT, reschedule", "PARTICIPANT, accept",
        "APPOINTMENT, cancel", "APPOINTMENT, reschedule", "APPOINTMENT, accept"})
    void aWriteThatWaitsUntilTheAppointmentHasEndedIsRefused(Held held, String action) throws Exception {
        JsonNode appointment = action.equals("accept") ? body(create(trainerA, linkAA, day, "10:00", "11:00"), 201)
            : confirmed(trainerA, memberA, linkAA, "10:00", "11:00");
        MovableClock clock = clockAt(day.atTime(9, 59));
        MockHttpServletResponse late = afterWaiting(held, appointment, () -> clock.set(day.atTime(11, 0)),
            () -> action.equals("reschedule")
                ? reschedule(trainerA, linkAA, appointment, day.plusDays(2), "10:00", "11:00")
                : act(memberA, linkAA, appointment, action));
        assertThat(decided(late)).isEqualTo(409);
        assertUnchanged(appointment);
    }

    /** 옮길 시간이 기다리는 사이에 지나가도 지난 시간으로는 저장되지 않는다. */
    @ParameterizedTest
    @EnumSource(Held.class)
    void aRescheduleWhoseTargetPassesWhileItWaitsIsRefused(Held held) throws Exception {
        JsonNode appointment = confirmed(trainerA, memberA, linkAA, "20:00", "21:00");
        MovableClock clock = clockAt(day.atTime(9, 59));
        MockHttpServletResponse late = afterWaiting(held, appointment, () -> clock.set(day.atTime(11, 0)),
            () -> reschedule(trainerA, linkAA, appointment, day, "10:00", "11:00"));
        assertThat(decided(late)).isEqualTo(400);
        assertUnchanged(appointment);
    }

    // ---------------------------------------------------------------- 동시 요청

    /** 네 요청의 시간은 모두 겹친다. 사람마다 하나씩만 남아야 하므로 서로 관계없는 두 건만 성공할 수 있다. */
    @RepeatedTest(5)
    void simultaneousOverlappingBookingsNeverDoubleBookAnyone() throws Exception {
        List<Integer> statuses = race(List.<Callable<Integer>>of(
            () -> decided(create(trainerA, linkAA, day, "10:00", "11:00")),
            () -> decided(create(trainerB, linkBB, day, "10:45", "11:45")),
            () -> decided(create(trainerA, linkAB, day, "10:30", "11:30")),
            () -> decided(create(trainerB, linkBA, day, "10:15", "11:15"))));

        assertThat(statuses).isIn(List.of(201, 201, 409, 409), List.of(409, 409, 201, 201));
        for (String person : List.of(trainerA, trainerB, memberA, memberB)) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_appointments"
                + " WHERE trainer_id = ? OR member_id = ?", Integer.class, person, person)).isEqualTo(1);
        }
    }

    @RepeatedTest(3)
    void simultaneousDecisionsOnOneVersionHaveOneWinner() throws Exception {
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        assertThat(race(List.<Callable<Integer>>of(
            () -> decided(act(memberA, linkAA, pending, "accept")),
            () -> decided(act(memberA, linkAA, pending, "decline")),
            () -> decided(act(trainerA, linkAA, pending, "cancel")),
            () -> decided(reschedule(trainerA, linkAA, pending, day, "15:00", "16:00")))))
            .containsExactlyInAnyOrder(200, 409, 409, 409);
        assertThat(stored(pending)).endsWith(":" + (pending.path("version").asLong() + 1));
    }

    /**
     * H2 에서는 계정 잠금도 배타적이라 위의 경합만으로는 참가자 잠금을 증명하지 못한다. MariaDB 의 계정 잠금은 공유
     * 잠금이므로 이 잠금이 유일한 방어선이다. 잠금을 기다린 예약은 앞 예약이 커밋한 자리를 봐야 한다.
     */
    @Test
    void aBookingWaitsForTheParticipantLockAndThenSeesTheCommittedSlot() throws Exception {
        body(create(trainerA, linkAA, day, "08:00", "09:00"), 201);
        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            Future<MockHttpServletResponse> late = new TransactionTemplate(transactionManager).execute(status -> {
                assertThat(jdbc.queryForList("SELECT user_id FROM trainer_pt_participants WHERE user_id = ? FOR UPDATE",
                    String.class, trainerA)).hasSize(1);
                Future<MockHttpServletResponse> waiting =
                    pool.submit(() -> create(trainerA, linkAB, day, "10:30", "11:30"));
                pause();
                assertThat(waiting.isDone()).isFalse();
                insert(linkAA, trainerA, memberA, "10:00", "11:00");
                return waiting;
            });
            assertThat(decided(late.get(10, TimeUnit.SECONDS))).isEqualTo(409);
        }
        assertThat(appointments(linkAB)).isZero();
    }

    /**
     * 잠금을 얻지 못하거나 교착의 희생자가 된 쓰기는 모두 되돌려진다. 500 이 아니라 다시 조회하라는 409 로 답해야 한다.
     * 하나는 JDBC 로 잠그는 참가자 행에서, 하나는 JPA 로 잠그는 계정 행에서 H2 의 잠금 대기 한도까지 막힌다.
     */
    @Test
    void aWriteThatCannotGetItsLocksIsAConflictAndStoresNothing() throws Exception {
        body(create(trainerA, linkAA, day, "08:00", "09:00"), 201);
        List<MockHttpServletResponse> blocked = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForList("SELECT user_id FROM trainer_pt_participants WHERE user_id = ? FOR UPDATE",
                    String.class, trainerA);
                jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE",
                    String.class, trainerB);
                List<Future<MockHttpServletResponse>> waiting = List.of(
                    pool.submit(() -> create(trainerA, linkAB, day, "10:00", "11:00")),
                    pool.submit(() -> create(trainerB, linkBA, day, "10:00", "11:00")));
                waiting.forEach(write -> blocked.add(finished(write)));
            });
        }
        for (MockHttpServletResponse response : blocked) assertRefused(response, 409);
        assertThat(appointments(linkAB) + appointments(linkBA)).isZero();
        // 잠금이 풀리면 같은 요청이 그대로 성공한다.
        body(create(trainerA, linkAB, day, "10:00", "11:00"), 201);
    }

    // ---------------------------------------------------------------- 연결 종료

    /**
     * 철회가 커밋되기 전에 도착해 첫 확인을 통과한 쓰기도 404 로 끝나야 한다. 남은 일정은 철회와 같은 트랜잭션에서 한 번만
     * 취소되고, 늦은 쓰기는 그 결과를 바꾸지 못한다.
     */
    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aWriteThatMeetsAnUncommittedRevocationIsRefusedAndChangesNothing(Revocation revocation) throws Exception {
        JsonNode pending = body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        List<Callable<MockHttpServletResponse>> writes = List.of(
            () -> create(trainerA, linkAA, day, "12:00", "13:00"),
            () -> reschedule(trainerA, linkAA, pending, day, "14:00", "15:00"),
            () -> act(memberA, linkAA, pending, "accept"),
            () -> act(memberA, linkAA, pending, "cancel"));
        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(writes.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                revoke(revocation);
                assertSettledBy(revocation, pending);
                writes.forEach(write -> late.add(pool.submit(write)));
                pause();
                assertThat(late).as("철회가 끝나기 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> write : late) {
                assertRefused(write.get(10, TimeUnit.SECONDS), 404);
            }
        }
        assertThat(appointments(linkAA)).isEqualTo(1);
        assertSettledBy(revocation, pending);
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void anEndedLinkHidesItsCalendarFreesItsSlotsAndNeverComesBack(Revocation revocation) throws Exception {
        JsonNode confirmed = body(act(memberA, linkAA, body(create(trainerA, linkAA, day, "10:00", "11:00"), 201),
            "accept"), 200);
        JsonNode pending = body(create(trainerA, linkAA, day, "12:00", "13:00"), 201);
        JsonNode otherMembers = confirmed(trainerA, memberB, linkAB, "18:00", "19:00");
        JsonNode otherTrainers = confirmed(trainerB, memberA, linkBA, "08:00", "09:00");

        revoke(revocation);
        assertSettledBy(revocation, confirmed);
        assertSettledBy(revocation, pending);
        assertUnchanged(otherMembers);
        // SERVICE 철회는 회원의 모든 연결을 끝내지만, 해제와 정지는 다른 트레이너와의 일정을 건드리지 않는다.
        if (revocation == Revocation.SERVICE_WITHDRAWN) {
            assertCancelled(otherTrainers);
        } else {
            assertUnchanged(otherTrainers);
        }
        assertClosed(linkAA, confirmed, pending, revocation == Revocation.TRAINER_SUSPENDED);
        // 끝난 연결의 일정은 남은 사람의 같은 시간을 막지 않는다.
        if (revocation == Revocation.TRAINER_SUSPENDED) {
            body(create(trainerB, linkBA, day, "10:00", "11:00"), 201);
        } else {
            body(create(trainerA, linkAB, day, "10:00", "11:00"), 201);
        }

        switch (revocation) {
            case DISCONNECTED -> { }
            case TRAINER_SUSPENDED -> setAccount(trainerA, "TRAINER", "ACTIVE");
            case SERVICE_WITHDRAWN -> privacy.grant(memberA, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        // 복구나 재동의만으로는 열리지 않는다.
        assertClosed(linkAA, confirmed, pending, false);
        assertSettledBy(revocation, confirmed);
        assertSettledBy(revocation, pending);

        // 새로 승인받으려면 다른 트레이너와의 연결을 먼저 끝내야 한다.
        signedIn(memberA, () -> linkService.disconnect(linkBA));
        assertCancelled(otherTrainers);
        String fresh = connect(trainerA, memberA);
        assertThat(fresh).isNotEqualTo(linkAA);
        assertClosed(linkAA, confirmed, pending, false);
        for (String party : List.of(trainerA, memberA)) {
            assertThat(body(list(party, fresh, day, day.plusDays(6)), 200)).isEmpty();
            // 예전 일정 번호를 새 연결 주소에 붙여도 열리지 않는다.
            assertRefused(act(party, fresh, confirmed, "cancel"), 404);
        }
        assertRefused(act(memberA, fresh, pending, "accept"), 404);
        assertRefused(reschedule(trainerA, fresh, pending, day, "14:00", "15:00"), 404);
        body(create(trainerA, fresh, day, "12:00", "13:00"), 201);
        // 정지로 닫힌 연결도 새 승인이 대신할 때 끝나므로, 이제는 어느 경우든 한 번만 취소된 이력으로 남는다.
        assertCancelled(confirmed);
        assertCancelled(pending);
        assertThat(appointments(linkAA)).isEqualTo(2);
        assertUnchanged(otherMembers);
        assertCancelled(otherTrainers);
    }

    @Test
    void theWithdrawalPurgeStillRunsAndRemovesPtRows() throws Exception {
        body(create(trainerA, linkAA, day, "10:00", "11:00"), 201);
        body(create(trainerA, linkAB, day, "12:00", "13:00"), 201);

        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), memberA);
        // H2 는 REPEATABLE READ 에서 이 연쇄 삭제를 하다 내부 오류를 낸다. PT 행이나 V24 의 FK 가 없어도 같다.
        TransactionTemplate readCommitted = new TransactionTemplate(transactionManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Map<String, Integer> purged =
            readCommitted.execute(status -> purger.purgeUser(memberA, LocalDateTime.of(2100, 1, 1, 0, 0)));
        assertThat(purged).containsEntry("user_profiles", 1);

        assertThat(appointments(linkAA)).isZero();
        assertThat(appointments(linkAB)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT user_id FROM trainer_pt_participants WHERE user_id IN (?, ?, ?)",
            String.class, trainerA, memberA, memberB)).containsExactlyInAnyOrder(trainerA, memberB);
    }

    // ---------------------------------------------------------------- 확인

    private void assertChanged(JsonNode before, JsonNode after, String status) {
        assertThat(after.path("id")).isEqualTo(before.path("id"));
        assertThat(after.path("linkId")).isEqualTo(before.path("linkId"));
        assertThat(after.path("status").asText()).isEqualTo(status);
        assertThat(after.path("version").asLong()).isGreaterThan(before.path("version").asLong());
    }

    private void assertClosed(String link, JsonNode confirmed, JsonNode pending, boolean trainerSignedOut)
        throws Exception {
        for (String party : List.of(trainerA, memberA)) {
            List<MockHttpServletResponse> responses = List.of(
                list(party, link, day, day), create(party, link, day, "16:00", "17:00"),
                act(party, link, confirmed, "cancel"), act(party, link, pending, "accept"),
                act(party, link, pending, "decline"), reschedule(party, link, pending, day, "16:00", "17:00"));
            for (MockHttpServletResponse response : responses) {
                if (trainerSignedOut && party.equals(trainerA)) {
                    // 정지된 본인은 인증 필터에서 먼저 막힐 수 있다.
                    assertThat(response.getStatus()).isIn(401, 403, 404);
                    assertThat(text(response)).doesNotContain("10:00", "12:00");
                } else {
                    assertRefused(response, 404);
                }
            }
        }
    }

    /** 거부 응답은 누구의 어떤 일정 때문인지 알려 주지 않고, 저장되지도 않는다. */
    private void assertRefused(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(text(response)).doesNotContain("SECRET", "@fitcore.test", trainerA, trainerB, memberA, memberB,
            linkAA, linkAB, linkBA, linkBB, day.toString(), "10:00", "11:00");
    }

    /** 잠금 실패도 409 라서, 겹침이나 버전을 실제로 보고 내린 답인지 구분한다. */
    private static int decided(MockHttpServletResponse response) {
        assertThat(text(response)).doesNotContain("TRAINER_PT_BUSY");
        return response.getStatus();
    }

    private String stored(JsonNode appointment) {
        return jdbc.queryForObject("SELECT CONCAT(status, ':', version) FROM trainer_pt_appointments"
            + " WHERE appointment_id = ?", String.class, appointment.path("id").asText());
    }

    private void assertUnchanged(JsonNode appointment) {
        assertThat(stored(appointment))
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

    /** 해제와 철회는 연결을 끝내며 남은 일정을 취소한다. 여기의 정지는 계정 행만 바꾸므로 연결도 일정도 아직 그대로다. */
    private void assertSettledBy(Revocation revocation, JsonNode before) {
        if (revocation == Revocation.TRAINER_SUSPENDED) {
            assertUnchanged(before);
        } else {
            assertCancelled(before);
        }
    }

    /** 수업 기록 연동(V25)이 행을 잠그고 확인할 조건. 연동은 다른 담당의 몫이라 여기서는 SQL 로만 흉내 낸다. */
    private boolean recordable(MovableClock clock, JsonNode seen) {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        return Boolean.TRUE.equals(new TransactionTemplate(transactionManager).execute(status ->
            !jdbc.queryForList("SELECT appointment_id FROM trainer_pt_appointments WHERE appointment_id = ?"
                    + " AND link_id = ? AND version = ? AND status = 'CONFIRMED'"
                    + " AND (appointment_date < ? OR (appointment_date = ? AND end_time <= ?)) FOR UPDATE", String.class,
                seen.path("id").asText(), seen.path("linkId").asText(), seen.path("version").asLong(),
                now.toLocalDate(), now.toLocalDate(), now.toLocalTime()).isEmpty()));
    }

    private int appointments(String link) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_appointments WHERE link_id = ?",
            Integer.class, link);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 준비

    private enum Held { PARTICIPANT, APPOINTMENT }

    /** PT 서비스만 이 시각을 쓴다. 토큰, 연결, 동의는 실제 시계를 그대로 쓴다. */
    private static final class MovableClock extends Clock {
        private volatile Instant now;

        void set(LocalDateTime kst) {
            now = kst.atZone(KST).toInstant();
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
            throw new UnsupportedOperationException();
        }
    }

    private MovableClock clockAt(LocalDateTime kst) {
        MovableClock clock = new MovableClock();
        clock.set(kst);
        ReflectionTestUtils.setField(service, "clock", clock);
        return clock;
    }

    @AfterEach
    void restoreClock() {
        ReflectionTestUtils.setField(service, "clock", Clock.system(KST));
    }

    private JsonNode confirmed(String trainer, String member, String link, String start, String end) throws Exception {
        return body(act(member, link, body(create(trainer, link, day, start, end), 201), "accept"), 200);
    }

    /** 다른 트랜잭션이 쥔 행을 기다리게 한 뒤, 그 사이에 meanwhile 을 하고 놓아준다. */
    private MockHttpServletResponse afterWaiting(Held held, JsonNode appointment, Runnable meanwhile,
                                                 Callable<MockHttpServletResponse> write) throws Exception {
        String sql = held == Held.PARTICIPANT
            ? "SELECT user_id FROM trainer_pt_participants WHERE user_id = ? FOR UPDATE"
            : "SELECT appointment_id FROM trainer_pt_appointments WHERE appointment_id = ? FOR UPDATE";
        String key = held == Held.PARTICIPANT ? trainerA : appointment.path("id").asText();
        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            Future<MockHttpServletResponse> late = new TransactionTemplate(transactionManager).execute(status -> {
                assertThat(jdbc.queryForList(sql, String.class, key)).hasSize(1);
                Future<MockHttpServletResponse> waiting = pool.submit(write);
                pause();
                assertThat(waiting.isDone()).isFalse();
                meanwhile.run();
                return waiting;
            });
            return late.get(10, TimeUnit.SECONDS);
        }
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").name("SECRET name").nickname("SECRET" + uuid().substring(0, 4)).build())
            .getUserId();
        setAccount(userId, role, "ACTIVE");
        if ("TRAINER".equals(role)) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else if ("MEMBER".equals(role)) {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    private void setAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainer, String member) throws Exception {
        String code = body(send(trainer, post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String application = body(send(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        return body(send(trainer, post("/api/trainer/members/{id}/approve", application), ""), 200)
            .path("linkId").asText();
    }

    private void revoke(Revocation revocation) {
        switch (revocation) {
            case DISCONNECTED -> signedIn(memberA, () -> linkService.disconnect(linkAA));
            case TRAINER_SUSPENDED -> setAccount(trainerA, "TRAINER", "BANNED");
            case SERVICE_WITHDRAWN -> privacy.withdraw(memberA, ConsentPurpose.SERVICE);
        }
    }

    private void signedIn(String userId, Runnable action) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), null), null, List.of()));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void insert(String link, String trainer, String member, String start, String end) {
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 1, ?, ?)", uuid(), link, trainer, member, day,
            LocalTime.parse(start), LocalTime.parse(end),
            LocalDateTime.of(2026, 12, 29, 0, 0), LocalDateTime.of(2026, 12, 29, 0, 0));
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

    private static <T> T finished(Future<T> future) {
        try {
            return future.get(40, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) results.add(future.get());
        return results;
    }

    // ---------------------------------------------------------------- HTTP

    private static String base(String link) {
        return "/api/trainer/pt/links/" + link + "/appointments";
    }

    private static String slot(String date, String start, String end) {
        return "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(date, start, end);
    }

    private MockHttpServletResponse list(String userId, String link, LocalDate from, LocalDate to) throws Exception {
        return send(userId, get(base(link)).param("from", from.toString()).param("to", to.toString()), "");
    }

    private MockHttpServletResponse create(String userId, String link, LocalDate date, String start, String end)
        throws Exception {
        return send(userId, post(base(link)), slot(date.toString(), start, end));
    }

    private MockHttpServletResponse reschedule(String userId, String link, JsonNode appointment, LocalDate date,
                                               String start, String end) throws Exception {
        return send(userId, post(base(link) + "/" + appointment.path("id").asText() + "/reschedule"),
            slot(date.toString(), start, end).replaceFirst("\\{",
                "{\"version\":" + appointment.path("version").asText() + ","));
    }

    private MockHttpServletResponse act(String userId, String link, JsonNode appointment, String action)
        throws Exception {
        return send(userId, post(base(link) + "/" + appointment.path("id").asText() + "/" + action),
            "{\"version\":" + appointment.path("version").asText() + "}");
    }

    private MockHttpServletResponse send(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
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
