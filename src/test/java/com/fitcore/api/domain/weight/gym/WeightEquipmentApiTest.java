package com.fitcore.api.domain.weight.gym;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 실제 보안 필터, 연결 승인, 동의, 운동 공유, V30 스키마(H2)로 확인한다. 권한은 흉내 내지 않는다. 모두 합성 자료다.
 * 기본 격리 수준은 MariaDB 처럼 REPEATABLE READ 로 맞춘다. H2 는 InnoDB 의 잠금을 그대로 재현하지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightEquipmentApiTest {
    private static final String API = "/api/weight/equipment";
    private static final String SHARES = "/api/trainer/shares";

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
    private TrainerLinkService linkService;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private WeightEquipmentService service;
    /** 읽는 도중의 철회를 만들 때만 가로챈다. 평소에는 실제 코드가 돈다. */
    @MockitoSpyBean
    private WeightEquipmentStore store;

    private final ObjectMapper json = new ObjectMapper();
    private String member;
    private String other;

    @BeforeEach
    void setUp() {
        member = user("MEMBER");
        other = user("MEMBER");
    }

    // ---------------------------------------------------------------- 등록, 수정, 삭제

    @Test
    void equipmentKeepsTheContractShapeThroughItsWholeLife() throws Exception {
        assertThat(body(send(member, get(API), ""), 200)).isEmpty();

        JsonNode created = body(send(member, post(API), """
            {"gymName":" 강남점 ","alias":"체스트 1번","exerciseId":"47","unitKg":2.50,
             "weightsKg":[10,5.0,7.5,5,100],"sharedWithTrainer":false}"""), 200);
        String id = created.path("id").asText();
        assertThat(created).isEqualTo(json.readTree("""
            {"id":"%s","gymName":"강남점","alias":"체스트 1번","exerciseId":"47","unitKg":2.5,
             "weightsKg":[5,7.5,10,100],"selected":false,"sharedWithTrainer":false,"unit":"KG"}""".formatted(id)));
        assertThat(body(send(member, get(API), ""), 200)).containsExactly(created);

        // 파운드 장비의 kg 값은 운동 기록과 같은 소수 둘째 자리로 맞춘다. 본문의 id 는 쓰지 않는다.
        JsonNode changed = body(send(member, put(API + "/" + id), """
            {"id":"%s","gymName":"판교점","alias":"체스트 2번","exerciseId":"47","unitKg":2.26796,
             "weightsKg":[],"selected":true,"sharedWithTrainer":true}""".formatted(UUID.randomUUID())), 200);
        assertThat(changed).isEqualTo(json.readTree("""
            {"id":"%s","gymName":"판교점","alias":"체스트 2번","exerciseId":"47","unitKg":2.27,
             "weightsKg":[],"selected":true,"sharedWithTrainer":true,"unit":"KG"}""".formatted(id)));
        assertThat(body(send(member, get(API), ""), 200)).containsExactly(changed);

        MockHttpServletResponse deleted = send(member, delete(API + "/" + id), "");
        assertThat(deleted.getStatus()).isEqualTo(204);
        assertThat(deleted.getContentAsByteArray()).isEmpty();
        assertThat(body(send(member, get(API), ""), 200)).isEmpty();
        assertThat(send(member, delete(API + "/" + id), "").getStatus()).isEqualTo(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "{}",
        "{'gymName':' '}", "{'gymName':'\\u3000'}", "{'gymName':null}", "{'alias':''}", "{'alias':null}",
        "{'exerciseId':' '}", "{'exerciseId':null}",
        "{'unitKg':0}", "{'unitKg':-1}", "{'unitKg':0.004}", "{'unitKg':500.01}", "{'unitKg':null}", "{'unitKg':'abc'}",
        "{'weightsKg':null}", "{'weightsKg':[0]}", "{'weightsKg':[5,-1]}", "{'weightsKg':[500.01]}",
        "{'weightsKg':[5,null]}", "{'weightsKg':'5'}",
        "{'selected':'true'}", "{'selected':1}",
        "{'unit':''}", "{'unit':'kg'}", "{'unit':'LB'}", "{'unit':' KG'}", "{'unit':'BODYWEIGHT'}", "{'unit':'SECONDS'}",
        "{'unit':1}", "{'unit':['KG']}",
        // 공유는 명시적인 JSON true 로만 켠다.
        "{'sharedWithTrainer':null}", "{'sharedWithTrainer':'true'}", "{'sharedWithTrainer':1}"
    })
    void invalidBodiesAreRefusedAndChangeNothing(String change) throws Exception {
        String id = create(member, "47", false, false);
        JsonNode before = body(send(member, get(API), ""), 200);
        String body = change.startsWith("{'") ? merged(change.replace('\'', '"')) : change;

        assertThat(send(member, post(API), body).getStatus()).isEqualTo(400);
        assertThat(send(member, put(API + "/" + id), body).getStatus()).isEqualTo(400);
        assertThat(body(send(member, get(API), ""), 200)).isEqualTo(before);
    }

    @Test
    void lengthsListSizeAndEquipmentCountAreBounded() throws Exception {
        assertThat(send(member, post(API), merged("{\"gymName\":\"" + "가".repeat(100) + "\"}")).getStatus()).isEqualTo(200);
        for (String tooLong : List.of("{\"gymName\":\"" + "가".repeat(101) + "\"}",
            "{\"alias\":\"" + "가".repeat(101) + "\"}", "{\"exerciseId\":\"" + "1".repeat(129) + "\"}",
            "{\"weightsKg\":" + IntStream.rangeClosed(1, 201).boxed().toList() + "}")) {
            assertThat(send(member, post(API), merged(tooLong)).getStatus()).isEqualTo(400);
        }

        for (int i = 1; i < WeightEquipmentService.MAX_PER_USER; i++) {
            jdbc.update("INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id, unit_kg,"
                + " weights_kg, created_at, updated_at) VALUES (?, ?, 'g', 'a', '1', 1, '', ?, ?)",
                UUID.randomUUID().toString(), member, LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 0));
        }
        assertThat(send(member, post(API), merged("{}")).getStatus()).isEqualTo(409);
        assertThat(rows(member)).isEqualTo(WeightEquipmentService.MAX_PER_USER);
        create(other, "47", false, false);
    }

    // ---------------------------------------------------------------- 단위

    @ParameterizedTest
    @ValueSource(strings = {"KG", "PER_HAND_KG", "ASSIST_KG"})
    void theUnitIsChosenOnceAndKeptWhateverElseChanges(String unit) throws Exception {
        String id = body(send(member, post(API), merged("{\"unit\":\"" + unit + "\"}")), 200).path("id").asText();
        // 예전 앱은 unit 을 보내지 않고, 새 앱은 받은 값을 그대로 돌려보낸다.
        for (String same : List.of("{\"alias\":\"새 이름\"}", "{\"unit\":null}", "{\"unit\":\"" + unit + "\"}")) {
            assertThat(body(send(member, put(API + "/" + id), merged(same)), 200).path("unit").asText()).isEqualTo(unit);
        }
        assertThat(body(send(member, post(API + "/" + id + "/select"), ""), 200).path("unit").asText()).isEqualTo(unit);
        assertThat(current(member, "47", null)).containsEntry("id", id).containsEntry("unit", unit);

        JsonNode before = body(send(member, get(API), ""), 200);
        assertThat(before.get(0).path("unit").asText()).isEqualTo(unit);
        for (String another : List.of("KG", "PER_HAND_KG", "ASSIST_KG")) {
            if (!another.equals(unit)) {
                assertThat(send(member, put(API + "/" + id),
                    merged("{\"alias\":\"다른 단위\",\"unit\":\"" + another + "\"}")).getStatus()).isEqualTo(409);
            }
        }
        assertThat(body(send(member, get(API), ""), 200)).isEqualTo(before);
    }

    /** V34 전에 등록한 장비. 아무도 단위를 말한 적이 없으므로 KG 로 채우지도, 나중에 이름을 붙이지도 않는다. */
    @Test
    void equipmentFromBeforeUnitsStaysUnknown() throws Exception {
        String id = create(member, "47", false, false);
        jdbc.update("UPDATE weight_equipment SET unit = NULL WHERE equipment_id = ?", id);

        for (JsonNode seen : List.of(body(send(member, get(API), ""), 200).get(0),
            body(send(member, put(API + "/" + id), merged("{\"alias\":\"새 이름\"}")), 200),
            body(send(member, put(API + "/" + id), merged("{\"unit\":null}")), 200),
            body(send(member, post(API + "/" + id + "/select"), ""), 200))) {
            assertThat(seen.required("unit").isNull()).isTrue();
        }
        assertThat(current(member, "47", null)).containsEntry("id", id).containsEntry("unit", null);
        for (String unit : List.of("KG", "PER_HAND_KG", "ASSIST_KG")) {
            assertThat(send(member, put(API + "/" + id), merged("{\"unit\":\"" + unit + "\"}")).getStatus())
                .isEqualTo(409);
        }
        assertThat(jdbc.queryForObject("SELECT unit FROM weight_equipment WHERE equipment_id = ?", String.class, id))
            .isNull();
    }

    @Test
    void otherUnitsAreCountedPerExerciseAndPerPerson() throws Exception {
        create(member, "47", true, false);
        body(send(member, post(API), merged("{\"exerciseId\":\"48\",\"unit\":\"PER_HAND_KG\"}")), 200);
        body(send(other, post(API), merged("{\"unit\":\"ASSIST_KG\"}")), 200);

        assertThat(signedIn(member, () -> service.measuredInOtherUnits("47"))).isFalse();
        assertThat(signedIn(member, () -> service.measuredInOtherUnits("48"))).isTrue();
        assertThat(signedIn(other, () -> service.measuredInOtherUnits("47"))).isTrue();
    }

    // ---------------------------------------------------------------- 운동마다 하나만 고른다

    @Test
    void selectingMovesWithinOneExerciseOnly() throws Exception {
        String first = create(member, "47", true, false);
        String second = create(member, "47", false, false);
        String squat = create(member, "48", true, false);
        String foreign = create(other, "47", true, false);

        for (int i = 0; i < 2; i++) {
            JsonNode selected = body(send(member, post(API + "/" + second + "/select"), ""), 200);
            assertThat(selected.path("id").asText()).isEqualTo(second);
            assertThat(selected.path("selected").asBoolean()).isTrue();
        }
        assertThat(selected(member)).containsExactlyInAnyOrder(second, squat);
        assertThat(selected(other)).containsExactly(foreign);

        // 고른 채로 새로 등록해도 하나만 남는다.
        String third = create(member, "47", true, false);
        assertThat(selected(member)).containsExactlyInAnyOrder(third, squat);
        // 생략하면 그대로 두고, false 면 풀기만 한다.
        body(send(member, put(API + "/" + third), merged("{\"alias\":\"새 이름\"}")), 200);
        assertThat(selected(member)).containsExactlyInAnyOrder(third, squat);
        // 운동을 바꾸면 고른 상태가 따라가지 않아 새 운동에서 고른 장비를 밀어내지 않는다.
        assertThat(body(send(member, put(API + "/" + third), merged("{\"exerciseId\":\"48\"}")), 200)
            .path("selected").asBoolean()).isFalse();
        assertThat(selected(member)).containsExactly(squat);
        body(send(member, put(API + "/" + squat), merged("{\"exerciseId\":\"48\",\"selected\":false}")), 200);
        assertThat(selected(member)).isEmpty();

        body(send(member, post(API + "/" + first + "/select"), ""), 200);
        assertThat(send(member, delete(API + "/" + first), "").getStatus()).isEqualTo(204);
        assertThat(selected(member)).isEmpty();
    }

    @Test
    void concurrentSelectionsAllSucceedAndLeaveExactlyOne() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 4; i++) ids.add(create(member, "47", false, false));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> pending = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 16; i++) {
                String id = ids.get(i % ids.size());
                pending.add(pool.submit(() -> {
                    start.await();
                    return send(member, post(API + "/" + id + "/select"), "").getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> response : pending) {
                assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }
        assertThat(selected(member)).hasSize(1);
    }

    // ---------------------------------------------------------------- 다른 weight 모듈이 쓰는 조회

    @Test
    void currentReturnsTheChosenEquipmentAndFailsClosedForAnyOtherId() throws Exception {
        assertThat(current(member, "47", null)).isEmpty();
        String unused = create(member, "47", false, false);
        assertThat(current(member, "47", null)).isEmpty();
        String chosen = create(member, "47", true, true);
        String foreign = create(other, "47", true, true);

        Map<String, Object> found = current(member, "47", null);
        assertThat(found).containsEntry("id", chosen).containsEntry("exerciseId", "47")
            .containsEntry("unitKg", new BigDecimal("2.5"))
            .containsEntry("weightsKg", List.of(new BigDecimal("5"), new BigDecimal("7.5")))
            .containsEntry("selected", true).containsEntry("sharedWithTrainer", true);
        List<String> fields = new ArrayList<>();
        body(send(member, get(API), ""), 200).get(0).fieldNames().forEachRemaining(fields::add);
        assertThat(found.keySet()).containsExactlyInAnyOrderElementsOf(fields);

        assertThat(current(member, "47", unused)).containsEntry("id", unused).containsEntry("selected", false);
        assertThat(current(member, "48", null)).isEmpty();
        for (String refused : List.of(foreign, UUID.randomUUID().toString(), "", "' OR 1=1 --")) {
            assertNotFound(() -> current(member, "47", refused));
        }
        // 다른 운동의 장비에 맞춰 중량을 정하지 않는다.
        assertNotFound(() -> current(member, "48", chosen));
    }

    // ---------------------------------------------------------------- 남의 장비

    @Test
    void anotherUsersEquipmentLooksLikeAMissingOne() throws Exception {
        String id = create(member, "47", true, true);
        JsonNode before = body(send(member, get(API), ""), 200);

        for (String target : List.of(id, UUID.randomUUID().toString(), "unknown")) {
            for (MockHttpServletResponse refused : List.of(
                send(other, put(API + "/" + target), merged("{\"selected\":true}")),
                send(other, post(API + "/" + target + "/select"), ""),
                send(other, delete(API + "/" + target), ""))) {
                assertThat(body(refused, 404).path("code").asText()).isEqualTo("U005");
            }
        }
        assertThat(body(send(other, get(API), ""), 200)).isEmpty();
        assertThat(body(send(member, get(API), ""), 200)).isEqualTo(before);
    }

    @Test
    void everyRouteNeedsALogin() throws Exception {
        String id = create(member, "47", false, true);
        for (MockHttpServletRequestBuilder request : List.of(get(API), post(API), put(API + "/" + id),
            post(API + "/" + id + "/select"), delete(API + "/" + id), get(sharedBy(member)))) {
            assertThat(mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(merged("{}")))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(rows(member)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 트레이너 공유

    @Test
    void aTrainerNeedsTheLinkALiveWorkoutShareAndTheOwnersOptIn() throws Exception {
        String shared = create(member, "47", true, true);
        String hidden = create(member, "48", false, false);
        create(other, "47", true, true);
        String trainer = user("TRAINER");
        String rival = user("TRAINER");
        assertDenied(trainer, member);

        String link = connect(trainer, member);
        connect(trainer, other);
        ApprovedLinkFixture.earlierTrainer(jdbc, rival, member);
        assertDenied(trainer, member);

        // 다른 종류의 공유로는 열리지 않는다.
        consent(member, link);
        share(member, link, "DIET", diet(member));
        assertDenied(trainer, member);

        share(member, link, "WORKOUT", workout(member));
        JsonNode seen = body(send(trainer, get(sharedBy(member)), ""), 200);
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)).isEqualTo(body(send(member, get(API), ""), 200).findParents("id").stream()
            .filter(item -> item.path("id").asText().equals(shared)).findFirst().orElseThrow());
        assertThat(seen.toString()).doesNotContain(hidden, member, trainer, link);

        // 같은 트레이너의 다른 회원, 같은 회원의 다른 트레이너, 회원 자신에게는 아무것도 열리지 않는다.
        assertDenied(trainer, other);
        assertDenied(rival, member);
        assertDenied(member, member);
        assertDenied(other, member);
        assertDenied(trainer, UUID.randomUUID().toString());
        // 볼 수 있어도 바꿀 수는 없고, 자기 추천에 회원의 장비를 쓸 수도 없다.
        assertThat(send(trainer, put(API + "/" + shared), merged("{}")).getStatus()).isEqualTo(404);
        assertThat(send(trainer, delete(API + "/" + shared), "").getStatus()).isEqualTo(404);
        assertNotFound(() -> current(trainer, "47", shared));

        // 본인이 끄면 다음 요청부터 바로 사라진다.
        body(send(member, put(API + "/" + shared), merged("{\"sharedWithTrainer\":false}")), 200);
        assertThat(body(send(trainer, get(sharedBy(member)), ""), 200)).isEmpty();
    }

    private enum Revocation {
        SHARE_STOPPED, SHARE_CONSENT_WITHDRAWN, SENSITIVE_WITHDRAWN, SERVICE_WITHDRAWN, DISCONNECTED,
        SHARE_EXPIRED, WORKOUT_CHANGED, TRAINER_ROLE_LOST, MEMBER_EPOCH_CHANGED
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void everyRevocationClosesTheNextRequest(Revocation revocation) throws Exception {
        create(member, "47", true, true);
        String trainer = user("TRAINER");
        String link = connect(trainer, member);
        consent(member, link);
        String workout = workout(member);
        String shareId = share(member, link, "WORKOUT", workout);
        assertThat(body(send(trainer, get(sharedBy(member)), ""), 200)).hasSize(1);

        switch (revocation) {
            case SHARE_STOPPED -> assertThat(send(member, delete(SHARES + "/" + shareId), "").getStatus()).isEqualTo(204);
            case SHARE_CONSENT_WITHDRAWN -> assertThat(
                send(member, delete(SHARES + "/links/" + link + "/consent"), "").getStatus()).isEqualTo(204);
            case SENSITIVE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SENSITIVE);
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case DISCONNECTED -> signedIn(member, () -> {
                linkService.disconnect(link);
                return null;
            });
            case SHARE_EXPIRED -> jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?",
                LocalDateTime.of(2026, 1, 1, 0, 0), shareId);
            case WORKOUT_CHANGED -> jdbc.update(
                "UPDATE workout_sets SET reps = reps + 1 WHERE workout_session_id = ?", workout);
            case TRAINER_ROLE_LOST -> setRole(trainer, "MEMBER");
            case MEMBER_EPOCH_CHANGED -> setRole(member, "MEMBER");
        }

        assertDenied(trainer, member);
        // 회원 본인의 장비는 그대로다.
        assertThat(body(send(member, get(API), ""), 200)).hasSize(1);
    }

    @Test
    void aRevocationThatCommitsDuringTheReadHidesWhatWasAlreadyRead() throws Exception {
        create(member, "47", true, true);
        String trainer = user("TRAINER");
        String link = connect(trainer, member);
        consent(member, link);
        String shareId = share(member, link, "WORKOUT", workout(member));
        doAnswer(call -> {
            Object read = call.callRealMethod();
            assertThat((List<?>) read).hasSize(1);
            jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?",
                LocalDateTime.of(2026, 1, 1, 0, 0), shareId);
            return read;
        }).when(store).listShared(anyString());

        assertDenied(trainer, member);
    }

    // ---------------------------------------------------------------- 탈퇴

    @Test
    void withdrawnAccountsCannotWriteAndThePurgeRemovesTheirEquipmentOnly() throws Exception {
        create(member, "47", true, true);
        create(other, "47", true, true);
        UserProfileEntity withdrawn = users.findById(member).orElseThrow();
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2026, 1, 1, 0, 0), member);

        // 필터를 이미 통과한 요청이 탈퇴 뒤에 도착한 경우.
        assertThatThrownBy(() -> signedIn(withdrawn, () -> service.select(UUID.randomUUID().toString())))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UNAUTHORIZED_ACCESS));

        TransactionTemplate readCommitted = new TransactionTemplate(transactionManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Map<String, Integer> purged =
            readCommitted.execute(status -> purger.purgeUser(member, LocalDateTime.of(2100, 1, 1, 0, 0)));
        assertThat(purged).containsEntry("user_profiles", 1);
        assertThat(rows(member)).isZero();
        assertThat(rows(other)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 확인

    /** 연결이 없는 회원, 공유하지 않은 회원, 없는 회원을 구분할 수 없어야 한다. */
    private void assertDenied(String viewer, String memberId) throws Exception {
        JsonNode refused = body(send(viewer, get(sharedBy(memberId)), ""), 403);
        assertThat(refused.path("code").asText()).isEqualTo("U004");
        assertThat(refused.path("message").asText()).isEqualTo(ErrorCode.ACCESS_DENIED.getMessage());
    }

    private static void assertNotFound(Supplier<?> read) {
        assertThatThrownBy(read::get).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private List<String> selected(String userId) throws Exception {
        List<String> ids = new ArrayList<>();
        body(send(userId, get(API), ""), 200).forEach(item -> {
            if (item.path("selected").asBoolean()) ids.add(item.path("id").asText());
        });
        return ids;
    }

    private int rows(String userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM weight_equipment WHERE user_id = ?", Integer.class, userId);
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").nickname("n" + UUID.randomUUID().toString().substring(0, 8)).build())
            .getUserId();
        setRole(userId, role);
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    private void setRole(String userId, String role) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?",
            role, userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainer, String memberId) throws Exception {
        String code = body(send(trainer, post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String application = body(send(memberId, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        return body(send(trainer, post("/api/trainer/members/{id}/approve", application), ""), 200)
            .path("linkId").asText();
    }

    private void consent(String memberId, String link) throws Exception {
        privacy.grant(memberId, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        String path = SHARES + "/links/" + link + "/consent";
        String version = body(send(memberId, get(path), ""), 200).path("noticeVersion").asText();
        body(send(memberId, put(path), "{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(version)), 200);
    }

    private String share(String memberId, String link, String type, String itemId) throws Exception {
        String item = "\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\"".formatted(link, type, itemId);
        JsonNode preview = body(send(memberId, post(SHARES + "/preview"), "{" + item + "}"), 200);
        return body(send(memberId, post(SHARES), "{%s,\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}"
            .formatted(item, preview.path("previewHash").asText(), preview.path("noticeVersion").asText())), 200)
            .path("shareId").asText();
    }

    private String workout(String userId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, duration_min)"
            + " VALUES (?, ?, ?, 45)", id, userId, LocalDate.of(2026, 12, 1));
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps) VALUES (?, ?, 1, '47', 'x', 1, 'working', 70, 5)",
            UUID.randomUUID().toString(), id);
        return id;
    }

    private String diet(String userId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, amount_g, kcal, protein_g, source)"
            + " VALUES (?, ?, ?, 'lunch', '현미밥', 150, 200, 5, 'manual')", id, userId, LocalDate.of(2026, 12, 1));
        return id;
    }

    /** 올바른 본문에 change 의 필드를 덮어쓴다. */
    private String merged(String change) throws Exception {
        JsonNode body = json.readTree("""
            {"gymName":"강남점","alias":"체스트","exerciseId":"47","unitKg":2.5,"weightsKg":[5,7.5],
             "sharedWithTrainer":false}""");
        return json.readerForUpdating(body).readTree(change).toString();
    }

    private String create(String userId, String exerciseId, boolean selected, boolean shared) throws Exception {
        return body(send(userId, post(API), merged("{\"exerciseId\":\"%s\",\"selected\":%s,\"sharedWithTrainer\":%s}"
            .formatted(exerciseId, selected, shared))), 200).path("id").asText();
    }

    private static String sharedBy(String memberId) {
        return "/api/weight/members/" + memberId + "/equipment";
    }

    private Map<String, Object> current(String userId, String exerciseId, String equipmentId) {
        return signedIn(userId, () -> service.current(exerciseId, equipmentId));
    }

    private <T> T signedIn(String userId, Supplier<T> action) {
        return signedIn(users.findById(userId).orElseThrow(), action);
    }

    private static <T> T signedIn(UserProfileEntity user, Supplier<T> action) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of()));
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletResponse send(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        String text = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        return json.readTree(text);
    }
}
