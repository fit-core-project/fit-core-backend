package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachInsight.Topic;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Evidence;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Grant;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Kind;
import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader.PtSummary;
import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader.Status;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 승인, 연결, 동의, 공유는 실제 빈과 필터 체인, H2 를 쓰고 PT 캘린더와 에너지 근거만 대역이다. 시계는 KST 2026-12-30(수)로
 * 고정한다. 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    // 정리 작업이 닫은 것을 조회가 막은 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoachInquiryTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String SHARES = "/api/trainer/shares";
    private static final String SECRET = "SECRET-무릎통증";
    private static final LocalDate MONDAY = LocalDate.of(2027, 1, 4);
    private static final LocalDate SUNDAY = LocalDate.of(2027, 1, 10);
    /** 시계가 수요일이므로 이번 주에 끝난 날은 이 이틀이다. */
    private static final LocalDate LAST_MONDAY = LocalDate.of(2026, 12, 28);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 29);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerConsent consent;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private CoachInquiryService service;
    @Autowired
    private ObjectProvider<EnergyEvidenceReader> energyReaders;
    @MockitoBean
    private PtScheduleReader pt;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        setClock(service, "2026-12-30T12:00");
        trainer = trainer();
        member = member("김하나");
        link = connect(trainer, member);
    }

    // ---------------------------------------------------------------- 운동한 날

    @Test
    void countsDistinctSharedCompletedDatesOfThisMonthOnly() throws Exception {
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 8));
        share(member, link, "WORKOUT", workout(member, "2026-12-01", 8));
        share(member, link, "WORKOUT", workout(member, "2026-12-30", 8));
        share(member, link, "WORKOUT", workout(member, "2026-11-30", 8));
        share(member, link, "WORKOUT", workout(member, "2026-12-31", 8));
        // 공유했지만 유효 세트가 없는 기록, 다른 종류의 공유, 공유하지 않은 기록은 근거가 아니다.
        share(member, link, "WORKOUT", workout(member, "2026-12-07", 0));
        share(member, link, "DIET", diet(member, "2026-12-08"));
        String unshared = workout(member, "2026-12-10", 8);

        MockHttpServletResponse response = ask(trainer, link, Topic.WORKOUT_DATES);
        JsonNode answer = body(response, 200);

        assertThat(texts(answer.get("dates"))).containsExactly("2026-12-01", "2026-12-05", "2026-12-30");
        assertThat(answer.get("evidenceDays").asInt()).isEqualTo(3);
        assertThat(answer.get("available").asBoolean()).isTrue();
        assertRange(answer, "2026-12-01", "2026-12-30");
        assertNulls(answer, "confirmed", "pending", "deficitKcal", "reason");
        assertThat(answer.get("topic").asText()).isEqualTo("WORKOUT_DATES");
        // 공유는 30일 뒤 끝나므로 31일에는 1일 기록이 빠질 수 있다. 출처에 그 사실이 보여야 한다.
        assertThat(answer.get("source").asText()).contains("공유한 기록만", "공유가 끝난 기록 제외");
        assertThat(answer.size()).isEqualTo(11);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(text(response)).doesNotContain("SECRET", "2026-12-10", unshared, member, trainer, link, "김하나");
    }

    @Test
    void nothingSharedIsUnavailableInsteadOfZeroAndDoesNotRevealUnsharedRecords() throws Exception {
        String nothingRecorded = text(ask(trainer, link, Topic.WORKOUT_DATES));
        workout(member, "2026-12-05", 5);

        JsonNode answer = body(ask(trainer, link, Topic.WORKOUT_DATES), 200);

        assertUnavailable(answer);
        assertThat(json.readTree(nothingRecorded)).isEqualTo(answer);
    }

    /** 서버나 브라우저 시간대가 아니라 KST 로 달이 바뀐다. UTC 로는 아직 12월 31일이다. */
    @Test
    void theMonthStartsAtKoreanMidnight() throws Exception {
        share(member, link, "WORKOUT", workout(member, "2026-12-31", 5));
        share(member, link, "WORKOUT", workout(member, "2027-01-01", 5));

        setClock(service, "2026-12-31T23:59");
        JsonNode december = body(ask(trainer, link, Topic.WORKOUT_DATES), 200);
        assertThat(texts(december.get("dates"))).containsExactly("2026-12-31");
        assertRange(december, "2026-12-01", "2026-12-31");

        setClock(service, "2027-01-01T00:00");
        JsonNode january = body(ask(trainer, link, Topic.WORKOUT_DATES), 200);
        assertThat(texts(january.get("dates"))).containsExactly("2027-01-01");
        assertRange(january, "2027-01-01", "2027-01-01");
    }

    // ---------------------------------------------------------------- 철회

    @Test
    void everyRevocationAppliesToTheNextQuestionAndNewConsentRevivesNothing() throws Exception {
        String first = share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        share(member, link, "WORKOUT", workout(member, "2026-12-06", 5));
        assertThat(sharedDates(link)).containsExactly("2026-12-05", "2026-12-06");

        assertThat(call(member, delete(SHARES + "/" + first)).getStatus()).isEqualTo(204);
        assertThat(sharedDates(link)).containsExactly("2026-12-06");

        assertThat(call(member, delete(SHARES + "/links/" + link + "/consent")).getStatus()).isEqualTo(204);
        assertUnavailable(body(ask(trainer, link, Topic.WORKOUT_DATES), 200));

        share(member, link, "WORKOUT", workout(member, "2026-12-09", 5));
        body(call(member, delete(CONSENTS + "SENSITIVE")), 200);
        assertDenied(ask(trainer, link, Topic.WORKOUT_DATES), 404);
        assertDenied(ask(trainer, link, Topic.ENERGY_DEFICIT), 404);
        // PT 일정은 건강정보가 아니므로 민감정보 동의와 무관하다.
        body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200);

        agree(member, ConsentPurpose.SENSITIVE);
        assertUnavailable(body(ask(trainer, link, Topic.WORKOUT_DATES), 200));
    }

    @ParameterizedTest
    @EnumSource(Topic.class)
    void anEndedLinkIsClosedAndANewApprovalStartsEmpty(Topic topic) throws Exception {
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        body(ask(trainer, link, topic), 200);

        disconnect(link);
        assertDenied(ask(trainer, link, topic), 404);

        String again = connect(trainer, member);
        assertDenied(ask(trainer, link, topic), 404);
        assertUnavailable(body(ask(trainer, again, Topic.WORKOUT_DATES), 200));
    }

    @ParameterizedTest
    @EnumSource(Topic.class)
    void withdrawingTheServiceConsentClosesEveryTopic(Topic topic) throws Exception {
        body(call(member, delete(CONSENTS + "SERVICE")), 200);
        assertDenied(ask(trainer, link, topic), 404);
        agree(member, ConsentPurpose.SERVICE);
        agree(member, ConsentPurpose.SENSITIVE);
        assertDenied(ask(trainer, link, topic), 404);
    }

    @ParameterizedTest
    @EnumSource(Topic.class)
    void aSuspendedPartyIsRefusedAndRestoringItDoesNotReopenTheLink(Topic topic) throws Exception {
        account(trainer, "TRAINER", "BANNED");
        assertThatThrownBy(() -> service.answer(trainer, link, topic.name())).isInstanceOf(AccountAccessException.class);
        account(trainer, "TRAINER", "ACTIVE");
        assertDenied(ask(trainer, link, topic), 404);

        String other = connect(trainer, member("박두리"));
        account(links.memberId(other), "MEMBER", "BANNED");
        assertDenied(ask(trainer, other, topic), 404);
    }

    /** 공유 하나를 읽은 직후에 커밋된 중단. 이미 읽은 날짜도 답에 들어가면 안 된다. */
    @Test
    void aShareRevokedWhileTheAnswerIsBeingBuiltIsNotCounted() throws Exception {
        String stopped = share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        share(member, link, "WORKOUT", workout(member, "2026-12-06", 5));
        TrainerShareService racing = racing(stopped,
            () -> assertThat(call(member, delete(SHARES + "/" + stopped)).getStatus()).isEqualTo(204));

        CoachInsight answer = service(racing, pt).answer(trainer, link, "WORKOUT_DATES");

        assertThat(answer.dates()).containsExactly("2026-12-06");
        assertThat(answer.evidenceDays()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SENSITIVE_WITHDRAWN", "SENSITIVE_RENEWED", "TRAINER_DEMOTED"})
    void accessLostWhileReadingSharesRefusesTheWholeAnswer(String change) throws Exception {
        String read = share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        TrainerShareService racing = racing(read, () -> loseAccess(change));

        assertThatThrownBy(() -> service(racing, pt).answer(trainer, link, "WORKOUT_DATES"))
            .isInstanceOf(change.equals("TRAINER_DEMOTED") ? AccountAccessException.class : BusinessException.class);
    }

    /** PT 는 공유 동의를 거치지 않으므로 연결 확인만이 늦은 답을 막는다. 실제 요청 경로로 본다. */
    @Test
    void aLinkEndedWhilePtIsBeingReadRefusesTheLateAnswer() throws Exception {
        when(pt.list(anyString(), any(), any())).thenAnswer(call -> {
            meanwhile(() -> disconnect(link));
            return List.of(slot(link, MONDAY, Status.CONFIRMED));
        });
        assertDenied(ask(trainer, link, Topic.PT_NEXT_WEEK), 404);
    }

    /**
     * 둘 중 하나만 읽지 못해도 나머지 하루를 전체인 것처럼 답하지 않는다. 공유 기능이 꺼지면 목록부터 예외가 나고,
     * 이때는 다시 조회해도 소용없으므로 재시도를 권하지 않는다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"LIST_FAILS", "DETAIL_FAILS", "REVOKED_BEFORE_DETAIL"})
    void aFailedShareReadIsUnavailableNotAPartialCount(String failure) throws Exception {
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        String failing = share(member, link, "WORKOUT", workout(member, "2026-12-06", 5));
        TrainerShareService broken = mock(TrainerShareService.class, delegatesTo(shares));
        if (failure.equals("LIST_FAILS")) {
            doThrow(new IllegalStateException(SECRET)).when(broken).received(anyString(), anyString());
        }
        doAnswer(read -> {
            if (failing.equals(read.getArgument(2))) {
                if (failure.equals("DETAIL_FAILS")) throw new IllegalStateException(SECRET);
                meanwhile(() -> assertThat(call(member, delete(SHARES + "/" + failing)).getStatus()).isEqualTo(204));
            }
            return shares.receivedOne(read.getArgument(0), read.getArgument(1), read.getArgument(2));
        }).when(broken).receivedOne(anyString(), anyString(), anyString());

        CoachInsight answer = service(broken, pt).answer(trainer, link, "WORKOUT_DATES");

        assertUnavailable(json.valueToTree(answer));
        assertThat(answer.reason()).doesNotContain("SECRET", "다시 조회");
    }

    // ---------------------------------------------------------------- 상대 구분

    @Test
    void membersWithTheSameNameAreAnsweredOnlyByTheChosenLink() throws Exception {
        String namesake = member("김하나");
        String otherLink = connect(trainer, namesake);
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        share(namesake, otherLink, "WORKOUT", workout(namesake, "2026-12-06", 5));
        when(pt.list(anyString(), any(), any()))
            .thenAnswer(call -> List.of(slot(call.getArgument(0), MONDAY,
                call.getArgument(0).equals(link) ? Status.CONFIRMED : Status.PENDING)));

        JsonNode listed = body(call(trainer, get("/api/trainer/links")), 200);
        assertThat(listed.findValuesAsText("partnerAlias")).containsExactly("김하나", "김하나");
        assertThat(listed.findValuesAsText("linkId")).containsExactlyInAnyOrder(link, otherLink);

        assertThat(sharedDates(link)).containsExactly("2026-12-05");
        assertThat(sharedDates(otherLink)).containsExactly("2026-12-06");
        assertThat(body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200).get("confirmed").asInt()).isEqualTo(1);
        assertThat(body(ask(trainer, otherLink, Topic.PT_NEXT_WEEK), 200).get("confirmed").asInt()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Topic.class)
    void onlyTheTrainerOfTheLinkMayAsk(Topic topic) throws Exception {
        share(member, link, "WORKOUT", workout(member, "2026-12-05", 5));
        String stranger = trainer();

        assertDenied(ask(member, link, topic), 403);
        MockHttpServletResponse foreign = ask(stranger, link, topic);
        assertDenied(foreign, 404);
        // 남의 연결과 없는 연결, 잘못된 번호를 구분할 수 없다.
        for (String unknown : List.of(UUID.randomUUID().toString(), link.toUpperCase(), "not-a-link")) {
            assertDenied(ask(trainer, unknown, topic), 404);
        }
        assertThat(mockMvc.perform(question(link, "{\"topic\":\"" + topic + "\"}")).andReturn().getResponse().getStatus())
            .isEqualTo(401);
        verifyNoInteractions(pt);
    }

    // ---------------------------------------------------------------- 다음 주 PT

    @ParameterizedTest
    @CsvSource({
        "2026-12-28T00:00,2026-12-28,2027-01-04", "2026-12-30T12:00,2026-12-28,2027-01-04",
        "2027-01-03T23:59,2026-12-28,2027-01-04", "2027-01-04T00:00,2027-01-04,2027-01-11"})
    void koreanWeeksStartOnMonday(String now, String thisMonday, LocalDate nextMonday) throws Exception {
        setClock(service, now);

        JsonNode next = body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200);
        assertRange(next, nextMonday.toString(), nextMonday.plusDays(6).toString());
        verify(pt).list(link, nextMonday, nextMonday.plusDays(6));

        JsonNode current = body(ask(trainer, link, Topic.ENERGY_DEFICIT), 200);
        assertRange(current, thisMonday, now.substring(0, 10));
    }

    @Test
    void confirmedAndPendingAppointmentsAreCountedSeparately() throws Exception {
        when(pt.list(link, MONDAY, SUNDAY)).thenReturn(List.of(
            slot(link, SUNDAY, Status.PENDING), slot(link, MONDAY, Status.CONFIRMED), slot(link, MONDAY, Status.CONFIRMED),
            slot(link, MONDAY.plusDays(1), Status.DECLINED), slot(link, MONDAY.plusDays(2), Status.CANCELLED)));

        JsonNode answer = body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200);

        assertThat(answer.get("topic").asText()).isEqualTo("PT_NEXT_WEEK");
        assertThat(answer.get("source").asText()).contains("PT 캘린더");
        assertThat(answer.get("available").asBoolean()).isTrue();
        assertThat(answer.get("confirmed").asInt()).isEqualTo(2);
        assertThat(answer.get("pending").asInt()).isEqualTo(1);
        assertThat(texts(answer.get("dates"))).containsExactly("2027-01-04", "2027-01-10");
        assertThat(answer.get("evidenceDays").asInt()).isEqualTo(2);
        assertNulls(answer, "deficitKcal", "reason");
    }

    /** 캘린더가 "예약 없음"을 확인해 준 0 과, 확인하지 못한 것은 다르다. */
    @Test
    void anEmptyCalendarIsZeroButAMissingOrFailingOneIsUnavailable() throws Exception {
        when(pt.list(anyString(), any(), any())).thenReturn(List.of());
        JsonNode empty = body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200);
        assertThat(empty.get("available").asBoolean()).isTrue();
        assertThat(empty.get("confirmed").asInt(-1)).isZero();
        assertThat(empty.get("pending").asInt(-1)).isZero();

        when(pt.list(anyString(), any(), any())).thenThrow(new IllegalStateException(SECRET));
        MockHttpServletResponse failed = ask(trainer, link, Topic.PT_NEXT_WEEK);
        assertUnavailable(body(failed, 200));
        assertThat(text(failed)).doesNotContain("SECRET");

        assertUnavailable(json.valueToTree(service(shares).answer(trainer, link, "PT_NEXT_WEEK")));
        assertUnavailable(json.valueToTree(service(shares, pt, pt).answer(trainer, link, "PT_NEXT_WEEK")));
    }

    static Stream<List<PtSummary>> untrustedCalendars() {
        String own = "OWN";
        return Stream.of(null,
            Arrays.asList(slot(own, MONDAY, Status.CONFIRMED), null),
            List.of(slot(own, MONDAY, Status.CONFIRMED), slot(UUID.randomUUID().toString(), MONDAY, Status.CONFIRMED)),
            List.of(slot(own, MONDAY.minusDays(1), Status.CONFIRMED)),
            List.of(slot(own, SUNDAY.plusDays(1), Status.PENDING)),
            List.of(slot(own, null, Status.CONFIRMED)),
            List.of(slot(own, MONDAY, null)));
    }

    /** 다른 연결, 기간 밖, 빈 값이 하나라도 섞이면 나머지도 믿지 않는다. */
    @ParameterizedTest
    @MethodSource("untrustedCalendars")
    void aCalendarAnswerThatDoesNotMatchTheQuestionIsNotUsed(List<PtSummary> rows) throws Exception {
        when(pt.list(anyString(), any(), any())).thenReturn(rows == null ? null : rows.stream()
            .map(row -> row == null || !"OWN".equals(row.linkId()) ? row : slot(link, row.date(), row.status())).toList());
        assertUnavailable(body(ask(trainer, link, Topic.PT_NEXT_WEEK), 200));
    }

    // ---------------------------------------------------------------- 에너지 적자

    @Test
    void partialFoodSharesNeverBecomeAnEnergyDeficit() throws Exception {
        share(member, link, "DIET", diet(member, "2026-12-28"));
        share(member, link, "DIET", diet(member, "2026-12-29"));
        share(member, link, "WORKOUT", workout(member, "2026-12-28", 5));

        MockHttpServletResponse response = ask(trainer, link, Topic.ENERGY_DEFICIT);
        JsonNode answer = body(response, 200);

        assertUnavailable(answer);
        assertThat(answer.get("topic").asText()).isEqualTo("ENERGY_DEFICIT");
        assertThat(answer.get("source").asText()).contains("총소모 추정치");
        assertRange(answer, "2026-12-28", "2026-12-30");
        assertThat(text(response)).doesNotContain("SECRET", "777");
    }

    /** 실제 앱에는 근거를 읽는 구현이 없다. 요청에 숫자를 적어 보내도 근거가 되지 않는다. */
    @Test
    void theAppHasNoEnergySourceAndIgnoresNumbersSentByTheCaller() throws Exception {
        assertThat(energyReaders.getIfAvailable()).isNull();

        JsonNode answer = body(call(trainer, question(link, "{\"topic\":\"ENERGY_DEFICIT\",\"intakeKcal\":1800,"
            + "\"totalExpenditureKcal\":2300,\"evidence\":[{\"kind\":\"COMPLETE_DAILY_INTAKE\",\"date\":\"2026-12-28\","
            + "\"kcal\":1800}]}")), 200);

        assertUnavailable(answer);
        assertThat(answer).isEqualTo(body(ask(trainer, link, Topic.ENERGY_DEFICIT), 200));
        // 근거를 읽는 통로가 생기기 전의 답과 글자까지 같다.
        assertThat(answer).isEqualTo(json.valueToTree(new CoachInsight(Topic.ENERGY_DEFICIT, "2026-12-28", "2026-12-30",
            "공유된 하루 전체 섭취량과 총소모 추정치", false, 0, List.of(), null, null, null,
            "하루 전체 섭취량과 총소모 추정치가 함께 공유된 날이 없어 계산할 수 없어요."
                + " 목표 칼로리나 일부 식단으로 추정하지 않아요.")));
        assertThat(answer).isEqualTo(energy());
    }

    /** 양수는 적자, 음수는 초과 섭취다. 0 과 먹지 않은 날도 근거가 있으면 답이다. */
    @ParameterizedTest
    @CsvSource({"1800,2300,2000,2100,600", "2600,2200,2100,2000,-500", "2000,2300,2300,2000,0", "0,2000,1500,1500,2000"})
    void completeSharedDaysAreSubtracted(int mondayIntake, int mondayTotal, int tuesdayIntake, int tuesdayTotal,
                                         int deficit) {
        List<Evidence> rows = join(day(grant(), LAST_MONDAY, mondayIntake, mondayTotal),
            day(grant(), TUESDAY, tuesdayIntake, tuesdayTotal));

        JsonNode answer = energy((current, from, to) -> rows);

        assertThat(answer.get("available").asBoolean()).isTrue();
        assertThat(answer.get("deficitKcal").isInt()).isTrue();
        assertThat(answer.get("deficitKcal").asInt()).isEqualTo(deficit);
        assertThat(answer.get("evidenceDays").asInt()).isEqualTo(2);
        assertThat(texts(answer.get("dates"))).containsExactly("2026-12-28", "2026-12-29");
        assertThat(answer.get("topic").asText()).isEqualTo("ENERGY_DEFICIT");
        assertThat(answer.get("source").asText()).contains("공유된", "총소모 추정치");
        assertRange(answer, "2026-12-28", "2026-12-30");
        assertNulls(answer, "confirmed", "pending", "reason");
        // 하루치 원본 값이나 식별자를 담은 필드가 없다.
        assertThat(answer.size()).isEqualTo(11);
        assertThat(answer.toString()).doesNotContain(rows.getFirst().shareId(), member, trainer, link);
    }

    @Test
    void aDayWithOnlyOneHalfIsLeftOutAndTheSameRowIsCountedOnce() {
        List<Evidence> monday = day(grant(), LAST_MONDAY, 1800, 2300);
        List<Evidence> tuesday = day(grant(), TUESDAY, 1000, 2300);

        for (Evidence half : tuesday) {
            JsonNode answer = energy((current, from, to) -> join(monday, monday, List.of(half)));
            assertThat(texts(answer.get("dates"))).containsExactly("2026-12-28");
            assertThat(answer.get("evidenceDays").asInt()).isEqualTo(1);
            assertThat(answer.get("deficitKcal").asInt()).isEqualTo(500);
        }
        // 서로 다른 날의 반쪽끼리는 짝이 아니다.
        assertThat(energy((current, from, to) -> List.of(monday.getFirst(), tuesday.getLast()))).isEqualTo(energy());
        assertThat(energy((current, from, to) -> List.of())).isEqualTo(energy());
    }

    /** 화요일 23:59 에 승인한 값은 화요일 전체일 수 없다. 날짜가 바뀌었다고 하루 전체가 되지 않는다. */
    @Test
    void aHalfApprovedBeforeItsDayEndedIsNotAWholeDay() {
        List<Evidence> monday = day(grant(), LAST_MONDAY, 1800, 2300);
        List<Evidence> tuesday = day(grant(), TUESDAY, 1000, 2300);
        Evidence earlyIntake = evidence(grant(), Kind.COMPLETE_DAILY_INTAKE, TUESDAY, 800, "2026-12-29T23:59",
            "2027-01-28T23:59");
        Evidence earlyTotal = evidence(grant(), Kind.TOTAL_EXPENDITURE_ESTIMATE, TUESDAY, 2300, "2026-12-29T23:59",
            "2027-01-28T23:59");

        for (List<Evidence> rows : List.of(join(monday, List.of(earlyIntake, tuesday.getLast())),
            join(monday, List.of(tuesday.getFirst(), earlyTotal)))) {
            JsonNode answer = energy((current, from, to) -> rows);
            assertThat(texts(answer.get("dates"))).containsExactly("2026-12-28");
            assertThat(answer.get("deficitKcal").asInt()).isEqualTo(500);
        }
        // 그날이 끝난 뒤 다시 승인했으면 그 값만 쓴다.
        assertThat(energy((current, from, to) -> join(monday, List.of(earlyIntake), tuesday)).get("deficitKcal").asInt())
            .isEqualTo(1800);
    }

    /** 자정은 KST 다. 오늘은 아직 끝나지 않아 하루 전체일 수 없으므로 어제까지만 묻고, 기간 표시는 오늘까지다. */
    @ParameterizedTest
    @CsvSource({"2026-12-29T00:00,2026-12-28,2026-12-28", "2027-01-01T00:00,2026-12-28,2026-12-31",
        "2027-01-03T23:59,2026-12-28,2027-01-02", "2027-01-05T00:00,2027-01-04,2027-01-04"})
    void onlyFinishedKoreanDaysOfThisWeekAreAsked(String now, LocalDate monday, LocalDate lastFullDay) {
        List<LocalDate> week = monday.datesUntil(lastFullDay.plusDays(1)).toList();
        List<Evidence> rows = week.stream().flatMap(date -> day(grant(), date, 1800, 2000).stream()).toList();
        EnergyEvidenceReader reader = mock(EnergyEvidenceReader.class);
        when(reader.read(grant(), monday, lastFullDay)).thenReturn(rows);
        CoachInquiryService asked = energyService(reader);
        setClock(asked, now);

        CoachInsight answer = asked.answer(trainer, link, "ENERGY_DEFICIT");

        assertThat(answer.dates()).isEqualTo(week.stream().map(LocalDate::toString).toList());
        assertThat(answer.evidenceDays()).isEqualTo(week.size());
        assertThat(answer.deficitKcal()).isEqualTo(200 * week.size());
        assertRange(json.valueToTree(answer), monday.toString(), now.substring(0, 10));
    }

    /** 물어보지 않았으므로 "공유된 날이 없다"고 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"2027-01-04T00:00", "2027-01-04T23:59"})
    void onMondayNoDayOfTheWeekHasFinished(String now) {
        EnergyEvidenceReader reader = mock(EnergyEvidenceReader.class);
        CoachInquiryService asked = energyService(reader);
        setClock(asked, now);

        JsonNode answer = json.valueToTree(asked.answer(trainer, link, "ENERGY_DEFICIT"));

        assertUnavailable(answer);
        assertRange(answer, "2027-01-04", "2027-01-04");
        assertThat(answer.get("reason").asText()).contains("끝난 날").doesNotContain("공유");
        verifyNoInteractions(reader);
    }

    /** 믿을 수 없는 근거가 하나라도 섞이면 멀쩡한 월요일도 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"OTHER_LINK", "OTHER_TRAINER", "OTHER_MEMBER", "OLD_TRAINER_EPOCH", "OLD_MEMBER_EPOCH",
        "OLD_SENSITIVE_EPOCH", "LAST_WEEK", "TODAY", "EXPIRED", "NOT_YET_APPROVED", "CONFLICTING_INTAKE",
        "SAME_INTAKE_SHARED_TWICE", "OVERFLOW", "NULL_ROW"})
    void oneUntrustedRowMakesTheWholeAnswerUnavailable(String flaw) {
        Grant ok = grant();
        String other = UUID.randomUUID().toString();
        List<Evidence> monday = day(ok, LAST_MONDAY, 1800, 2300);
        assertThat(energy((current, from, to) -> monday).get("deficitKcal").asInt()).isEqualTo(500);

        List<Evidence> flawed = switch (flaw) {
            case "OTHER_LINK" -> day(new Grant(other, ok.trainerId(), ok.memberId(), ok.trainerEpoch(),
                ok.memberEpoch(), ok.sensitiveEpoch()), TUESDAY, 1800, 2300);
            case "OTHER_TRAINER" -> day(new Grant(link, other, ok.memberId(), ok.trainerEpoch(), ok.memberEpoch(),
                ok.sensitiveEpoch()), TUESDAY, 1800, 2300);
            case "OTHER_MEMBER" -> day(new Grant(link, ok.trainerId(), other, ok.trainerEpoch(), ok.memberEpoch(),
                ok.sensitiveEpoch()), TUESDAY, 1800, 2300);
            case "OLD_TRAINER_EPOCH" -> day(new Grant(link, ok.trainerId(), ok.memberId(), ok.trainerEpoch() - 1,
                ok.memberEpoch(), ok.sensitiveEpoch()), TUESDAY, 1800, 2300);
            case "OLD_MEMBER_EPOCH" -> day(new Grant(link, ok.trainerId(), ok.memberId(), ok.trainerEpoch(),
                ok.memberEpoch() - 1, ok.sensitiveEpoch()), TUESDAY, 1800, 2300);
            case "OLD_SENSITIVE_EPOCH" -> day(new Grant(link, ok.trainerId(), ok.memberId(), ok.trainerEpoch(),
                ok.memberEpoch(), ok.sensitiveEpoch() - 1), TUESDAY, 1800, 2300);
            case "LAST_WEEK" -> day(ok, LAST_MONDAY.minusDays(1), 1800, 2300);
            case "TODAY" -> List.of(
                evidence(ok, Kind.COMPLETE_DAILY_INTAKE, TUESDAY.plusDays(1), 800, "2026-12-30T11:00", "2027-01-29T11:00"),
                evidence(ok, Kind.TOTAL_EXPENDITURE_ESTIMATE, TUESDAY.plusDays(1), 2300, "2026-12-30T11:00",
                    "2027-01-29T11:00"));
            // 시계는 12-30T12:00 이다. 끝나는 시각은 포함하지 않는다.
            case "EXPIRED" -> List.of(evidence(ok, Kind.COMPLETE_DAILY_INTAKE, TUESDAY, 1800, "2026-12-30T00:00",
                "2026-12-30T12:00"));
            case "NOT_YET_APPROVED" -> List.of(evidence(ok, Kind.COMPLETE_DAILY_INTAKE, TUESDAY, 1800,
                "2026-12-30T12:01", "2027-01-29T12:01"));
            case "CONFLICTING_INTAKE" -> day(ok, LAST_MONDAY, 1700, 2300).subList(0, 1);
            case "SAME_INTAKE_SHARED_TWICE" -> day(ok, LAST_MONDAY, 1800, 2300).subList(0, 1);
            case "OVERFLOW" -> day(ok, TUESDAY, 0, Integer.MAX_VALUE);
            default -> Arrays.asList((Evidence) null);
        };
        // 믿을 수 없는 근거가 앞에 와도 뒤에 와도 같다.
        for (List<Evidence> rows : List.of(join(monday, flawed), join(flawed, monday))) {
            assertUnreadable(energy((current, from, to) -> rows));
        }
    }

    @Test
    void aFailedOrAmbiguousEnergySourceIsUnavailableWithoutItsMessage() {
        List<Evidence> rows = day(grant(), LAST_MONDAY, 1800, 2300);
        EnergyEvidenceReader good = (current, from, to) -> rows;
        assertThat(energy(good).get("available").asBoolean()).isTrue();

        assertUnreadable(energy(good, good));
        for (EnergyEvidenceReader broken : List.<EnergyEvidenceReader>of(
            (current, from, to) -> null,
            (current, from, to) -> {
                throw new IllegalStateException(SECRET);
            },
            (current, from, to) -> join(rows, day(current, TUESDAY, -1, 2300)),
            (current, from, to) -> join(rows, day(current, TUESDAY, 1800, 0)),
            (current, from, to) -> join(rows, List.of(new Evidence(null, current, Kind.COMPLETE_DAILY_INTAKE, TUESDAY,
                1800, rows.getFirst().approvedAt(), rows.getFirst().expiresAt()))))) {
            assertUnreadable(energy(broken));
        }
    }

    /** 거절은 "공유한 자료가 없다"가 아니다. 처음 읽을 때든 다시 확인할 때든 같은 404 이고 이유를 알리지 않는다. */
    @Test
    void aDenialByTheEnergySourceIsTheSameGeneric404() {
        List<Evidence> rows = day(grant(), LAST_MONDAY, 1800, 2300);
        EnergyEvidenceReader first = mock(EnergyEvidenceReader.class);
        when(first.read(any(), any(), any())).thenThrow(new BusinessException(ErrorCode.ACCESS_DENIED));
        EnergyEvidenceReader recheck = mock(EnergyEvidenceReader.class);
        when(recheck.read(any(), any(), any())).thenReturn(rows)
            .thenThrow(new BusinessException(ErrorCode.ACCESS_DENIED));
        // 회원은 트레이너가 아니므로 실제 역할 확인이 거절한다.
        EnergyEvidenceReader byRole = (current, from, to) -> {
            access.requireTrainer(member);
            return rows;
        };

        for (EnergyEvidenceReader denying : List.of(first, recheck, byRole)) {
            assertThatThrownBy(() -> energyService(denying).answer(trainer, link, "ENERGY_DEFICIT"))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        }
    }

    /** 화요일 총소모 공유를 읽은 직후에 멈췄다. 이번에는 답하지 않고, 다음 질문은 남은 날만 센다. */
    @Test
    void evidenceStoppedWhileItIsBeingReadIsNotAnswered() {
        List<Evidence> rows = new ArrayList<>(
            join(day(grant(), LAST_MONDAY, 1800, 2300), day(grant(), TUESDAY, 1000, 2300)));
        Evidence stopped = rows.getLast();
        CoachInquiryService asked = energyService((current, from, to) -> {
            List<Evidence> read = List.copyOf(rows);
            rows.remove(stopped);
            return read;
        });

        assertUnreadable(json.valueToTree(asked.answer(trainer, link, "ENERGY_DEFICIT")));

        CoachInsight next = asked.answer(trainer, link, "ENERGY_DEFICIT");
        assertThat(next.dates()).containsExactly("2026-12-28");
        assertThat(next.deficitKcal()).isEqualTo(500);
    }

    /** 다시 확인하는 사이 어긋나는 값이 더 공유됐거나, 같은 값을 돌려줬지만 볼 수 있는 기한이 지났다. */
    @Test
    void evidenceContradictedOrExpiredByTheRecheckIsNotAnswered() {
        List<Evidence> rows = day(grant(), LAST_MONDAY, 1800, 2300);
        EnergyEvidenceReader contradicted = mock(EnergyEvidenceReader.class);
        when(contradicted.read(any(), any(), any())).thenReturn(rows)
            .thenReturn(join(rows, day(grant(), LAST_MONDAY, 1700, 2300).subList(0, 1)));
        assertUnreadable(energy(contradicted));

        List<Evidence> ending = List.of(rows.getFirst(), evidence(grant(), Kind.TOTAL_EXPENDITURE_ESTIMATE, LAST_MONDAY,
            2300, "2026-12-29T00:00", "2026-12-30T12:01"));
        EnergyEvidenceReader slow = mock(EnergyEvidenceReader.class);
        CoachInquiryService asked = energyService(slow);
        when(slow.read(any(), any(), any())).thenReturn(ending).thenAnswer(call -> {
            setClock(asked, "2026-12-30T12:01");
            return ending;
        });
        assertUnreadable(json.valueToTree(asked.answer(trainer, link, "ENERGY_DEFICIT")));
    }

    /** 근거를 읽는 쪽이 끝난 권한을 놓치고 같은 값을 계속 돌려줘도, 답하기 직전의 확인이 거절한다. */
    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SENSITIVE_WITHDRAWN", "SENSITIVE_RENEWED", "TRAINER_DEMOTED"})
    void accessLostWhileReadingEnergyEvidenceRefusesTheWholeAnswer(String change) {
        List<Evidence> rows = day(grant(), LAST_MONDAY, 1800, 2300);
        assertThat(energy((current, from, to) -> rows).get("available").asBoolean()).isTrue();
        EnergyEvidenceReader stale = mock(EnergyEvidenceReader.class);
        when(stale.read(any(), any(), any())).thenReturn(rows).thenAnswer(call -> {
            meanwhile(() -> loseAccess(change));
            return rows;
        });

        assertThatThrownBy(() -> energyService(stale).answer(trainer, link, "ENERGY_DEFICIT"))
            .isInstanceOf(change.equals("TRAINER_DEMOTED") ? AccountAccessException.class : BusinessException.class);
        verify(stale, times(2)).read(any(), any(), any());
    }

    @Test
    void energyEvidenceIsReadOnlyAfterAuthorizationAndNewConsentRevivesNothing() throws Exception {
        List<Evidence> old = day(grant(), LAST_MONDAY, 1800, 2300);
        EnergyEvidenceReader reader = mock(EnergyEvidenceReader.class);
        when(reader.read(any(), any(), any())).thenReturn(old);
        CoachInquiryService asked = energyService(reader);

        String stranger = trainer();
        assertThatThrownBy(() -> asked.answer(stranger, link, "ENERGY_DEFICIT")).isInstanceOf(BusinessException.class);
        body(call(member, delete(CONSENTS + "SENSITIVE")), 200);
        assertThatThrownBy(() -> asked.answer(trainer, link, "ENERGY_DEFICIT")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(reader);

        agree(member, ConsentPurpose.SENSITIVE);
        assertUnavailable(json.valueToTree(asked.answer(trainer, link, "ENERGY_DEFICIT")));

        // 새 동의로 다시 공유한 것만 근거가 된다.
        List<Evidence> again = day(grant(), LAST_MONDAY, 1800, 2300);
        assertThat(energy((current, from, to) -> again).get("deficitKcal").asInt()).isEqualTo(500);
    }

    /** 공유 조회는 끝난 공유를 정리하며 DB 에 쓴다. 이 질문은 그 경로를 부르지 않아 아무것도 바꾸지 않는다. */
    @Test
    void askingAboutEnergyDoesNotReadOrEndShares() throws Exception {
        String expired = share(member, link, "DIET", diet(member, "2026-12-28"));
        jdbc.update("UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?",
            LocalDateTime.of(2020, 1, 1, 0, 0), expired);
        List<Evidence> rows = day(grant(), LAST_MONDAY, 1800, 2300);
        TrainerShareService untouched = mock(TrainerShareService.class);
        EnergyEvidenceReader reader = (current, from, to) -> rows;

        CoachInsight answer = service(untouched, beans(PtScheduleReader.class), beans(EnergyEvidenceReader.class, reader))
            .answer(trainer, link, "ENERGY_DEFICIT");

        assertThat(answer.deficitKcal()).isEqualTo(500);
        verifyNoInteractions(untouched);
        body(ask(trainer, link, Topic.ENERGY_DEFICIT), 200);
        assertThat(endReason(expired)).isNull();
        // 같은 공유를 운동 질문으로 조회하면 끝난다. 위의 확인이 헛돌지 않았다는 증거다.
        body(ask(trainer, link, Topic.WORKOUT_DATES), 200);
        assertThat(endReason(expired)).isEqualTo("EXPIRED");
    }

    // ---------------------------------------------------------------- 요청과 플래그

    @ParameterizedTest
    @ValueSource(strings = {"{\"topic\":\"SECRET-질문\"}", "{\"topic\":\"workout_dates\"}", "{\"topic\":0}",
        "{\"topic\":null}", "{\"question\":\"SECRET-질문\"}", "{", ""})
    void onlyTheThreeTopicsAreAcceptedAndInputIsNeverEchoed(String body) throws Exception {
        MockHttpServletResponse response = call(trainer, question(link, body));
        assertDenied(response, 400);
        verifyNoInteractions(pt);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void isNotRegisteredUnlessBothFlagsAreOn(boolean trainerEnabled, boolean helpEnabled) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CoachInquiryController.class, CoachInquiryService.class);
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachInquiryController.class));
        runner.withPropertyValues("fit.trainer.enabled=" + trainerEnabled, "fit.trainer.help.enabled=" + helpEnabled)
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CoachInquiryController.class)
                .doesNotHaveBean(CoachInquiryService.class));
    }

    // ---------------------------------------------------------------- 확인

    private static void assertUnavailable(JsonNode answer) {
        assertThat(answer.get("available").asBoolean(true)).isFalse();
        assertThat(answer.get("evidenceDays").asInt(-1)).isZero();
        assertThat(answer.get("dates")).isEmpty();
        assertThat(answer.get("reason").asText()).isNotBlank();
        assertNulls(answer, "confirmed", "pending", "deficitKcal");
    }

    private static void assertNulls(JsonNode answer, String... fields) {
        for (String field : fields) {
            assertThat(answer.get(field).isNull()).as(field).isTrue();
        }
    }

    private static void assertRange(JsonNode answer, String from, String to) {
        assertThat(answer.get("from").asText()).isEqualTo(from);
        assertThat(answer.get("to").asText()).isEqualTo(to);
    }

    /** 거절에는 근거나 받은 값이 섞이지 않고, 저장되지도 않는다. */
    private static void assertDenied(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(text(response)).doesNotContain("SECRET", "2026-12-05", "available");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
    }

    private List<String> sharedDates(String linkId) throws Exception {
        return texts(body(ask(trainer, linkId, Topic.WORKOUT_DATES), 200).get("dates"));
    }

    // ---------------------------------------------------------------- 끼어들기

    private interface Action {
        void run() throws Exception;
    }

    /** 다른 요청이 먼저 커밋한 것처럼 별도 스레드에서 끝까지 실행한다. */
    private static void meanwhile(Action action) throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> {
                action.run();
                return null;
            }).get(10, TimeUnit.SECONDS);
        }
    }

    /** shareId 를 읽은 직후에 action 이 커밋되는 공유 서비스. 나머지는 실제 서비스가 답한다. */
    private TrainerShareService racing(String shareId, Action action) {
        TrainerShareService racing = mock(TrainerShareService.class, delegatesTo(shares));
        doAnswer(call -> {
            Object detail = shares.receivedOne(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            if (shareId.equals(call.getArgument(2))) meanwhile(action);
            return detail;
        }).when(racing).receivedOne(anyString(), anyString(), anyString());
        return racing;
    }

    private void loseAccess(String change) throws Exception {
        switch (change) {
            case "DISCONNECTED" -> disconnect(link);
            case "SENSITIVE_WITHDRAWN" -> body(call(member, delete(CONSENTS + "SENSITIVE")), 200);
            case "SENSITIVE_RENEWED" -> {
                body(call(member, delete(CONSENTS + "SENSITIVE")), 200);
                agree(member, ConsentPurpose.SENSITIVE);
            }
            default -> account(trainer, "MEMBER", "ACTIVE");
        }
    }

    private CoachInquiryService service(TrainerShareService shareService, PtScheduleReader... readers) {
        return service(shareService, beans(PtScheduleReader.class, readers), beans(EnergyEvidenceReader.class));
    }

    private CoachInquiryService service(TrainerShareService shareService, ObjectProvider<PtScheduleReader> ptReaders,
                                        ObjectProvider<EnergyEvidenceReader> energy) {
        CoachInquiryService built = new CoachInquiryService(access, links, consent, shareService, ptReaders, energy);
        setClock(built, "2026-12-30T12:00");
        return built;
    }

    @SafeVarargs
    private static <T> ObjectProvider<T> beans(Class<T> type, T... readers) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        for (int i = 0; i < readers.length; i++) beans.addBean("reader" + i, readers[i]);
        return beans.getBeanProvider(type);
    }

    // ---------------------------------------------------------------- 에너지 근거 대역

    private CoachInquiryService energyService(EnergyEvidenceReader... readers) {
        return service(shares, beans(PtScheduleReader.class), beans(EnergyEvidenceReader.class, readers));
    }

    private JsonNode energy(EnergyEvidenceReader... readers) {
        return json.valueToTree(energyService(readers).answer(trainer, link, "ENERGY_DEFICIT"));
    }

    /** 확인하지 못한 것을 "공유된 날이 없다"고 답하지 않고, 원인도 내보내지 않는다. */
    private void assertUnreadable(JsonNode answer) {
        assertUnavailable(answer);
        assertThat(answer.get("reason").asText()).contains("확인할 수 없어").doesNotContain("SECRET", "날이 없어");
    }

    /** 지금의 실제 연결과 동의로 승인했다면 저장됐을 값. */
    private Grant grant() {
        return new Grant(link, trainer, member, access.epoch(trainer), access.epoch(member),
            consent.sensitiveEpoch(member).orElseThrow());
    }

    /** 그날이 끝나자마자 30일 동안 공유한 섭취와 총소모. 순서도 섭취, 총소모다. */
    private static List<Evidence> day(Grant grant, LocalDate date, int intake, int total) {
        String approvedAt = date.plusDays(1) + "T00:00";
        String expiresAt = date.plusDays(31) + "T00:00";
        return List.of(evidence(grant, Kind.COMPLETE_DAILY_INTAKE, date, intake, approvedAt, expiresAt),
            evidence(grant, Kind.TOTAL_EXPENDITURE_ESTIMATE, date, total, approvedAt, expiresAt));
    }

    private static Evidence evidence(Grant grant, Kind kind, LocalDate date, int kcal, String approvedAt,
                                     String expiresAt) {
        return new Evidence(UUID.randomUUID().toString(), grant, kind, date, kcal,
            LocalDateTime.parse(approvedAt).atZone(KST).toInstant(),
            LocalDateTime.parse(expiresAt).atZone(KST).toInstant());
    }

    @SafeVarargs
    private static List<Evidence> join(List<Evidence>... parts) {
        List<Evidence> all = new ArrayList<>();
        for (List<Evidence> part : parts) all.addAll(part);
        return all;
    }

    private String endReason(String shareId) {
        return jdbc.queryForObject("SELECT end_reason FROM trainer_shares WHERE share_id = ?", String.class, shareId);
    }

    /** 시계의 시간대는 일부러 UTC 다. 서비스가 KST 로 바꿔야 한다. */
    private static void setClock(CoachInquiryService target, String koreanTime) {
        ReflectionTestUtils.setField(target, "clock",
            Clock.fixed(LocalDateTime.parse(koreanTime).atZone(KST).toInstant(), ZoneOffset.UTC));
    }

    private static PtSummary slot(String linkId, LocalDate date, Status status) {
        return new PtSummary(linkId, date, status);
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, nickname, userId);
        return userId;
    }

    private String trainer() {
        String userId = user("TRAINER", "코치");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        return userId;
    }

    private String member(String nickname) throws Exception {
        String userId = user("MEMBER", nickname);
        agree(userId, ConsentPurpose.SERVICE);
        agree(userId, ConsentPurpose.SENSITIVE);
        return userId;
    }

    /** 정지·강등·복구는 모두 epoch 를 올린다. */
    private void account(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private void agree(String userId, ConsentPurpose purpose) throws Exception {
        body(call(userId, put(CONSENTS + purpose).contentType(MediaType.APPLICATION_JSON)
            .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version()))), 200);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainerId, String memberId) throws Exception {
        String code = body(call(trainerId, post("/api/trainer/members/code")), 200).path("code").asText();
        String applicationId = body(call(memberId, post("/api/trainer/members/applications")
            .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"%s\"}".formatted(code))), 200)
            .path("applicationId").asText();
        return body(call(trainerId, post("/api/trainer/members/{id}/approve", applicationId)), 200)
            .path("linkId").asText();
    }

    private void disconnect(String linkId) throws Exception {
        assertThat(call(member, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(204);
    }

    private String workout(String userId, String date, int reps) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, userId, LocalDate.parse(date), SECRET, SECRET);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
                + " VALUES (?, ?, 1, '47', ?, 1, 'working', 70.00, ?, 90, ?)",
            UUID.randomUUID().toString(), id, SECRET, reps, SECRET);
        return id;
    }

    private String diet(String userId, String date) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', ?, 777, 'manual')", id, userId, LocalDate.parse(date), SECRET);
        return id;
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인. */
    private String share(String memberId, String linkId, String type, String itemId) throws Exception {
        String consentPath = SHARES + "/links/" + linkId + "/consent";
        String notice = body(call(memberId, get(consentPath)), 200).path("noticeVersion").asText();
        body(call(memberId, put(consentPath).contentType(MediaType.APPLICATION_JSON)
            .content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice))), 200);
        String target = "\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\"".formatted(linkId, type, itemId);
        String hash = body(call(memberId, post(SHARES + "/preview").contentType(MediaType.APPLICATION_JSON)
            .content("{" + target + "}")), 200).path("previewHash").asText();
        return body(call(memberId, post(SHARES).contentType(MediaType.APPLICATION_JSON).content("{" + target
            + ",\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(hash, notice))), 200)
            .path("shareId").asText();
    }

    // ---------------------------------------------------------------- 요청

    private static MockHttpServletRequestBuilder question(String linkId, String body) {
        return post(java.net.URI.create("/api/trainer/help/links/" + linkId + "/insights"))
            .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletResponse ask(String userId, String linkId, Topic topic) throws Exception {
        return call(userId, question(linkId, "{\"topic\":\"" + topic + "\"}"));
    }

    /** 매번 새 토큰을 쓴다. 옛 토큰이 막힌 것을 연결이 막힌 것으로 착각하지 않기 위해서다. */
    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new java.util.ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
