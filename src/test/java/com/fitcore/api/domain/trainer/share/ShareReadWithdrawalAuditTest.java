package com.fitcore.api.domain.trainer.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 트레이너가 원본을 읽는 사이에 커밋된 중단. 공유 동의는 그대로인데 이 항목이나 트레이너 역할만 끝난 경우에도 이미 읽은
 * 내용을 내보내지 않고, 되돌리거나 다시 동의·승인해도 예전 공유와 코멘트가 열리지 않아야 한다.
 * 연결 해제는 공유 동의까지 함께 끝내므로 원래 막히던 경로를 지키는 확인이다.
 *
 * <p>실제 필터 체인, 연결, 동의, 코칭을 쓰고 모두 합성 자료다. ShareItems 와 ShareStore 는 끼어들 순간을 만들 때만
 * 가로챈다. 트레이너 강등은 SQL 로 흉내 낸다. 계정 모듈의 정리 이벤트가 없어도 막히는지 보기 위해서다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "fit.trainer.sharing-enabled=true",
    // 정리 작업이 끝낸 것을 요청이 끝낸 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ShareReadWithdrawalAuditTest {
    private static final String SHARES = "/api/trainer/shares";
    private static final String FOOD = "SECRET-food";
    private static final String COMMENT = "SECRET-comment";

    private enum Stop {
        SHARE_REVOKED(false), SOURCE_EDITED(false), LINK_DISCONNECTED(true), TRAINER_DEMOTED(true);

        final boolean closesLink;

        Stop(boolean closesLink) {
            this.closesLink = closesLink;
        }
    }

    private enum Read { DETAIL, LIST, ACTIVE }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerShares trainerShares;
    @MockitoSpyBean
    private ShareItems items;
    @MockitoSpyBean
    private ShareStore store;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;
    private String stoppedItem;
    private String stopped;
    private String kept;

    @BeforeEach
    void setUp() throws Exception {
        trainer = user("TRAINER");
        member = user("MEMBER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 2, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            agree(purpose);
        }
        link = connect();
        stoppedItem = diet();
        stopped = share(stoppedItem);
        kept = share(diet());
        assertThat(call(trainer, post(comments(link)),
            "{\"requestId\":\"%s\",\"body\":\"%s\"}".formatted(uuid(), COMMENT)).getStatus()).isEqualTo(201);
        // 멈추기 전에는 모두 열려 있다.
        assertThat(ok(detail(link, stopped)).at("/content/food/name").asText()).isEqualTo(FOOD);
        assertThat(receivedIds(link)).containsExactlyInAnyOrder(stopped, kept);
        assertThat(trainerShares.active(link, stopped)).isTrue();
    }

    static Stream<Arguments> everyStopDuringEveryRead() {
        return Arrays.stream(Stop.values())
            .flatMap(stop -> Arrays.stream(Read.values()).map(read -> Arguments.of(stop, read)));
    }

    @ParameterizedTest
    @MethodSource("everyStopDuringEveryRead")
    void contentReadJustBeforeAStopIsNotReturnedAndNeverComesBack(Stop stop, Read read) throws Exception {
        AtomicBoolean stoppedInTime = new AtomicBoolean();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            onNextRead(() -> {
                pool.submit(() -> {
                    stop(stop);
                    return null;
                }).get(10, TimeUnit.SECONDS);
                stoppedInTime.set(true);
            });
            switch (read) {
                case DETAIL -> assertHidden(detail(link, stopped));
                // 멈추지 않은 공유까지 닫으면 안 된다.
                case LIST -> assertThat(receivedIds(link)).isEqualTo(stop.closesLink ? List.of() : List.of(kept));
                case ACTIVE -> assertThat(trainerShares.active(link, stopped)).isFalse();
            }
        }
        assertThat(stoppedInTime).as("원본을 읽는 사이에 중단이 커밋돼야 한다").isTrue();

        undo(stop);
        assertOldShareIsGone(link);
        if (stop.closesLink) {
            String newLink = connect();
            assertThat(newLink).isNotEqualTo(link);
            assertOldShareIsGone(link);
            assertOldShareIsGone(newLink);
            assertThat(receivedIds(newLink)).isEmpty();
            assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", stopped)).isZero();
        } else {
            confirmTrainer();
            assertOldShareIsGone(link);
            assertThat(receivedIds(link)).containsExactly(kept);
            assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", stopped)).isZero();
            // 회원이 다시 미리 보고 승인하면 새 공유로만 열린다.
            String renewed = share(stoppedItem);
            assertThat(renewed).isNotEqualTo(stopped);
            assertThat(receivedIds(link)).containsExactlyInAnyOrder(kept, renewed);
            assertOldShareIsGone(link);
        }
    }

    /** 만료된 공유를 끝내며 잠금을 기다리는 사이에 역할을 잃으면, 함께 읽은 다른 공유도 목록에 나오지 않는다. */
    @Test
    void aRoleLostWhileAnExpiredShareIsBeingEndedEmptiesTheList() throws Exception {
        jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).withNano(0).minusSeconds(5), stopped);
        AtomicBoolean demotedInTime = new AtomicBoolean();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            doAnswer(call -> {
                pool.submit(() -> changeRole("MEMBER")).get(10, TimeUnit.SECONDS);
                demotedInTime.set(true);
                return call.callRealMethod();
            }).when(store).endShare(eq(stopped), any(), any());

            assertThat(receivedIds(link)).isEmpty();
        }
        assertThat(demotedInTime).isTrue();
    }

    /** 철회 이벤트 없이 동의 행만 사라진 경우. 정상 경로에서는 생기지 않아 H2 에만 구성한다. */
    @Test
    void consentingAgainAfterTheSensitiveRowIsLostDoesNotReopenOldShares() throws Exception {
        jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ? AND purpose = 'SENSITIVE'", member);
        agree(ConsentPurpose.SENSITIVE);

        // 조회가 뒤늦게 정리한 결과가 섞이지 않도록 저장된 상태를 먼저 본다.
        assertThat(rows("trainer_share_consents WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_shares WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", stopped)).isZero();
        assertOldShareIsGone(link);

        confirmTrainer();
        assertOldShareIsGone(link);
        assertThat(receivedIds(link)).isEmpty();
        String renewed = share(stoppedItem);
        assertThat(receivedIds(link)).containsExactly(renewed);
    }

    /** 부분 복원처럼 유효했던 예전 세대의 행이 돌아온 경우. 철회는 그 세대까지만 끝내므로 뒤 세대의 공유가 남는다. */
    @Test
    void consentingAgainAfterAnOlderSensitiveRowIsRestoredDoesNotReopenLaterShares() throws Exception {
        ok(call(member, delete("/api/trainer/privacy/consents/SENSITIVE")));
        agree(ConsentPurpose.SENSITIVE);
        stopped = share(stoppedItem);
        assertThat(receivedIds(link)).containsExactly(stopped);
        assertThat(jdbc.update("UPDATE trainer_privacy_consents SET generation = generation - 1, notice_version = 'old'"
            + " WHERE user_id = ? AND purpose = 'SENSITIVE' AND granted = 1", member)).isEqualTo(1);

        agree(ConsentPurpose.SENSITIVE);

        assertThat(rows("trainer_share_consents WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_shares WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertOldShareIsGone(link);
        confirmTrainer();
        assertOldShareIsGone(link);
        assertThat(receivedIds(link)).isEmpty();
    }

    /** 목록이 만료된 공유 여러 건을 끝내는 사이에 온 철회. 서로가 쥔 공유를 기다리면 둘 중 하나가 오류로 끝난다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aWithdrawalWhileTheListEndsSeveralExpiredSharesDoesNotDeadlock(boolean sensitive) throws Exception {
        String consent = sensitive ? "/api/trainer/privacy/consents/SENSITIVE" : SHARES + "/links/" + link + "/consent";
        // 목록은 나중에 승인한 kept 부터 끝내고, 철회는 먼저 저장된 stopped 부터 잠근다.
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        for (String shareId : List.of(stopped, kept)) {
            jdbc.update("UPDATE trainer_shares SET approved_at = ?, expires_at = ? WHERE share_id = ?",
                now.minusMinutes(shareId.equals(stopped) ? 2 : 1), now.minusSeconds(5), shareId);
        }
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            doAnswer(call -> {
                Object ended = call.callRealMethod();
                if (withdrawal.get() == null) {
                    Future<Integer> running = pool.submit(() -> call(member, delete(consent)).getStatus());
                    withdrawal.set(running);
                    // 철회가 잠금을 기다리는 상태에서 다음 공유를 끝내게 한다. H2 의 잠금 대기 한도보다 짧다.
                    assertThatThrownBy(() -> running.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                }
                return ended;
            }).when(store).endShare(anyString(), any(), any());

            assertThat(receivedIds(link)).isEmpty();
            assertThat(withdrawal.get().get(10, TimeUnit.SECONDS)).isEqualTo(sensitive ? 200 : 204);
        }
        assertThat(rows("trainer_share_consents WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_shares WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", stopped)).isZero();
        assertOldShareIsGone(link);
    }

    // ---------------------------------------------------------------- 중단

    private void stop(Stop stop) throws Exception {
        switch (stop) {
            case SHARE_REVOKED -> assertThat(call(member, delete(SHARES + "/" + stopped)).getStatus()).isEqualTo(204);
            case SOURCE_EDITED -> editDiet("changed");
            case LINK_DISCONNECTED ->
                assertThat(call(member, delete("/api/trainer/links/{id}", link)).getStatus()).isEqualTo(204);
            case TRAINER_DEMOTED -> changeRole("MEMBER");
        }
    }

    /** 원래 상태로 되돌려도 끝난 것은 끝난 채여야 한다. */
    private void undo(Stop stop) throws Exception {
        switch (stop) {
            case SOURCE_EDITED -> editDiet(FOOD);
            case TRAINER_DEMOTED -> changeRole("TRAINER");
            case SHARE_REVOKED, LINK_DISCONNECTED -> {
            }
        }
    }

    private void editDiet(String food) throws Exception {
        ok(call(member, put("/api/diet-logs/{id}", stoppedItem),
            "{\"foodName\":\"%s\",\"mealType\":\"lunch\",\"kcal\":300}".formatted(food)));
    }

    private void changeRole(String role) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?",
            role, trainer);
    }

    private interface Action {
        void run() throws Exception;
    }

    /** 멈출 항목의 원본을 읽은 직후에 한 번만 끼어든다. 목록에서 다른 항목을 먼저 읽어도 순간이 바뀌지 않는다. */
    private void onNextRead(Action action) {
        AtomicBoolean pending = new AtomicBoolean(true);
        doAnswer(call -> {
            Object content = call.callRealMethod();
            if (stoppedItem.equals(call.getArgument(2)) && pending.getAndSet(false)) action.run();
            return content;
        }).when(items).read(anyString(), any(), anyString());
    }

    // ---------------------------------------------------------------- 확인

    private void assertOldShareIsGone(String linkId) throws Exception {
        assertThat(trainerShares.active(linkId, stopped)).isFalse();
        assertHidden(detail(linkId, stopped));
        assertHidden(call(trainer, get(comments(linkId))));
    }

    private static void assertHidden(MockHttpServletResponse response) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(404);
        assertThat(text(response)).doesNotContain("SECRET");
    }

    private MockHttpServletResponse detail(String linkId, String shareId) throws Exception {
        return call(trainer, get(SHARES + "/received/" + linkId + "/" + shareId));
    }

    private List<String> receivedIds(String linkId) throws Exception {
        return ok(call(trainer, get(SHARES + "/received/" + linkId))).findValuesAsText("shareId");
    }

    private int rows(String fromWhere, String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class, id);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private void agree(ConsentPurpose purpose) throws Exception {
        ok(call(member, put("/api/trainer/privacy/consents/" + purpose),
            "{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version())));
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect() throws Exception {
        String code = ok(call(trainer, post("/api/trainer/members/code"))).path("code").asText();
        String applicationId = ok(call(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code))).path("applicationId").asText();
        return ok(call(trainer, post("/api/trainer/members/{id}/approve", applicationId))).path("linkId").asText();
    }

    private String diet() {
        String itemId = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', ?, 300, 'manual')", itemId, member, LocalDate.of(2026, 12, 1), FOOD);
        return itemId;
    }

    private void confirmTrainer() throws Exception {
        ok(call(member, put(SHARES + "/links/" + link + "/consent"),
            "{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(ShareNotice.VERSION)));
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인. */
    private String share(String itemId) throws Exception {
        confirmTrainer();
        String hash = ok(call(member, post(SHARES + "/preview"),
            "{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\"}".formatted(link, itemId)))
            .path("previewHash").asText();
        return ok(call(member, post(SHARES), ("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\","
            + "\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}")
            .formatted(link, itemId, hash, ShareNotice.VERSION))).path("shareId").asText();
    }

    private String comments(String linkId) {
        return "/api/trainer/coaching/links/" + linkId + "/shares/" + stopped + "/comments";
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        return call(userId, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 매번 새 토큰을 쓴다. 옛 토큰이 막힌 것을 공유가 막힌 것으로 착각하지 않기 위해서다. */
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
