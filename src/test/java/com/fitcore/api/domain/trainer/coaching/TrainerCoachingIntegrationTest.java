package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.share.TrainerShares;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/** 회원 2명 x 트레이너 2명으로 교차 노출과 철회 직후 접근을 확인한다. 모두 합성 자료다. */
@SpringBootTest(properties = "fit.trainer.enabled=true")
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@Transactional
class TrainerCoachingIntegrationTest {
    private static final String API = "/api/trainer/coaching";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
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
    private TrainerShares shares;
    @MockitoBean
    private AcceptedCopies acceptedCopies;

    private final ObjectMapper json = new ObjectMapper();
    private final String link = id();
    private final String otherLink = id();
    private final String share = id();
    private String member;
    private String trainer;
    private String otherMember;
    private String otherTrainer;
    private String copy;

    @BeforeEach
    void setUp() {
        member = user();
        trainer = user();
        otherMember = user();
        otherTrainer = user();
        for (String id : List.of(member, otherMember)) {
            when(access.activeMember(id)).thenReturn(true);
        }
        for (String id : List.of(trainer, otherTrainer)) {
            when(access.activeTrainer(id)).thenReturn(true);
            doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireMember(id);
        }
        activate(link, member, trainer);
        activate(otherLink, otherMember, otherTrainer);
        when(shares.active(link, share)).thenReturn(true);

        copy = routine(member, "회원이 바꾼 비공개 제목");
        String source = routine(trainer, "가슴 루틴");
        when(acceptedCopies.forLink(link)).thenReturn(List.of(new AcceptedCopies.Copy(copy, source)));
    }

    // ------------------------------------------------------------ 코멘트

    @Test
    void trainerCommentsAndMemberRepliesOnSharedItemWithPrivateNotice() throws Exception {
        as(trainer);
        String root = comment(share, id(), null, "무릎 각도 좋아요").andExpect(status().isCreated())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.authorRole").value("TRAINER")).andExpect(jsonPath("$.mine").value(true))
            .andReturn().getResponse().getContentAsString();
        String rootId = json.readTree(root).path("commentId").asText();

        as(member);
        perform(get(API + "/notices")).andExpect(status().isOk())
            .andExpect(jsonPath("$.unread").value(1))
            .andExpect(jsonPath("$.items[0].kind").value("COMMENT"))
            .andExpect(jsonPath("$.items[0].targetId").value(share))
            .andExpect(hides("무릎"));
        comment(share, id(), rootId, "고맙습니다").andExpect(status().isCreated())
            .andExpect(jsonPath("$.parentId").value(rootId));
        perform(get(comments(share))).andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(2)));
        perform(get(API + "/links/" + link + "/threads")).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].shareId").value(share)).andExpect(jsonPath("$[0].commentCount").value(2));
    }

    @Test
    void unsharedItemsAndOutsidersAreIndistinguishableFromMissing() throws Exception {
        as(trainer);
        comment(id(), id(), null, "공유되지 않은 항목").andExpect(status().isNotFound());
        comment(share, id(), null, "공유된 항목").andExpect(status().isCreated());
        for (String outsider : List.of(otherMember, otherTrainer)) {
            as(outsider);
            perform(get(comments(share))).andExpect(status().isNotFound());
            comment(share, id(), null, "끼어들기").andExpect(status().isNotFound());
            perform(get(API + "/links/" + link + "/threads")).andExpect(status().isNotFound());
            perform(get(API + "/links/" + link + "/schedules")).andExpect(status().isNotFound());
            perform(get(API + "/notices")).andExpect(status().isOk()).andExpect(jsonPath("$.items", hasSize(0)));
        }
        assertThat(count("trainer_coaching_comments", "link_id", link)).isEqualTo(1);
    }

    @Test
    void revokingTheShareBlocksReadsNoticesAndIdempotentReplayAtOnce() throws Exception {
        String requestId = id();
        as(trainer);
        String saved = comment(share, requestId, null, "저장된 코멘트").andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        String commentId = json.readTree(saved).path("commentId").asText();
        as(member);
        String notice = json.readTree(perform(get(API + "/notices")).andReturn().getResponse().getContentAsString())
            .path("items").get(0).path("noticeId").asText();

        when(shares.active(link, share)).thenReturn(false);

        perform(get(API + "/notices")).andExpect(jsonPath("$.unread").value(0)).andExpect(jsonPath("$.items", hasSize(0)));
        perform(post(API + "/notices/" + notice + "/read")).andExpect(status().isNotFound());
        perform(get(API + "/links/" + link + "/threads")).andExpect(jsonPath("$", hasSize(0)));
        as(trainer);
        comment(share, requestId, null, "저장된 코멘트").andExpect(status().isNotFound())
            .andExpect(hides("저장된"));
        perform(get(comments(share))).andExpect(status().isNotFound());
        perform(delete(comments(share) + "/" + commentId)).andExpect(status().isNotFound());
    }

    @Test
    void suspendedTrainerLosesAccessEvenBeforeTheLinkIsCleanedUp() throws Exception {
        when(access.activeTrainer(trainer)).thenReturn(false);
        as(trainer);
        perform(get(comments(share))).andExpect(status().isForbidden());
        perform(get(API + "/links/" + link + "/schedules")).andExpect(status().isForbidden());
        perform(get(API + "/notices")).andExpect(status().isForbidden());
    }

    @Test
    void sameRequestIsStoredOnceAndReusedKeyWithOtherTextConflicts() throws Exception {
        String requestId = id();
        as(trainer);
        String first = comment(share, requestId, null, "한 번만").andReturn().getResponse().getContentAsString();
        String second = comment(share, requestId, null, "  한 번만 ").andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(second).path("commentId")).isEqualTo(json.readTree(first).path("commentId"));
        comment(share, requestId, null, "다른 내용").andExpect(status().isConflict());
        assertThat(count("trainer_coaching_comments", "link_id", link)).isEqualTo(1);
    }

    @Test
    void commentLimitsAndReplyDepth() throws Exception {
        as(trainer);
        comment(share, id(), null, "   ").andExpect(status().isBadRequest());
        comment(share, id(), null, "가".repeat(501)).andExpect(status().isBadRequest())
            .andExpect(hides("가가가"));
        comment(share, id(), id(), "없는 글에 답글").andExpect(status().isNotFound());
        String root = commentId(comment(share, id(), null, "글"));
        String reply = commentId(comment(share, id(), root, "답글"));
        comment(share, id(), reply, "답글의 답글").andExpect(status().isNotFound());
        for (int i = 2; i < CoachingCommentService.MAX_PER_MINUTE; i++) {
            comment(share, id(), null, "글 " + i).andExpect(status().isCreated());
        }
        comment(share, id(), null, "너무 빠름").andExpect(status().isTooManyRequests());
    }

    @Test
    void onlyTheAuthorCanEraseACommentAndTheTextIsReallyGone() throws Exception {
        as(trainer);
        String root = commentId(comment(share, id(), null, "지울 내용"));
        as(member);
        perform(delete(comments(share) + "/" + root)).andExpect(status().isNotFound());
        as(trainer);
        perform(delete(comments(share) + "/" + root)).andExpect(status().isNoContent());
        perform(delete(comments(share) + "/" + root)).andExpect(status().isNoContent());
        perform(get(comments(share))).andExpect(jsonPath("$[0].deleted").value(true))
            .andExpect(jsonPath("$[0].body").value(nullValue()));
        assertThat(jdbc.queryForObject("SELECT body FROM trainer_coaching_comments WHERE comment_id = ?",
            String.class, root)).isNull();
    }

    // ------------------------------------------------------------ 일정

    @Test
    void changesApplyOnlyAfterTheMemberAccepts() throws Exception {
        LocalDate today = CoachingTime.today();
        as(trainer);
        String first = scheduleId(propose(copy, id(), today, today.plusDays(2)).andExpect(status().isCreated()));
        decide(first, "ACCEPT").andExpect(status().isForbidden());

        as(member);
        decide(first, "WITHDRAW").andExpect(status().isForbidden());
        perform(post(schedules() + "/" + first + "/decision").content("{\"action\":\"ACCEPT\",\"confirmed\":false}"))
            .andExpect(status().isBadRequest());
        decide(first, "ACCEPT").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACCEPTED"));
        decide(first, "ACCEPT").andExpect(status().isOk());

        as(trainer);
        String change = scheduleId(propose(copy, id(), today.plusDays(1)).andExpect(status().isCreated()));
        propose(copy, id(), today.plusDays(3)).andExpect(status().isConflict());
        assertThat(statusOf(first)).isEqualTo("ACCEPTED");
        assertThat(statusOf(change)).isEqualTo("PROPOSED");

        as(member);
        decide(change, "ACCEPT").andExpect(status().isOk());
        assertThat(statusOf(first)).isEqualTo("SUPERSEDED");
        assertThat(statusOf(change)).isEqualTo("ACCEPTED");
        decide(first, "ACCEPT").andExpect(status().isConflict());
        decide(change, "CANCEL").andExpect(status().isOk());
        assertThat(statusOf(change)).isEqualTo("CANCELLED");
    }

    @Test
    void onlyAcceptedCopiesOfThisLinkCanBeScheduled() throws Exception {
        LocalDate today = CoachingTime.today();
        String privateRoutine = routine(member, "혼자 쓰는 루틴");
        String foreign = routine(otherMember, "남의 루틴");
        as(trainer);
        propose(privateRoutine, id(), today).andExpect(status().isNotFound());
        // 포트가 잘못된 소유자의 루틴을 돌려줘도 막는다.
        when(acceptedCopies.forLink(link)).thenReturn(List.of(new AcceptedCopies.Copy(foreign, null)));
        propose(foreign, id(), today).andExpect(status().isNotFound());
        perform(get(schedules())).andExpect(jsonPath("$.copies", hasSize(0)));
        assertThat(count("trainer_coaching_schedules", "link_id", link)).isZero();
    }

    @Test
    void trainerNeverReceivesMemberTitleOrAdherence() throws Exception {
        LocalDate today = CoachingTime.today();
        as(trainer);
        String schedule = scheduleId(propose(copy, id(), today));
        as(member);
        decide(schedule, "ACCEPT").andExpect(status().isOk());
        workout(member, today, copy, 1, 8, "60");
        perform(get(schedules())).andExpect(jsonPath("$.available").value(true))
            .andExpect(jsonPath("$.copies[0].title").value("회원이 바꾼 비공개 제목"))
            .andExpect(jsonPath("$.schedules[0].adherence.dueDays").value(1))
            .andExpect(jsonPath("$.schedules[0].adherence.doneDays").value(1))
            .andExpect(jsonPath("$.schedules[0].adherence.rate").value(1.0));
        as(trainer);
        perform(get(schedules())).andExpect(jsonPath("$.copies[0].title").value("가슴 루틴"))
            .andExpect(jsonPath("$.schedules[0].adherence").value(nullValue()))
            .andExpect(hides("비공개"));
    }

    @Test
    void scheduleDatesAreBoundedAndReplayIsStable() throws Exception {
        LocalDate today = CoachingTime.today();
        as(trainer);
        propose(copy, id(), today.minusDays(1)).andExpect(status().isBadRequest());
        propose(copy, id(), today.plusDays(CoachingScheduleService.MAX_DAYS_AHEAD + 1)).andExpect(status().isBadRequest());
        propose(copy, id()).andExpect(status().isBadRequest());
        String requestId = id();
        String first = scheduleId(propose(copy, requestId, today, today.plusDays(1)).andExpect(status().isCreated()));
        assertThat(scheduleId(propose(copy, requestId, today.plusDays(1), today))).isEqualTo(first);
        propose(copy, requestId, today).andExpect(status().isConflict());

        when(links.active(link)).thenReturn(false);
        propose(copy, requestId, today, today.plusDays(1)).andExpect(status().isNotFound());
        as(member);
        decide(first, "ACCEPT").andExpect(status().isNotFound());
        assertThat(statusOf(first)).isEqualTo("PROPOSED");
    }

    @Test
    void expiredProposalCannotBeAccepted() throws Exception {
        LocalDate today = CoachingTime.today();
        as(trainer);
        String schedule = scheduleId(propose(copy, id(), today));
        jdbc.update("UPDATE trainer_coaching_schedule_days SET planned_date = ? WHERE schedule_id = ?",
            today.minusDays(1), schedule);
        as(member);
        decide(schedule, "ACCEPT").andExpect(status().isConflict());
        assertThat(statusOf(schedule)).isEqualTo("PROPOSED");
    }

    // ------------------------------------------------------------ 본인 전용 기록

    @Test
    void weeklyReportUsesOnlyOwnValidSetsAndKeepsMissingValuesNull() throws Exception {
        LocalDate today = CoachingTime.today();
        workout(member, today, null, 1, 8, "50");
        workout(member, today, null, 1, 5, null);
        workout(member, today.plusDays(1), null, 1, 8, "50");
        workout(otherMember, today, null, 1, 8, "500");
        workout(member, today.minusWeeks(1), null, 1, 0, "50");
        workout(member, today.minusWeeks(1), null, 0, 8, "50");

        as(member);
        perform(get(API + "/me/weekly-reports?weeks=2")).andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(2)))
            .andExpect(jsonPath("$[1].weekStart").value(CoachingTime.monday(today).toString()))
            .andExpect(jsonPath("$[1].inProgress").value(true))
            .andExpect(jsonPath("$[1].completedDays").value(1))
            .andExpect(jsonPath("$[1].validSets").value(2))
            .andExpect(jsonPath("$[1].volumeKg").value(400.0))
            .andExpect(jsonPath("$[1].adherenceRate").value(nullValue()))
            .andExpect(jsonPath("$[1].avgEnergy").value(nullValue()))
            .andExpect(jsonPath("$[0].completedDays").value(0))
            .andExpect(jsonPath("$[0].volumeKg").value(nullValue()));
        perform(get(API + "/me/weekly-reports?weeks=0")).andExpect(status().isBadRequest());
        perform(get(API + "/me/weekly-reports?weeks=13")).andExpect(status().isBadRequest());
        as(trainer);
        perform(get(API + "/me/weekly-reports")).andExpect(status().isForbidden());
        perform(get(API + "/me/check-ins")).andExpect(status().isForbidden());
    }

    @Test
    void endingTheLinkRemovesItsPlanFromTheReport() throws Exception {
        LocalDate today = CoachingTime.today();
        as(trainer);
        String schedule = scheduleId(propose(copy, id(), today));
        as(member);
        decide(schedule, "ACCEPT");
        perform(get(API + "/me/weekly-reports?weeks=1")).andExpect(jsonPath("$[0].plannedDays").value(1));
        when(links.activeLinkIds(member)).thenReturn(List.of());
        perform(get(API + "/me/weekly-reports?weeks=1")).andExpect(jsonPath("$[0].plannedDays").value(0));
    }

    @Test
    void checkInNeedsConfirmationAndStaysWithItsOwner() throws Exception {
        LocalDate today = CoachingTime.today();
        String path = API + "/me/check-ins/";
        String valid = "{\"energy\":4,\"sleepQuality\":3,\"soreness\":2,\"confirmed\":true}";
        as(member);
        perform(put(path + today).content(valid.replace("true", "false"))).andExpect(status().isBadRequest());
        perform(put(path + today).content(valid.replace(",\"confirmed\":true", ""))).andExpect(status().isBadRequest());
        perform(put(path + today).content(valid.replace("4", "6"))).andExpect(status().isBadRequest());
        perform(put(path + today.plusDays(1)).content(valid)).andExpect(status().isBadRequest());
        perform(put(path + today.minusDays(8)).content(valid)).andExpect(status().isBadRequest());
        perform(put(path + "not-a-date").content(valid)).andExpect(status().isBadRequest());
        perform(put(path + today).content(valid)).andExpect(status().isOk());
        perform(put(path + today).content(valid.replace("4", "5"))).andExpect(status().isOk());
        perform(get(API + "/me/check-ins")).andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].energy").value(5));
        perform(get(API + "/me/weekly-reports?weeks=1")).andExpect(jsonPath("$[0].avgEnergy").value(5.0));

        as(otherMember);
        perform(get(API + "/me/check-ins")).andExpect(jsonPath("$", hasSize(0)));
        perform(delete(API + "/me/check-ins")).andExpect(status().isNoContent());
        assertThat(count("trainer_coaching_checkins", "user_id", member)).isEqualTo(1);
        as(member);
        perform(delete(path + today)).andExpect(status().isNoContent());
        assertThat(count("trainer_coaching_checkins", "user_id", member)).isZero();
    }

    // ------------------------------------------------------------ 정리

    @Test
    void withdrawalPurgeOrderIsNotBlockedAndRemovesCoachingRows() throws Exception {
        as(trainer);
        comment(share, id(), null, "글").andExpect(status().isCreated());
        propose(copy, id(), CoachingTime.today()).andExpect(status().isCreated());
        as(member);
        perform(put(API + "/me/check-ins/" + CoachingTime.today())
            .content("{\"energy\":4,\"sleepQuality\":3,\"soreness\":2,\"confirmed\":true}")).andExpect(status().isOk());

        // WithdrawnUserDataPurger 와 같은 순서.
        jdbc.update("DELETE FROM routine_finals WHERE user_id = ?", member);
        jdbc.update("DELETE FROM routine_drafts WHERE user_id = ?", member);
        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", member);

        assertThat(count("trainer_coaching_comments", "member_id", member)).isZero();
        assertThat(count("trainer_coaching_schedules", "member_id", member)).isZero();
        assertThat(count("trainer_coaching_notices", "recipient_id", member)).isZero();
        assertThat(count("trainer_coaching_checkins", "user_id", member)).isZero();
    }

    // ------------------------------------------------------------ helpers

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private void as(String userId) {
        when(securityUtils.getCurrentUserId()).thenReturn(userId);
    }

    private void activate(String linkId, String memberId, String trainerId) {
        when(links.active(linkId)).thenReturn(true);
        when(links.memberId(linkId)).thenReturn(memberId);
        when(links.trainerId(linkId)).thenReturn(trainerId);
        when(links.activeLinkIds(memberId)).thenReturn(List.of(linkId));
        when(links.activeLinkIds(trainerId)).thenReturn(List.of(linkId));
    }

    private String user() {
        String userId = id();
        jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", userId, userId + "@fitcore.test");
        return userId;
    }

    private String routine(String userId, String title) {
        RoutineDraftEntity draft = drafts.saveAndFlush(RoutineDraftEntity.builder()
            .userId(userId).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());
        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setGenerationStatus(GenerationStatus.success);
        payload.setStatusReasonCode(StatusReasonCode.none);
        payload.setSummaryTitle(title);
        payload.setRationaleSummary(List.of());
        payload.setWarnings(List.of());
        payload.setRoutineBlocks(List.of());
        return finals.saveAndFlush(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(userId).targetSplitLabel("push").finalRoutinePayload(payload)
            .acceptedWithoutEdits(true).userEditSummary(List.of()).savedAt(LocalDateTime.now()).build()).getId();
    }

    private void workout(String userId, LocalDate date, String copyId, int setIndex, int reps, String weight) {
        String session = id();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, source_routine_final_id)"
            + " VALUES (?, ?, ?, ?)", session, userId, date, copyId);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_name_snapshot, set_index,"
                + " reps, weight_kg) VALUES (?, ?, 'Bench Press', ?, ?, ?)",
            id(), session, setIndex, reps, weight == null ? null : new java.math.BigDecimal(weight));
    }

    /** 응답 문자셋을 고정해 한글이 깨져서 통과하는 일을 막는다. */
    private static ResultMatcher hides(String text) {
        return result -> assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain(text);
    }

    private ResultActions perform(
        org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request
    ) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON));
    }

    private String comments(String shareId) {
        return API + "/links/" + link + "/shares/" + shareId + "/comments";
    }

    private String schedules() {
        return API + "/links/" + link + "/schedules";
    }

    private ResultActions comment(String shareId, String requestId, String parentId, String body) throws Exception {
        return perform(post(comments(shareId)).content(json.writeValueAsString(
            new CoachingDtos.CommentRequest(requestId, parentId, body))));
    }

    private ResultActions propose(String copyId, String requestId, LocalDate... dates) throws Exception {
        String list = Arrays.stream(dates).map(date -> '"' + date.toString() + '"').collect(Collectors.joining(","));
        return perform(post(schedules()).content("{\"requestId\":\"" + requestId + "\",\"copyId\":\"" + copyId
            + "\",\"plannedDates\":[" + list + "]}"));
    }

    private ResultActions decide(String scheduleId, String action) throws Exception {
        return perform(post(schedules() + "/" + scheduleId + "/decision")
            .content("{\"action\":\"" + action + "\",\"confirmed\":true}"));
    }

    private String commentId(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .path("commentId").asText();
    }

    private String scheduleId(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
            .path("scheduleId").asText();
    }

    private String statusOf(String scheduleId) {
        return jdbc.queryForObject("SELECT status FROM trainer_coaching_schedules WHERE schedule_id = ?",
            String.class, scheduleId);
    }

    private int count(String table, String column, String value) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?",
            Integer.class, value);
        return count == null ? 0 : count;
    }
}
