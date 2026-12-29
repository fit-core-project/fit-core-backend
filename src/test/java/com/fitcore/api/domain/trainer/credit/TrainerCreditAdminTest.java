package com.fitcore.api.domain.trainer.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.credit.CreditFixture.Balance;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 소유자의 지급·회수 API. 실제 보안 필터 체인과 H2 를 쓰며 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + TrainerCreditAdminTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerCreditAdminTest {
    static final String MASTER_SUBJECT = "synthetic-master-credit-test";
    private static final String CREDITS = "/api/trainer/admin/credits";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private MasterBootstrapService masterBootstrap;
    @Autowired
    private TrainerCreditLedger ledger;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private WithdrawnUserDataPurger purger;

    private Login master;
    private String masterToken;

    private record Login(String userId, String socialAccountId) {
    }

    @BeforeEach
    void signInMasterWithoutAnyTrainer() {
        for (String table : List.of("trainer_credit_charges", "trainer_credit_adjustments", "trainer_credit_accounts")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE account_role = 'TRAINER'"
            + " AND sandbox_owner_id IS NULL");
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        signInMaster();
    }

    private void signInMaster() {
        master = newLogin("owner", MASTER_SUBJECT);
        masterBootstrap.onVerifiedLogin(socialAccounts.findById(master.socialAccountId()).orElseThrow());
        masterToken = token(master);
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheVerifiedOwnerCanReadOrChangeCredits() throws Exception {
        Login trainer = newTrainer("a");
        Login delegatedAdmin = newMember("b");
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", delegatedAdmin.userId());
        Login legacyAdmin = newMember("c");
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());

        for (var request : everyRequest(trainer)) {
            mockMvc.perform(request).andExpect(status().isUnauthorized());
        }
        for (Login other : List.of(trainer, newMember("d"), delegatedAdmin, legacyAdmin)) {
            for (var request : everyRequest(trainer)) {
                as(token(other), request).andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", containsString("no-store")));
            }
        }
        // 샌드박스 계정으로 바꾼 소유자의 요청은 소유자의 요청이 아니다.
        as(masterToken, post("/api/v1/admin/sandbox")).andExpect(status().isOk());
        for (var request : everyRequest(trainer)) {
            as(masterToken, request.header("X-FitCore-Sandbox", "TRAINER")).andExpect(status().isForbidden());
        }

        assertThat(rows("trainer_credit_accounts")).isZero();
        assertThat(rows("trainer_credit_adjustments")).isZero();
    }

    /** 마지막은 본문이 틀렸다. 권한이 없으면 그것도 알 수 없어야 한다. */
    private static List<MockHttpServletRequestBuilder> everyRequest(Login trainer) {
        String path = CREDITS + "/" + trainer.userId();
        return List.of(get(CREDITS), get(path), get(path + "/history"),
            withBody(post(path + "/grant"), body(id(), 10, "합성 지급")),
            withBody(post(path + "/revoke"), "{"));
    }

    // ---------------------------------------------------------------- 지급, 회수, 이력

    @Test
    void everyTrainerStartsAtZeroAndEveryManualChangeStaysInTheHistory() throws Exception {
        Login first = newTrainer("a");
        Login second = newTrainer("b");
        newMember("c");

        JsonNode list = read(CREDITS);
        assertThat(list.required("totalElements").asInt()).isEqualTo(3);
        assertThat(list.required("content")).hasSize(3).allSatisfy(account -> {
            // 회원별 사용량이나 다른 값을 덧붙이지 않는다.
            assertThat(account.fieldNames()).toIterable()
                .containsExactly("trainerId", "nickname", "active", "available", "held", "spent");
            assertThat(account.required("active").asBoolean()).isTrue();
            assertThat(account.required("available").asLong() + account.required("held").asLong()
                + account.required("spent").asLong()).isZero();
        });
        assertThat(list.required("content").findValuesAsText("trainerId"))
            .containsExactly(first.userId(), second.userId(), master.userId());

        String granted = id();
        change(first, "grant", granted, 15000, "  1월 운영분 ").andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.changed").value(true))
            .andExpect(jsonPath("$.adjustment.adjustmentId").isString())
            .andExpect(jsonPath("$.adjustment.requestId").value(granted))
            .andExpect(jsonPath("$.adjustment.kind").value("GRANT"))
            .andExpect(jsonPath("$.adjustment.amount").value(15000))
            .andExpect(jsonPath("$.adjustment.availableAfter").value(15000))
            .andExpect(jsonPath("$.adjustment.reason").value("1월 운영분"))
            .andExpect(jsonPath("$.adjustment.actorId").value(master.userId()))
            .andExpect(jsonPath("$.adjustment.createdAt").value(endsWith("Z")))
            .andExpect(jsonPath("$.account.trainerId").value(first.userId()))
            .andExpect(jsonPath("$.account.available").value(15000));
        change(first, "revoke", id(), 14000, "과다 지급 회수").andExpect(status().isOk())
            .andExpect(jsonPath("$.adjustment.kind").value("REVOKE"))
            .andExpect(jsonPath("$.adjustment.availableAfter").value(1000))
            .andExpect(jsonPath("$.account.available").value(1000));

        JsonNode history = read(path(first) + "/history");
        assertThat(history.required("totalElements").asInt()).isEqualTo(2);
        assertThat(history.required("content").findValuesAsText("kind")).containsExactly("REVOKE", "GRANT");
        assertThat(history.required("content").findValuesAsText("reason")).containsExactly("과다 지급 회수", "1월 운영분");
        JsonNode older = read(path(first) + "/history?page=1&size=1");
        assertThat(older.required("totalPages").asInt()).isEqualTo(2);
        assertThat(older.required("content").findValuesAsText("kind")).containsExactly("GRANT");

        assertThat(read(path(second)).required("available").asLong()).isZero();
        assertThat(read(path(second) + "/history").required("content")).isEmpty();
        assertThat(read(CREDITS + "?page=-1&size=999").required("size").asInt()).isEqualTo(50);
        assertThat(read(CREDITS + "?page=1&size=0").required("content").findValuesAsText("trainerId"))
            .containsExactly(second.userId());
    }

    @Test
    void invalidInputChangesNothing() throws Exception {
        Login trainer = newTrainer("a");
        String valid = quoted(id());
        List<String> bodies = List.of("{}",
            raw("null", "1", quoted("x")), raw("7", "1", quoted("x")), raw(quoted("1"), "1", quoted("x")),
            raw(quoted("ABCDEF00-0000-4000-8000-000000000000"), "1", quoted("x")),
            raw(valid, "null", quoted("x")), raw(valid, "0", quoted("x")), raw(valid, "-1", quoted("x")),
            raw(valid, "1000001", quoted("x")), raw(valid, "99999999999", quoted("x")), raw(valid, "1.0", quoted("x")),
            raw(valid, "1e2", quoted("x")), raw(valid, quoted("5"), quoted("x")), raw(valid, "true", quoted("x")),
            raw(valid, "1", "null"), raw(valid, "1", quoted("  ")), raw(valid, "1", "5"),
            raw(valid, "1", quoted("가".repeat(201))), raw(valid, "1", quoted("a\\nb")));

        for (String action : List.of("grant", "revoke")) {
            for (String body : bodies) {
                MockHttpServletResponse response = as(masterToken, withBody(post(path(trainer) + "/" + action), body))
                    .andReturn().getResponse();
                assertThat(response.getStatus()).as(body).isEqualTo(400);
                assertThat(json.readTree(response.getContentAsByteArray()).required("code").asText()).as(body)
                    .isEqualTo("CREDIT_INPUT_INVALID");
            }
            as(masterToken, withBody(post(path(trainer) + "/" + action), "{")).andExpect(status().isBadRequest());
        }
        assertThat(rows("trainer_credit_accounts")).isZero();
        assertThat(rows("trainer_credit_adjustments")).isZero();

        change(trainer, "grant", id(), 1_000_000, "가".repeat(200)).andExpect(status().isOk());
    }

    @Test
    void aRetryReturnsTheFirstResultAndOtherContentIsAConflict() throws Exception {
        Login trainer = newTrainer("a");
        String requestId = id();
        change(trainer, "grant", requestId, 100, "합성 지급").andExpect(jsonPath("$.changed").value(true));
        change(trainer, "revoke", id(), 30, "합성 회수").andExpect(jsonPath("$.account.available").value(70));

        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", trainer.userId());
        change(trainer, "grant", requestId, 100, " 합성 지급 ").andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(false))
            .andExpect(jsonPath("$.adjustment.availableAfter").value(100))
            .andExpect(jsonPath("$.account.available").value(70));

        expectCode(change(trainer, "grant", requestId, 101, "합성 지급"), 409, "CREDIT_REQUEST_CONFLICT");
        expectCode(change(trainer, "grant", requestId, 100, "다른 사유"), 409, "CREDIT_REQUEST_CONFLICT");
        expectCode(change(trainer, "revoke", requestId, 100, "합성 지급"), 409, "CREDIT_REQUEST_CONFLICT");
        Login other = newTrainer("b");
        expectCode(change(other, "grant", requestId, 100, "합성 지급"), 409, "CREDIT_REQUEST_CONFLICT");

        assertThat(balance(trainer)).isEqualTo(Balance.of(70));
        assertThat(balance(other)).isEqualTo(Balance.of(0));
        assertThat(rows("trainer_credit_adjustments")).isEqualTo(2);
    }

    @Test
    void onlyAvailableCreditsCanBeRevoked() throws Exception {
        Login trainer = newTrainer("a");
        expectCode(change(trainer, "revoke", id(), 1, "합성 회수"), 409, "CREDIT_INSUFFICIENT");
        change(trainer, "grant", id(), 71, "합성 지급");
        String spent = id();
        assertThat(hold(spent, trainer)).isTrue();
        ledger.close(spent, true, Instant.now());
        assertThat(hold(id(), trainer)).isTrue();

        expectCode(change(trainer, "revoke", id(), 32, "합성 회수"), 409, "CREDIT_INSUFFICIENT");
        assertThat(balance(trainer)).isEqualTo(new Balance(31, 20, 20));
        change(trainer, "revoke", id(), 31, "합성 회수").andExpect(status().isOk())
            .andExpect(jsonPath("$.account.available").value(0))
            .andExpect(jsonPath("$.account.held").value(20))
            .andExpect(jsonPath("$.account.spent").value(20));
        assertThat(rows("trainer_credit_adjustments")).isEqualTo(2);
    }

    // ---------------------------------------------------------------- 대상 계정

    @Test
    void aFormerOrSuspendedTrainerCanOnlyLoseCredits() throws Exception {
        for (String change : List.of("account_role = 'MEMBER'", "account_role = 'ADMIN'", "status = 'BANNED'",
            "status = 'SLEEP'")) {
            Login trainer = newTrainer("a");
            change(trainer, "grant", id(), 10, "합성 지급").andExpect(status().isOk());
            jdbc.update("UPDATE user_profiles SET " + change + " WHERE user_id = ?", trainer.userId());

            expectCode(change(trainer, "grant", id(), 10, "합성 지급"), 409, "CREDIT_TRAINER_INACTIVE");
            assertThat(read(path(trainer)).required("active").asBoolean()).as(change).isFalse();
            assertThat(read(CREDITS).required("content").findValuesAsText("trainerId")).contains(trainer.userId());
            change(trainer, "revoke", id(), 10, "합성 회수").andExpect(status().isOk());
            assertThat(balance(trainer)).isEqualTo(Balance.of(0));
        }
    }

    @Test
    void accountsThatCannotHaveCreditsAreNotFound() throws Exception {
        as(masterToken, post("/api/v1/admin/sandbox")).andExpect(status().isOk());
        Login sandbox = new Login(jdbc.queryForObject("SELECT user_id FROM user_profiles WHERE sandbox_owner_id = ?"
            + " AND sandbox_persona = 'TRAINER'", String.class, master.userId()), null);
        Login deleted = newTrainer("a");
        change(deleted, "grant", id(), 10, "합성 지급").andExpect(status().isOk());
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", deleted.userId());
        // 소유자가 아닌 ADMIN 은 직접 위임받았어도, 역할 값만 있어도 트레이너가 아니다.
        Login delegatedAdmin = newMember("c");
        as(masterToken, withBody(post("/api/admin/accounts/" + delegatedAdmin.userId() + "/role"),
            "{\"role\":\"ADMIN\"}")).andExpect(status().isNoContent());
        Login unverifiedAdmin = newMember("d");
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", unverifiedAdmin.userId());

        for (Login account : List.of(sandbox, deleted, newMember("b"), delegatedAdmin, unverifiedAdmin,
            new Login(id(), null))) {
            expectCode(as(masterToken, get(path(account))), 404, "CREDIT_TRAINER_NOT_FOUND");
            expectCode(as(masterToken, get(path(account) + "/history")), 404, "CREDIT_TRAINER_NOT_FOUND");
            for (String action : List.of("grant", "revoke")) {
                expectCode(change(account, action, id(), 5, "합성"), 404, "CREDIT_TRAINER_NOT_FOUND");
            }
        }
        assertThat(read(CREDITS).required("content").findValuesAsText("trainerId")).containsExactly(master.userId());
        assertThat(rows("trainer_credit_accounts")).isOne();
    }

    /** 소유자 본인은 크레딧을 쓰지 않는다. 여기서 받은 잔액은 소유자가 가르치는 회원들이 함께 쓴다. */
    @Test
    void theVerifiedOwnerGrantsAFixedBalanceToTheirOwnTrainerAccount() throws Exception {
        assertThat(read(path(master)).required("active").asBoolean()).isTrue();
        assertThat(hold(id(), master)).as("Nothing is given automatically").isFalse();

        String requestId = id();
        change(master, "grant", requestId, 50, "합성 지급").andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true))
            .andExpect(jsonPath("$.adjustment.actorId").value(master.userId()))
            .andExpect(jsonPath("$.account.trainerId").value(master.userId()))
            .andExpect(jsonPath("$.account.active").value(true))
            .andExpect(jsonPath("$.account.available").value(50));
        change(master, "grant", requestId, 50, "합성 지급").andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(false))
            .andExpect(jsonPath("$.account.available").value(50));

        assertThat(hold(id(), master)).isTrue();
        assertThat(hold(id(), master)).isTrue();
        assertThat(hold(id(), master)).as("The balance is fixed").isFalse();
        expectCode(change(master, "revoke", id(), 11, "합성 회수"), 409, "CREDIT_INSUFFICIENT");
        change(master, "revoke", id(), 10, "합성 회수").andExpect(status().isOk());

        assertThat(balance(master)).isEqualTo(new Balance(0, 40, 0));
        assertThat(read(path(master) + "/history").required("content").findValuesAsText("kind"))
            .containsExactly("REVOKE", "GRANT");
        assertThat(jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class,
            master.userId())).isEqualTo("ADMIN");
    }

    /** 소유자의 카카오 계정이 다른 사용자로 옮겨 가면 전 소유자는 역할이 ADMIN 으로 남아 있어도 회수만 된다. */
    @Test
    void aFormerOwnerCanOnlyLoseCreditsEvenWithTheAdminRole() throws Exception {
        Login former = master;
        CreditFixture.fund(jdbc, former.userId(), 10);
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", former.socialAccountId());
        signInMaster();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", former.userId());

        assertThat(read(path(former)).required("active").asBoolean()).isFalse();
        assertThat(read(path(master)).required("active").asBoolean()).isTrue();
        expectCode(change(former, "grant", id(), 10, "합성 지급"), 409, "CREDIT_TRAINER_INACTIVE");
        change(former, "revoke", id(), 10, "합성 회수").andExpect(status().isOk());
        assertThat(balance(former)).isEqualTo(Balance.of(0));
    }

    /** 보관 기간이 지나 지워져도 합계는 남고, 누구의 것이었는지만 사라진다. */
    @Test
    void erasingATrainerKeepsTheHistoryWithoutTheIdentity() throws Exception {
        Login trainer = newTrainer("a");
        change(trainer, "grant", id(), 50, "합성 지급").andExpect(status().isOk());
        String inProgress = id();
        assertThat(hold(inProgress, trainer)).isTrue();
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = '2020-01-01 00:00:00' WHERE user_id = ?",
            trainer.userId());

        purger.purgeUser(trainer.userId(), LocalDateTime.of(2100, 1, 1, 0, 0));
        ledger.close(inProgress, true, Instant.now());

        assertThat(rows("trainer_credit_accounts")).isZero();
        assertThat(jdbc.queryForMap("SELECT trainer_id, actor_id, amount FROM trainer_credit_adjustments"))
            .containsEntry("trainer_id", null).containsEntry("actor_id", master.userId()).containsEntry("amount", 50L);
        assertThat(jdbc.queryForMap("SELECT trainer_id, amount, status FROM trainer_credit_charges"))
            .containsEntry("trainer_id", null).containsEntry("amount", 20L).containsEntry("status", "SPENT");
    }

    // ---------------------------------------------------------------- 동시성

    @RepeatedTest(3)
    void simultaneousCopiesOfOneRequestApplyOnce() throws Exception {
        Login trainer = newTrainer("a");
        String requestId = id();

        List<JsonNode> answers = CreditFixture.together(10,
            i -> () -> changeUntilDone(trainer, "grant", requestId, 100));

        assertThat(answers).filteredOn(answer -> answer.required("changed").asBoolean()).hasSize(1);
        assertThat(answers).allSatisfy(answer -> {
            assertThat(answer.required("adjustment")).isEqualTo(answers.getFirst().required("adjustment"));
            assertThat(answer.required("account").required("available").asLong()).isEqualTo(100);
        });
        assertThat(balance(trainer)).isEqualTo(Balance.of(100));
        assertThat(rows("trainer_credit_adjustments")).isOne();
    }

    @Test
    void simultaneousChangesAllCountAndEachRecordsTheBalanceItLeft() throws Exception {
        Login trainer = newTrainer("a");
        change(trainer, "grant", id(), 100, "합성 지급").andExpect(status().isOk());

        CreditFixture.together(12, i -> () -> changeUntilDone(trainer, i % 3 == 0 ? "revoke" : "grant", id(), 7));

        assertThat(balance(trainer)).isEqualTo(Balance.of(100 + 8 * 7 - 4 * 7));
        long expected = 0;
        for (Map<String, Object> row : jdbc.queryForList(
            "SELECT kind, amount, available_after FROM trainer_credit_adjustments ORDER BY adjustment_id")) {
            expected += "GRANT".equals(row.get("kind")) ? (Long) row.get("amount") : -(Long) row.get("amount");
            assertThat(row.get("available_after")).isEqualTo(expected);
        }
        assertThat(rows("trainer_credit_adjustments")).isEqualTo(13);
    }

    /** requestId 하나를 두 트레이너에게 동시에 보내도 한 번만 바뀐다. */
    @RepeatedTest(3)
    void oneRequestIdCannotReachTwoTrainersAtOnce() throws Exception {
        List<Login> trainers = List.of(newTrainer("a"), newTrainer("b"));
        String requestId = id();

        List<Integer> statuses = CreditFixture.together(2, i -> () ->
            change(trainers.get(i), "grant", requestId, 10, "합성 지급").andReturn().getResponse().getStatus());

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(rows("trainer_credit_adjustments")).isOne();
        assertThat(balance(trainers.getFirst()).available() + balance(trainers.getLast()).available()).isEqualTo(10);
    }

    /** 회수는 V22 잠금을 얻지 않는다. 그래도 같은 크레딧을 회수하면서 쓸 수는 없다. */
    @RepeatedTest(5)
    void aRevokeAndACallNeverUseTheSameCredits() throws Exception {
        Login trainer = newTrainer("a");
        change(trainer, "grant", id(), 20, "합성 지급").andExpect(status().isOk());

        List<Boolean> done = CreditFixture.together(6, i -> i % 2 == 0
            ? () -> hold(id(), trainer)
            : () -> change(trainer, "revoke", id(), 20, "합성 회수").andReturn().getResponse().getStatus() == 200);

        assertThat(done).filteredOn(Boolean::booleanValue).hasSize(1);
        long held = done.indexOf(true) % 2 == 0 ? 20 : 0;
        assertThat(balance(trainer)).isEqualTo(new Balance(0, held, 0));
        assertThat(rows("trainer_credit_adjustments")).isEqualTo(held == 20 ? 1 : 2);
    }

    // ---------------------------------------------------------------- helpers

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static String path(Login trainer) {
        return CREDITS + "/" + trainer.userId();
    }

    private static String quoted(String text) {
        return '"' + text + '"';
    }

    private static String raw(String requestId, String amount, String reason) {
        return "{\"requestId\":" + requestId + ",\"amount\":" + amount + ",\"reason\":" + reason + "}";
    }

    private static String body(String requestId, int amount, String reason) {
        return raw(quoted(requestId), Integer.toString(amount), quoted(reason));
    }

    private static MockHttpServletRequestBuilder withBody(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private ResultActions as(String token, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token));
    }

    private ResultActions change(Login trainer, String action, String requestId, int amount, String reason)
        throws Exception {
        return as(masterToken, withBody(post(path(trainer) + "/" + action), body(requestId, amount, reason)));
    }

    /** CREDIT_BUSY 는 아무것도 바꾸지 않았다는 뜻이다. contract.md 대로 같은 requestId 로 다시 보낸다. */
    private JsonNode changeUntilDone(Login trainer, String action, String requestId, int amount) throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            MockHttpServletResponse response = change(trainer, action, requestId, amount, "합성").andReturn().getResponse();
            JsonNode answer = json.readTree(response.getContentAsByteArray());
            if (response.getStatus() == 200) {
                return answer;
            }
            assertThat(answer.required("code").asText()).isEqualTo("CREDIT_BUSY");
        }
        throw new AssertionError("still busy");
    }

    private JsonNode read(String path) throws Exception {
        return json.readTree(as(masterToken, get(path)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andReturn().getResponse().getContentAsByteArray());
    }

    private static void expectCode(ResultActions answer, int status, String code) throws Exception {
        answer.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
            .andExpect(jsonPath("$.status").value(status))
            .andExpect(header().string("Cache-Control", containsString("no-store")));
    }

    /** 식단 한 번의 크레딧을 묶는다. 실제로는 AiBudgetService 가 V22 잠금을 얻은 트랜잭션에서 부른다. */
    private boolean hold(String reservationId, Login trainer) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(
            tx -> ledger.hold(reservationId, trainer.userId(), "DIET", Instant.now())));
    }

    private Balance balance(Login trainer) {
        return CreditFixture.balance(jdbc, trainer.userId());
    }

    private int rows(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private Login newTrainer(String name) {
        Login login = newMember(name);
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", login.userId());
        return login;
    }

    private Login newMember(String name) {
        return newLogin(name, "k-" + UUID.randomUUID());
    }

    /** 목록은 별명 순서라 name 이 순서를 정한다. */
    private Login newLogin(String name, String subject) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname(name + "-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build());
        String socialAccountId = id();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), subject);
        return new Login(user.getUserId(), socialAccountId);
    }

    private String token(Login login) {
        UserProfileEntity user = users.findById(login.userId()).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), login.socialAccountId()), null, List.of()), null);
    }
}
