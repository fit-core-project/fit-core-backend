package com.fitcore.api.domain.trainer.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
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
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 공유 기능을 끈 서버에서도 회원이 공유를 멈출 수 있고, 다시 켜도 되살아나지 않는지 확인한다. 모두 합성 자료다.
 *
 * <p>요청을 받는 서버는 실제 설정으로 꺼져 있다. 끄기 전과 다시 켠 뒤는 같은 DB 를 쓰는 switchedOn() 으로 본다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "fit.trainer.sharing-enabled=false",
    // 정리 작업이 끝낸 것을 요청이 끝낸 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ShareStopWhileDisabledIntegrationTest {
    private static final String SHARES = "/api/trainer/shares";
    private static final String FOOD = "SECRET-food";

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
    @Autowired
    private ShareStore store;
    @Autowired
    private ShareItems items;
    @Autowired
    private ObjectProvider<TrainerAccess> access;
    @Autowired
    private ObjectProvider<TrainerLinks> links;
    @Autowired
    private ObjectProvider<TrainerConsent> consents;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String otherMember;
    private String linkId;
    private String otherLink;
    private String first;
    private String second;
    private String otherShare;
    private String unsharedItem;
    private String unsharedHash;

    @BeforeEach
    void shareBeforeTheSwitchGoesOff() throws Exception {
        trainer = user("TRAINER");
        member = user("MEMBER");
        otherMember = user("MEMBER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 2, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        linkId = connect(member);
        otherLink = connect(otherMember);
        first = share(member, linkId);
        second = share(member, linkId);
        otherShare = share(otherMember, otherLink);
        unsharedItem = diet(member);
        unsharedHash = previewHash(member, linkId, unsharedItem);
        // 켜져 있으면 모두 보인다. 여기서 보이던 것만 나중에 멈췄다고 말할 수 있다.
        assertThat(visibleOnceSwitchedOn(linkId)).containsExactlyInAnyOrder(first, second);
        assertThat(visibleOnceSwitchedOn(otherLink)).containsExactly(otherShare);
        assertNothingCanBeReadOrShared();
    }

    @Test
    void theOwnerCanStopOneShareWhileDisabledAndItStaysStoppedAfterReenabling() throws Exception {
        assertStopped(call(member, delete(SHARES + "/" + first)));

        assertThat(endedShares(first, "REVOKED")).isEqualTo(1);
        assertNothingCanBeReadOrShared();
        assertNotFound(call(member, delete(SHARES + "/" + first)));

        assertThat(visibleOnceSwitchedOn(linkId)).containsExactly(second);
        assertThatThrownBy(() -> switchedOn().receivedOne(trainer, linkId, first)).isInstanceOf(ShareException.class);
        assertThat(visibleOnceSwitchedOn(otherLink)).containsExactly(otherShare);
    }

    @Test
    void theOwnerCanWithdrawTheWholeConsentWhileDisabledAndANewConsentRevivesNothing() throws Exception {
        assertStopped(call(member, delete(consentPath(linkId))));

        assertThat(endedConsents(linkId, "WITHDRAWN")).isEqualTo(1);
        assertThat(endedShares(first, "WITHDRAWN") + endedShares(second, "WITHDRAWN")).isEqualTo(2);
        assertNothingCanBeReadOrShared();
        assertNotFound(call(member, delete(consentPath(linkId))));

        assertThat(switchedOn().consent(member, linkId).granted()).isFalse();
        assertThat(visibleOnceSwitchedOn(linkId)).isEmpty();
        switchedOn().grant(member, linkId, new ConsentRequest(ShareNotice.VERSION, true));
        assertThat(visibleOnceSwitchedOn(linkId)).isEmpty();
        assertThat(visibleOnceSwitchedOn(otherLink)).containsExactly(otherShare);
    }

    @Test
    void nobodyElseCanStopSharingWhileDisabledOrLearnThatItExists() throws Exception {
        for (String stranger : List.of(trainer, otherMember)) {
            assertNotFound(call(stranger, delete(SHARES + "/" + first)));
            assertNotFound(call(stranger, delete(consentPath(linkId))));
        }
        // 없는 번호에도 같은 답이 나온다.
        assertNotFound(call(member, delete(SHARES + "/" + uuid())));
        assertNotFound(call(member, delete(consentPath(uuid()))));

        assertThat(visibleOnceSwitchedOn(linkId)).containsExactlyInAnyOrder(first, second);
    }

    /** 정리 작업은 기능이 꺼져 있으면 이 동의를 끝내지 않는다. 해제 요청이 직접 끝내야 한다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cuttingTheLinkEndsItsSharesInTheSameRequestWhileDisabled(boolean byTrainer) throws Exception {
        assertThat(call(otherMember, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(404);
        assertThat(visibleOnceSwitchedOn(linkId)).containsExactlyInAnyOrder(first, second);

        for (int i = 0; i < 2; i++) {
            assertThat(call(byTrainer ? trainer : member, delete("/api/trainer/links/{id}", linkId)).getStatus())
                .isEqualTo(204);
            assertThat(endedConsents(linkId, "ACCESS_ENDED")).isEqualTo(1);
            assertThat(endedShares(first, "ACCESS_ENDED") + endedShares(second, "ACCESS_ENDED")).isEqualTo(2);
        }
        assertThatThrownBy(() -> switchedOn().received(trainer, linkId)).isInstanceOf(ShareException.class);
        assertThat(visibleOnceSwitchedOn(otherLink)).containsExactly(otherShare);
    }

    // ---------------------------------------------------------------- 확인

    /** 멈추는 요청 말고는 모두 닫혀 있어야 한다. */
    private void assertNothingCanBeReadOrShared() throws Exception {
        assertNotFound(call(trainer, get(SHARES + "/received/" + linkId)));
        assertNotFound(call(trainer, get(SHARES + "/received/" + linkId + "/" + first)));
        assertNotFound(call(member, get(SHARES + "/links/" + linkId)));
        assertNotFound(call(member, get(consentPath(linkId))));
        assertNotFound(call(member, put(consentPath(linkId)).contentType(MediaType.APPLICATION_JSON)
            .content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(ShareNotice.VERSION))));
        // 켜져 있으면 미리보기도 승인도 되는 기록이라, 404 는 기능이 꺼져 있어서 난 것이다.
        assertNotFound(call(member, post(SHARES + "/preview").contentType(MediaType.APPLICATION_JSON)
            .content("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\"}".formatted(linkId, unsharedItem))));
        assertNotFound(call(member, post(SHARES).contentType(MediaType.APPLICATION_JSON)
            .content(("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\",\"previewHash\":\"%s\","
                + "\"noticeVersion\":\"%s\",\"confirmed\":true}")
                .formatted(linkId, unsharedItem, unsharedHash, ShareNotice.VERSION))));
    }

    private static void assertStopped(MockHttpServletResponse response) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(204);
        assertThat(response.getContentAsByteArray()).isEmpty();
    }

    private void assertNotFound(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(404);
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertThat(body.path("code").asText()).isEqualTo("SHARE_NOT_FOUND");
        assertThat(text(response)).doesNotContain(FOOD, linkId, first, second, member, trainer);
    }

    private List<String> visibleOnceSwitchedOn(String link) {
        return switchedOn().received(trainer, link).stream().map(ReceivedShareView::shareId).toList();
    }

    /** 끝난 공유에는 원본을 가리키는 값도 남지 않는다. */
    private int endedShares(String shareId, String reason) {
        return count("trainer_shares WHERE share_id = ? AND end_reason = ? AND ended_at IS NOT NULL"
            + " AND item_id IS NULL AND content_hash IS NULL", shareId, reason);
    }

    private int endedConsents(String link, String reason) {
        return count("trainer_share_consents WHERE link_id = ? AND end_reason = ? AND ended_at IS NOT NULL"
            + " AND active_link_id IS NULL", link, reason);
    }

    private int count(String fromWhere, String id, String reason) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class, id, reason);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 준비

    /** 같은 DB 를 쓰지만 공유 기능이 켜진 서버. */
    private TrainerShareService switchedOn() {
        return new TrainerShareService(new ShareGate(true, true, access, links, consents), store, items);
    }

    private String share(String owner, String link) {
        String itemId = diet(owner);
        TrainerShareService on = switchedOn();
        on.grant(owner, link, new ConsentRequest(ShareNotice.VERSION, true));
        return on.create(owner, new CreateRequest(link, ShareItemType.DIET, itemId, previewHash(owner, link, itemId),
            ShareNotice.VERSION, true)).shareId();
    }

    private String previewHash(String owner, String link, String itemId) {
        return switchedOn().preview(owner, new PreviewRequest(link, ShareItemType.DIET, itemId)).previewHash();
    }

    private String diet(String owner) {
        String itemId = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', ?, 300, 'manual')", itemId, owner, LocalDate.of(2026, 12, 1), FOOD);
        return itemId;
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    /** 두 동의, 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String memberId) throws Exception {
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            privacy.grant(memberId, purpose, purpose.version());
        }
        String code = ok(call(trainer, post("/api/trainer/members/code"))).path("code").asText();
        String applicationId = ok(call(memberId, post("/api/trainer/members/applications")
            .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"%s\"}".formatted(code))))
            .path("applicationId").asText();
        return ok(call(trainer, post("/api/trainer/members/{id}/approve", applicationId))).path("linkId").asText();
    }

    private static String consentPath(String link) {
        return SHARES + "/links/" + link + "/consent";
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
