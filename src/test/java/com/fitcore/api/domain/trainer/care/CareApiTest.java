package com.fitcore.api.domain.trainer.care;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrantService;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 승인, 연결, 동의, 공유, 샌드박스, PT 는 모두 실제 빈과 H2 를 쓰고, 공유와 허락은 회원이 쓰는 서비스를 거쳐 만든다. 시계는
 * KST 2026-12-30(수) 12:00 으로 고정한다. 모두 합성 자료다.
 * <br>H2 는 MariaDB 의 콜레이션 차이를 재현하지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    // 정리 작업이 닫은 것을 조회가 막은 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CareApiTest.OWNER_SUBJECT})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CareApiTest {
    static final String OWNER_SUBJECT = "synthetic-care-owner";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String CARE = "/api/trainer/care";
    private static final String SECRET = "SECRET-무릎통증";
    private static final String BENCH = "30";
    private static final String DUMBBELL_PRESS = "76";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private CareService care;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @Autowired
    private SecurityUtils securityUtils;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private MembershipService memberships;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private CoachMetricGrantService grants;
    @Autowired
    private PtAppointmentService calendar;
    @Autowired
    private PtSessionService sessions;

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong ledger = new AtomicLong();
    private String trainer;
    private Linked first;

    private record Linked(String member, String link) {
    }

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(care, "clock", clock("2026-12-30T12:00"));
        trainer = user("TRAINER", "코치");
        first = join("김하나");
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(care, "clock", Clock.system(KST));
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 모양과 값

    /** 응답 전체를 비교한다. 필드가 하나라도 늘거나 줄면 실패한다. */
    @Test
    void theAnswersCarryExactlyWhatWasSharedAndNothingElse() throws Exception {
        String before = shareWorkout(first, "2026-12-10", set(1, BENCH, "warmup", "40", 8), set(1, BENCH, "working", "70.00", 5));
        String latest = shareWorkout(first, "2026-12-29", set(1, BENCH, "warmup", "40", 8), set(1, BENCH, "working", "72.5", 5),
            set(1, BENCH, "failure", "70", 6), set(2, DUMBBELL_PRESS, "working", "14", 10),
            set(3, "custom-1", SECRET, null, 12));
        String breakfast = shareMeal(first, "2026-12-30", "breakfast", "그릭요거트와 바나나", 302, "20");
        String lunch = shareMeal(first, "2026-12-30", "lunch", "닭가슴살 비빔밥", 612, "42.0");
        String apple = shareMeal(first, "2026-12-28", "야식 " + SECRET, "사과", 104, null);
        body(first, """
            [{"measuredAt":"2026-12-28","bodyWeightKg":70.90,"skeletalMuscleMassKg":31.5,"bodyFatPct":20.6,
              "note":"%s","photoUrl":"https://private.test/x"},
             {"measuredAt":"2026-12-02","bodyWeightKg":72.0}]""".formatted(SECRET));
        targets(first, 1800, "110.0");
        allow(first, true, true);
        event(first, "GRANT", 5, 0, null, null);
        event(first, "COMPLETED", 1, 1, lesson(first, "2026-12-20", "10:00", "11:00", "CONFIRMED"), null);
        lesson(first, "2026-12-30", "09:00", "10:00", "CONFIRMED");
        lesson(first, "2027-01-02", "18:30", "19:20", "PENDING");
        lesson(first, "2026-12-31", "10:00", "11:00", "CONFIRMED");
        // 공유하지 않은 기록.
        workout(first.member(), "2026-12-30", set(1, BENCH, "working", "120", 5));
        meal(first.member(), "2026-12-30", "dinner", SECRET, 999, "99");

        String member = """
            {"linkId":"%s","name":"김하나","sharing":true,"bodyAllowed":true,"targetsAllowed":true,"attention":["PENDING_PT"],
             "lastWorkoutDate":"2026-12-29","lastDietDate":"2026-12-30","workouts7d":1,"dietDays7d":2,
             "pt":{"remaining":4,"completed":1,
              "nextConfirmed":{"date":"2026-12-31","startTime":"10:00","endTime":"11:00","status":"CONFIRMED"},
              "nextPending":{"date":"2027-01-02","startTime":"18:30","endTime":"19:20","status":"PENDING"},"pendingCount":1,
              "today":[{"date":"2026-12-30","startTime":"09:00","endTime":"10:00","status":"CONFIRMED"}]}}
            """.formatted(first.link());
        JsonNode list = ok(get(CARE));
        assertThat(list).isEqualTo(json.readTree("{\"today\":\"2026-12-30\",\"members\":[" + member + "]}"));
        JsonNode detail = ok(get(CARE + "/" + first.link()));
        assertThat(detail).isEqualTo(json.readTree("""
            {"today":"2026-12-30","days":28,"member":%s,
             "workouts":[
              {"date":"2026-12-29","shareId":"%s","durationMinutes":45,"exercises":[
               {"name":"바벨 벤치프레스","unit":"kg","sets":[{"kg":40,"reps":8,"kind":"warmup"},
                 {"kg":72.5,"reps":5,"kind":"working"},{"kg":70,"reps":6,"kind":"failure"}],
                "previousDate":"2026-12-10","previousSets":[{"kg":40,"reps":8,"kind":"warmup"},
                 {"kg":70,"reps":5,"kind":"working"}],"comparison":"EXACT"},
               {"name":"덤벨 숄더 프레스","unit":"kg","sets":[{"kg":14,"reps":10,"kind":"working"}],
                "previousDate":null,"previousSets":[],"comparison":"UNKNOWN"},
               {"name":"직접 입력한 운동","unit":null,"sets":[{"kg":null,"reps":12,"kind":"working"}],
                "previousDate":null,"previousSets":[],"comparison":"UNKNOWN"}]},
              {"date":"2026-12-10","shareId":"%s","durationMinutes":45,"exercises":[
               {"name":"바벨 벤치프레스","unit":"kg","sets":[{"kg":40,"reps":8,"kind":"warmup"},
                 {"kg":70,"reps":5,"kind":"working"}],"previousDate":null,"previousSets":[],"comparison":"UNKNOWN"}]}],
             "dietDays":[
              {"date":"2026-12-30","kcal":914,"proteinG":62,"items":[
               {"shareId":"%s","meal":"breakfast","name":"그릭요거트와 바나나","kcal":302,"proteinG":20},
               {"shareId":"%s","meal":"lunch","name":"닭가슴살 비빔밥","kcal":612,"proteinG":42}]},
              {"date":"2026-12-28","kcal":104,"proteinG":null,"items":[
               {"shareId":"%s","meal":null,"name":"사과","kcal":104,"proteinG":null}]}],
             "body":[{"date":"2026-12-28","weightKg":70.9,"bodyFatPct":20.6,"muscleKg":31.5}],
             "targets":{"kcal":1800,"proteinG":110}}
            """.formatted(member, latest, before, breakfast, lunch, apple)));
        for (JsonNode answer : List.of(list, detail)) {
            assertThat(answer.toString()).doesNotContain("SECRET", trainer, first.member(), "private.test", "@");
        }
        login(trainer);
        assertThat(care.list().toString() + care.detail(first.link(), 28)).isEqualTo("[redacted][redacted]");
    }

    /** 기록이 있지만 공유하지 않은 회원과 아무 기록도 없는 회원은 이름과 연결 ID 말고는 똑같이 보인다. */
    @Test
    void aMemberWhoSharesNothingLooksTheSameWhetherOrNotRecordsExist() throws Exception {
        workout(first.member(), "2026-12-29", set(1, BENCH, "working", "80", 5));
        meal(first.member(), "2026-12-29", "lunch", SECRET, 700, "40");
        body(first, "[{\"measuredAt\":\"2026-12-28\",\"bodyWeightKg\":70}]");
        targets(first, 2000, "100");
        Linked empty = join("박두리");

        String hidden = """
            {"linkId":"%s","name":"%s","sharing":false,"bodyAllowed":false,"targetsAllowed":false,"attention":[],
             "lastWorkoutDate":null,"lastDietDate":null,"workouts7d":null,"dietDays7d":null,
             "pt":{"remaining":null,"completed":0,"nextConfirmed":null,"nextPending":null,"pendingCount":0,"today":[]}}""";
        for (Linked each : List.of(first, empty)) {
            JsonNode member = json.readTree(hidden.formatted(each.link(), each == first ? "김하나" : "박두리"));
            assertThat(listed(each)).isEqualTo(member);
            JsonNode detail = detail(each, 90);
            assertThat(detail.path("member")).isEqualTo(member);
            assertThat(detail.path("targets").isNull()).isTrue();
            for (String field : List.of("workouts", "dietDays", "body")) assertThat(detail.path(field)).as(field).isEmpty();
        }
        assertThat(ok(get(CARE)).path("members")).hasSize(2);
    }

    /** 동의만 하고 공유한 것이 없는 상태는 공유하지 않는 것과 다르다. 허락했지만 저장한 값이 없는 것도 마찬가지다. */
    @Test
    void permissionWithoutRecordsIsNotTheSameAsNoPermission() throws Exception {
        grantSharing(first);
        allow(first, true, true);
        JsonNode member = listed(first);
        assertThat(member.path("sharing").asBoolean()).isTrue();
        assertThat(member.path("workouts7d")).isEqualTo(json.readTree("0"));
        assertThat(member.path("dietDays7d")).isEqualTo(json.readTree("0"));
        assertThat(member.path("lastWorkoutDate").isNull()).isTrue();
        assertThat(texts(member.path("attention"))).containsExactly("NO_SHARED_WORKOUT_7D");
        JsonNode detail = detail(first, 28);
        assertThat(detail.path("body")).isEmpty();
        assertThat(detail.path("targets")).isEqualTo(json.readTree("{\"kcal\":null,\"proteinG\":null}"));
        assertThat(detail.path("member").path("bodyAllowed").asBoolean()).isTrue();
    }

    @Test
    void anUnsharedRecordNeverChangesAnAnswer() throws Exception {
        shareWorkout(first, "2026-12-20", set(1, BENCH, "working", "70", 5));
        shareMeal(first, "2026-12-20", "lunch", "비빔밥", 600, "30");
        JsonNode list = ok(get(CARE));
        JsonNode detail = detail(first, 90);
        workout(first.member(), "2026-12-29", set(1, BENCH, "working", "120", 5));
        workout(first.member(), "2026-12-15", set(1, BENCH, "working", "60", 5));
        meal(first.member(), "2026-12-20", "lunch", SECRET, 100, "1");
        assertThat(ok(get(CARE))).isEqualTo(list);
        assertThat(detail(first, 90)).isEqualTo(detail);
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void onlyTheTrainerOfAnOpenLinkGetsAnAnswerAndRefusalsDoNotExplainThemselves() throws Exception {
        String stranger = user("TRAINER", "다른코치");
        Linked theirs = connect(stranger, member("남의회원"));
        Linked ended = join("끝난회원");
        disconnect(ended);
        String detail = CARE + "/" + first.link();

        for (String path : List.of(CARE, detail)) {
            assertThat(call(null, get(path)).getStatus()).isEqualTo(401);
            for (String userId : List.of(first.member(), user("ADMIN", "관리자"))) {
                assertStatus(call(userId, get(path)), 403);
            }
        }
        assertThat(texts(ok(get(CARE)).path("members"), "linkId")).containsExactly(first.link());

        List<String> refusals = new ArrayList<>();
        refusals.add(assertStatus(call(stranger, get(detail)), 404));
        for (String linkId : List.of(theirs.link(), ended.link(), UUID.randomUUID().toString(), first.link().toUpperCase(),
            first.member(), "x")) {
            refusals.add(assertStatus(call(trainer, get(CARE + "/{id}", linkId)), 404));
        }
        refusals.replaceAll(body -> body.replaceFirst("\"timestamp\":\"[^\"]*\"", ""));
        assertThat(refusals).allMatch(refusals.getFirst()::equals).noneMatch(body -> body.contains(first.link()));
        assertThat(ok(get(CARE)).toString()).doesNotContain("남의회원", "끝난회원");
    }

    @Test
    void theDemoLoginIsRefused() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
        assertDenied(care::list, ErrorCode.ACCESS_DENIED);
        assertDenied(() -> care.detail(first.link(), 28), ErrorCode.ACCESS_DENIED);
    }

    /** 합성 트레이너는 소유자의 지금 샌드박스 요청으로만 보고, 경계를 넘는 연결은 저장돼 있어도 나오지 않는다. */
    @Test
    void theSandboxTrainerSeesOnlyTheOwnersSyntheticMembers() {
        Linked real = join("실제회원");
        String owner = user("ADMIN", "소유자");
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", OWNER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            UUID.randomUUID().toString(), owner, OWNER_SUBJECT);
        sandbox(first.member(), owner, "MEMBER_1");

        login(trainer);
        assertThat(care.list().members()).extracting("name").containsExactly("실제회원");
        assertDenied(() -> care.detail(first.link(), 28), ErrorCode.NOT_FOUND);

        sandbox(trainer, owner, "TRAINER");
        login(trainer);
        assertDenied(care::list, ErrorCode.ACCESS_DENIED);
        login(new SandboxPrincipal(users.findById(trainer).orElseThrow(), UUID.randomUUID().toString()));
        assertDenied(care::list, ErrorCode.ACCESS_DENIED);

        login(new SandboxPrincipal(users.findById(trainer).orElseThrow(), owner));
        assertThat(care.list().members()).extracting("name").containsExactly("김하나");
        assertThat(care.detail(first.link(), 28).member().name()).isEqualTo("김하나");
        assertDenied(() -> care.detail(real.link(), 28), ErrorCode.NOT_FOUND);

        // 읽는 사이 소유자가 권한을 잃으면 이미 읽었어도 답하지 않는다.
        CareService losing = build(after("trainer_pt_appointments", () -> jdbc.update(
            "UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", "moved-" + UUID.randomUUID(), owner)));
        assertDenied(() -> losing.detail(first.link(), 28), ErrorCode.ACCESS_DENIED);
        assertDenied(care::list, ErrorCode.ACCESS_DENIED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SERVICE_WITHDRAWN", "SERVICE_RENEWED", "MEMBER_SUSPENDED", "MEMBER_RESTORED"})
    void aMemberWhoseAccessEndedIsGoneBeforeAndDuringTheReading(String change) {
        login(trainer);
        for (boolean whileReading : List.of(false, true)) {
            for (boolean detail : List.of(false, true)) {
                Linked leaving = join("떠난회원");
                shareWorkout(leaving, "2026-12-29", set(1, BENCH, "working", "70", 5));
                Runnable end = () -> revoke(leaving, change);
                if (!whileReading) end.run();
                CareService service = whileReading ? build(after("FROM workout_sets", end)) : care;
                if (detail) {
                    assertDenied(() -> service.detail(leaving.link(), 28), ErrorCode.NOT_FOUND);
                } else {
                    assertThat(service.list().members()).as(change + whileReading).extracting("linkId")
                        .containsExactly(first.link());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEMOTED", "SUSPENDED_AND_RESTORED"})
    void aTrainerWhoseAccessChangedWhileReadingGetsNothing(String change) {
        String role = change.equals("DEMOTED") ? "MEMBER" : "TRAINER";
        Class<? extends Exception> refused = role.equals("MEMBER") ? AccountAccessException.class : BusinessException.class;
        for (boolean detail : List.of(false, true)) {
            trainer = user("TRAINER", "코치");
            Linked linked = join("회원");
            login(trainer);
            CareService service = build(after("trainer_pt_session_events", () -> jdbc.update(
                "UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?", role, trainer)));
            assertThatThrownBy(() -> {
                if (detail) service.detail(linked.link(), 28);
                else service.list();
            }).isInstanceOf(refused);
        }
    }

    // ---------------------------------------------------------------- 공유와 동의

    /** 만료, 중지, 승인한 뒤 달라진 원본, 남의 기록은 쓰지 않는다. 읽기만 하므로 정리하지도 않는다. 공유 화면과 판단이 같다. */
    @ParameterizedTest
    @ValueSource(strings = {"NONE", "EXPIRED", "STOPPED", "SOURCE_CHANGED", "SOURCE_GONE", "OTHERS_RECORD", "OTHER_LINK"})
    void aShareThatIsNoLongerWhatTheMemberApprovedIsNotUsed(String change) throws Exception {
        String lift = shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "70", 5));
        String food = shareMeal(first, "2026-12-29", "lunch", "비빔밥", 600, "30");
        String keptLift = shareWorkout(first, "2026-12-15", set(1, BENCH, "working", "65", 5));
        String keptFood = shareMeal(first, "2026-12-15", "lunch", "국밥", 500, "25");
        String stranger = member("모르는회원");
        Linked other = join("다른연결");
        grantSharing(other);
        for (String share : List.of(lift, food)) {
            String item = "(SELECT item_id FROM trainer_shares WHERE share_id = ?)";
            switch (change) {
                case "NONE" -> { }
                case "EXPIRED" -> jdbc.update("UPDATE trainer_shares SET expires_at = '2026-01-01 00:00:00' WHERE share_id = ?",
                    share);
                case "STOPPED" -> shares.revoke(first.member(), share);
                case "SOURCE_CHANGED" -> {
                    jdbc.update("UPDATE workout_sets SET weight_kg = 71 WHERE workout_session_id = " + item, share);
                    jdbc.update("UPDATE diet_logs SET protein_g = 31 WHERE id = " + item, share);
                }
                case "SOURCE_GONE" -> {
                    jdbc.update("DELETE FROM workout_sets WHERE workout_session_id = " + item, share);
                    jdbc.update("UPDATE diet_logs SET is_deleted = 1 WHERE id = " + item, share);
                }
                case "OTHERS_RECORD" -> {
                    jdbc.update("UPDATE workout_sessions SET user_id = ? WHERE workout_session_id = " + item, stranger, share);
                    jdbc.update("UPDATE diet_logs SET user_id = ? WHERE id = " + item, stranger, share);
                }
                default -> jdbc.update("UPDATE trainer_shares SET link_id = ? WHERE share_id = ?", other.link(), share);
            }
        }
        var rows = jdbc.queryForList("SELECT * FROM trainer_shares ORDER BY share_id");
        boolean open = change.equals("NONE");

        JsonNode detail = detail(first, 90);

        assertThat(texts(detail.path("workouts"), "shareId"))
            .containsExactlyElementsOf(open ? List.of(lift, keptLift) : List.of(keptLift));
        List<String> foods = new ArrayList<>();
        detail.path("dietDays").forEach(day -> foods.addAll(texts(day.path("items"), "shareId")));
        assertThat(foods).containsExactlyElementsOf(open ? List.of(food, keptFood) : List.of(keptFood));
        assertThat(detail.path("member")).isEqualTo(listed(first));
        assertThat(detail.path("member").path("lastWorkoutDate").asText()).isEqualTo(open ? "2026-12-29" : "2026-12-15");
        assertThat(detail.path("member").path("lastDietDate").asText()).isEqualTo(open ? "2026-12-29" : "2026-12-15");
        assertThat(detail.path("member").path("workouts7d").asInt()).isEqualTo(open ? 1 : 0);
        assertThat(jdbc.queryForList("SELECT * FROM trainer_shares ORDER BY share_id")).isEqualTo(rows);
        // 공유 화면은 끝난 공유를 정리하며 읽으므로 마지막에 견준다.
        if (!change.equals("OTHER_LINK")) {
            List<String> shown = new ArrayList<>(texts(detail.path("workouts"), "shareId"));
            shown.addAll(foods);
            assertThat(shares.received(trainer, first.link())).extracting("shareId").containsExactlyInAnyOrderElementsOf(shown);
        }
    }

    @Test
    void aShareEndsAtItsExpiryInstant() throws Exception {
        String share = shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "70", 5));
        String expiry = "UPDATE trainer_shares SET expires_at = ? WHERE share_id = ?";
        jdbc.update(expiry, "2026-12-30 03:00:01", share);
        assertThat(detail(first, 7).path("workouts")).hasSize(1);
        jdbc.update(expiry, "2026-12-30 03:00:00", share);
        assertThat(detail(first, 7).path("workouts")).isEmpty();
        assertThat(listed(first).path("workouts7d").asInt()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SENSITIVE_WITHDRAWN", "SENSITIVE_RENEWED", "GENERATION_ONLY", "OLD_SENSITIVE_NOTICE",
        "SHARING_WITHDRAWN", "OLD_NOTICE", "OTHER_MEMBER", "OTHER_TRAINER", "OLD_TRAINER_EPOCH", "OLD_MEMBER_EPOCH"})
    void aBrokenSharingConsentHidesTheRecordsButNotThePt(String change) throws Exception {
        shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "70", 5));
        shareMeal(first, "2026-12-29", "lunch", "비빔밥", 600, "30");
        event(first, "GRANT", 1, 0, null, null);
        assertThat(listed(first).path("sharing").asBoolean()).isTrue();
        String consent = "UPDATE trainer_share_consents SET %s WHERE link_id = ?";
        switch (change) {
            case "SENSITIVE_WITHDRAWN" -> privacy.withdraw(first.member(), ConsentPurpose.SENSITIVE);
            case "SENSITIVE_RENEWED" -> renewSensitive(first);
            // 공유 동의를 끝내는 이벤트를 놓쳤더라도 세대로 막는다.
            case "GENERATION_ONLY" -> jdbc.update("UPDATE trainer_privacy_consents SET generation = generation + 1"
                + " WHERE user_id = ? AND purpose = 'SENSITIVE'", first.member());
            case "OLD_SENSITIVE_NOTICE" -> jdbc.update("UPDATE trainer_privacy_consents SET notice_version = 'old'"
                + " WHERE user_id = ? AND purpose = 'SENSITIVE'", first.member());
            case "SHARING_WITHDRAWN" -> shares.withdraw(first.member(), first.link());
            case "OLD_NOTICE" -> jdbc.update(consent.formatted("notice_version = 'old'"), first.link());
            case "OTHER_MEMBER" -> jdbc.update(consent.formatted("member_id = '" + member("모르는회원") + "'"), first.link());
            case "OTHER_TRAINER" -> jdbc.update(consent.formatted("trainer_id = '" + user("TRAINER", "남") + "'"), first.link());
            case "OLD_TRAINER_EPOCH" -> jdbc.update(consent.formatted("trainer_epoch = trainer_epoch + 1"), first.link());
            default -> jdbc.update(consent.formatted("member_epoch = member_epoch + 1"), first.link());
        }
        JsonNode detail = detail(first, 90);
        JsonNode member = detail.path("member");
        assertThat(member).isEqualTo(listed(first));
        assertThat(member.path("sharing").asBoolean()).isFalse();
        for (String field : List.of("lastWorkoutDate", "lastDietDate", "workouts7d", "dietDays7d")) {
            assertThat(member.path(field).isNull()).as(field).isTrue();
        }
        assertThat(detail.path("workouts")).isEmpty();
        assertThat(detail.path("dietDays")).isEmpty();
        // PT 는 건강정보가 아니므로 기록 공유와 무관하고, 공유하지 않는 회원에게 운동이 없다고 하지 않는다.
        assertThat(texts(member.path("attention"))).containsExactly("LOW_PT");
    }

    /** 연결은 그대로지만 기록을 읽는 사이 공유나 동의만 끝난 경우. */
    @ParameterizedTest
    @ValueSource(strings = {"SHARE_STOPPED", "SHARING_WITHDRAWN", "SHARING_RENEWED", "SENSITIVE_RENEWED"})
    void aShareEndedWhileReadingIsLeftOut(String change) {
        for (boolean detail : List.of(false, true)) {
            Linked linked = join("회원");
            String share = shareWorkout(linked, "2026-12-29", set(1, BENCH, "working", "70", 5));
            login(trainer);
            CareService service = build(after("FROM workout_sets", () -> {
                switch (change) {
                    case "SHARE_STOPPED" -> shares.revoke(linked.member(), share);
                    case "SHARING_WITHDRAWN" -> shares.withdraw(linked.member(), linked.link());
                    case "SHARING_RENEWED" -> {
                        shares.withdraw(linked.member(), linked.link());
                        grantSharing(linked);
                    }
                    default -> renewSensitive(linked);
                }
            }));
            CareContract.CareMember member;
            if (detail) {
                CareContract.CareDetail answer = service.detail(linked.link(), 28);
                assertThat(answer.workouts()).isEmpty();
                member = answer.member();
            } else {
                member = service.list().members().stream().filter(each -> each.linkId().equals(linked.link()))
                    .findFirst().orElseThrow();
            }
            assertThat(member.lastWorkoutDate()).isNull();
            assertThat(member.sharing()).isEqualTo(change.equals("SHARE_STOPPED"));
        }
    }

    // ---------------------------------------------------------------- 체성분과 영양 목표

    /**
     * 명단의 표시는 모아 읽어 판단하고 상세는 CoachMetricGrants 에 묻는다. 둘이 어긋나면 안 된다. 기록을 공유하지 않아도 이것만 켤 수
     * 있지만, 기록 제공 동의를 철회하면 함께 끝난다 (ShareStore).
     */
    @ParameterizedTest
    @CsvSource({"NEVER,false,false", "BODY,true,false", "TARGETS,false,true", "BOTH,true,true", "WITHOUT_SHARING,true,true",
        "OFF_AGAIN,false,false", "EXPIRED,false,false", "OLD_NOTICE,false,false", "OWNER_EPOCH,false,false",
        "SENSITIVE_WITHDRAWN,false,false", "SENSITIVE_RENEWED,false,false", "GENERATION_ONLY,false,false",
        "SHARING_WITHDRAWN,false,false"})
    void bodyAndTargetsFollowTheirOwnPermission(String change, boolean body, boolean targets) throws Exception {
        body(first, "[{\"measuredAt\":\"2026-12-28\",\"bodyWeightKg\":70}]");
        targets(first, 1800, "110");
        if (!change.equals("WITHOUT_SHARING")) grantSharing(first);
        String grant = "UPDATE trainer_coach_metric_grants SET %s WHERE link_id = ?";
        if (!change.equals("NEVER")) allow(first, !change.equals("TARGETS"), !change.equals("BODY"));
        switch (change) {
            case "OFF_AGAIN" -> grants.save(first.member(), first.link(), CareApprovals.METRIC_NOTICE, false, false);
            case "EXPIRED" -> jdbc.update(grant.formatted("granted_at = '2025-12-01 00:00:00',"
                + " expires_at = '2026-01-01 00:00:00'"), first.link());
            case "OLD_NOTICE" -> jdbc.update(grant.formatted("notice_version = 'old'"), first.link());
            case "OWNER_EPOCH" -> jdbc.update(grant.formatted("owner_epoch = 1"), first.link());
            case "SENSITIVE_WITHDRAWN" -> privacy.withdraw(first.member(), ConsentPurpose.SENSITIVE);
            case "SENSITIVE_RENEWED" -> renewSensitive(first);
            case "GENERATION_ONLY" -> jdbc.update("UPDATE trainer_privacy_consents SET generation = generation + 1"
                + " WHERE user_id = ? AND purpose = 'SENSITIVE'", first.member());
            case "SHARING_WITHDRAWN" -> shares.withdraw(first.member(), first.link());
            default -> { }
        }
        Grant lookup = grants.lookup(trainer, first.link());
        assertThat(List.of(lookup.bodyTrend(), lookup.nutritionTargets())).containsExactly(body, targets);
        JsonNode detail = detail(first, 28);
        for (JsonNode member : List.of(listed(first), detail.path("member"))) {
            assertThat(member.path("bodyAllowed").asBoolean()).isEqualTo(body);
            assertThat(member.path("targetsAllowed").asBoolean()).isEqualTo(targets);
        }
        assertThat(detail.path("body")).hasSize(body ? 1 : 0);
        assertThat(detail.path("targets").isNull()).isEqualTo(!targets);
    }

    /** 끈 것뿐 아니라, 읽는 사이 껐다가 다시 켠 것도 새 허락이라 이미 읽은 값은 내보내지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void metricsChangedWhileReadingAreNotReleased(boolean onAgain) {
        body(first, "[{\"measuredAt\":\"2026-12-28\",\"bodyWeightKg\":70}]");
        targets(first, 1800, "110");
        allow(first, true, true);
        login(trainer);
        CareContract.CareDetail answer = build(after("FROM nutrition_targets",
            () -> grants.save(first.member(), first.link(), CareApprovals.METRIC_NOTICE, onAgain, onAgain)))
            .detail(first.link(), 28);
        assertThat(answer.body()).isEmpty();
        assertThat(answer.targets()).isNull();
        assertThat(answer.member().bodyAllowed()).isFalse();
        assertThat(answer.member().targetsAllowed()).isFalse();
    }

    @Test
    void bodyKeepsOnlyDatedPlausibleValuesInsideTheWindow() throws Exception {
        allow(first, true, true);
        body(first, """
            [{"measuredAt":"2026-12-24","bodyWeightKg":70,"bodyFatPct":20},{"measuredAt":"2026-12-23","bodyWeightKg":99},
             {"measuredAt":"2026-12-30","bodyWeightKg":69.5,"skeletalMuscleMassKg":31},
             {"measuredAt":"2026-12-30","bodyWeightKg":69.50,"skeletalMuscleMassKg":32,"bodyFatPct":0.5},
             {"measuredAt":"2026-12-31","bodyWeightKg":68},{"measuredAt":"2026-12-27","bodyWeightKg":7000},
             {"measuredAt":"2026-12-26","bodyWeightKg":"70"},{"measuredAt":"어제","bodyWeightKg":70},{"bodyWeightKg":71},
             {"measuredAt":"2026-12-25","visceralFatLevel":9}]""");
        targets(first, 0, "5000");
        JsonNode detail = detail(first, 7);
        assertThat(detail.path("body")).isEqualTo(json.readTree("""
            [{"date":"2026-12-30","weightKg":69.5,"bodyFatPct":null,"muscleKg":null},
             {"date":"2026-12-24","weightKg":70,"bodyFatPct":20,"muscleKg":null}]"""));
        assertThat(detail.path("targets")).isEqualTo(json.readTree("{\"kcal\":null,\"proteinG\":null}"));
        assertThat(detail(first, 28).path("body")).hasSize(3);
    }

    /** 읽을 수 없는 것을 측정이 없는 것처럼 보이지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"{broken " + SECRET, "{\"note\":\"" + SECRET + "\"}"})
    void unreadableBodyRecordsAreNotReportedAsEmpty(String stored) throws Exception {
        allow(first, true, false);
        body(first, stored);
        JsonNode detail = detail(first, 28);
        assertThat(detail.path("member").path("bodyAllowed").asBoolean()).isFalse();
        assertThat(detail.path("body")).isEmpty();
        assertThat(detail.toString()).doesNotContain("SECRET");
    }

    // ---------------------------------------------------------------- 합계와 기간

    @Test
    void windowsIncludeTodayAndCountSharedWorkoutsAndDistinctDietDays() throws Exception {
        for (String date : List.of("2026-12-30", "2026-12-24", "2026-12-24", "2026-12-23", "2026-12-03", "2026-12-02",
            "2026-10-02", "2026-10-01", "2026-12-31")) {
            shareWorkout(first, date, set(1, BENCH, "working", "70", 5));
            shareMeal(first, date, "lunch", "비빔밥", 600, "30");
        }
        JsonNode member = listed(first);
        assertThat(member.path("workouts7d").asInt()).isEqualTo(3);
        assertThat(member.path("dietDays7d").asInt()).isEqualTo(2);
        assertThat(member.path("lastWorkoutDate").asText()).isEqualTo("2026-12-30");
        assertThat(texts(detail(first, 7).path("workouts"), "date"))
            .containsExactly("2026-12-30", "2026-12-24", "2026-12-24");
        assertThat(texts(detail(first, 28).path("dietDays"), "date"))
            .containsExactly("2026-12-30", "2026-12-24", "2026-12-23", "2026-12-03");
        assertThat(texts(detail(first, 90).path("workouts"), "date")).hasSize(7).last().isEqualTo("2026-10-02");
        assertThat(detail(first, 90).path("dietDays").path(1).path("kcal").asInt()).isEqualTo(1200);
    }

    /** 마지막 기록일은 보고 있는 기간보다 앞이어도 알려 준다. */
    @Test
    void theLastSharedDateMayBeOlderThanTheWindow() throws Exception {
        shareWorkout(first, "2026-11-01", set(1, BENCH, "working", "70", 5));
        JsonNode detail = detail(first, 7);
        assertThat(detail.path("workouts")).isEmpty();
        assertThat(detail.path("member").path("lastWorkoutDate").asText()).isEqualTo("2026-11-01");
        assertThat(texts(detail.path("member").path("attention"))).containsExactly("NO_SHARED_WORKOUT_7D");
    }

    @Test
    void aDayWithAnyUnknownProteinHasNoProteinTotalButZeroIsAValue() throws Exception {
        shareMeal(first, "2026-12-30", "snack", "사과", 104, null);
        shareMeal(first, "2026-12-30", "breakfast", "계란", 80, "6.5");
        shareMeal(first, "2026-12-29", "lunch", "탄산수", 0, "0");
        shareMeal(first, "2026-12-29", "dinner", "두부", 100, "10.5");
        JsonNode days = detail(first, 7).path("dietDays");
        assertThat(days.path(0).path("kcal").asInt()).isEqualTo(184);
        assertThat(days.path(0).path("proteinG").isNull()).isTrue();
        assertThat(texts(days.path(0).path("items"), "meal")).containsExactly("breakfast", "snack");
        assertThat(days.path(1).path("kcal").asInt()).isEqualTo(100);
        assertThat(days.path(1).path("proteinG").decimalValue()).isEqualByComparingTo("10.5");
        assertThat(days.path(1).path("items").path(0).path("proteinG").isNull()).isFalse();
    }

    // ---------------------------------------------------------------- 이전 기록과 비교

    /** 현재 기록은 늘 같고 앞의 기록만 바꾼다. "종목|세트종류|방식|무게|횟수" 를 ; 로 잇는다. */
    @ParameterizedTest
    @CsvSource({
        "30|working|weightReps|70|5,true",
        "30|working|weightReps|70|5;30|drop|weightReps|50|8,true",
        "30|failure|weightReps|70|5,true",
        // 준비 세트가 한쪽에만 있다.
        "30|warmup|weightReps|40|8;30|working|weightReps|70|5,false",
        "30|warmup|weightReps|40|8,false",
        // 무게나 횟수를 모르거나, 무게와 횟수로 적지 않았거나, 어떤 세트인지 알 수 없다.
        "30|working|weightReps||5,false",
        "30|working|weightReps|0|5,false",
        "30|working|weightReps|900|5,false",
        "30|working|weightReps|70|0,false",
        "30|working|timed|70|40,false",
        "30|assisted|weightReps|70|5,false",
        "30|working|weightReps|70|5;30|timed|weightReps|70|5,false",
        // 번호가 다르다. 이름이 같아도, 비슷한 변형이어도 다른 종목이다.
        "31|working|weightReps|70|5,false",
        "custom-1|working|weightReps|70|5,false"})
    void onlyTheSameCatalogIdWithTheSameMeaningOfKgIsCompared(String previous, boolean exact) throws Exception {
        shareWorkout(first, "2026-12-01", set(1, BENCH, "working", "60", 5));
        SetSpec[] sets = Arrays.stream(previous.split(";")).map(line -> line.split("\\|", -1))
            .map(part -> new SetSpec(1, part[0], "바벨 벤치프레스", part[1], part[2], part[3].isEmpty() ? null : part[3],
                Integer.parseInt(part[4]))).toArray(SetSpec[]::new);
        shareWorkout(first, "2026-12-20", sets);
        shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "72.5", 5));

        JsonNode exercise = detail(first, 7).path("workouts").path(0).path("exercises").path(0);

        // 번호가 다른 종목은 이 종목의 앞 기록이 아니므로 그 앞의 12월 1일과 견준다.
        boolean otherLift = !previous.startsWith("30|");
        assertThat(exercise.path("comparison").asText()).isEqualTo(exact || otherLift ? "EXACT" : "UNKNOWN");
        assertThat(exercise.path("previousDate").isNull()).isEqualTo(!exact && !otherLift);
        if (exact || otherLift) {
            assertThat(exercise.path("previousDate").asText()).isEqualTo(otherLift ? "2026-12-01" : "2026-12-20");
            assertThat(exercise.path("previousSets")).hasSize(otherLift ? 1 : sets.length);
        } else {
            assertThat(exercise.path("previousSets")).isEmpty();
        }
        assertThat(exercise.path("sets")).hasSize(1);
    }

    /** 바벨로만 하는 종목이 아니면 한 손 무게인지, 보조 중량인지, 어느 기구인지 알 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = {"34", "37", "40", "46", "47", "7", "72", DUMBBELL_PRESS, "custom-1", "999999"})
    void aLiftWithoutAKnownUnitAndEquipmentIsNeverCompared(String exerciseId) throws Exception {
        shareWorkout(first, "2026-12-20", set(1, exerciseId, "working", "20", 5));
        shareWorkout(first, "2026-12-29", set(1, exerciseId, "working", "22.5", 5));
        JsonNode exercise = detail(first, 28).path("workouts").path(0).path("exercises").path(0);
        assertThat(exercise.path("comparison").asText()).isEqualTo("UNKNOWN");
        assertThat(exercise.path("previousDate").isNull()).isTrue();
        assertThat(exercise.path("previousSets")).isEmpty();
        assertThat(exercise.path("sets").path(0).path("kg").decimalValue()).isEqualByComparingTo("22.5");
        assertThat(exercise.path("name").asText()).doesNotContain("SECRET");
    }

    /** 하루에 두 번 적은 종목은 어느 쪽과 견줄지 알 수 없다. 같은 날의 다른 기록은 앞 기록이 아니다. */
    @Test
    void aLiftRecordedTwiceInADayIsNotCompared() throws Exception {
        shareWorkout(first, "2026-12-10", set(1, BENCH, "working", "60", 5));
        shareWorkout(first, "2026-12-20", set(1, BENCH, "working", "70", 5), set(2, BENCH, "working", "50", 10));
        shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "72.5", 5));
        List<String> comparisons = new ArrayList<>();
        detail(first, 28).path("workouts").forEach(workout -> workout.path("exercises")
            .forEach(exercise -> comparisons.add(exercise.path("comparison").asText())));
        assertThat(comparisons).containsExactly("UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN");
    }

    /** 앞 기록의 공유가 끝나면 비교에서도 사라진다. */
    @Test
    void thePreviousSetsComeOnlyFromRecordsStillShared() throws Exception {
        String previous = shareWorkout(first, "2026-10-01", set(1, BENCH, "working", "61", 5));
        String latest = shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "72.5", 5));
        assertThat(detail(first, 7).path("workouts").path(0).path("exercises").path(0).path("previousDate").asText())
            .isEqualTo("2026-10-01");
        shares.revoke(first.member(), previous);
        // 남아 있어야 하는 두 ID 는 임의의 UUID 라 "61" 이 우연히 들어갈 수 있다. 그 둘만 가리고 나머지는 모두 본다.
        String answer = detail(first, 90).toString().replace(first.link(), "link").replace(latest, "latest");
        assertThat(answer).contains("UNKNOWN").doesNotContain("2026-10-01", "61", "EXACT", previous);
    }

    // ---------------------------------------------------------------- PT

    /** 정정한 등록과 수업을 섞어도 PT 수업 관리의 요약과 같다. */
    @Test
    void theBalanceMatchesTheSessionLedger() throws Exception {
        Linked none = join("미등록");
        Linked undone = join("등록취소");
        Linked over = join("초과");
        event(first, "GRANT", 10, 0, null, null);
        reverse(first, event(first, "GRANT", 99, 0, null, null), 99, 0, null);
        String lesson = lesson(first, "2026-12-20", "10:00", "11:00", "CONFIRMED");
        reverse(first, event(first, "COMPLETED", 1, 1, lesson, null), 1, 1, lesson);
        event(first, "NO_SHOW", 1, 0, lesson, null);
        event(first, "COMPLETED", 1, 1, lesson(first, "2026-12-21", "10:00", "11:00", "CONFIRMED"), null);
        event(first, "COMPLETED", 1, 0, lesson(first, "2026-12-22", "10:00", "11:00", "CONFIRMED"), null);
        event(none, "COMPLETED", 1, 0, lesson(none, "2026-12-22", "12:00", "13:00", "CONFIRMED"), null);
        reverse(undone, event(undone, "GRANT", 5, 0, null, null), 5, 0, null);
        event(over, "GRANT", 2, 0, null, null);
        for (int day = 1; day <= 2; day++) {
            event(over, "COMPLETED", 1, 1, lesson(over, "2026-12-0" + day, "10:00", "11:00", "CONFIRMED"), null);
        }
        List<String> found = new ArrayList<>();
        for (Linked each : List.of(first, none, undone, over)) {
            JsonNode member = listed(each);
            login(trainer);
            var summary = sessions.summary(each.link());
            assertThat(member.path("pt").path("remaining")).isEqualTo(json.valueToTree(
                summary.remaining() == null ? null : summary.remaining().intValue()));
            assertThat(member.path("pt").path("completed").asLong()).isEqualTo(summary.completed());
            found.add(member.path("pt").path("remaining") + "/" + member.path("pt").path("completed")
                + texts(member.path("attention")));
        }
        assertThat(found).containsExactly("9/2[]", "null/1[]", "null/0[]", "0/2[LOW_PT]");
    }

    @Test
    void confirmedAndPendingAreNeverMixedAndAStartedProposalIsNotWaiting() throws Exception {
        lesson(first, "2026-12-30", "18:00", "19:00", "PENDING");
        lesson(first, "2026-12-30", "11:30", "12:30", "CONFIRMED");
        lesson(first, "2026-12-30", "12:00", "12:50", "PENDING");
        lesson(first, "2026-12-30", "08:00", "09:00", "PENDING");
        lesson(first, "2026-12-30", "20:00", "21:00", "CANCELLED");
        lesson(first, "2026-12-31", "08:00", "09:00", "DECLINED");
        lesson(first, "2027-01-05", "10:00", "11:00", "CONFIRMED");
        lesson(first, "2027-01-04", "10:00", "11:00", "PENDING");
        lesson(first, "2026-12-29", "10:00", "11:00", "CONFIRMED");
        JsonNode pt = listed(first).path("pt");
        assertThat(pt.path("nextConfirmed").path("date").asText()).isEqualTo("2027-01-05");
        assertThat(pt.path("nextPending").path("startTime").asText()).isEqualTo("18:00");
        assertThat(pt.path("pendingCount").asInt()).isEqualTo(2);
        assertThat(texts(pt.path("today"), "startTime")).containsExactly("11:30", "18:00");
        assertThat(texts(pt.path("today"), "status")).containsExactly("CONFIRMED", "PENDING");
    }

    /** 연결의 회원과 다른 회원이 적힌 행은 세지 않는다. */
    @Test
    void aPtRowNamingSomeoneElseIsIgnored() throws Exception {
        event(first, "GRANT", 5, 0, null, null);
        lesson(first, "2026-12-31", "10:00", "11:00", "CONFIRMED");
        String stranger = member("모르는회원");
        jdbc.update("UPDATE trainer_pt_session_events SET member_id = ? WHERE link_id = ?", stranger, first.link());
        jdbc.update("UPDATE trainer_pt_appointments SET member_id = ? WHERE link_id = ?", stranger, first.link());
        JsonNode pt = listed(first).path("pt");
        assertThat(pt.path("remaining").isNull()).isTrue();
        assertThat(pt.path("nextConfirmed").isNull()).isTrue();
    }

    // ---------------------------------------------------------------- 입력, 플래그, 실패, 쿼리 수

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "8", "-7", "+7", "007", "28.0", "91", "365", "7,28", " 7", "SECRET"})
    void onlyThreeWindowsAreAccepted(String days) throws Exception {
        String refused = assertStatus(call(trainer, get(CARE + "/" + first.link()).param("days", days)), 400);
        assertThat(refused).doesNotContain("SECRET", first.link());
    }

    @Test
    void theDefaultWindowIsTwentyEightDays() throws Exception {
        assertThat(ok(get(CARE + "/" + first.link())).path("days").asInt()).isEqualTo(28);
        for (int days : List.of(7, 28, 90)) assertThat(detail(first, days).path("days").asInt()).isEqualTo(days);
    }

    /** 꺼진 기능은 0 이 아니라 모르는 값이고, 공유가 꺼지면 저장된 동의가 있어도 공유하지 않는 것과 같다. */
    @Test
    void aDisabledFeatureIsUnknownInsteadOfZero() {
        shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "70", 5));
        allow(first, true, true);
        event(first, "GRANT", 1, 0, null, null);
        lesson(first, "2026-12-30", "18:00", "19:00", "PENDING");
        login(trainer);
        NamedParameterJdbcTemplate reader = new NamedParameterJdbcTemplate(jdbc);

        var closed = build(reader, memberships, false, true, true).list().members().getFirst();
        assertThat(closed.sharing()).isFalse();
        assertThat(closed.bodyAllowed()).isFalse();
        assertThat(closed.targetsAllowed()).isFalse();
        assertThat(closed.workouts7d()).isNull();
        assertThat(closed.attention()).containsExactly("LOW_PT", "PENDING_PT");

        var uncounted = build(reader, memberships, true, true, false).list().members().getFirst();
        assertThat(uncounted.pt().remaining()).isNull();
        assertThat(uncounted.pt().completed()).isNull();
        assertThat(uncounted.pt().pendingCount()).isEqualTo(1);

        var noPt = build(reader, memberships, true, false, false).detail(first.link(), 28);
        assertThat(noPt.member().pt()).isEqualTo(new CareContract.CarePt(null, null, null, null, 0, List.of()));
        assertThat(noPt.member().attention()).isEmpty();
        assertThat(noPt.workouts()).hasSize(1);
    }

    /** 읽지 못한 것을 기록이 없는 것으로 보이지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"trainer_share_consents", "FROM trainer_shares", "FROM workout_sets", "FROM diet_logs",
        "trainer_pt_appointments", "trainer_pt_session_events"})
    void aFailedReadFailsTheWholeAnswer(String table) {
        shareWorkout(first, "2026-12-29", set(1, BENCH, "working", "70", 5));
        shareMeal(first, "2026-12-29", "lunch", "비빔밥", 600, "30");
        login(trainer);
        for (boolean detail : List.of(false, true)) {
            CareService service = build(after(table, () -> {
                throw new IllegalStateException("unavailable");
            }));
            assertThatThrownBy(() -> {
                if (detail) service.detail(first.link(), 28);
                else service.list();
            }).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void queriesDoNotGrowWithTheRosterOrTheRecords() {
        fill(first);
        List<Integer> one = queries();
        for (int i = 0; i < 4; i++) {
            fill(join("회원" + i));
            shareWorkout(first, "2026-12-1" + i, set(1, BENCH, "working", "70", 5));
        }
        assertThat(queries()).isEqualTo(one);
    }

    private void fill(Linked linked) {
        shareWorkout(linked, "2026-12-29", set(1, BENCH, "working", "70", 5));
        shareMeal(linked, "2026-12-29", "lunch", "비빔밥", 600, "30");
        allow(linked, true, true);
        event(linked, "GRANT", 5, 0, null, null);
        lesson(linked, "2026-12-31", "10:00", "11:00", "PENDING");
    }

    /** 명단과 상세에서 부른 쿼리 수. 명단 확인도 언제나 두 번이다. */
    private List<Integer> queries() {
        login(trainer);
        List<Integer> counts = new ArrayList<>();
        for (boolean detail : List.of(false, true)) {
            NamedParameterJdbcTemplate counted = spy(new NamedParameterJdbcTemplate(jdbc));
            MembershipService roster = mock(MembershipService.class, delegatesTo(memberships));
            CareService service = build(counted, roster, true, true, true);
            if (detail) service.detail(first.link(), 90);
            else service.list();
            counts.add(mockingDetails(counted).getInvocations().size());
            counts.add(mockingDetails(roster).getInvocations().size());
        }
        return counts;
    }

    @Test
    void isNotRegisteredWhileTheTrainerFeatureIsOff() {
        for (String enabled : List.of("false", "")) {
            new ApplicationContextRunner().withUserConfiguration(CareController.class, CareService.class)
                .withPropertyValues("fit.trainer.enabled=" + enabled)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CareController.class)
                    .doesNotHaveBean(CareService.class));
        }
    }

    // ---------------------------------------------------------------- 부르기

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = call(trainer, request);
        return json.readTree(assertStatus(response, 200));
    }

    private JsonNode detail(Linked linked, int days) throws Exception {
        return ok(get(CARE + "/" + linked.link()).param("days", Integer.toString(days)));
    }

    private JsonNode listed(Linked linked) throws Exception {
        return StreamSupport.stream(ok(get(CARE)).path("members").spliterator(), false)
            .filter(member -> member.path("linkId").asText().equals(linked.link())).findFirst().orElseThrow();
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        if (userId != null) {
            String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
                new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
            request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        }
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        return response;
    }

    /** 거절한 응답도 저장되면 안 된다. */
    private static String assertStatus(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        return response.getContentAsString();
    }

    private static List<String> texts(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asText).toList();
    }

    private static List<String> texts(JsonNode array, String field) {
        return StreamSupport.stream(array.spliterator(), false).map(node -> node.path(field).asText()).toList();
    }

    private static void assertDenied(Runnable question, ErrorCode code) {
        assertThatThrownBy(question::run).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    private CareService build(NamedParameterJdbcTemplate reader) {
        return build(reader, memberships, true, true, true);
    }

    private CareService build(NamedParameterJdbcTemplate reader, MembershipService roster, boolean sharing, boolean pt,
                              boolean counted) {
        CareQueries queries = new CareQueries(reader);
        CareService built = new CareService(securityUtils, access, roster, grants, queries,
            new CareApprovals(queries, sharing, true), new CareRecords(queries),
            new CareLessons(queries, pt ? provider(PtAppointmentService.class, calendar) : provider(PtAppointmentService.class),
                counted ? provider(PtSessionService.class, sessions) : provider(PtSessionService.class)),
            new CareMetrics(queries));
        ReflectionTestUtils.setField(built, "clock", clock("2026-12-30T12:00"));
        return built;
    }

    /** table 을 처음 읽은 직후에 action 이 커밋된다. */
    private NamedParameterJdbcTemplate after(String table, Runnable action) {
        boolean[] done = {false};
        return new NamedParameterJdbcTemplate(jdbc) {
            @Override
            public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
                List<T> rows = super.query(sql, params, mapper);
                if (!done[0] && sql.contains(table)) {
                    done[0] = true;
                    action.run();
                }
                return rows;
            }
        };
    }

    @SafeVarargs
    private static <T> ObjectProvider<T> provider(Class<T> type, T... beans) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        for (int i = 0; i < beans.length; i++) factory.addBean("bean" + i, beans[i]);
        return factory.getBeanProvider(type);
    }

    /** 시계의 시간대는 일부러 UTC 다. 서비스가 KST 로 바꿔야 한다. */
    private static Clock clock(String koreanTime) {
        return Clock.fixed(LocalDateTime.parse(koreanTime).atZone(KST).toInstant(), ZoneOffset.UTC);
    }

    // ---------------------------------------------------------------- 회원과 연결

    private void login(String userId) {
        login(new PrincipalDetails(users.findById(userId).orElseThrow()));
    }

    private static void login(PrincipalDetails principal) {
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, nickname, userId);
        return userId;
    }

    private String member(String nickname) {
        String userId = user("MEMBER", nickname);
        privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        privacy.grant(userId, ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        return userId;
    }

    private Linked join(String nickname) {
        return connect(trainer, member(nickname));
    }

    private Linked connect(String trainerId, String memberId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, active_marker,"
                + " created_at) VALUES (?, ?, ?, ?, ?, 1, '2026-10-01 00:00:00')",
            id, trainerId, memberId, access.epoch(trainerId), access.epoch(memberId));
        ApprovedLinkFixture.approve(jdbc, id);
        return new Linked(memberId, id);
    }

    private void disconnect(Linked linked) {
        jdbc.update("UPDATE trainer_links SET revoked_at = '2026-12-30 03:00:00', active_marker = NULL WHERE link_id = ?",
            linked.link());
    }

    private void sandbox(String userId, String owner, String persona) {
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?", owner, persona,
            userId);
    }

    private void renewSensitive(Linked linked) {
        privacy.withdraw(linked.member(), ConsentPurpose.SENSITIVE);
        privacy.grant(linked.member(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
    }

    private void revoke(Linked linked, String change) {
        switch (change) {
            case "DISCONNECTED" -> disconnect(linked);
            case "SERVICE_WITHDRAWN" -> privacy.withdraw(linked.member(), ConsentPurpose.SERVICE);
            case "SERVICE_RENEWED" -> {
                privacy.withdraw(linked.member(), ConsentPurpose.SERVICE);
                privacy.grant(linked.member(), ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
                privacy.grant(linked.member(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
            }
            default -> {
                // 정지와 복구는 모두 epoch 를 올린다.
                jdbc.update("UPDATE user_profiles SET status = 'BANNED', access_epoch = access_epoch + 1 WHERE user_id = ?",
                    linked.member());
                if (change.equals("MEMBER_RESTORED")) {
                    jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', access_epoch = access_epoch + 1"
                        + " WHERE user_id = ?", linked.member());
                }
            }
        }
    }

    // ---------------------------------------------------------------- PT

    private String lesson(Linked linked, String date, String start, String end, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id, appointment_date,"
                + " start_time, end_time, status, version, created_at, updated_at) SELECT ?, link_id, trainer_id, member_id,"
                + " ?, ?, ?, ?, 1, '2026-10-01 00:00:00', '2026-10-01 00:00:00' FROM trainer_links WHERE link_id = ?",
            id, LocalDate.parse(date), LocalTime.parse(start), LocalTime.parse(end), status, linked.link());
        return id;
    }

    private void reverse(Linked linked, String eventId, int quantity, int deducted, String lessonId) {
        event(linked, "REVERSAL", -quantity, -deducted, lessonId, eventId);
    }

    private String event(Linked linked, String kind, int quantity, int deducted, String lessonId, String reverses) {
        String id = UUID.randomUUID().toString();
        boolean lesson = lessonId != null && reverses == null;
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at, reverses_id,"
                + " reason, created_at) SELECT ?, link_id, ?, ?, member_id, trainer_id, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " '2026-12-01 00:00:00' FROM trainer_links WHERE link_id = ?",
            id, ledger.incrementAndGet(), UUID.randomUUID().toString(), kind, quantity, deducted, lessonId, lesson ? 1L : null,
            lesson ? LocalDateTime.of(2026, 12, 20, 2, 0) : null, reverses, reverses == null ? null : "ENTRY_ERROR",
            linked.link());
        return id;
    }

    // ---------------------------------------------------------------- 기록과 허락

    private record SetSpec(int order, String exerciseId, String name, String type, String mode, String weight, int reps) {
    }

    /** 저장된 이름은 자유 입력이라 답에 나오면 안 된다. */
    private static SetSpec set(int order, String exerciseId, String type, String weight, int reps) {
        return new SetSpec(order, exerciseId, SECRET, type, "weightReps", weight, reps);
    }

    private String workout(String memberId, String date, SetSpec... sets) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, memberId, LocalDate.parse(date), SECRET, SECRET);
        for (int i = 0; i < sets.length; i++) {
            jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                    + " exercise_name_snapshot, set_index, set_type, tracking_mode, weight_kg, reps, rest_sec, set_note)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 90, ?)", UUID.randomUUID().toString(), id, sets[i].order(),
                sets[i].exerciseId(), sets[i].name(), i + 1, sets[i].type(), sets[i].mode(),
                sets[i].weight() == null ? null : new BigDecimal(sets[i].weight()), sets[i].reps(), SECRET);
        }
        return id;
    }

    private String meal(String memberId, String date, String type, String name, int kcal, String protein) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, amount_g, amount_raw, kcal, protein_g,"
                + " carbs_g, fat_g, source) VALUES (?, ?, ?, ?, ?, 150.0, ?, ?, ?, 10.5, NULL, 'manual')", id, memberId,
            LocalDate.parse(date), type, name, SECRET, kcal, protein == null ? null : new BigDecimal(protein));
        return id;
    }

    private String shareWorkout(Linked linked, String date, SetSpec... sets) {
        return share(linked, ShareItemType.WORKOUT, workout(linked.member(), date, sets));
    }

    private String shareMeal(Linked linked, String date, String type, String name, int kcal, String protein) {
        return share(linked, ShareItemType.DIET, meal(linked.member(), date, type, name, kcal, protein));
    }

    private void grantSharing(Linked linked) {
        shares.grant(linked.member(), linked.link(),
            new ConsentRequest(shares.consent(linked.member(), linked.link()).noticeVersion(), true));
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인을 실제 서비스로 거친다. 기한만 고정한 시계보다 늦춘다. */
    private String share(Linked linked, ShareItemType type, String itemId) {
        grantSharing(linked);
        var preview = shares.preview(linked.member(), new PreviewRequest(linked.link(), type, itemId));
        String shareId = shares.create(linked.member(), new CreateRequest(linked.link(), type, itemId, preview.previewHash(),
            preview.noticeVersion(), true)).shareId();
        jdbc.update("UPDATE trainer_shares SET expires_at = '2099-01-01 00:00:00' WHERE share_id = ?", shareId);
        return shareId;
    }

    private void allow(Linked linked, boolean body, boolean targets) {
        grants.save(linked.member(), linked.link(), CareApprovals.METRIC_NOTICE, body, targets);
        jdbc.update("UPDATE trainer_coach_metric_grants SET expires_at = '2099-01-01 00:00:00' WHERE link_id = ?",
            linked.link());
    }

    private void body(Linked linked, String records) {
        jdbc.update("UPDATE user_profiles SET body_composition_snapshot = ? WHERE user_id = ?", records, linked.member());
    }

    private void targets(Linked linked, Integer kcal, String protein) {
        jdbc.update("INSERT INTO nutrition_targets (id, user_id, kcal_goal, protein_g_min) VALUES (?, ?, ?, ?)",
            UUID.randomUUID().toString(), linked.member(), kcal, new BigDecimal(protein));
    }
}
