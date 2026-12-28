package com.fitcore.api.domain.trainer.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 회원 둘(ana, ben)과 트레이너 둘(tom, uma). 연결은 ana-tom, ben-uma. 합성 자료만 쓴다.
 * V14·V15·V17 은 가짜다. 실제 V17 과의 철회·재동의는 TrainerShareConsentSyncTest 가 본다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class TrainerShareFlowTest {
    private static final String BASE = "/api/trainer/shares";
    /** 나가면 안 되는 모든 값에 넣는 표식. */
    private static final String SECRET = "SECRET-무릎통증";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TrainerShares trainerShares;
    @Autowired
    private ShareSweeper sweeper;
    @Autowired
    private RoutineDraftRepository drafts;
    @Autowired
    private RoutineFinalRepository finals;

    @MockitoBean
    private SecurityUtils securityUtils;
    @MockitoBean
    private TrainerAccess access;
    @MockitoBean
    private TrainerLinks links;
    @MockitoBean
    private TrainerConsent consent;

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> users = new ArrayList<>();
    private String ana;
    private String ben;
    private String tom;
    private String uma;
    private String anaTom;
    private String benUma;

    @BeforeEach
    void setUp() {
        ana = member();
        ben = member();
        tom = trainer();
        uma = trainer();
        anaTom = link(ana, tom);
        benUma = link(ben, uma);
    }

    @AfterEach
    void cleanUp() {
        for (String user : users) {
            jdbc.update("DELETE FROM trainer_share_consents WHERE member_id = ? OR trainer_id = ?", user, user);
            jdbc.update("DELETE FROM workout_sets WHERE workout_session_id IN"
                + " (SELECT workout_session_id FROM workout_sessions WHERE user_id = ?)", user);
            for (String table : List.of("workout_sessions", "diet_logs", "routine_finals", "routine_drafts", "user_profiles")) {
                jdbc.update("DELETE FROM " + table + " WHERE user_id = ?", user);
            }
        }
    }

    // ---------------------------------------------------------------- 정상 흐름

    @Test
    void memberPreviewsApprovesAndRevokesWhileTrainerSeesOnlyThatItem() throws Exception {
        String shared = diet(ana, "닭가슴살", 300);
        String kept = diet(ana, "승인하지 않은 음식", 999);

        JsonNode preview = preview(ana, anaTom, "DIET", shared);
        assertThat(preview.at("/content/food/name").asText()).isEqualTo("닭가슴살");
        assertThat(received(tom, anaTom)).isEmpty();

        grant(ana, anaTom);
        String shareId = share(ana, anaTom, "DIET", shared, preview).get("shareId").asText();

        JsonNode list = received(tom, anaTom);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("shareId").asText()).isEqualTo(shareId);
        JsonNode detail = body(get(BASE + "/received/{l}/{s}", anaTom, shareId), tom, 200);
        assertThat(detail.get("content")).isEqualTo(preview.get("content"));
        assertThat(trainerShares.active(anaTom, shareId)).isTrue();

        // 트레이너 응답에는 사용자 id, 원본 기록 id, 승인하지 않은 기록이 없다.
        assertThat(list.toString() + detail).doesNotContain(ana, tom, shared, kept, "승인하지 않은 음식");

        assertThat(call(delete(BASE + "/{s}", shareId), ana).getStatus()).isEqualTo(204);
        assertThat(received(tom, anaTom)).isEmpty();
        assertGone(tom, anaTom, shareId);
        assertEnded(shareId, "REVOKED");
    }

    @Test
    void workoutPreviewKeepsOnlyWhitelistedValues() throws Exception {
        String workout = workout(ana, "47", SECRET);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, set_note) VALUES (?, ?, 2, 'my-own', ?, 1, ?, 20, 8, ?)",
            uuid(), workout, SECRET, "SECRET", SECRET);

        JsonNode content = preview(ana, anaTom, "WORKOUT", workout).get("content");

        assertThat(content.toString()).doesNotContain("SECRET", "knees", "chest", ana, workout);
        assertThat(names(content)).containsExactlyInAnyOrder("date", "minutes", "exercises", "food");
        assertThat(content.get("date").asText()).isEqualTo("2026-12-01");
        assertThat(content.get("minutes").asInt()).isEqualTo(45);
        // 카탈로그 번호 47 은 입력한 이름 대신 카탈로그 이름으로, 카탈로그에 없는 운동은 중립 이름으로 나간다.
        String catalogName = jdbc.queryForObject("SELECT name_kr FROM exercise_tier WHERE id = 47", String.class);
        assertThat(content.at("/exercises/0/name").asText()).isEqualTo(catalogName.strip());
        assertThat(content.at("/exercises/1/name").asText()).isEqualTo(ShareItems.CUSTOM_EXERCISE);
        JsonNode set = content.at("/exercises/0/sets/0");
        assertThat(names(set)).containsExactlyInAnyOrder("setIndex", "setType", "reps", "weightKg", "restSec");
        assertThat(set.get("setIndex").asInt()).isEqualTo(1);
        assertThat(set.get("weightKg").decimalValue()).isEqualByComparingTo("70");
    }

    @Test
    void routinePreviewDropsTitleNotesAndTargetWeight() throws Exception {
        JsonNode content = preview(ana, anaTom, "ROUTINE", routine(ana)).get("content");

        assertThat(content.toString()).doesNotContain("SECRET", "77.5");
        assertThat(content.at("/exercises/0/sets/0/reps").asInt()).isEqualTo(8);
        assertThat(content.at("/exercises/0/sets/0/restSec").asInt()).isEqualTo(120);
        assertThat(content.at("/exercises/0/sets/0/weightKg").isNull()).isTrue();
        assertThat(content.get("minutes").asInt()).isEqualTo(45);
        assertThat(content.get("date").isNull()).isTrue();
    }

    @Test
    void dietPreviewDropsFreeTextOutsideTheFoodName() throws Exception {
        String item = diet(ana, "현미밥", 210);
        jdbc.update("UPDATE diet_logs SET amount_raw = 'SECRET', meal_type = 'SECRET' WHERE id = ?", item);

        JsonNode content = preview(ana, anaTom, "DIET", item).get("content");

        assertThat(content.toString()).doesNotContain("SECRET");
        assertThat(names(content.get("food"))).containsExactlyInAnyOrder(
            "mealType", "name", "amountG", "kcal", "proteinG", "carbsG", "fatG");
        assertThat(content.at("/food/mealType").isNull()).isTrue();
    }

    @Test
    void responsesAreNeverCached() throws Exception {
        String item = diet(ana, "현미밥", 210);
        assertThat(call(json(post(BASE + "/preview"), previewBody(anaTom, "DIET", item)), ana).getHeader("Cache-Control"))
            .contains("no-store");
        assertThat(call(get(BASE + "/links/{l}/consent", anaTom), ana).getHeader("Cache-Control")).contains("no-store");
        assertThat(call(get(BASE + "/received/{l}", anaTom), tom).getHeader("Cache-Control")).contains("no-store");
        assertThat(call(get(BASE + "/received/{l}/{s}", anaTom, uuid()), tom).getHeader("Cache-Control"))
            .contains("no-store");
    }

    // ---------------------------------------------------------------- 동의

    @Test
    void sharingNeedsBothConsentsAndAnExplicitYes() throws Exception {
        String item = diet(ana, "현미밥", 210);
        JsonNode preview = preview(ana, anaTom, "DIET", item);
        String body = createBody(anaTom, "DIET", item, preview);

        assertThat(errorCode(json(post(BASE), body), ana, 409)).isEqualTo("SHARE_CONSENT_REQUIRED");

        sensitiveWithdrawn(ana);
        assertThat(errorCode(json(put(BASE + "/links/{l}/consent", anaTom), grantBody()), ana, 409))
            .isEqualTo("SHARE_SENSITIVE_CONSENT_REQUIRED");
        sensitiveGranted(ana, 1L);

        grant(ana, anaTom);
        for (String refused : List.of("false", "null")) {
            assertThat(call(json(post(BASE), body.replace("\"confirmed\":true", "\"confirmed\":" + refused)), ana).getStatus())
                .isEqualTo(400);
        }
        assertThat(call(json(post(BASE), body.replace(",\"confirmed\":true", "")), ana).getStatus()).isEqualTo(400);
        assertThat(errorCode(json(post(BASE), body.replace(ShareNotice.VERSION, "old")), ana, 409))
            .isEqualTo("SHARE_NOTICE_CHANGED");
        assertThat(activeRows(anaTom)).isZero();

        share(ana, anaTom, "DIET", item, preview);
        assertThat(activeRows(anaTom)).isEqualTo(1);
    }

    @Test
    void consentToOneTrainerDoesNotCoverAnother() throws Exception {
        String anaUma = link(ana, uma);
        String item = diet(ana, "현미밥", 210);
        grant(ana, anaTom);
        JsonNode forTom = preview(ana, anaTom, "DIET", item);
        share(ana, anaTom, "DIET", item, forTom);

        assertThat(received(uma, anaUma)).isEmpty();
        assertThat(errorCode(json(post(BASE), createBody(anaUma, "DIET", item, forTom)), ana, 409))
            .isEqualTo("SHARE_CONSENT_REQUIRED");
        // 동의가 있어도 다른 트레이너용 미리보기로는 승인할 수 없다.
        grant(ana, anaUma);
        assertThat(errorCode(json(post(BASE), createBody(anaUma, "DIET", item, forTom)), ana, 409))
            .isEqualTo("SHARE_PREVIEW_CHANGED");
    }

    @Test
    void withdrawingConsentEndsEveryShareAndNewConsentRevivesNothing() throws Exception {
        String first = shareDiet(ana, anaTom);
        String second = shareDiet(ana, anaTom);

        assertThat(call(delete(BASE + "/links/{l}/consent", anaTom), ana).getStatus()).isEqualTo(204);
        assertGone(tom, anaTom, first);
        assertGone(tom, anaTom, second);

        grant(ana, anaTom);
        assertThat(received(tom, anaTom)).isEmpty();
        assertThat(trainerShares.active(anaTom, first)).isFalse();
        assertEnded(first, "WITHDRAWN");
    }

    @Test
    void oldNoticeVersionStopsCounting() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        jdbc.update("UPDATE trainer_share_consents SET notice_version = 'old' WHERE active_link_id = ?", anaTom);

        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
        assertThat(body(get(BASE + "/links/{l}/consent", anaTom), ana, 200).get("granted").asBoolean()).isFalse();
    }

    // ---------------------------------------------------------------- 상대와 소유권

    @Test
    void twoMembersAndTwoTrainersNeverCross() throws Exception {
        String anaItem = diet(ana, "현미밥", 210);
        String anaShare = shareDiet(ana, anaTom);
        String benShare = shareDiet(ben, benUma);

        // 남의 기록, 남의 연결
        assertThat(call(json(post(BASE + "/preview"), previewBody(benUma, "DIET", anaItem)), ben).getStatus()).isEqualTo(404);
        assertThat(call(json(post(BASE + "/preview"), previewBody(anaTom, "DIET", anaItem)), ben).getStatus()).isEqualTo(404);
        assertThat(call(get(BASE + "/links/{l}", anaTom), ben).getStatus()).isEqualTo(404);
        assertThat(call(delete(BASE + "/{s}", anaShare), ben).getStatus()).isEqualTo(404);
        assertThat(call(delete(BASE + "/links/{l}/consent", anaTom), ben).getStatus()).isEqualTo(404);

        // 남의 회원, 남의 연결에 끼워 넣은 공유 id
        assertThat(call(get(BASE + "/received/{l}", anaTom), uma).getStatus()).isEqualTo(404);
        assertGone(uma, anaTom, anaShare);
        assertGone(uma, benUma, anaShare);
        assertGone(tom, anaTom, benShare);
        assertThat(trainerShares.active(benUma, anaShare)).isFalse();

        // 막힌 시도 뒤에도 원래 공유는 그대로다.
        assertThat(trainerShares.active(anaTom, anaShare)).isTrue();
        assertThat(trainerShares.active(benUma, benShare)).isTrue();
    }

    @Test
    void rolesCannotUseEachOthersEndpoints() throws Exception {
        shareDiet(ana, anaTom);
        String admin = user();
        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireMember(admin);
        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireTrainer(admin);

        assertThat(call(get(BASE + "/links/{l}", anaTom), tom).getStatus()).isEqualTo(403);
        assertThat(call(get(BASE + "/received/{l}", anaTom), ana).getStatus()).isEqualTo(403);
        assertThat(call(get(BASE + "/links/{l}", anaTom), admin).getStatus()).isEqualTo(403);
        assertThat(call(get(BASE + "/received/{l}", anaTom), admin).getStatus()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DIET", "WORKOUT", "ROUTINE"})
    void aNonexistentItemOrTheWrongTypeIsNotFound(String type) throws Exception {
        String otherType = type.equals("DIET") ? workout(ana, "47", "Push-up") : diet(ana, "현미밥", 210);
        for (String itemId : List.of(uuid(), otherType)) {
            assertThat(call(json(post(BASE + "/preview"), previewBody(anaTom, type, itemId)), ana).getStatus()).isEqualTo(404);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"linkId\":\"%\",\"itemType\":\"DIET\",\"itemId\":\"1\"}", "[]", "{"})
    void malformedRequestsAreBadRequests(String body) throws Exception {
        assertThat(call(json(post(BASE + "/preview"), body), ana).getStatus()).isEqualTo(400);
        assertThat(call(json(post(BASE), body), ana).getStatus()).isEqualTo(400);
    }

    @Test
    void bodyCompositionIsNotAShareableType() throws Exception {
        String body = previewBody(anaTom, "BODY_COMPOSITION", uuid());
        assertThat(call(json(post(BASE + "/preview"), body), ana).getStatus()).isEqualTo(400);
    }

    // ---------------------------------------------------------------- 원본 변경

    @Test
    void editBetweenPreviewAndApprovalNeedsANewPreview() throws Exception {
        String item = diet(ana, "현미밥", 210);
        grant(ana, anaTom);
        JsonNode stale = preview(ana, anaTom, "DIET", item);
        jdbc.update("UPDATE diet_logs SET food_name = '술' WHERE id = ?", item);

        assertThat(errorCode(json(post(BASE), createBody(anaTom, "DIET", item, stale)), ana, 409))
            .isEqualTo("SHARE_PREVIEW_CHANGED");
        assertThat(activeRows(anaTom)).isZero();
    }

    @Test
    void editAfterApprovalEndsTheShareForGood() throws Exception {
        String item = diet(ana, "현미밥", 210);
        String shareId = shareItem(ana, anaTom, "DIET", item);
        jdbc.update("UPDATE diet_logs SET food_name = '술' WHERE id = ?", item);

        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
        assertEnded(shareId, "SOURCE_CHANGED");

        // 내용을 되돌려도 한번 끝난 공유는 살아나지 않는다.
        jdbc.update("UPDATE diet_logs SET food_name = '현미밥' WHERE id = ?", item);
        assertGone(tom, anaTom, shareId);
        // 새로 확인하고 승인하면 새 공유가 된다.
        assertThat(shareItem(ana, anaTom, "DIET", item)).isNotEqualTo(shareId);
    }

    @ParameterizedTest
    @EnumSource(ShareItemType.class)
    void deletingTheSourceEndsTheShare(ShareItemType type) throws Exception {
        String item = switch (type) {
            case DIET -> diet(ana, "현미밥", 210);
            case WORKOUT -> workout(ana, "47", "Push-up");
            case ROUTINE -> routine(ana);
        };
        String shareId = shareItem(ana, anaTom, type.name(), item);
        assertThat(received(tom, anaTom)).hasSize(1);

        switch (type) {
            case DIET -> jdbc.update("UPDATE diet_logs SET is_deleted = 1 WHERE id = ?", item);
            case WORKOUT -> jdbc.update("DELETE FROM workout_sessions WHERE workout_session_id = ?", item);
            case ROUTINE -> jdbc.update("DELETE FROM routine_finals WHERE routine_final_id = ?", item);
        }

        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertThat(received(tom, anaTom)).isEmpty();
        assertGone(tom, anaTom, shareId);
        assertEnded(shareId, "SOURCE_CHANGED");
    }

    @Test
    void aSourceMovedToAnotherOwnerIsNoLongerShown() throws Exception {
        String item = diet(ana, "현미밥", 210);
        String shareId = shareItem(ana, anaTom, "DIET", item);
        jdbc.update("UPDATE diet_logs SET user_id = ? WHERE id = ?", ben, item);
        assertGone(tom, anaTom, shareId);
    }

    // ---------------------------------------------------------------- 수명

    @Test
    void endedLinkBlocksAtOnceAndANewLinkStartsEmpty() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        when(links.active(anaTom)).thenReturn(false);

        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
        String again = link(ana, tom);
        assertThat(received(tom, again)).isEmpty();
        assertGone(tom, again, shareId);

        sweeper.sweep();
        assertEnded(shareId, "ACCESS_ENDED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"member", "trainer"})
    void aRoleChangeAndRestoreDoesNotRestoreShares(String side) throws Exception {
        String shareId = shareDiet(ana, anaTom);
        String changed = side.equals("member") ? ana : tom;
        // 정지 뒤 복구: 지금은 양쪽 모두 정상이지만 세대가 올라갔다.
        when(access.epoch(changed)).thenReturn(2L);

        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
        assertEnded(shareId, "ACCESS_ENDED");
    }

    @Test
    void suspendedPartiesAreBlockedEvenIfTheLinkStillSaysActive() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        when(access.activeTrainer(tom)).thenReturn(false);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);

        when(access.activeTrainer(tom)).thenReturn(true);
        when(access.activeMember(ana)).thenReturn(false);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
    }

    @Test
    void withdrawnSensitiveConsentBlocksAndLaterConsentDoesNotRevive() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        sensitiveWithdrawn(ana);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();

        // 세대가 그대로인 최악의 경우에도 withdrawAll 로 끝낸 공유는 돌아오지 않는다.
        trainerShares.withdrawAll(ana);
        sensitiveGranted(ana, 1L);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
    }

    @Test
    void sharesExpireAndPressingShareAgainDoesNotExtendThem() throws Exception {
        String item = diet(ana, "현미밥", 210);
        String shareId = shareItem(ana, anaTom, "DIET", item);
        jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?", utcNow().plusMinutes(5), shareId);
        LocalDateTime before = expiresAt(shareId);
        assertThat(shareItem(ana, anaTom, "DIET", item)).isEqualTo(shareId);
        assertThat(expiresAt(shareId)).isEqualTo(before);

        jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?", utcNow().minusSeconds(5), shareId);
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertGone(tom, anaTom, shareId);
        assertEnded(shareId, "EXPIRED");
        assertThat(shareItem(ana, anaTom, "DIET", item)).isNotEqualTo(shareId);
    }

    @Test
    void sweepEndsWhatNobodyReadsAndKeepsValidShares() throws Exception {
        String item = diet(ana, "현미밥", 210);
        String changed = shareItem(ana, anaTom, "DIET", item);
        String valid = shareDiet(ana, anaTom);
        jdbc.update("UPDATE diet_logs SET kcal = 999 WHERE id = ?", item);

        sweeper.sweep();

        assertEnded(changed, "SOURCE_CHANGED");
        assertThat(trainerShares.active(anaTom, valid)).isTrue();
    }

    @Test
    void sweepRemovesWithdrawnUsersAndOldHistory() throws Exception {
        String anaShare = shareDiet(ana, anaTom);
        String benShare = shareDiet(ben, benUma);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", ana);
        call(delete(BASE + "/{s}", benShare), ben);
        jdbc.update("UPDATE trainer_shares SET ended_at = ? WHERE share_id = ?",
            utcNow().minusDays(ShareNotice.AUDIT_DAYS + 1), benShare);

        sweeper.sweep();

        assertThat(count("trainer_shares", "share_id", anaShare)).isZero();
        assertThat(count("trainer_share_consents", "member_id", ana)).isZero();
        assertThat(count("trainer_shares", "share_id", benShare)).isZero();
        assertThat(count("trainer_share_consents", "member_id", ben)).isEqualTo(1);
    }

    @Test
    void anExternalFailureIsNeverReadAsPermission() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        when(consent.sensitiveAllowed(eq(ana), anyLong())).thenThrow(new IllegalStateException("down"));
        assertThat(trainerShares.active(anaTom, shareId)).isFalse();
        assertThat(call(get(BASE + "/received/{l}/{s}", anaTom, shareId), tom).getStatus()).isEqualTo(500);
        sweeper.sweep();
        // 판단하지 못한 것이지 철회가 아니므로 지우지 않는다.
        assertThat(activeRows(anaTom)).isEqualTo(1);
    }

    @Test
    void activeRejectsMissingOrMalformedIds() throws Exception {
        String shareId = shareDiet(ana, anaTom);
        assertThat(trainerShares.active(null, shareId)).isFalse();
        assertThat(trainerShares.active(anaTom, null)).isFalse();
        assertThat(trainerShares.active("%", shareId)).isFalse();
        assertThat(trainerShares.active(anaTom, uuid())).isFalse();
    }

    // ---------------------------------------------------------------- 중복과 한도

    @Test
    void simultaneousApprovalsCreateOneShare() throws Exception {
        String item = diet(ana, "현미밥", 210);
        grant(ana, anaTom);
        String body = createBody(anaTom, "DIET", item, preview(ana, anaTom, "DIET", item));
        when(securityUtils.getCurrentUserId()).thenReturn(ana);

        List<String> ids = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(5)) {
            Callable<MockHttpServletResponse> press = () ->
                mockMvc.perform(json(post(BASE), body)).andReturn().getResponse();
            for (var done : pool.invokeAll(List.of(press, press, press, press, press))) {
                MockHttpServletResponse response = done.get();
                if (response.getStatus() == 200) ids.add(read(response).get("shareId").asText());
            }
        }

        assertThat(ids).isNotEmpty();
        assertThat(ids.stream().distinct()).hasSize(1);
        assertThat(activeRows(anaTom)).isEqualTo(1);
    }

    @Test
    void simultaneousConsentsLeaveOneActiveConsent() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn(ana);
        int granted = 0;
        try (var pool = Executors.newFixedThreadPool(5)) {
            Callable<MockHttpServletResponse> press = () ->
                mockMvc.perform(json(put(BASE + "/links/{l}/consent", anaTom), grantBody())).andReturn().getResponse();
            for (var done : pool.invokeAll(List.of(press, press, press, press, press))) {
                if (done.get().getStatus() == 200) granted++;
            }
        }
        assertThat(granted).isPositive();
        assertThat(count("trainer_share_consents", "active_link_id", anaTom)).isEqualTo(1);
    }

    @Test
    void oneLinkHasALimitedNumberOfActiveShares() throws Exception {
        grant(ana, anaTom);
        for (int i = 0; i < TrainerShareService.MAX_ACTIVE_PER_LINK; i++) shareDiet(ana, anaTom);
        String extra = diet(ana, "현미밥", 210);
        assertThat(errorCode(json(post(BASE), createBody(anaTom, "DIET", extra, preview(ana, anaTom, "DIET", extra))), ana, 409))
            .isEqualTo("SHARE_LIMIT");
    }

    // ---------------------------------------------------------------- helpers

    private String user() {
        String id = uuid();
        users.add(id);
        jdbc.update("INSERT INTO user_profiles (user_id, email, status, is_deleted) VALUES (?, ?, 'ACTIVE', 0)",
            id, id + "@fitcore.test");
        return id;
    }

    private String member() {
        String id = user();
        when(access.activeMember(id)).thenReturn(true);
        when(access.epoch(id)).thenReturn(1L);
        sensitiveGranted(id, 1L);
        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireTrainer(id);
        return id;
    }

    /** V17 이 지금 이 세대의 민감정보 동의만 인정한다. */
    private void sensitiveGranted(String userId, long epoch) {
        when(consent.sensitiveEpoch(userId)).thenReturn(OptionalLong.of(epoch));
        when(consent.sensitiveAllowed(eq(userId), anyLong())).thenAnswer(call -> call.<Long>getArgument(1) == epoch);
    }

    private void sensitiveWithdrawn(String userId) {
        when(consent.sensitiveEpoch(userId)).thenReturn(OptionalLong.empty());
        when(consent.sensitiveAllowed(eq(userId), anyLong())).thenReturn(false);
    }

    private String trainer() {
        String id = user();
        when(access.activeTrainer(id)).thenReturn(true);
        when(access.epoch(id)).thenReturn(1L);
        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireMember(id);
        return id;
    }

    private String link(String memberId, String trainerId) {
        String id = uuid();
        when(links.active(id)).thenReturn(true);
        when(links.memberId(id)).thenReturn(memberId);
        when(links.trainerId(id)).thenReturn(trainerId);
        return id;
    }

    private String diet(String userId, String food, int kcal) {
        String id = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, amount_g, amount_raw, kcal,"
                + " protein_g, source) VALUES (?, ?, ?, 'lunch', ?, 150.0, ?, ?, 20.5, 'manual')",
            id, userId, LocalDate.of(2026, 12, 1), food, SECRET, kcal);
        return id;
    }

    private String workout(String userId, String exerciseId, String exerciseName) {
        String id = uuid();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
                + " current_pain_areas, doms, session_note) VALUES (?, ?, ?, ?, 45, '[\"knees\"]', '[{\"bodyPart\":\"chest\"}]', ?)",
            id, userId, LocalDate.of(2026, 12, 1), SECRET, SECRET);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
                + " VALUES (?, ?, 1, ?, ?, 1, 'working', 70.00, 5, 90, ?)",
            uuid(), id, exerciseId, exerciseName, SECRET);
        return id;
    }

    private String routine(String userId) {
        RoutineDraftEntity draft = drafts.save(RoutineDraftEntity.builder()
            .userId(userId).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());

        Prescription set = new Prescription();
        set.setSetIndex(1);
        set.setSetType("working");
        set.setTargetReps(8);
        set.setTargetWeightKg(new BigDecimal("77.5"));
        set.setTargetRestSec(120);
        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("my-own");
        block.setExerciseName(SECRET);
        block.setExerciseRationale(SECRET);
        block.setPrescription(List.of(set));
        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setSummaryTitle(SECRET);
        payload.setTotalEstimatedTime(45);
        payload.setRationaleSummary(List.of(SECRET));
        payload.setWarnings(List.of(SECRET));
        payload.setRoutineBlocks(List.of(block));

        return finals.save(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(userId).targetSplitLabel("push").finalRoutinePayload(payload)
            .acceptedWithoutEdits(true).userEditSummary(List.of(SECRET)).savedAt(LocalDateTime.now()).build()).getId();
    }

    private void grant(String userId, String linkId) throws Exception {
        JsonNode state = body(json(put(BASE + "/links/{l}/consent", linkId), grantBody()), userId, 200);
        assertThat(state.get("granted").asBoolean()).isTrue();
    }

    private JsonNode preview(String userId, String linkId, String type, String itemId) throws Exception {
        return body(json(post(BASE + "/preview"), previewBody(linkId, type, itemId)), userId, 200);
    }

    private JsonNode share(String userId, String linkId, String type, String itemId, JsonNode preview) throws Exception {
        return body(json(post(BASE), createBody(linkId, type, itemId, preview)), userId, 200);
    }

    private String shareItem(String userId, String linkId, String type, String itemId) throws Exception {
        grant(userId, linkId);
        return share(userId, linkId, type, itemId, preview(userId, linkId, type, itemId)).get("shareId").asText();
    }

    private String shareDiet(String userId, String linkId) throws Exception {
        return shareItem(userId, linkId, "DIET", diet(userId, "현미밥", 210));
    }

    private JsonNode received(String trainerId, String linkId) throws Exception {
        return body(get(BASE + "/received/{l}", linkId), trainerId, 200);
    }

    private void assertGone(String trainerId, String linkId, String shareId) throws Exception {
        assertThat(call(get(BASE + "/received/{l}/{s}", linkId, shareId), trainerId).getStatus()).isEqualTo(404);
    }

    /** 끝난 공유에는 원본을 가리키는 값이 남지 않는다. */
    private void assertEnded(String shareId, String reason) {
        assertThat(jdbc.queryForMap("SELECT item_id, content_hash, end_reason FROM trainer_shares WHERE share_id = ?", shareId))
            .containsEntry("item_id", null).containsEntry("content_hash", null).containsEntry("end_reason", reason);
    }

    private static String grantBody() {
        return "{\"noticeVersion\":\"" + ShareNotice.VERSION + "\",\"confirmed\":true}";
    }

    private static String previewBody(String linkId, String type, String itemId) {
        return "{\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\"}".formatted(linkId, type, itemId);
    }

    private static String createBody(String linkId, String type, String itemId, JsonNode preview) {
        return ("{\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\",\"previewHash\":\"%s\","
            + "\"noticeVersion\":\"%s\",\"confirmed\":true}").formatted(
            linkId, type, itemId, preview.get("previewHash").asText(), preview.get("noticeVersion").asText());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request, String userId) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn(userId);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletRequestBuilder request, String userId, int status) throws Exception {
        MockHttpServletResponse response = call(request, userId);
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        return read(response);
    }

    private String errorCode(MockHttpServletRequestBuilder request, String userId, int status) throws Exception {
        return body(request, userId, status).get("code").asText();
    }

    private JsonNode read(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsByteArray());
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private int activeRows(String linkId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_shares WHERE link_id = ? AND ended_at IS NULL",
            Integer.class, linkId);
    }

    private int count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
    }

    private LocalDateTime expiresAt(String shareId) {
        return jdbc.queryForObject("SELECT expires_at FROM trainer_shares WHERE share_id = ?", LocalDateTime.class, shareId);
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).withNano(0);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
