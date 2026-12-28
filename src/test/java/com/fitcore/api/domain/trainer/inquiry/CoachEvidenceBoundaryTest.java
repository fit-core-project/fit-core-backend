package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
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
import com.fitcore.api.domain.trainer.account.TrainerAccess;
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

/**
 * 서로 어긋나거나 있을 수 없는 근거가 섞였을 때 숫자를 지어내지 않는지 본다. 공유는 실제 API 로 만들고, 어긋난 값은 실제 응답에서
 * 날짜만 바꿔 만든다. 설정은 CoachInquiryTest 와 같아 스프링 컨텍스트를 함께 쓴다. 시계는 KST 2026-12-30(수), 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoachEvidenceBoundaryTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String SHARES = "/api/trainer/shares";
    private static final LocalDate LAST_MONDAY = LocalDate.of(2026, 12, 28);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 29);
    private static final LocalDate NEXT_MONDAY = LocalDate.of(2027, 1, 4);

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
    @MockitoBean
    private PtScheduleReader pt;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        trainer = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        member = user("MEMBER");
        agree(ConsentPurpose.SERVICE);
        agree(ConsentPurpose.SENSITIVE);
        link = connect();
    }

    // ---------------------------------------------------------------- 운동한 날

    /** 목록은 12월 6일이라는데 내용은 지난달, 아직 오지 않은 날, 이번 달 다른 날이다. 어느 쪽이 맞는지 알 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-30", "2026-12-31", "2026-12-07"})
    void aDetailDatedDifferentlyFromItsListingMakesTheCountUnavailable(String detailDate) throws Exception {
        share(workout("2026-12-05"));
        String flawed = share(workout("2026-12-06"));
        assertThat(workouts(shares).dates()).containsExactly("2026-12-05", "2026-12-06");
        TrainerShareService conflicting = mock(TrainerShareService.class, delegatesTo(shares));
        doAnswer(call -> {
            var detail = shares.receivedOne(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return flawed.equals(call.getArgument(2))
                ? with(detail, "content", with(detail.content(), "date", detailDate)) : detail;
        }).when(conflicting).receivedOne(anyString(), anyString(), anyString());

        assertUnavailable(workouts(conflicting));
    }

    /** 끝나지 않은 공유라도 다시 확인할 때 날짜가 달라졌으면 먼저 읽은 날짜는 낡은 값이다. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-30", "2026-12-07"})
    void aListingRedatedDuringTheAnswerMakesTheCountUnavailable(String newDate) throws Exception {
        share(workout("2026-12-05"));
        String moved = share(workout("2026-12-06"));
        TrainerShareService changing = mock(TrainerShareService.class, delegatesTo(shares));
        AtomicInteger reads = new AtomicInteger();
        doAnswer(call -> {
            boolean recheck = reads.incrementAndGet() > 1;
            List<Object> rows = new ArrayList<>();
            for (var row : shares.received(call.getArgument(0), call.getArgument(1))) {
                rows.add(recheck && moved.equals(row.shareId()) ? with(row, "date", newDate) : row);
            }
            return rows;
        }).when(changing).received(anyString(), anyString());

        assertUnavailable(workouts(changing));
        assertThat(reads.get()).isEqualTo(2);
    }

    /** 대역 없이, 공유한 뒤 원본 날짜가 지난달로 바뀐 경우. 공유가 사본이든 원본을 다시 읽든 기간 밖의 날은 답이 아니다. */
    @Test
    void movingTheOriginalRecordOutOfTheMonthNeverPutsThatDateInTheAnswer() throws Exception {
        share(workout("2026-12-05"));
        String moved = workout("2026-12-06");
        share(moved);
        jdbc.update("UPDATE workout_sessions SET workout_date = ? WHERE workout_session_id = ?",
            LocalDate.of(2026, 11, 30), moved);

        assertThat(workouts(shares).dates()).allSatisfy(date -> assertThat(date).isBetween("2026-12-01", "2026-12-30"));
    }

    // ---------------------------------------------------------------- 다음 주 PT

    @Test
    void onlyCancelledOrDeclinedSessionsAreAConfirmedZeroWithoutDates() {
        when(pt.list(anyString(), any(), any())).thenReturn(List.of(
            new PtSummary(link, NEXT_MONDAY, Status.CANCELLED), new PtSummary(link, NEXT_MONDAY.plusDays(1), Status.DECLINED)));

        CoachInsight answer = ptNextWeek();

        assertThat(answer.available()).isTrue();
        assertThat(answer.confirmed()).isZero();
        assertThat(answer.pending()).isZero();
        assertThat(answer.dates()).isEmpty();
    }

    /** 셀 필요가 없는 취소 예약이라도 다른 연결이나 기간 밖의 것이면 질문과 다른 일정을 받은 것이다. */
    @Test
    void aCancelledSessionThatDoesNotMatchTheQuestionStillDiscreditsTheCalendar() {
        PtSummary sound = new PtSummary(link, NEXT_MONDAY, Status.CONFIRMED);
        for (PtSummary flawed : List.of(new PtSummary(UUID.randomUUID().toString(), NEXT_MONDAY, Status.CANCELLED),
            new PtSummary(link, NEXT_MONDAY.minusDays(1), Status.CANCELLED),
            new PtSummary(link, NEXT_MONDAY.plusDays(7), Status.DECLINED))) {
            when(pt.list(anyString(), any(), any())).thenReturn(List.of(sound, flawed));
            assertUnavailable(ptNextWeek());
        }
    }

    // ---------------------------------------------------------------- 에너지 적자

    /** 하루뿐이라 합계가 넘치지 않아도, 사람의 하루일 수 없는 값(단위 착오 등)은 빼지 않는다. 앞뒤의 멀쩡한 날도 답하지 않는다. */
    @ParameterizedTest
    @CsvSource({"0,2147483647", "1800,2300000", "1000000,2300", "1800,1"})
    void anImpossibleDailyAmountIsNeverSubtracted(int intake, int total) {
        List<Evidence> impossible = day(TUESDAY, intake, total);

        assertUnreadable(energy(impossible));
        assertUnreadable(energy(join(day(LAST_MONDAY, 1800, 2300), impossible)));
    }

    /** 드물지만 있을 수 있는 하루까지 막지 않는다. */
    @ParameterizedTest
    @CsvSource({"0,1200", "9000,10000", "12000,3000"})
    void anExtremeButPossibleDayIsStillAnswered(int intake, int total) {
        CoachInsight answer = energy(day(TUESDAY, intake, total));

        assertThat(answer.available()).isTrue();
        assertThat(answer.deficitKcal()).isEqualTo(total - intake);
        assertThat(answer.dates()).containsExactly("2026-12-29");
    }

    /** 하루가 끝나기 전에 승인해 어차피 세지 않을 값이라도, 남의 것이거나 기한이 어긋났으면 나머지도 믿지 않는다. */
    @Test
    void aPartialDayRowIsCheckedBeforeItIsSkipped() {
        List<Evidence> monday = day(LAST_MONDAY, 1800, 2300);
        Grant own = grant();
        Grant foreign = new Grant(UUID.randomUUID().toString(), own.trainerId(), own.memberId(), own.trainerEpoch(),
            own.memberEpoch(), own.sensitiveEpoch());
        // 새벽까지의 소모 300 은 하루 전체로는 있을 수 없지만 거짓은 아니다. 그 값만 빼고 월요일은 답한다.
        Evidence earlyTotal = evidence(own, Kind.TOTAL_EXPENDITURE_ESTIMATE, TUESDAY, 300, "2026-12-29T05:00",
            "2027-01-28T05:00");
        for (Evidence partial : List.of(intake(own, "2026-12-29T20:00", "2027-01-28T20:00"), earlyTotal)) {
            assertThat(energy(join(monday, List.of(partial))).deficitKcal()).isEqualTo(500);
        }

        for (Evidence flawed : List.of(intake(foreign, "2026-12-29T20:00", "2027-01-28T20:00"),
            intake(own, "2026-12-29T20:00", "2026-12-30T11:00"),
            intake(own, "2026-12-29T20:00", "2026-12-29T19:00"))) {
            assertUnreadable(energy(join(monday, List.of(flawed))));
        }
    }

    // ---------------------------------------------------------------- 확인

    private static void assertUnavailable(CoachInsight answer) {
        assertThat(answer.available()).as(answer.toString()).isFalse();
        assertThat(answer.evidenceDays()).isZero();
        assertThat(answer.dates()).isEmpty();
        assertThat(Arrays.asList(answer.confirmed(), answer.pending(), answer.deficitKcal())).containsOnlyNulls();
        assertThat(answer.reason()).isNotBlank();
    }

    /** "공유된 날이 없다"가 아니라 "확인할 수 없다"고 답해야 한다. */
    private static void assertUnreadable(CoachInsight answer) {
        assertUnavailable(answer);
        assertThat(answer.reason()).contains("확인할 수 없어").doesNotContain("날이 없어");
    }

    // ---------------------------------------------------------------- 질문

    private CoachInsight workouts(TrainerShareService shareService) {
        return service(shareService, beans(EnergyEvidenceReader.class)).answer(trainer, link, "WORKOUT_DATES");
    }

    private CoachInsight ptNextWeek() {
        return service(shares, beans(EnergyEvidenceReader.class)).answer(trainer, link, "PT_NEXT_WEEK");
    }

    private CoachInsight energy(List<Evidence> rows) {
        EnergyEvidenceReader reader = (current, from, to) -> rows;
        return service(shares, beans(EnergyEvidenceReader.class, reader)).answer(trainer, link, "ENERGY_DEFICIT");
    }

    private CoachInquiryService service(TrainerShareService shareService, ObjectProvider<EnergyEvidenceReader> energy) {
        CoachInquiryService built = new CoachInquiryService(access, links, consent, shareService,
            beans(PtScheduleReader.class, pt), energy);
        ReflectionTestUtils.setField(built, "clock",
            Clock.fixed(LocalDateTime.parse("2026-12-30T12:00").atZone(KST).toInstant(), ZoneOffset.UTC));
        return built;
    }

    @SafeVarargs
    private static <T> ObjectProvider<T> beans(Class<T> type, T... readers) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        for (int i = 0; i < readers.length; i++) beans.addBean("reader" + i, readers[i]);
        return beans.getBeanProvider(type);
    }

    /** 실제 응답 레코드에서 값 하나만 바꾼 사본. */
    private static Object with(Object original, String name, Object value) throws Exception {
        RecordComponent[] parts = original.getClass().getRecordComponents();
        assertThat(parts).extracting(RecordComponent::getName).contains(name);
        Object[] values = new Object[parts.length];
        for (int i = 0; i < parts.length; i++) {
            parts[i].getAccessor().setAccessible(true);
            values[i] = parts[i].getName().equals(name) ? value : parts[i].getAccessor().invoke(original);
        }
        Constructor<?> constructor = original.getClass().getDeclaredConstructor(
            Arrays.stream(parts).map(RecordComponent::getType).toArray(Class<?>[]::new));
        constructor.setAccessible(true);
        return constructor.newInstance(values);
    }

    // ---------------------------------------------------------------- 에너지 근거

    private Grant grant() {
        return new Grant(link, trainer, member, access.epoch(trainer), access.epoch(member),
            consent.sensitiveEpoch(member).orElseThrow());
    }

    /** 그날이 끝나자마자 30일 동안 공유한 섭취와 총소모. */
    private List<Evidence> day(LocalDate date, int intake, int total) {
        String approvedAt = date.plusDays(1) + "T00:00";
        String expiresAt = date.plusDays(31) + "T00:00";
        return List.of(evidence(grant(), Kind.COMPLETE_DAILY_INTAKE, date, intake, approvedAt, expiresAt),
            evidence(grant(), Kind.TOTAL_EXPENDITURE_ESTIMATE, date, total, approvedAt, expiresAt));
    }

    private static Evidence intake(Grant grant, String approvedAt, String expiresAt) {
        return evidence(grant, Kind.COMPLETE_DAILY_INTAKE, TUESDAY, 800, approvedAt, expiresAt);
    }

    private static Evidence evidence(Grant grant, Kind kind, LocalDate date, int kcal, String approvedAt,
                                     String expiresAt) {
        return new Evidence(UUID.randomUUID().toString(), grant, kind, date, kcal,
            LocalDateTime.parse(approvedAt).atZone(KST).toInstant(),
            LocalDateTime.parse(expiresAt).atZone(KST).toInstant());
    }

    private static List<Evidence> join(List<Evidence> first, List<Evidence> second) {
        List<Evidence> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, "합성", userId);
        return userId;
    }

    private void agree(ConsentPurpose purpose) throws Exception {
        ok(member, put("/api/trainer/privacy/consents/" + purpose)
            .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version())));
    }

    private String connect() throws Exception {
        String code = ok(trainer, post("/api/trainer/members/code")).path("code").asText();
        String applicationId = ok(member, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code))).path("applicationId").asText();
        return ok(trainer, post("/api/trainer/members/{id}/approve", applicationId)).path("linkId").asText();
    }

    private String workout(String date) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, '합성', 45, '합성')", id, member, LocalDate.parse(date));
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
                + " VALUES (?, ?, 1, '47', '합성', 1, 'working', 70.00, 5, 90, '합성')",
            UUID.randomUUID().toString(), id);
        return id;
    }

    private String share(String workoutId) throws Exception {
        String consentPath = SHARES + "/links/" + link + "/consent";
        String notice = ok(member, get(consentPath)).path("noticeVersion").asText();
        ok(member, put(consentPath).content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)));
        String target = "\"linkId\":\"%s\",\"itemType\":\"WORKOUT\",\"itemId\":\"%s\"".formatted(link, workoutId);
        String hash = ok(member, post(SHARES + "/preview").content("{" + target + "}")).path("previewHash").asText();
        return ok(member, post(SHARES).content("{" + target
            + ",\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(hash, notice)))
            .path("shareId").asText();
    }

    private JsonNode ok(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }
}
