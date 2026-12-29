package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.inquiry.CoachAskRequest;
import com.fitcore.api.domain.trainer.inquiry.CoachAskService;
import com.fitcore.api.domain.trainer.inquiry.CoachHealthTools;
import com.fitcore.api.domain.trainer.inquiry.CoachHelpTools;
import com.fitcore.api.domain.trainer.inquiry.CoachRosterTools;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The trainer helper inside the owner sandbox: real filter chain, signed logins, committed H2 rows, no model call. */
@TestPropertySource(properties = {
    "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
class SandboxCoachAskTest extends SandboxJourneySupport {
    private static final String ASK = "/api/trainer/help/ask";
    private static final String SHARES = "/api/trainer/shares";
    private static final String CONSENTS = "/api/trainer/privacy/consents";

    private static final String GUIDE = "참여 코드 발급 방법 알려줘";
    private static final String UNSCHEDULED = "다음 주 PT 안 잡힌 회원 알려줘";
    private static final String AGENDA = "다음 주 일정 알려줘";
    private static final String INACTIVE = "최근 2주 미활동 회원 목록 알려줘";
    private static final String BALANCE = "PT 남은 횟수 알려줘";
    private static final String ATTENDANCE = "이번 달 출석 알려줘";
    private static final String WORKOUT_DAYS = "최근 2주 운동한 날 알려줘";
    private static final String BENCH = "최근 3개월 벤치프레스 추이 알려줘";
    private static final List<String> ROSTER = List.of(UNSCHEDULED, AGENDA, INACTIVE);
    private static final List<String> HEALTH = List.of(WORKOUT_DAYS, BENCH, "최근 3개월 벤치프레스 정체인지 알려줘",
        "이번 주 칼로리 적자 알려줘", "이번 주 단백질 목표 달성 알려줘", "최근 3개월 체중 변화 알려줘");

    @Autowired CoachAskService service;
    @Autowired CoachRosterTools rosterTools;
    @Autowired CoachHealthTools healthTools;
    @Autowired CoachHelpTools helpTools;

    @AfterEach
    void logOut() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- what the owner's trainer persona may ask

    @Test
    void theOwnersTrainerPersonaGetsGuidesRosterAndMemberAnswers() throws Exception {
        String link = onlyLink(first);
        propose(coach, link);
        grantLessons(link);
        agree(first, "SENSITIVE");
        share(first, link, bench(first, "82.50"));

        JsonNode guide = answer(coach, GUIDE, null);
        assertThat(guide.required("mode").asText()).isEqualTo("GUIDE");
        assertThat(guide.required("sources").get(0).required("path").asText())
            .isEqualTo("/trainer/help#guide-member-code");

        JsonNode unscheduled = answer(coach, UNSCHEDULED, null);
        assertThat(unscheduled.required("mode").asText()).isEqualTo("LOCAL");
        assertThat(unscheduled.required("answer").asText()).contains("회원 10명 가운데", "회원은 9명");
        // With the closing quote: the name of member 10 starts like the name of member 1.
        assertThat(unscheduled.toString()).contains("\"샌드박스 회원 2\"", "\"샌드박스 회원 10\"")
            .doesNotContain("\"샌드박스 회원 1\"");
        assertThat(answer(coach, AGENDA, null).toString()).contains("수락 대기 1건", "\"샌드박스 회원 1 · ");
        assertThat(answer(coach, INACTIVE, null).required("answer").asText())
            .contains("회원은 0명", "확인할 수 없는 회원 9명");

        assertThat(answer(coach, BALANCE, link).required("answer").asText()).contains("남은 PT는 10회");
        assertThat(answer(coach, ATTENDANCE, link).required("topic").asText()).isEqualTo("ATTENDANCE");
        assertThat(answer(coach, WORKOUT_DAYS, link).required("answer").asText()).contains("1일");
        assertThat(answer(coach, BENCH, link).toString()).contains("82.5kg");
    }

    /** Exercise the actual HTTP flow, independent of tool mocks and of the weekday the test runs on. */
    @Test
    void rosterQuestionsAndWeekdayScopeWorkEvenWithThePlannerDisabled() throws Exception {
        String link = onlyLink(first);
        java.time.LocalDate monday = today().with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.MONDAY));
        coach.call(submit("/api/trainer/pt/links/" + link + "/appointments", json.createObjectNode()
            .put("date", monday.toString()).put("startTime", "10:00").put("endTime", "11:00")))
            .andExpect(status().isCreated());

        JsonNode schedule = answer(coach, "다음주 월요일에 잡혀 있는 PT 수업 좀 보여줄래?", null);
        JsonNode tomorrow = answer(coach, "내일 잡혀 있는 수업이 있니?", null);
        String code = today().plusDays(1).getDayOfWeek().name().substring(0, 3);
        assertThat(tomorrow.required("period").asText()).isEqualTo(("MON".equals(code) ? "NEXT_WEEK_" : "THIS_WEEK_") + code);
        assertThat(tomorrow.required("mode").asText()).isEqualTo("LOCAL");
        assertThat(schedule.required("mode").asText()).isEqualTo("LOCAL");
        assertThat(schedule.required("period").asText()).isEqualTo("NEXT_WEEK_MON");
        assertThat(schedule.toString()).contains("10:00").doesNotContain(link, first.id);
        assertThat(answer(coach, "다음 주 화요일 수업 일정", null).toString()).doesNotContain("10:00");

        JsonNode context = json.createObjectNode().put("topic", "AGENDA").put("period", "NEXT_WEEK");
        JsonNode day = body(coach.call(submit(ASK, json.createObjectNode()
            .put("question", "다음주 월요일").set("context", context))).andExpect(status().isOk()));
        assertThat(day.required("period").asText()).isEqualTo("NEXT_WEEK_MON");
        assertThat(day.toString()).contains("10:00");

        JsonNode attendance = answer(coach, "이번달 출석률 가장 낮은 회원", null);
        assertThat(attendance.required("topic").asText()).isEqualTo("LOW_ATTENDANCE");
        assertThat(attendance.required("mode").asText()).isEqualTo("LOCAL");
        assertThat(attendance.toString()).doesNotContain("샌드박스 회원 1", "샌드박스 회원 2", link);
        JsonNode plateau = answer(coach, "최근 중량이 정체된 회원 찾아줘", null);
        assertThat(plateau.required("topic").asText()).isEqualTo("ROSTER_PLATEAU");
        assertThat(plateau.required("mode").asText()).isEqualTo("LOCAL");
        assertThat(plateau.toString()).doesNotContain("샌드박스 회원 1", "샌드박스 회원 2", link);
        String foreign = connect(trainer, member);
        coach.call(ask("다음주 월요일 일정", foreign)).andExpect(status().isNotFound());
    }

    @Test
    void aHowToQuestionUsesThePublishedDocumentAndCitesItsScreen() throws Exception {
        JsonNode context = json.createObjectNode().put("topic", "ROSTER_PLATEAU").put("period", "LAST_3_MONTHS");
        JsonNode enrollment = body(coach.call(submit("/api/trainer/help/ask", json.createObjectNode()
            .put("question", "회원 신청은 어디에서 승인해?").set("context", context))).andExpect(status().isOk()));
        assertThat(enrollment.required("mode").asText()).isEqualTo("GUIDE");
        assertThat(enrollment.required("sources").toString()).contains("/trainer/help#guide-member-approve");
        JsonNode guide = answer(coach, "말로 식단을 기록하고 저장하는 방법", null);
        assertThat(guide.required("mode").asText()).isEqualTo("GUIDE");
        assertThat(guide.required("sources").toString()).contains("/ai_quicklog");
        assertThat(guide.required("answer").asText()).contains("저장").doesNotContain("tsx", "http");
        for (String question : List.of("식단이 저장되지 않아요", "식단 삭제할 수 있나요?")) {
            JsonNode howTo = answer(coach, question, null);
            assertThat(howTo.required("mode").asText()).as(question).isEqualTo("GUIDE");
            assertThat(howTo.required("sources").isEmpty()).as(question).isFalse();
        }
        first.call(ask("말로 식단을 기록하고 저장하는 방법", null)).andExpect(status().isForbidden());
    }

    /** Asking stores nothing, and no answer carries an identifier, a private note or anything about a real account. */
    @Test
    void answersCarryNoPersonalDataAndAskingWritesNothing() throws Exception {
        String realLink = connect(trainer, member);
        propose(trainer, realLink);
        agree(member, "SENSITIVE");
        share(member, realLink, bench(member, "133.00"));
        String link = onlyLink(first);
        agree(first, "SENSITIVE");
        String workout = bench(first, "82.50");
        String share = share(first, link, workout);
        var before = allRows();

        List<String> hidden = new ArrayList<>(List.of(PRIVATE_NOTE, "133", "@", link, onlyLink(second), realLink, workout,
            share, owner.id, trainer.id, member.id, coach.id, first.id, second.id));
        hidden.addAll(personaIds());
        members.forEach(persona -> hidden.add(onlyLink(persona)));
        for (Actor real : List.of(owner, trainer, member)) {
            hidden.add(users.findById(real.id).orElseThrow().getNickname());
        }
        List<String> questions = new ArrayList<>(HEALTH);
        questions.addAll(ROSTER);
        questions.addAll(List.of(GUIDE, BALANCE, ATTENDANCE, "회원 PT 알려줘", "서울 날씨 알려줘"));
        for (String question : questions) {
            assertThat(answer(coach, question, link).toString()).as(question).doesNotContain(hidden);
        }
        assertThat(allRows()).isEqualTo(before);
    }

    // ---------------------------------------------------------------- consent, shares and links

    @Test
    void everyMemberAnswerFollowsConsentItemSharesExpiryAndTheLink() throws Exception {
        String link = onlyLink(first);
        String unshared = bench(first, "133.00");
        for (String question : HEALTH) {
            coach.call(ask(question, link)).andExpect(status().isNotFound());
        }
        answer(coach, BALANCE, link);

        agree(first, "SENSITIVE");
        assertThat(answer(coach, BENCH, link).toString()).contains("벤치프레스가 없어").doesNotContain("133");
        assertThat(answer(coach, WORKOUT_DAYS, link).toString()).contains("완료 운동 기록이 없어");
        String expiring = share(first, link, bench(first, "82.50"));
        String stopped = share(first, link, bench(first, "91.00"));
        assertThat(answer(coach, BENCH, link).toString()).contains("91kg").doesNotContain("133");
        // One member's consent opens nothing about the other.
        coach.call(ask(BENCH, onlyLink(second))).andExpect(status().isNotFound());

        first.call(delete(SHARES + "/" + stopped)).andExpect(status().is2xxSuccessful());
        assertThat(answer(coach, BENCH, link).toString()).contains("82.5kg").doesNotContain("91kg");
        jdbc.update("UPDATE trainer_shares SET expires_at = '2020-01-01 00:00:00' WHERE share_id = ?", expiring);
        assertThat(answer(coach, WORKOUT_DAYS, link).toString()).contains("완료 운동 기록이 없어");
        assertThat(answer(coach, BENCH, link).toString()).doesNotContain("82.5kg", "91kg", "133");

        share(first, link, unshared);
        assertThat(answer(coach, BENCH, link).toString()).contains("133kg");
        first.call(delete(CONSENTS + "/SENSITIVE")).andExpect(status().isOk());
        coach.call(ask(BENCH, link)).andExpect(status().isNotFound());
        agree(first, "SENSITIVE");
        assertThat(answer(coach, BENCH, link).toString()).as("A new consent revives no old share").doesNotContain("133");

        first.call(delete(CONSENTS + "/SERVICE")).andExpect(status().isOk());
        for (String question : List.of(GUIDE, UNSCHEDULED, BALANCE, BENCH)) {
            coach.call(ask(question, link)).andExpect(status().isNotFound());
        }
        assertThat(answer(coach, UNSCHEDULED, null).required("answer").asText()).contains("회원 9명 가운데");
    }

    @Test
    void aResetEndsTheEarlierLinksAndLeavesNothingToAnswerWith() throws Exception {
        String old = onlyLink(first);
        propose(coach, old);
        agree(first, "SENSITIVE");
        share(first, old, bench(first, "82.50"));

        reset().andExpect(status().isOk());

        for (String question : List.of(GUIDE, UNSCHEDULED, BALANCE, BENCH)) {
            coach.call(ask(question, old)).andExpect(status().isNotFound());
        }
        assertThat(answer(coach, UNSCHEDULED, null).required("answer").asText()).contains("회원 10명 가운데", "회원은 10명");
        coach.call(ask(BENCH, onlyLink(first))).andExpect(status().isNotFound());
        answer(coach, BALANCE, onlyLink(first));
    }

    // ---------------------------------------------------------------- the boundary

    @Test
    void linksOfAnotherWorldAndEveryOtherCallerAreRefused() throws Exception {
        String realLink = connect(trainer, member);
        String link = onlyLink(first);
        for (String question : List.of(GUIDE, UNSCHEDULED, BALANCE, BENCH)) {
            for (String unusable : List.of(realLink, UUID.randomUUID().toString(), link.toUpperCase(), "x", first.id)) {
                coach.call(ask(question, unusable)).andExpect(status().isNotFound());
            }
            trainer.call(ask(question, link)).andExpect(status().isNotFound());
            for (Actor other : List.of(first, second, member)) {
                other.call(ask(question, null)).andExpect(status().isForbidden());
                other.call(ask(question, link)).andExpect(status().isForbidden());
            }
            // Without the header the owner is a trainer of their own members only.
            for (String unusable : List.of(link, realLink)) {
                owner.call(ask(question, unusable)).andExpect(status().isNotFound());
            }
            withHeader(trainer, "TRAINER", ask(question, link)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
            coach.callWithOwnToken(ask(question, link)).andExpect(status().isUnauthorized());
            mvc.perform(ask(question, link)).andExpect(status().isUnauthorized());
        }
        assertThat(answer(trainer, UNSCHEDULED, null).required("answer").asText()).contains("회원 1명 가운데");
        assertThat(answer(coach, UNSCHEDULED, null).required("answer").asText()).contains("회원 10명 가운데");
        assertThat(answer(owner, UNSCHEDULED, null).required("answer").asText()).contains("연결된 회원이 없어요");
    }

    /** Rows written past every other check. Neither the roster nor a count may mix real and synthetic accounts. */
    @Test
    void storedLinksAcrossTheBoundaryNeverReachARosterAnswer() throws Exception {
        String realLink = connect(trainer, member);
        String mixed = onlyLink(second);
        propose(coach, mixed);
        propose(trainer, realLink);
        point(mixed, otherMember.id);
        point(realLink, first.id);

        assertThat(answer(coach, UNSCHEDULED, null).required("answer").asText()).contains("회원 9명 가운데", "회원은 9명");
        assertThat(answer(coach, AGENDA, null).required("answer").asText()).contains("일정이 없어요");
        assertThat(answer(coach, INACTIVE, null).required("answer").asText()).contains("확인할 수 없는 회원 9명");
        assertThat(answer(trainer, UNSCHEDULED, null).required("answer").asText()).contains("연결된 회원이 없어요");
        for (String question : List.of(GUIDE, BALANCE, BENCH)) {
            coach.call(ask(question, mixed)).andExpect(status().isNotFound());
            trainer.call(ask(question, realLink)).andExpect(status().isNotFound());
        }
    }

    /** The link itself is sound here, but an appointment, an outcome or a share consent on it names a real member. */
    @Test
    void recordsOfARealMemberOnASyntheticLinkAreNotCounted() throws Exception {
        String link = onlyLink(first);
        propose(coach, link);
        agree(first, "SENSITIVE");
        String share = share(first, link, bench(first, "82.50"));
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
            + " trainer_id, kind, quantity, deducted, appointment_id, lesson_ended_at, created_at)"
            + " VALUES (RANDOM_UUID(), ?, 1, RANDOM_UUID(), ?, ?, 'COMPLETED', 1, 0, RANDOM_UUID(), ?, CURRENT_TIMESTAMP)",
            link, first.id, coach.id, today().atStartOfDay());
        assertThat(answer(coach, "최근 2주 출석 알려줘", link).required("answer").asText()).contains("완료 1회");
        assertThat(answer(coach, INACTIVE, null).required("answer").asText()).contains("확인할 수 없는 회원 9명");

        agreeToService(member);
        agree(member, "SENSITIVE");
        String realWorkout = bench(member, "133.00");
        jdbc.update("UPDATE trainer_pt_appointments SET member_id = ? WHERE link_id = ?", member.id, link);
        jdbc.update("UPDATE trainer_pt_session_events SET member_id = ? WHERE link_id = ?", member.id, link);
        jdbc.update("UPDATE trainer_share_consents SET member_id = ?, member_epoch ="
            + " (SELECT access_epoch FROM user_profiles WHERE user_id = ?), sensitive_epoch ="
            + " (SELECT generation FROM trainer_privacy_consents WHERE user_id = ? AND purpose = 'SENSITIVE')"
            + " WHERE active_link_id = ?", member.id, member.id, member.id, link);
        jdbc.update("UPDATE trainer_shares SET item_id = ? WHERE share_id = ?", realWorkout, share);

        assertThat(answer(coach, UNSCHEDULED, null).required("answer").asText()).contains("회원은 10명");
        assertThat(answer(coach, AGENDA, null).required("answer").asText()).contains("일정이 없어요");
        assertThat(answer(coach, "최근 2주 출석 알려줘", link).required("answer").asText()).contains("기록한 PT 수업이 없어");
        assertThat(answer(coach, INACTIVE, null).required("answer").asText()).contains("확인할 수 없는 회원 10명");
        assertThat(answer(coach, WORKOUT_DAYS, link).required("answer").asText()).contains("완료 운동 기록이 없어");
        assertThat(answer(coach, BENCH, link).toString()).doesNotContain("133", "82.5");
    }

    @Test
    void twoOwnersNeverShareAnAnswer() throws Exception {
        String firstOwnersLink = onlyLink(first);
        propose(coach, firstOwnersLink);
        Actor next = registerOperator();
        next.call(post(SANDBOX)).andExpect(status().isOk());

        for (String question : List.of(GUIDE, UNSCHEDULED, BALANCE, BENCH)) {
            withHeader(next, "TRAINER", ask(question, firstOwnersLink)).andExpect(status().isNotFound());
            // The former owner's login ended together with the identity.
            coach.call(ask(question, null)).andExpect(status().isUnauthorized());
        }
        String nextCoach = account(next, SandboxPersona.TRAINER).getUserId();
        String moved = jdbc.queryForObject("SELECT link_id FROM trainer_links WHERE trainer_id = ? AND member_id = ?",
            String.class, nextCoach, account(next, SandboxPersona.MEMBER_1).getUserId());
        assertThat(body(withHeader(next, "TRAINER", ask(UNSCHEDULED, null))).required("answer").asText())
            .contains("회원 10명 가운데", "회원은 10명");
        point(moved, second.id);
        assertThat(body(withHeader(next, "TRAINER", ask(UNSCHEDULED, null))).required("answer").asText())
            .contains("회원 9명 가운데", "회원은 9명");
        withHeader(next, "TRAINER", ask(BALANCE, moved)).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- the tools themselves, past the filter

    @Test
    void everyToolAcceptsOnlyTheTrainerPrincipalOfThisOwner() throws Exception {
        String realLink = connect(trainer, member);
        String link = onlyLink(first);
        agree(first, "SENSITIVE");
        var persona = account(owner, SandboxPersona.TRAINER);
        var realTrainer = users.findById(trainer.id).orElseThrow();
        var realOwner = users.findById(owner.id).orElseThrow();
        String ownersLogin = socialAccounts.findByUserUserId(owner.id).getFirst().getId();
        SandboxPrincipal issued = new SandboxPrincipal(persona, owner.id);

        logIn(issued);
        calls(coach.id, link).forEach(call -> assertThatNoRefusal(call));
        calls(trainer.id, realLink).subList(0, 3).forEach(this::assertRefused);

        for (PrincipalDetails forged : List.of(
            // A plain login of the synthetic account, whatever social account it claims.
            new PrincipalDetails(persona), new PrincipalDetails(persona, null, ownersLogin),
            new SandboxPrincipal(persona, otherMember.id), new SandboxPrincipal(persona, null),
            new SandboxPrincipal(account(owner, SandboxPersona.MEMBER_1), owner.id),
            new SandboxPrincipal(realTrainer, owner.id), new SandboxPrincipal(realTrainer, trainer.id),
            new SandboxPrincipal(realOwner, owner.id))) {
            logIn(forged);
            calls(coach.id, link).forEach(this::assertRefused);
            calls(forged.getUser().getUserId(), forged.getUser() == realTrainer ? realLink : link)
                .forEach(this::assertRefused);
        }
        logIn(issued);
        assertRefused(() -> service.ask(JwtFilter.DEMO_USER_ID, new CoachAskRequest(GUIDE, null, null)));
    }

    /** A request that was already running when the sandbox was reset or the owner lost the authority. */
    @Test
    void aPrincipalFromAnEarlierGenerationOrAFormerOwnerIsRefused() throws Exception {
        SandboxPrincipal earlier = new SandboxPrincipal(account(owner, SandboxPersona.TRAINER), owner.id);
        reset().andExpect(status().isOk());
        String link = onlyLink(first);
        agree(first, "SENSITIVE");
        logIn(earlier);
        calls(coach.id, link).forEach(this::assertRefused);

        SandboxPrincipal current = new SandboxPrincipal(account(owner, SandboxPersona.TRAINER), owner.id);
        logIn(current);
        calls(coach.id, link).forEach(call -> assertThatNoRefusal(call));
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", owner.id);
        calls(coach.id, link).forEach(this::assertRefused);
        jdbc.update("UPDATE user_profiles SET status = 'ACTIVE' WHERE user_id = ?", owner.id);
        calls(coach.id, link).forEach(call -> assertThatNoRefusal(call));
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", "moved-" + UUID.randomUUID(), owner.id);
        calls(coach.id, link).forEach(this::assertRefused);
    }

    // ---------------------------------------------------------------- helpers

    /** The help tool comes last: it takes no account, so only the login decides. */
    private List<ThrowingCallable> calls(String trainerId, String link) {
        return List.of(
            () -> service.ask(trainerId, new CoachAskRequest(UNSCHEDULED, null, null)),
            () -> rosterTools.answer(trainerId, null, "PT_UNSCHEDULED", "NEXT_WEEK"),
            () -> healthTools.answer(trainerId, link, "BENCH_TREND", "LAST_3_MONTHS"),
            () -> helpTools.answer(GUIDE));
    }

    private static void assertThatNoRefusal(ThrowingCallable call) {
        org.assertj.core.api.Assertions.assertThatCode(call).doesNotThrowAnyException();
    }

    private void assertRefused(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfAny(BusinessException.class, AccountAccessException.class)
            .satisfies(e -> {
                if (e instanceof BusinessException refused) {
                    assertThat(refused.getErrorCode()).isIn(ErrorCode.ACCESS_DENIED, ErrorCode.NOT_FOUND);
                }
            });
    }

    private static void logIn(PrincipalDetails principal) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private MockHttpServletRequestBuilder ask(String question, String linkId) {
        return submit(ASK, json.createObjectNode().put("question", question).put("linkId", linkId));
    }

    private JsonNode answer(Actor actor, String question, String linkId) throws Exception {
        return body(actor.call(ask(question, linkId)).andExpect(status().isOk()));
    }

    private void propose(Actor trainer, String link) throws Exception {
        trainer.call(submit("/api/trainer/pt/links/" + link + "/appointments", json.createObjectNode()
            .put("date", today().plusDays(7).toString()).put("startTime", "10:00").put("endTime", "11:00")))
            .andExpect(status().isCreated());
    }

    private void grantLessons(String link) throws Exception {
        coach.call(submit("/api/trainer/pt/links/" + link + "/sessions/grants", json.createObjectNode().put("version", 0)
            .put("requestId", UUID.randomUUID().toString()).put("quantity", 10))).andExpect(status().is2xxSuccessful());
    }

    private void agree(Actor actor, String purpose) throws Exception {
        for (var state : body(actor.call(get(CONSENTS))).required("consents")) {
            if (state.required("purpose").asText().equals(purpose)) {
                actor.call(put(CONSENTS + "/" + purpose).contentType(MediaType.APPLICATION_JSON)
                    .content(json.createObjectNode().put("confirmed", true).set("version", state.required("version"))
                        .toString())).andExpect(status().isOk());
                return;
            }
        }
        throw new AssertionError("Missing " + purpose);
    }

    /** A completed bench press today, recorded but not shared. */
    private String bench(Actor lifter, String weight) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, lifter.id, today(), PRIVATE_NOTE, PRIVATE_NOTE);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
            + " VALUES (RANDOM_UUID(), ?, 1, '30', ?, 1, 'working', ?, 5, 90, ?)", id, PRIVATE_NOTE,
            new java.math.BigDecimal(weight), PRIVATE_NOTE);
        return id;
    }

    /** The member's own consent, preview and approval of this one item. */
    private String share(Actor member, String link, String workout) throws Exception {
        String consent = SHARES + "/links/" + link + "/consent";
        JsonNode notice = body(member.call(get(consent)).andExpect(status().isOk()));
        member.call(put(consent).contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
            .put("confirmed", true).set("noticeVersion", notice.required("noticeVersion")).toString()))
            .andExpect(status().isOk());
        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workout);
        JsonNode preview = body(member.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        item.put("confirmed", true);
        item.set("noticeVersion", preview.required("noticeVersion"));
        item.set("previewHash", preview.required("previewHash"));
        return body(member.call(submit(SHARES, item)).andExpect(status().isOk())).required("shareId").asText();
    }

    /** Rewrites a stored connection to another member with that member's current epoch. */
    private void point(String link, String memberId) {
        for (String table : List.of("trainer_links", "trainer_memberships")) {
            jdbc.update("UPDATE " + table + " SET member_id = ?, member_epoch ="
                + " (SELECT access_epoch FROM user_profiles WHERE user_id = ?) WHERE link_id = ?", memberId, memberId, link);
        }
    }
}
