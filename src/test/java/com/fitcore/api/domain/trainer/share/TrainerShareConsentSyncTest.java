package com.fitcore.api.domain.trainer.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.ConsentWithdrawnEvent;
import com.fitcore.api.domain.trainer.privacy.PrivacyAccess;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 민감정보 동의(V17)의 철회와 재동의가 공유(V16)에 닿는 경로를 실제 V14~V17 빈과 H2 로 본다. 합성 자료만 쓴다.
 * 가짜는 로그인 사용자와 PrivacyAccess 뿐이다. PrivacyAccess 는 병합 때 추가될 어댑터처럼 실제 TrainerAccess 에 넘긴다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class TrainerShareConsentSyncTest {
    private static final String BASE = "/api/trainer/shares";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationEventPublisher events;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private TrainerConsent consent;
    @Autowired
    private TrainerShares trainerShares;
    @Autowired
    private ShareSweeper sweeper;

    @MockitoBean
    private SecurityUtils securityUtils;
    @MockitoBean
    private PrivacyAccess privacyAccess;
    /** 정리 실패와 겹친 요청을 만들 때만 가로챈다. 평소에는 실제 코드가 돈다. */
    @MockitoSpyBean
    private ShareStore store;
    @MockitoSpyBean
    private ShareItems items;

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> users = new ArrayList<>();
    private String ana;
    private String tom;
    private String anaTom;

    @BeforeEach
    void setUp() {
        when(privacyAccess.activeMember(anyString())).thenAnswer(call -> access.activeMember(call.getArgument(0)));
        when(privacyAccess.epoch(anyString())).thenAnswer(call -> access.epoch(call.getArgument(0)));
        doAnswer(call -> {
            access.requireMember(call.getArgument(0));
            return null;
        }).when(privacyAccess).requireMember(anyString());

        ana = member();
        tom = user("TRAINER");
        anaTom = link(ana, tom);
    }

    @AfterEach
    void cleanUp() {
        for (String user : users) {
            jdbc.update("DELETE FROM trainer_share_consents WHERE member_id = ? OR trainer_id = ?", user, user);
            for (String table : List.of("trainer_privacy_consents", "trainer_privacy_consent_audit", "diet_logs")) {
                jdbc.update("DELETE FROM " + table + " WHERE user_id = ?", user);
            }
            jdbc.update("DELETE FROM trainer_links WHERE member_id = ? OR trainer_id = ?", user, user);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", user);
        }
    }

    // ---------------------------------------------------------------- 철회와 재동의

    @Test
    void anImmediateNewConsentNeverBringsTheOldShareBack() throws Exception {
        String item = diet(ana);
        String oldShare = share(ana, anaTom, item);
        JsonNode oldPreview = preview(ana, anaTom, item);
        long oldEpoch = consent.sensitiveEpoch(ana).orElseThrow();
        assertThat(detail(tom, anaTom, oldShare).getStatus()).isEqualTo(200);

        privacy.withdraw(ana, ConsentPurpose.SENSITIVE);
        agree(ana, ConsentPurpose.SENSITIVE);

        // V17 만 보면 다시 허용된 상태다. 이전 공유는 누가 조회하기 전에 이미 끝나 있다.
        assertThat(consent.sensitiveEpoch(ana)).hasValue(oldEpoch + 1);
        assertEnded(oldShare, "WITHDRAWN");
        assertDenied(oldShare);
        assertThat(body(get(BASE + "/received/{l}", anaTom), tom, 200)).isEmpty();
        assertThat(body(get(BASE + "/links/{l}", anaTom), ana, 200)).isEmpty();
        JsonNode state = body(get(BASE + "/links/{l}/consent", anaTom), ana, 200);
        assertThat(state.get("granted").asBoolean()).isFalse();
        assertThat(state.get("sensitiveAllowed").asBoolean()).isTrue();

        // 예전 미리보기로 바로 승인할 수 없다. 트레이너별 동의부터 다시 받는다.
        assertThat(body(approval(anaTom, item, oldPreview), ana, 409).get("code").asText())
            .isEqualTo("SHARE_CONSENT_REQUIRED");
        confirmTrainer(ana, anaTom);
        assertDenied(oldShare);
        assertThat(activeRows(anaTom)).isZero();

        String newShare = share(ana, anaTom, item);
        assertThat(newShare).isNotEqualTo(oldShare);
        assertThat(detail(tom, anaTom, newShare).getStatus()).isEqualTo(200);
        assertDenied(oldShare);
    }

    @Test
    void withdrawingTheServiceConsentEndsSharesToo() throws Exception {
        String shareId = share(ana, anaTom, diet(ana));

        privacy.withdraw(ana, ConsentPurpose.SERVICE);
        agree(ana, ConsentPurpose.SERVICE);
        agree(ana, ConsentPurpose.SENSITIVE);

        assertEnded(shareId, "WITHDRAWN");
        assertDenied(shareId);
    }

    @Test
    void renewingAnOutdatedNoticeEndsPriorSharingImmediately() throws Exception {
        String shareId = share(ana, anaTom, diet(ana));
        jdbc.update("UPDATE trainer_privacy_consents SET notice_version = 'old'"
            + " WHERE user_id = ? AND purpose = 'SENSITIVE'", ana);
        agree(ana, ConsentPurpose.SENSITIVE);
        assertEnded(shareId, "WITHDRAWN");
        assertDenied(shareId);
    }

    /** 이벤트가 전달되지 않은 경우도 재현한다. 정상 재동의는 즉시 철회 이벤트를 발행한다. */
    @ParameterizedTest
    @ValueSource(strings = {"read", "sweep"})
    void aNewGenerationWithoutAnEventIsDeniedAndCleanedUp(String cleanedBy) throws Exception {
        String shareId = share(ana, anaTom, diet(ana));
        jdbc.update("UPDATE trainer_privacy_consents SET generation = generation + 1"
            + " WHERE user_id = ? AND purpose = 'SENSITIVE'", ana);

        // 정리되지 않은 행이 남아 있어도 세대가 달라 열리지 않는다.
        assertThat(activeRows(anaTom)).isEqualTo(1);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();

        if (cleanedBy.equals("sweep")) {
            sweeper.sweep();
        } else {
            assertDenied(shareId);
        }
        assertEnded(shareId, "ACCESS_ENDED");
        assertDenied(shareId);
    }

    @Test
    void lateOrUnrelatedEventsDoNotTouchSharesMadeAfterTheNewConsent() throws Exception {
        String item = diet(ana);
        share(ana, anaTom, item);
        long oldEpoch = consent.sensitiveEpoch(ana).orElseThrow();
        privacy.withdraw(ana, ConsentPurpose.SENSITIVE);
        agree(ana, ConsentPurpose.SENSITIVE);
        String newShare = share(ana, anaTom, item);

        events.publishEvent(new ConsentWithdrawnEvent(ana, ConsentPurpose.SENSITIVE, oldEpoch));
        events.publishEvent(new ConsentWithdrawnEvent(ana, ConsentPurpose.QUALITY, Long.MAX_VALUE));

        assertThat(trainerShares.active(anaTom, newShare)).isTrue();
    }

    /** 같은 트레이너의 회원 둘. 한 명의 철회는 그 회원의 모든 연결에만 닿는다. */
    @Test
    void oneMembersWithdrawalStaysPrivateWithinTheTrainersGroup() throws Exception {
        String uma = user("TRAINER");
        String anaUma = link(ana, uma);
        String ben = member();
        String benTom = link(ben, tom);
        String anaShare = share(ana, anaTom, diet(ana));
        String anaOtherShare = share(ana, anaUma, diet(ana));
        String benShare = share(ben, benTom, diet(ben));

        privacy.withdraw(ana, ConsentPurpose.SENSITIVE);

        assertEnded(anaShare, "WITHDRAWN");
        assertEnded(anaOtherShare, "WITHDRAWN");
        assertThat(detail(tom, benTom, benShare).getStatus()).isEqualTo(200);
        assertThat(trainerShares.active(benTom, benShare)).isTrue();

        // 트레이너가 받는 답은 처음부터 없던 공유와 똑같다. 철회했다는 사실이 드러나지 않는다.
        MockHttpServletResponse withdrawn = detail(tom, anaTom, anaShare);
        MockHttpServletResponse unknown = detail(tom, anaTom, uuid());
        assertThat(withdrawn.getStatus()).isEqualTo(unknown.getStatus()).isEqualTo(404);
        assertThat(withdrawn.getContentAsString(StandardCharsets.UTF_8))
            .isEqualTo(unknown.getContentAsString(StandardCharsets.UTF_8));
        assertThat(body(get(BASE + "/received/{l}", anaTom), tom, 200)).isEmpty();
    }

    // ---------------------------------------------------------------- 트랜잭션과 겹친 요청

    @Test
    void theWithdrawalAndThePurgeCommitOrRollBackTogether() throws Exception {
        String shareId = share(ana, anaTom, diet(ana));

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            privacy.withdraw(ana, ConsentPurpose.SENSITIVE);
            assertThat(activeRows(anaTom)).isZero();
            status.setRollbackOnly();
        });
        assertThat(detail(tom, anaTom, shareId).getStatus()).isEqualTo(200);

        doThrow(new IllegalStateException("purge failed")).when(store).withdrawUpTo(eq(ana), anyLong(), any());
        assertThatThrownBy(() -> privacy.withdraw(ana, ConsentPurpose.SENSITIVE)).hasMessage("purge failed");
        assertThat(consent.sensitiveAllowed(ana)).isTrue();
        assertThat(detail(tom, anaTom, shareId).getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"detail", "list", "active"})
    void contentReadJustBeforeAWithdrawalIsNotReturnedAfterIt(String path) throws Exception {
        String shareId = share(ana, anaTom, diet(ana));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            onNextRead(() -> pool.submit(() -> privacy.withdraw(ana, ConsentPurpose.SENSITIVE)).get(10, TimeUnit.SECONDS));

            switch (path) {
                case "detail" -> assertThat(detail(tom, anaTom, shareId).getStatus()).isEqualTo(404);
                case "list" -> assertThat(body(get(BASE + "/received/{l}", anaTom), tom, 200)).isEmpty();
                default -> assertThat(trainerShares.active(anaTom, shareId)).isFalse();
            }
        }
        assertEnded(shareId, "WITHDRAWN");
    }

    @Test
    void aWithdrawalDuringAnApprovalWaitsAndThenEndsTheNewShare() throws Exception {
        String item = diet(ana);
        confirmTrainer(ana, anaTom);
        JsonNode preview = preview(ana, anaTom, item);
        AtomicReference<Future<?>> withdrawal = new AtomicReference<>();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            onNextRead(() -> {
                Future<?> running = pool.submit(() -> privacy.withdraw(ana, ConsentPurpose.SENSITIVE));
                withdrawal.set(running);
                assertBlocked(running);
                return null;
            });

            String shareId = body(approval(anaTom, item, preview), ana, 200).get("shareId").asText();
            withdrawal.get().get(10, TimeUnit.SECONDS);

            assertEnded(shareId, "WITHDRAWN");
            assertThat(activeRows(anaTom)).isZero();
            assertDenied(shareId);
        }
    }

    @Test
    void anApprovalDuringAWithdrawalWaitsAndIsRefused() throws Exception {
        String item = diet(ana);
        confirmTrainer(ana, anaTom);
        JsonNode preview = preview(ana, anaTom, item);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<JsonNode> approval = new TransactionTemplate(transactionManager).execute(status -> {
                privacy.withdraw(ana, ConsentPurpose.SENSITIVE);
                Future<JsonNode> running = pool.submit(() -> body(approval(anaTom, item, preview), ana, 409));
                assertBlocked(running);
                return running;
            });

            assertThat(approval.get(10, TimeUnit.SECONDS).get("code").asText())
                .isEqualTo("SHARE_SENSITIVE_CONSENT_REQUIRED");
            assertThat(activeRows(anaTom)).isZero();
        }
    }

    // ---------------------------------------------------------------- helpers

    /** 다음 한 번만, 원본을 읽은 직후에 끼어든다. */
    private void onNextRead(Callable<?> action) {
        AtomicBoolean pending = new AtomicBoolean(true);
        doAnswer(call -> {
            Object content = call.callRealMethod();
            if (pending.getAndSet(false)) action.call();
            return content;
        }).when(items).read(anyString(), any(), anyString());
    }

    /** H2 잠금 대기 한도보다 충분히 짧게 기다린다. */
    private static void assertBlocked(Future<?> running) {
        assertThatThrownBy(() -> running.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    private String member() {
        String id = user("MEMBER");
        agree(id, ConsentPurpose.SERVICE);
        agree(id, ConsentPurpose.SENSITIVE);
        return id;
    }

    private String user(String role) {
        String id = uuid();
        users.add(id);
        jdbc.update("INSERT INTO user_profiles (user_id, email, status, is_deleted, account_role)"
            + " VALUES (?, ?, 'ACTIVE', 0, ?)", id, id + "@fitcore.test", role);
        return id;
    }

    private String link(String memberId, String trainerId) {
        String id = uuid();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)",
            id, trainerId, memberId, access.epoch(trainerId), access.epoch(memberId),
            LocalDateTime.now(ZoneOffset.UTC).withNano(0));
        com.fitcore.api.domain.trainer.ApprovedLinkFixture.approve(jdbc, id);
        return id;
    }

    private void agree(String userId, ConsentPurpose purpose) {
        privacy.grant(userId, purpose, purpose.version());
    }

    private String diet(String userId) {
        String id = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', '현미밥', 210, 'manual')", id, userId, LocalDate.of(2026, 12, 1));
        return id;
    }

    private void confirmTrainer(String userId, String linkId) throws Exception {
        body(put(BASE + "/links/{l}/consent", linkId).contentType(MediaType.APPLICATION_JSON)
            .content("{\"noticeVersion\":\"" + ShareNotice.VERSION + "\",\"confirmed\":true}"), userId, 200);
    }

    private JsonNode preview(String userId, String linkId, String itemId) throws Exception {
        return body(post(BASE + "/preview").contentType(MediaType.APPLICATION_JSON)
            .content("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\"}".formatted(linkId, itemId)), userId, 200);
    }

    private static MockHttpServletRequestBuilder approval(String linkId, String itemId, JsonNode preview) {
        return post(BASE).contentType(MediaType.APPLICATION_JSON)
            .content(("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\",\"previewHash\":\"%s\","
                + "\"noticeVersion\":\"%s\",\"confirmed\":true}").formatted(
                linkId, itemId, preview.get("previewHash").asText(), preview.get("noticeVersion").asText()));
    }

    /** 트레이너별 동의, 미리보기, 항목 승인까지 회원이 하는 순서 그대로. */
    private String share(String userId, String linkId, String itemId) throws Exception {
        confirmTrainer(userId, linkId);
        return body(approval(linkId, itemId, preview(userId, linkId, itemId)), userId, 200).get("shareId").asText();
    }

    private MockHttpServletResponse detail(String trainerId, String linkId, String shareId) throws Exception {
        return call(get(BASE + "/received/{l}/{s}", linkId, shareId), trainerId);
    }

    /** 가지고 있던 공유 id 로 직접 조회해도, 코칭이 쓰는 확인 창구로도 열리지 않는다. */
    private void assertDenied(String shareId) throws Exception {
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertThat(detail(tom, anaTom, shareId).getStatus()).isEqualTo(404);
    }

    private void assertEnded(String shareId, String reason) {
        assertThat(jdbc.queryForMap("SELECT item_id, content_hash, end_reason FROM trainer_shares WHERE share_id = ?", shareId))
            .containsEntry("item_id", null).containsEntry("content_hash", null).containsEntry("end_reason", reason);
    }

    private int activeRows(String linkId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares WHERE link_id = ? AND ended_at IS NULL",
            Integer.class, linkId);
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request, String userId) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn(userId);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletRequestBuilder request, String userId, int status) throws Exception {
        MockHttpServletResponse response = call(request, userId);
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
