package com.fitcore.api.domain.weight.trainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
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
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 중량 처방의 허락, 읽기, 쓰기, 철회를 공개 API 로 확인한다. 로그인 토큰, 역할, 승인된 연결, 세 동의, 운동 공유, V31 테이블과
 * 커밋은 모두 실제 코드와 H2 다. 모두 합성 자료다.
 *
 * <p>H2 는 InnoDB 의 인덱스 잠금과 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightPrescriptionIntegrationTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String API = "/api/weight";
    private static final String SHARES = "/api/trainer/shares";
    private static final String SQUAT = "47";
    private static final String[] KEYS = {"exerciseId", "weightKg", "fixed", "maxWeightKg", "unitKg", "minReps", "maxReps",
        "targetRir", "deloadUntil", "deloadPercent", "note"};
    private static final String FULL = "{\"weightKg\":60,\"fixed\":true,\"maxWeightKg\":82.50,\"unitKg\":2.5,\"minReps\":6,"
        + "\"maxReps\":10,\"targetRir\":1.5,\"deloadUntil\":\"2026-12-31\",\"deloadPercent\":12.5,\"note\":\" 천천히 내려가요 \"}";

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
    private WorkoutSessionService workouts;
    @Autowired
    private WeightPrescriptionService prescriptions;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;
    private String workout;
    private String share;

    /** 연결과 운동 공유까지 끝난 회원. 중량 처방 허락은 아직 켜지 않았다. */
    @BeforeEach
    void connectAndShareAWorkout() throws Exception {
        today("2026-12-29");
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainer, member);
        workout = workout(member);
        share = shareWorkout(member, link, workout);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------ 기본 흐름

    @Test
    void nothingIsSharedUntilTheMemberTurnsItOnAndThenBothSeeTheSamePrescription() throws Exception {
        assertThat(ok(sharing(member))).isEqualTo(json.readTree("{\"enabled\":false,\"trainerId\":null}"));
        assertClosed();

        JsonNode on = ok(enable(member, null));
        assertThat(on).isEqualTo(json.readTree("{\"enabled\":true,\"trainerId\":\"" + trainer + "\",\"linkId\":\"" + link + "\"}"));
        assertThat(ok(sharing(member))).isEqualTo(on);
        assertThat(ok(ofMember(trainer, member))).isEmpty();
        assertThat(as(member, () -> prescriptions.current(SQUAT))).isEmpty();

        JsonNode saved = ok(save(SQUAT, FULL));
        assertThat(fields(saved)).containsExactly(KEYS);
        assertThat(saved).isEqualTo(json.readTree("{\"exerciseId\":\"47\",\"weightKg\":60,\"fixed\":true,\"maxWeightKg\":82.5,"
            + "\"unitKg\":2.5,\"minReps\":6,\"maxReps\":10,\"targetRir\":1.5,\"deloadUntil\":\"2026-12-31\","
            + "\"deloadPercent\":12.5,\"note\":\"천천히 내려가요\"}"));
        assertThat(ok(mine(member))).containsExactly(saved);
        assertThat(ok(ofMember(trainer, member))).containsExactly(saved);

        Map<String, Object> current = as(member, () -> prescriptions.current(SQUAT));
        assertThat(current.keySet()).containsExactly(KEYS);
        assertThat(json.readTree(json.writeValueAsString(current))).isEqualTo(saved);
        assertThat(as(member, () -> prescriptions.current("48"))).isEmpty();
        assertThat(as(member, () -> prescriptions.current(null))).isEmpty();
        assertThat(as(trainer, () -> prescriptions.current(SQUAT))).as("트레이너 본인의 운동에는 적용하지 않는다").isEmpty();
        as(trainer, () -> {
            prescriptions.requireTrainerRead(member);
            return null;
        });
    }

    @Test
    void savingReplacesEveryValueAndDeletingIsRepeatable() throws Exception {
        ok(enable(member, trainer));
        ok(save(SQUAT, FULL));
        ok(save("my-own", "{\"maxWeightKg\":40}"));

        JsonNode replaced = ok(save(SQUAT, "{\"minReps\":8}"));
        assertThat(replaced.path("minReps").asInt()).isEqualTo(8);
        assertThat(replaced.path("fixed").isBoolean()).isTrue();
        assertThat(replaced.path("fixed").asBoolean()).isFalse();
        for (String cleared : List.of("weightKg", "maxWeightKg", "unitKg", "maxReps", "targetRir", "deloadUntil",
            "deloadPercent", "note")) {
            assertThat(replaced.get(cleared).isNull()).as(cleared).isTrue();
        }
        assertThat(ok(mine(member))).hasSize(2).contains(replaced);
        assertThat(ok(save(SQUAT, "{\"exerciseId\":\"99\",\"minReps\":8}"))).as("운동은 경로로만 정한다").isEqualTo(replaced);

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(remove(trainer, member, SQUAT).getStatus()).isEqualTo(204);
        }
        assertThat(ok(mine(member)).findValuesAsText("exerciseId")).containsExactly("my-own");
        assertThat(as(member, () -> prescriptions.current(SQUAT))).isEmpty();
    }

    /** KST 로 마지막 날까지 적용한다. 목록에는 트레이너가 정한 그대로 남는다. */
    @Test
    void anEndedDeloadIsNoLongerInTheCurrentPrescription() throws Exception {
        ok(enable(member, null));
        JsonNode saved = ok(save(SQUAT, FULL));

        today("2026-12-31");
        assertThat(as(member, () -> prescriptions.current(SQUAT))).containsEntry("deloadUntil", "2026-12-31");
        today("2027-01-01");
        Map<String, Object> after = as(member, () -> prescriptions.current(SQUAT));
        assertThat(after.keySet()).containsExactly(KEYS);
        assertThat(after.get("deloadUntil")).isNull();
        assertThat(after.get("deloadPercent")).isNull();
        assertThat(after.get("fixed")).isEqualTo(true);
        assertThat(ok(mine(member))).containsExactly(saved);
    }

    @Test
    void aPrescriptionLeftWithOnlyAnEndedDeloadIsEmpty() throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, "{\"deloadUntil\":\"2026-12-31\",\"deloadPercent\":10}"));
        assertThat(as(member, () -> prescriptions.current(SQUAT))).hasSize(KEYS.length);
        today("2027-01-01");
        assertThat(as(member, () -> prescriptions.current(SQUAT))).isEmpty();
    }

    // ------------------------------------------------------------ 켜는 조건

    @Test
    void turningItOnNeedsAWorkoutSharedWithThatTrainer() throws Exception {
        String other = user("MEMBER");
        assertThat(enable(other, null).getStatus()).as("연결 없음").isEqualTo(404);
        String otherLink = connect(trainer, other);
        assertRefused(enable(other, null), 409, "WEIGHT_WORKOUT_SHARE_REQUIRED");

        // 식단 공유로는 켤 수 없다.
        shareItem(other, otherLink, "DIET", diet(other));
        assertRefused(enable(other, null), 409, "WEIGHT_WORKOUT_SHARE_REQUIRED");
        assertThat(ok(sharing(other)).path("enabled").asBoolean()).isFalse();

        shareWorkout(other, otherLink, workout(other));
        assertThat(ok(enable(other, null)).path("enabled").asBoolean()).isTrue();
        assertThat(ok(sharing(member)).path("enabled").asBoolean()).as("같은 트레이너의 다른 회원").isFalse();
    }

    @Test
    void withTwoTrainersTheMemberMustChooseAndOnlyThatOneIsLetIn() throws Exception {
        String second = user("TRAINER");
        String secondLink = ApprovedLinkFixture.earlierTrainer(jdbc, second, member);
        assertRefused(enable(member, null), 400, "WEIGHT_TRAINER_REQUIRED");
        assertRefused(enable(member, second), 409, "WEIGHT_WORKOUT_SHARE_REQUIRED");
        assertThat(enable(member, user("TRAINER")).getStatus()).as("연결되지 않은 트레이너").isEqualTo(404);
        assertThat(enable(member, "").getStatus()).isEqualTo(404);

        ok(enable(member, trainer));
        ok(save(SQUAT, FULL));
        assertThat(ofMember(second, member).getStatus()).isEqualTo(404);

        // 같은 사람을 다시 켜면 처방이 그대로다.
        ok(enable(member, trainer));
        assertThat(ok(mine(member))).hasSize(1);

        // 다른 트레이너로 바꾸면 이전 트레이너는 바로 막히고, 그 처방은 새 트레이너에게 보이지 않는다.
        shareWorkout(member, secondLink, workout(member));
        assertThat(ok(enable(member, second)).path("trainerId").asText()).isEqualTo(second);
        assertThat(ofMember(trainer, member).getStatus()).isEqualTo(404);
        assertThat(save(SQUAT, FULL).getStatus()).isEqualTo(404);
        assertThat(ok(ofMember(second, member))).isEmpty();
        assertThat(rows()).isZero();
    }

    // ------------------------------------------------------------ 남의 기록

    @Test
    void everyoneExceptTheChosenTrainerGetsTheSameAnswerAsForAnUnknownMember() throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, FULL));
        String otherTrainer = user("TRAINER");
        String otherMember = user("MEMBER");
        String otherLink = connect(otherTrainer, otherMember);
        shareWorkout(otherMember, otherLink, workout(otherMember));
        ok(enable(otherMember, null));

        String unknown = body(ofMember(otherTrainer, uuid()));
        for (String stranger : List.of(otherTrainer, otherMember, member, user("ADMIN"))) {
            for (MockHttpServletResponse refused : List.of(ofMember(stranger, member), save(stranger, member, SQUAT, FULL),
                remove(stranger, member, SQUAT))) {
                assertThat(refused.getStatus()).isEqualTo(404);
                assertThat(body(refused)).isEqualTo(unknown);
            }
            assertThatThrownBy(() -> as(stranger, () -> {
                prescriptions.requireTrainerRead(member);
                return null;
            })).isInstanceOf(ResponseStatusException.class).hasMessageNotContaining(member);
        }
        assertThat(ofMember(trainer, member.toUpperCase()).getStatus()).isEqualTo(404);
        assertThat(ok(mine(otherMember))).isEmpty();
        assertThat(ok(mine(trainer))).isEmpty();
        assertThat(ok(mine(member))).hasSize(1);

        for (MockHttpServletRequestBuilder request : List.of(get(API + "/sharing"), get(API + "/prescriptions"),
            get(API + "/members/" + member + "/prescriptions"), put(API + "/sharing").content("{\"enabled\":false}"))) {
            assertThat(mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        }
        assertThat(ok(sharing(member)).path("enabled").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------ 철회

    private enum Revocation {
        TURNED_OFF, WORKOUT_SHARE_REVOKED, WORKOUT_SHARE_EXPIRED, WORKOUT_EDITED, WORKOUT_DELETED, SHARE_CONSENT_WITHDRAWN,
        SENSITIVE_WITHDRAWN, SERVICE_WITHDRAWN, DISCONNECTED, TRAINER_SUSPENDED, TRAINER_DEMOTED
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void everyWayOfStoppingClosesTheVeryNextRequest(Revocation revocation) throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, FULL));

        revoke(revocation);

        // 정지된 계정은 이 API 에 닿기 전에 로그인부터 거부된다.
        assertClosed(revocation == Revocation.TRAINER_SUSPENDED ? 401 : 404);
        assertThat(ok(sharing(member))).isEqualTo(json.readTree("{\"enabled\":false,\"trainerId\":null}"));
        assertThat(ok(changeSharing(member, "{\"enabled\":false}")).path("enabled").asBoolean()).isFalse();
        assertThat(rows()).as("끄면 처방과 메모도 지운다").isZero();
    }

    /** 다시 동의하고 다시 공유해도 회원이 직접 켜기 전에는 열리지 않고, 켜도 이전 처방은 없다. */
    @ParameterizedTest
    @EnumSource(value = Revocation.class, names = {"SHARE_CONSENT_WITHDRAWN", "SENSITIVE_WITHDRAWN", "SERVICE_WITHDRAWN"})
    void aNewConsentNeverRevivesAnEndedPermission(Revocation revocation) throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, FULL));
        revoke(revocation);

        if (revocation == Revocation.SERVICE_WITHDRAWN) {
            privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
            link = connect(trainer, member);
        }
        shareWorkout(member, link, workout(member));
        assertClosed();

        ok(enable(member, null));
        assertThat(ok(ofMember(trainer, member))).isEmpty();
        assertThat(ok(mine(member))).isEmpty();
    }

    /** 공유 동의를 유지한 채 운동 하나를 멈추고 다른 운동을 공유하면 같은 허락이 이어진다. */
    @Test
    void anotherWorkoutUnderTheSameConsentKeepsThePermission() throws Exception {
        ok(enable(member, null));
        JsonNode saved = ok(save(SQUAT, FULL));
        String next = shareWorkout(member, link, workout(member));
        revoke(Revocation.WORKOUT_SHARE_REVOKED);
        assertThat(ok(ofMember(trainer, member))).containsExactly(saved);

        assertThat(call(member, delete(SHARES + "/" + next)).getStatus()).isEqualTo(204);
        assertClosed();
        shareWorkout(member, link, workout(member));
        assertThat(ok(ofMember(trainer, member))).containsExactly(saved);
    }

    @Test
    void turningItOffAlwaysWorksWhateverElseIsWrong() throws Exception {
        ok(enable(member, null));
        String off = "{\"enabled\":false,\"trainerId\":\"아무 값\"}";
        assertThat(ok(changeSharing(member, off)).path("enabled").asBoolean()).isFalse();
        assertThat(ok(changeSharing(member, off)).path("enabled").asBoolean()).as("켠 적이 없어도").isFalse();

        ok(enable(member, null));
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER', access_epoch = access_epoch + 1 WHERE user_id = ?",
            member);
        assertThat(enable(member, null).getStatus()).isEqualTo(403);
        assertThat(permissions(member)).isEqualTo(1);
        assertThat(ok(changeSharing(member, off)).path("enabled").asBoolean()).isFalse();
        assertThat(permissions(member)).isZero();
    }

    // ------------------------------------------------------------ 동시성

    @ParameterizedTest
    @EnumSource(value = Revocation.class, names = {"TURNED_OFF", "WORKOUT_SHARE_REVOKED", "SHARE_CONSENT_WITHDRAWN",
        "SENSITIVE_WITHDRAWN", "SERVICE_WITHDRAWN", "DISCONNECTED", "TRAINER_SUSPENDED"})
    void aTrainerWriteThatMeetsAnUncommittedRevocationChangesNothing(Revocation revocation) throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, "{\"weightKg\":50}"));

        List<MockHttpServletResponse> late = whileUncommitted(() -> revoke(revocation),
            List.of(() -> save(SQUAT, FULL), () -> save("48", FULL), () -> remove(trainer, member, SQUAT)));

        assertThat(late).extracting(MockHttpServletResponse::getStatus).containsOnly(404);
        List<String> left = jdbc.queryForList("SELECT CONCAT(exercise_id, ' ', CAST(weight_kg AS INT)) FROM"
            + " weight_trainer_prescriptions p JOIN weight_trainer_permissions m ON m.permission_id = p.permission_id"
            + " WHERE m.member_id = ?", String.class, member);
        assertThat(left).isEqualTo(revocation == Revocation.TURNED_OFF ? List.of() : List.of("47 50"));
    }

    /** 부르는 쪽이 오래된 스냅샷을 쥐고 있어도 그 사이 커밋된 철회를 보고, 부르는 쪽 트랜잭션은 그대로 커밋된다. */
    @ParameterizedTest
    @EnumSource(value = Revocation.class, names = {"TURNED_OFF", "WORKOUT_SHARE_REVOKED", "SENSITIVE_WITHDRAWN", "DISCONNECTED"})
    void anOldSnapshotOfTheCallerCannotHideARevocation(Revocation revocation) throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, FULL));
        TransactionTemplate caller = new TransactionTemplate(transactionManager);
        caller.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            caller.executeWithoutResult(status -> {
                String open = "SELECT COUNT(*) FROM weight_trainer_permissions p JOIN trainer_links l ON l.link_id = p.link_id"
                    + " JOIN trainer_shares s ON s.consent_id = p.share_consent_id AND s.ended_at IS NULL"
                    + " WHERE l.revoked_at IS NULL AND p.member_id = ?";
                assertThat(count(open, member)).isEqualTo(1);
                try {
                    pool.submit(() -> {
                        revoke(revocation);
                        return null;
                    }).get(20, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                assertThat(count(open, member)).as("부르는 쪽에는 아직 옛 값이 보인다").isEqualTo(1);

                assertThat(as(member, () -> prescriptions.current(SQUAT))).isEmpty();
                assertThatThrownBy(() -> as(trainer, () -> {
                    prescriptions.requireTrainerRead(member);
                    return null;
                })).isInstanceOf(ResponseStatusException.class);
            });
        }
    }

    /** 잠금을 끝내 얻지 못하면 500 이 아니라 다시 보낼 수 있는 409 이고, 저장된 것은 그대로다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE",
        "SELECT member_id FROM trainer_links WHERE member_id = ? FOR UPDATE",
        "SELECT member_id FROM weight_trainer_permissions WHERE member_id = ? FOR UPDATE"})
    void aWriteThatNeverGetsItsLockIsAskedToRetry(String hold) throws Exception {
        ok(enable(member, null));
        JsonNode before = ok(save(SQUAT, "{\"weightKg\":50}"));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            MockHttpServletResponse late = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.queryForList(hold, String.class, member);
                try {
                    return pool.submit(() -> save(SQUAT, FULL)).get(20, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertRefused(late, 409, "WEIGHT_TRAINER_BUSY");
        }
        assertThat(ok(mine(member))).containsExactly(before);
    }

    @Test
    void turningItOnWhileTheShareIsBeingWithdrawnGrantsNothing() throws Exception {
        List<MockHttpServletResponse> late = whileUncommitted(() -> revoke(Revocation.SHARE_CONSENT_WITHDRAWN),
            List.of(() -> enable(member, null)));
        assertRefused(late.getFirst(), 409, "WEIGHT_WORKOUT_SHARE_REQUIRED");
        assertThat(permissions(member)).isZero();
    }

    @Test
    void simultaneousRequestsLeaveOnePermissionAndOnePrescription() throws Exception {
        assertThat(race(Collections.nCopies(4, () -> enable(member, trainer)))).extracting(MockHttpServletResponse::getStatus)
            .contains(200).isSubsetOf(200, 409);
        assertThat(permissions(member)).isEqualTo(1);

        List<MockHttpServletResponse> saved = race(List.of(() -> save(SQUAT, "{\"weightKg\":50}"),
            () -> save(SQUAT, "{\"weightKg\":55}"), () -> save(SQUAT, "{\"weightKg\":60}")));
        assertThat(saved).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        assertThat(ok(mine(member))).hasSize(1);
    }

    // ------------------------------------------------------------ 입력과 저장

    @Test
    void malformedOrContradictoryPrescriptionsAreRefused() throws Exception {
        ok(enable(member, null));
        for (String body : List.of("", "[]", "{}", "{\"fixed\":false}", "{\"fixed\":true}", "{\"note\":\"  \"}",
            "{\"fixed\":true,\"maxWeightKg\":50}",
            "{\"weightKg\":0}", "{\"weightKg\":-1}", "{\"weightKg\":500.01}", "{\"weightKg\":1.234}", "{\"weightKg\":\"무거움\"}",
            "{\"weightKg\":1e400}", "{\"weightKg\":80,\"maxWeightKg\":79.99}", "{\"maxWeightKg\":0}", "{\"unitKg\":0}",
            "{\"unitKg\":100.5}", "{\"minReps\":0}", "{\"minReps\":5.5}", "{\"maxReps\":51}", "{\"minReps\":9,\"maxReps\":8}",
            "{\"targetRir\":-0.5}", "{\"targetRir\":10.5}", "{\"targetRir\":1.25}", "{\"deloadPercent\":0}",
            "{\"deloadPercent\":100}", "{\"deloadUntil\":\"2026-02-30\"}", "{\"deloadUntil\":\"2026-12-31T00:00:00\"}",
            "{\"deloadUntil\":20000}", "{\"note\":\"" + "가".repeat(501) + "\"}")) {
            assertThat(save(SQUAT, body).getStatus()).as(body).isEqualTo(400);
        }
        assertThat(save("x".repeat(129), FULL).getStatus()).isEqualTo(400);
        assertThat(save(" ", FULL).getStatus()).isEqualTo(400);
        for (String body : List.of("", "{}", "{\"enabled\":null}", "{\"enabled\":\"그래\"}")) {
            assertThat(changeSharing(member, body).getStatus()).as(body).isEqualTo(400);
        }
        assertThat(rows()).isZero();
        assertThat(ok(sharing(member)).path("enabled").asBoolean()).isTrue();

        // 경계값은 그대로 저장된다.
        JsonNode edge = ok(save("x".repeat(128), "{\"weightKg\":500,\"maxWeightKg\":500,\"unitKg\":0.01,\"minReps\":50,"
            + "\"maxReps\":50,\"targetRir\":0,\"deloadPercent\":99.99,\"note\":\"" + "가".repeat(500) + "\"}"));
        assertThat(ok(mine(member))).containsExactly(edge);
    }

    @Test
    void onePermissionHoldsALimitedNumberOfPrescriptions() throws Exception {
        ok(enable(member, null));
        for (int i = 0; i < WeightPrescriptionService.MAX_PRESCRIPTIONS; i++) {
            jdbc.update("INSERT INTO weight_trainer_prescriptions (permission_id, exercise_id, weight_kg, updated_at)"
                + " SELECT permission_id, ?, 20, granted_at FROM weight_trainer_permissions WHERE member_id = ?", "e" + i, member);
        }
        assertRefused(save(SQUAT, FULL), 409, "WEIGHT_PRESCRIPTION_LIMIT");
        assertThat(rows()).isEqualTo(WeightPrescriptionService.MAX_PRESCRIPTIONS);
        assertThat(save("e0", FULL).getStatus()).as("이미 있는 처방은 고칠 수 있다").isEqualTo(200);
    }

    @Test
    void theTablesRefuseContradictionsAndDisappearWithTheLinkOrTheAccount() throws Exception {
        ok(enable(member, null));
        ok(save(SQUAT, FULL));
        for (String change : List.of("weight_kg = 0", "weight_kg = 90", "max_weight_kg = 501", "unit_kg = 0", "min_reps = 11",
            "max_reps = 51", "target_rir = 11", "deload_percent = 0", "weight_kg = NULL")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE weight_trainer_prescriptions SET " + change
                + " WHERE permission_id = (SELECT permission_id FROM weight_trainer_permissions WHERE member_id = ?)", member))
                .as(change).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(rows()).isEqualTo(1);

        // 샌드박스 초기화는 계정을 남기고 연결만 지운다.
        jdbc.update("DELETE FROM trainer_links WHERE link_id = ?", link);
        assertThat(permissions(member)).isZero();
        assertThat(rows()).isZero();

        for (String leaving : List.of("trainer", "member")) {
            String nextTrainer = user("TRAINER");
            String nextMember = user("MEMBER");
            shareWorkout(nextMember, connect(nextTrainer, nextMember), workout(nextMember));
            ok(enable(nextMember, null));
            assertThat(save(nextTrainer, nextMember, SQUAT, FULL).getStatus()).isEqualTo(200);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", leaving.equals("trainer") ? nextTrainer : nextMember);
            assertThat(permissions(nextMember)).as(leaving).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM weight_trainer_prescriptions p WHERE NOT EXISTS (SELECT 1 FROM"
            + " weight_trainer_permissions m WHERE m.permission_id = p.permission_id)", Integer.class)).isZero();
    }

    // ------------------------------------------------------------ 요청

    private MockHttpServletResponse sharing(String actor) throws Exception {
        return call(actor, get(API + "/sharing"));
    }

    private MockHttpServletResponse enable(String actor, String trainerId) throws Exception {
        return changeSharing(actor, trainerId == null ? "{\"enabled\":true}"
            : "{\"enabled\":true,\"trainerId\":\"" + trainerId + "\"}");
    }

    private MockHttpServletResponse mine(String actor) throws Exception {
        return call(actor, get(API + "/prescriptions"));
    }

    private MockHttpServletResponse ofMember(String actor, String memberId) throws Exception {
        return call(actor, get(API + "/members/" + memberId + "/prescriptions"));
    }

    private MockHttpServletResponse save(String exerciseId, String body) throws Exception {
        return save(trainer, member, exerciseId, body);
    }

    private MockHttpServletResponse save(String actor, String memberId, String exerciseId, String body) throws Exception {
        return call(actor, put(API + "/members/{m}/prescriptions/{e}", memberId, exerciseId).content(body));
    }

    private MockHttpServletResponse remove(String actor, String memberId, String exerciseId) throws Exception {
        return call(actor, delete(API + "/members/{m}/prescriptions/{e}", memberId, exerciseId));
    }

    private MockHttpServletResponse changeSharing(String actor, String body) throws Exception {
        return call(actor, put(API + "/sharing").content(body));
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

    /** 다른 모듈이 서비스를 직접 부르는 경우. */
    private <T> T as(String actor, Supplier<T> action) {
        SecurityContextHolder.getContext().setAuthentication(login(actor));
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // ------------------------------------------------------------ 확인

    private static String body(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(200);
        return json.readTree(body(response));
    }

    private void assertRefused(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(status);
        assertThat(json.readTree(body(response)).path("code").asText()).isEqualTo(code);
    }

    private void assertClosed() throws Exception {
        assertClosed(404);
    }

    /** 트레이너에게는 모든 경로가 막히고, 회원에게는 적용되는 처방이 없다. */
    private void assertClosed(int status) throws Exception {
        for (MockHttpServletResponse refused : List.of(ofMember(trainer, member), save(SQUAT, FULL),
            remove(trainer, member, SQUAT))) {
            assertThat(refused.getStatus()).isEqualTo(status);
        }
        assertThatThrownBy(() -> as(trainer, () -> {
            prescriptions.requireTrainerRead(member);
            return null;
        })).isInstanceOf(ResponseStatusException.class);
        assertThat(ok(mine(member))).isEmpty();
        assertThat(as(member, () -> prescriptions.current(SQUAT))).isEmpty();
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private int permissions(String memberId) {
        return count("SELECT COUNT(*) FROM weight_trainer_permissions WHERE member_id = ?", memberId);
    }

    /** 이 트레이너가 이 회원에게 남긴 처방. */
    private int rows() {
        return count("SELECT COUNT(*) FROM weight_trainer_prescriptions p JOIN weight_trainer_permissions m"
            + " ON m.permission_id = p.permission_id WHERE m.member_id = ?", member);
    }

    private int count(String sql, String id) {
        Integer count = jdbc.queryForObject(sql, Integer.class, id);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------ 동시 실행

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

    private interface Change {
        void run() throws Exception;
    }

    /** change 를 커밋하기 전에 도착한 요청들이 기다리는지 보고, 커밋한 뒤의 응답을 모은다. */
    private List<MockHttpServletResponse> whileUncommitted(Change change, List<Callable<MockHttpServletResponse>> requests)
        throws Exception {
        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                try {
                    change.run();
                    requests.forEach(request -> late.add(pool.submit(request)));
                    // 잠그지 않는 쓰기라면 끝나고도 남을 시간. H2 의 잠금 대기 한도보다는 짧아야 한다.
                    Thread.sleep(300);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                assertThat(late).as("커밋 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> response : late) {
                responses.add(response.get(20, TimeUnit.SECONDS));
            }
        }
        return responses;
    }

    private void revoke(Revocation revocation) throws Exception {
        switch (revocation) {
            case TURNED_OFF -> ok(changeSharing(member, "{\"enabled\":false}"));
            case WORKOUT_SHARE_REVOKED ->
                assertThat(call(member, delete(SHARES + "/" + share)).getStatus()).isEqualTo(204);
            case WORKOUT_SHARE_EXPIRED -> jdbc.update("UPDATE trainer_shares SET expires_at = approved_at WHERE share_id = ?",
                share);
            case WORKOUT_EDITED -> jdbc.update("UPDATE workout_sets SET reps = reps + 1 WHERE workout_session_id = ?", workout);
            case WORKOUT_DELETED -> as(member, () -> {
                workouts.deleteWorkoutSession(workout);
                return null;
            });
            case SHARE_CONSENT_WITHDRAWN ->
                assertThat(call(member, delete(SHARES + "/links/" + link + "/consent")).getStatus()).isEqualTo(204);
            case SENSITIVE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SENSITIVE);
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case DISCONNECTED -> assertThat(call(member, delete("/api/trainer/links/" + link)).getStatus()).isEqualTo(204);
            case TRAINER_SUSPENDED -> jdbc.update("UPDATE user_profiles SET status = 'BANNED',"
                + " access_epoch = access_epoch + 1 WHERE user_id = ?", trainer);
            case TRAINER_DEMOTED -> jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER',"
                + " access_epoch = access_epoch + 1 WHERE user_id = ?", trainer);
        }
    }

    // ------------------------------------------------------------ 준비

    private void today(String date) {
        ReflectionTestUtils.setField(prescriptions, "clock",
            Clock.fixed(LocalDate.parse(date).atStartOfDay(KST).toInstant(), ZoneId.of("UTC")));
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

    private String workout(String memberId) {
        String id = uuid();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, duration_min)"
            + " VALUES (?, ?, ?, 45)", id, memberId, LocalDate.of(2026, 12, 28));
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps) VALUES (?, ?, 1, ?, ?, 1, 'working', 70, 5)",
            uuid(), id, SQUAT, "합성 운동");
        return id;
    }

    private String diet(String memberId) {
        String id = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', ?, 300, 'manual')", id, memberId, LocalDate.of(2026, 12, 28), "합성 음식");
        return id;
    }

    private String shareWorkout(String memberId, String linkId, String workoutId) throws Exception {
        return shareItem(memberId, linkId, "WORKOUT", workoutId);
    }

    /** 민감정보 동의, 트레이너별 동의, 미리보기, 항목 승인. */
    private String shareItem(String memberId, String linkId, String type, String itemId) throws Exception {
        privacy.grant(memberId, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        String item = "\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\"".formatted(linkId, type, itemId);
        JsonNode preview = ok(call(memberId, post(SHARES + "/preview").content("{" + item + "}")));
        String agreed = "\"noticeVersion\":\"%s\",\"confirmed\":true".formatted(preview.path("noticeVersion").asText());
        ok(call(memberId, put(SHARES + "/links/" + linkId + "/consent").content("{" + agreed + "}")));
        return ok(call(memberId, post(SHARES).content("{" + item + "," + agreed + ",\"previewHash\":\""
            + preview.path("previewHash").asText() + "\"}"))).path("shareId").asText();
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
