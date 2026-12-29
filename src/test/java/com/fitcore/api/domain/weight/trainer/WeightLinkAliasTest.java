package com.fitcore.api.domain.weight.trainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 화면이 아는 값은 연결 목록의 linkId 뿐이다. 그 값으로 양쪽의 모든 중량 경로를 쓸 수 있고, 회원 ID 로 막히는 것은 linkId 로도 똑같이
 * 막히는지 공개 API 로 확인한다. 로그인, 승인, 동의, 공유와 커밋은 모두 실제 코드와 H2 이고 자료는 모두 합성이다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightLinkAliasTest {
    private static final String API = "/api/weight";
    private static final String LINKS = "/api/trainer/links";
    private static final String SHARES = "/api/trainer/shares";
    private static final String SQUAT = "47";
    private static final String LIMIT = "{\"maxWeightKg\":40}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private PrivacyConsentService privacy;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;
    private String share;

    /** 연결과 운동 공유, 공유하는 장비, 남긴 결과까지 있는 회원. 중량 처방 허락은 아직 켜지 않았다. */
    @BeforeEach
    void connectAndShareAWorkout() throws Exception {
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect(trainer, member);
        share = shareWorkout(member, link);
        addMachine(member);
        leaveResult(member);
    }

    // ------------------------------------------------------------ 맞는 상대

    @Test
    void bothSidesUseEveryRouteWithOnlyTheLinkIdFromTheirOwnLists() throws Exception {
        String fromMember = onlyLinkListedFor(member);
        String fromTrainer = onlyLinkListedFor(trainer);
        JsonNode membership = ok(call(trainer, get("/api/trainer/members")));
        assertThat(membership.toString()).doesNotContain(member, trainer);
        assertThat(membership.findValuesAsText("linkId")).containsExactly(fromTrainer);

        JsonNode on = ok(share(member, fromMember));
        assertThat(on).isEqualTo(json.readTree("{\"enabled\":true,\"trainerId\":\"" + trainer + "\",\"linkId\":\"" + fromMember + "\"}"));
        assertThat(ok(call(member, get(API + "/sharing")))).isEqualTo(on);

        JsonNode saved = ok(save(trainer, fromTrainer, LIMIT));
        assertThat(saved.path("maxWeightKg").asInt()).isEqualTo(40);
        assertThat(ok(call(member, get(API + "/prescriptions")))).containsExactly(saved);
        for (String part : List.of("equipment", "prescriptions", "feedback")) {
            JsonNode seen = ok(read(trainer, fromTrainer, part));
            assertThat(seen).as(part).hasSize(1);
            assertThat(seen).as(part).isEqualTo(ok(read(trainer, member, part)));
            assertThat(seen.toString()).as(part).doesNotContain(member, trainer, link);
        }

        // 원래의 회원 ID 와 섞어 써도 같은 처방 하나다.
        ok(save(trainer, member, "{\"maxWeightKg\":50}"));
        assertThat(ok(read(trainer, fromTrainer, "prescriptions")).findValuesAsText("maxWeightKg")).containsExactly("50");
        assertThat(remove(trainer, fromTrainer).getStatus()).isEqualTo(204);
        assertThat(ok(call(member, get(API + "/prescriptions")))).isEmpty();
    }

    @Test
    void theLinkIdChoosesOneOfTwoTrainersAndOnlyThatOneIsLetIn() throws Exception {
        String second = user("TRAINER");
        String secondLink = ApprovedLinkFixture.earlierTrainer(jdbc, second, member);
        assertRefused(share(member, null), 400, "WEIGHT_TRAINER_REQUIRED");
        assertRefused(share(member, secondLink), 409, "WEIGHT_WORKOUT_SHARE_REQUIRED");
        assertThat(permissions(member)).isZero();

        shareWorkout(member, secondLink);
        assertThat(ok(share(member, secondLink)).path("trainerId").asText()).isEqualTo(second);
        ok(save(second, secondLink, LIMIT));
        for (String notChosen : List.of(link, secondLink, member)) {
            assertThat(read(trainer, notChosen, "prescriptions").getStatus()).isEqualTo(404);
            assertThat(save(trainer, notChosen, LIMIT).getStatus()).isEqualTo(404);
        }

        // 같은 상대를 다른 값으로 다시 켜도 같은 허락이라 처방이 남는다.
        ok(share(member, second));
        ok(share(member, secondLink));
        assertThat(ok(read(second, secondLink, "prescriptions"))).hasSize(1);
    }

    // ------------------------------------------------------------ 남의 연결

    @Test
    void aLinkIdOpensNothingForAnyoneButItsOwnTrainer() throws Exception {
        ok(share(member, link));
        ok(save(trainer, link, LIMIT));
        String otherTrainer = user("TRAINER");
        String otherMember = user("MEMBER");
        String otherLink = connect(otherTrainer, otherMember);
        shareWorkout(otherMember, otherLink);
        ok(share(otherMember, otherLink));

        // 연결의 회원 본인도 트레이너 경로는 쓸 수 없다.
        for (String stranger : List.of(otherTrainer, otherMember, member, user("TRAINER"), user("ADMIN"))) {
            assertClosed(stranger, link);
        }
        assertClosed(trainer, otherLink);
        assertThat(ok(read(trainer, link, "prescriptions"))).hasSize(1);
        assertThat(ok(read(otherTrainer, otherLink, "prescriptions"))).isEmpty();

        // 같은 트레이너의 다른 회원은 그 회원이 켜기 전까지 자기 linkId 로도 닫혀 있다.
        String silent = user("MEMBER");
        assertClosed(trainer, connect(trainer, silent));
        assertThat(permissions(silent)).isZero();
    }

    @Test
    void aMemberCannotTurnItOnWithALinkThatIsNotTheirs() throws Exception {
        String otherMember = user("MEMBER");
        String otherLink = connect(trainer, otherMember);
        JsonNode unknown = withoutTime(share(member, uuid()));
        for (String wrong : List.of(otherLink, connect(user("TRAINER"), user("MEMBER")), "", " ", link + " ", member)) {
            MockHttpServletResponse refused = share(member, wrong);
            assertThat(refused.getStatus()).as(wrong).isEqualTo(404);
            assertThat(withoutTime(refused)).as(wrong).isEqualTo(unknown);
        }
        // 트레이너는 자기 연결이라도 회원 대신 켤 수 없다.
        assertThat(share(trainer, link).getStatus()).isEqualTo(403);
        assertThat(permissions(member) + permissions(otherMember)).isZero();
    }

    // ------------------------------------------------------------ 끝난 연결

    private enum Ending {
        DISCONNECTED, PAUSED, SERVICE_WITHDRAWN, TRAINER_EPOCH_CHANGED, MEMBER_EPOCH_CHANGED, TRAINER_DEMOTED, APPROVAL_MISSING,
        SENSITIVE_WITHDRAWN, SHARE_CONSENT_WITHDRAWN, WORKOUT_SHARE_REVOKED
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    void everyEndingClosesTheLinkIdOnTheVeryNextRequest(Ending ending) throws Exception {
        ok(share(member, link));
        ok(save(trainer, link, LIMIT));

        switch (ending) {
            case DISCONNECTED -> assertThat(call(member, delete(LINKS + "/" + link)).getStatus()).isEqualTo(204);
            case PAUSED -> ok(call(trainer, post("/api/trainer/relationships/{id}/pause", link)));
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case TRAINER_EPOCH_CHANGED -> role(trainer, "TRAINER");
            case MEMBER_EPOCH_CHANGED -> role(member, "MEMBER");
            case TRAINER_DEMOTED -> role(trainer, "MEMBER");
            case APPROVAL_MISSING -> jdbc.update("DELETE FROM trainer_memberships WHERE link_id = ?", link);
            case SENSITIVE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SENSITIVE);
            case SHARE_CONSENT_WITHDRAWN ->
                assertThat(call(member, delete(SHARES + "/links/" + link + "/consent")).getStatus()).isEqualTo(204);
            case WORKOUT_SHARE_REVOKED ->
                assertThat(call(member, delete(SHARES + "/" + share)).getStatus()).isEqualTo(204);
        }

        assertClosed(trainer, link);
        assertThat(ok(call(member, get(API + "/sharing"))).path("enabled").asBoolean()).isFalse();
        // 연결이 남아 있으면 공유부터 다시 하라고 알리고, 끝난 연결은 없는 연결과 같다.
        assertThat(share(member, link).getStatus()).isIn(404, 409);
        // 끄는 일은 어떤 값을 보내도 된다.
        ok(call(member, put(API + "/sharing").content("{\"enabled\":false,\"trainerId\":\"" + link + "\"}")));
        assertThat(permissions(member)).isZero();
    }

    @Test
    void turningOffClosesPrescriptionsAndResultsButNotTheSeparatelySharedMachine() throws Exception {
        ok(share(member, link));
        ok(save(trainer, link, LIMIT));
        ok(call(member, put(API + "/sharing").content("{\"enabled\":false}")));

        assertThat(read(trainer, link, "prescriptions").getStatus()).isEqualTo(404);
        assertThat(read(trainer, link, "feedback").getStatus()).isEqualTo(404);
        assertThat(save(trainer, link, LIMIT).getStatus()).isEqualTo(404);
        assertThat(remove(trainer, link).getStatus()).isEqualTo(404);
        assertThat(ok(read(trainer, link, "equipment"))).hasSize(1);
    }

    /** 같은 두 사람이 다시 연결해도 이전 linkId 는 되살아나지 않는다. */
    @Test
    void anOldLinkIdNeverStandsInForANewConnection() throws Exception {
        ok(share(member, link));
        assertThat(call(trainer, delete(LINKS + "/" + link)).getStatus()).isEqualTo(204);
        String renewed = connect(trainer, member);
        assertThat(renewed).isNotEqualTo(link);
        shareWorkout(member, renewed);
        assertThat(read(trainer, renewed, "prescriptions").getStatus()).as("회원이 다시 켜기 전").isEqualTo(404);
        assertThat(share(member, link).getStatus()).isEqualTo(404);

        ok(share(member, renewed));
        ok(save(trainer, renewed, LIMIT));
        assertClosed(trainer, link);
        assertThat(ok(read(trainer, renewed, "prescriptions"))).hasSize(1);
    }

    // ------------------------------------------------------------ 한 값이 두 사람을 가리킬 때

    @Test
    void aValueThatNamesTwoOfTheTrainersMembersReachesNeither() throws Exception {
        String twin = user("MEMBER", link);
        String twinLink = connect(trainer, twin);
        shareWorkout(twin, twinLink);
        ok(share(member, null));
        ok(share(twin, twinLink));
        ok(save(trainer, member, LIMIT));
        ok(save(trainer, twinLink, LIMIT));

        assertClosed(trainer, link);
        assertThat(ok(read(trainer, member, "prescriptions"))).hasSize(1);
        assertThat(ok(read(trainer, twinLink, "prescriptions"))).hasSize(1);
    }

    @Test
    void aValueThatNamesTwoOfTheMembersTrainersTurnsNothingOn() throws Exception {
        String twin = user("TRAINER", link);
        String twinLink = ApprovedLinkFixture.earlierTrainer(jdbc, twin, member);
        shareWorkout(member, twinLink);
        assertRefused(share(member, link), 400, "WEIGHT_TRAINER_REQUIRED");
        assertThat(permissions(member)).isZero();
        assertThat(ok(share(member, twinLink)).path("trainerId").asText()).isEqualTo(twin);
    }

    // ------------------------------------------------------------ 요청

    /** @param trainerOrLinkId null 이면 보내지 않는다. */
    private MockHttpServletResponse share(String actor, String trainerOrLinkId) throws Exception {
        return call(actor, put(API + "/sharing").content(trainerOrLinkId == null ? "{\"enabled\":true}"
            : "{\"enabled\":true,\"trainerId\":\"" + trainerOrLinkId + "\"}"));
    }

    private MockHttpServletResponse read(String actor, String memberOrLinkId, String part) throws Exception {
        return call(actor, get(API + "/members/{m}/{part}", memberOrLinkId, part));
    }

    private MockHttpServletResponse save(String actor, String memberOrLinkId, String body) throws Exception {
        return call(actor, put(API + "/members/{m}/prescriptions/{e}", memberOrLinkId, SQUAT).content(body));
    }

    private MockHttpServletResponse remove(String actor, String memberOrLinkId) throws Exception {
        return call(actor, delete(API + "/members/{m}/prescriptions/{e}", memberOrLinkId, SQUAT));
    }

    private MockHttpServletResponse call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(actor).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)).andReturn().getResponse();
    }

    // ------------------------------------------------------------ 확인

    /** 모든 경로의 거절이 없는 회원을 물었을 때와 시각만 빼고 같고, 저장된 처방은 그대로다. */
    private void assertClosed(String actor, String memberOrLinkId) throws Exception {
        List<String> before = stored();
        List<MockHttpServletResponse> refused = everyRoute(actor, memberOrLinkId);
        List<MockHttpServletResponse> unknown = everyRoute(actor, uuid());
        for (int i = 0; i < refused.size(); i++) {
            assertThat(refused.get(i).getStatus()).isIn(403, 404).isEqualTo(unknown.get(i).getStatus());
            assertThat(withoutTime(refused.get(i))).isEqualTo(withoutTime(unknown.get(i)));
        }
        assertThat(stored()).isEqualTo(before);
    }

    private List<MockHttpServletResponse> everyRoute(String actor, String memberOrLinkId) throws Exception {
        List<MockHttpServletResponse> responses = new ArrayList<>();
        for (String part : List.of("equipment", "prescriptions", "feedback")) {
            responses.add(read(actor, memberOrLinkId, part));
        }
        responses.add(save(actor, memberOrLinkId, "{\"maxWeightKg\":99}"));
        responses.add(remove(actor, memberOrLinkId));
        return responses;
    }

    private List<String> stored() {
        return jdbc.queryForList("SELECT CONCAT(permission_id, exercise_id, max_weight_kg) FROM weight_trainer_prescriptions"
            + " ORDER BY permission_id, exercise_id", String.class);
    }

    private int permissions(String memberId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM weight_trainer_permissions WHERE member_id = ?", Integer.class,
            memberId);
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    /** 오류 응답에는 만든 시각이 들어갈 수 있다. */
    private JsonNode withoutTime(MockHttpServletResponse response) throws Exception {
        JsonNode body = json.readTree(text(response));
        if (body instanceof ObjectNode fields) {
            fields.remove("timestamp");
        }
        return body;
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(200);
        return json.readTree(text(response));
    }

    private void assertRefused(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(json.readTree(text(response)).path("code").asText()).isEqualTo(code);
    }

    /** 화면이 실제로 받는 목록에는 linkId 만 있고 어느 쪽의 계정 ID 도 없다. */
    private String onlyLinkListedFor(String actor) throws Exception {
        JsonNode links = ok(call(actor, get(LINKS)));
        assertThat(links).hasSize(1);
        assertThat(links.toString()).doesNotContain(member, trainer);
        return links.get(0).path("linkId").asText();
    }

    // ------------------------------------------------------------ 준비

    private String user(String role) {
        return user(role, null);
    }

    /** @param id null 이 아니면 이 ID 의 계정으로 만든다. 다른 행이 이 계정을 가리키기 전에 바꾼다. */
    private String user(String role, String id) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        if (id != null) {
            jdbc.update("UPDATE user_profiles SET user_id = ? WHERE user_id = ?", id, userId);
            userId = id;
        }
        role(userId, role);
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        }
        if (role.equals("MEMBER")) {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    private void role(String userId, String role) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?",
            role, userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainerId, String memberId) throws Exception {
        String code = ok(call(trainerId, post("/api/trainer/members/code"))).path("code").asText();
        String application = ok(call(memberId, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code)))).path("applicationId").asText();
        return ok(call(trainerId, post("/api/trainer/members/{id}/approve", application))).path("linkId").asText();
    }

    /** 민감정보 동의, 트레이너별 동의, 미리보기, 항목 승인. */
    private String shareWorkout(String memberId, String linkId) throws Exception {
        String workout = uuid();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, duration_min)"
            + " VALUES (?, ?, ?, 45)", workout, memberId, LocalDate.of(2026, 12, 28));
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps) VALUES (?, ?, 1, ?, ?, 1, 'working', 70, 5)",
            uuid(), workout, SQUAT, "합성 운동");
        privacy.grant(memberId, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        String item = "\"linkId\":\"%s\",\"itemType\":\"WORKOUT\",\"itemId\":\"%s\"".formatted(linkId, workout);
        JsonNode preview = ok(call(memberId, post(SHARES + "/preview").content("{" + item + "}")));
        String agreed = "\"noticeVersion\":\"%s\",\"confirmed\":true".formatted(preview.path("noticeVersion").asText());
        ok(call(memberId, put(SHARES + "/links/" + linkId + "/consent").content("{" + agreed + "}")));
        return ok(call(memberId, post(SHARES).content("{" + item + "," + agreed + ",\"previewHash\":\""
            + preview.path("previewHash").asText() + "\"}"))).path("shareId").asText();
    }

    private void addMachine(String memberId) throws Exception {
        ok(call(memberId, post(API + "/equipment").content("""
            {"gymName":"합성 헬스장","alias":"1번","exerciseId":"47","unitKg":5,"weightsKg":[20,40],"sharedWithTrainer":true}""")));
    }

    private void leaveResult(String memberId) throws Exception {
        String id = ok(call(memberId, post(API + "/recommend").content("{\"exerciseId\":\"47\"}")))
            .path("recommendationId").asText();
        ok(call(memberId, post(API + "/feedback").content(
            "{\"recommendationId\":\"%s\",\"decision\":\"ACCEPTED\"}".formatted(id))));
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
