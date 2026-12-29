package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 실제 빈, HTTP, H2 로 확인한다. 모두 합성 계정이다. 설정은 CoachHealthToolsAccessTest 와 같아 스프링 컨텍스트를 함께 쓴다.
 * 샌드박스는 OwnerSandboxMetricGrantTest 가 본다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoachMetricGrantsTest {
    private static final Grant NONE = new Grant(false, false, "");
    private static final String VERSION = "2026-12-29.1";
    private static final String SHARING = "/api/trainer/help/sharing/";
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String OFF = "{\"bodyTrend\":false,\"nutritionTargets\":false,\"version\":\"2026-12-29.1\","
        + "\"expiresAt\":null}";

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
    private CoachMetricGrantStore store;
    @Autowired
    private CoachMetricGrants grants;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private PlatformTransactionManager transactions;
    @MockitoBean
    private PtScheduleReader pt;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        trainer = trainer();
        member = member();
        link = connect(trainer, member);
    }

    // ---------------------------------------------------------------- 기본값과 저장

    /** 연결, 민감정보 동의, 트레이너별 공유 동의가 모두 있어도 켠 것으로 짐작하지 않는다. */
    @Test
    void everythingIsOffUntilTheMemberSavesIt() throws Exception {
        String shareConsent = "/api/trainer/shares/links/" + link + "/consent";
        String notice = ok(member, get(shareConsent)).path("noticeVersion").asText();
        ok(member, put(shareConsent).content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)));

        MockHttpServletResponse response = call(member, get(SHARING + link));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEqualTo(OFF);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(stored(link)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true", "true,true"})
    void eachItemIsGrantedOnItsOwnForThirtyDays(boolean bodyTrend, boolean nutritionTargets) throws Exception {
        Instant before = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        MockHttpServletResponse response = call(member, save(link, bodyTrend, nutritionTargets));
        Instant after = Instant.now();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        JsonNode saved = json.readTree(response.getContentAsByteArray());
        assertThat(saved.properties()).extracting(Map.Entry::getKey)
            .containsExactly("bodyTrend", "nutritionTargets", "version", "expiresAt");
        assertThat(saved.path("bodyTrend").booleanValue()).isEqualTo(bodyTrend);
        assertThat(saved.path("nutritionTargets").booleanValue()).isEqualTo(nutritionTargets);
        assertThat(saved.path("version").textValue()).isEqualTo(VERSION);
        assertThat(saved.path("expiresAt").textValue()).endsWith("Z");
        assertThat(Instant.parse(saved.path("expiresAt").textValue()))
            .isBetween(before.plus(30, ChronoUnit.DAYS), after.plus(30, ChronoUnit.DAYS));
        assertThat(ok(member, get(SHARING + link))).isEqualTo(saved);

        Grant grant = lookup();
        assertThat(grant.bodyTrend()).isEqualTo(bodyTrend);
        assertThat(grant.nutritionTargets()).isEqualTo(nutritionTargets);
        assertThat(grant.revision()).isNotBlank().doesNotContain(link, trainer, member);
        assertThat(saved.toString()).doesNotContain(grant.revision());
    }

    @Test
    void everySaveChangesTheRevisionAndEachItemCanBeWithdrawn() throws Exception {
        ok(member, save(link, true, true));
        Grant both = lookup();
        ok(member, save(link, true, true));
        Grant again = lookup();
        assertThat(again).isEqualTo(new Grant(true, true, again.revision()));
        ok(member, save(link, true, false));
        Grant one = lookup();
        assertThat(one).isEqualTo(new Grant(true, false, one.revision()));

        assertThat(call(member, save(link, false, false)).getContentAsString()).isEqualTo(OFF);
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(stored(link)).isZero();
        assertThat(call(member, save(link, false, false)).getContentAsString()).isEqualTo(OFF);

        ok(member, save(link, true, true));
        assertThat(List.of(both.revision(), again.revision(), one.revision(), lookup().revision()))
            .doesNotHaveDuplicates();
    }

    /** 기한은 읽어도 늘어나지 않고, 정확히 그 시각부터 꺼져 있다. */
    @Test
    void theGrantEndsAtItsExpiryAndOnlyANewSaveRestartsIt() throws Exception {
        JsonNode saved = ok(member, save(link, true, true));
        lookup();
        assertThat(ok(member, get(SHARING + link))).isEqualTo(saved);

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("UPDATE trainer_coach_metric_grants SET granted_at = ?, expires_at = ? WHERE link_id = ?",
            now.minusDays(30), now.plusMinutes(5), link);
        assertThat(lookup().bodyTrend()).isTrue();
        jdbc.update("UPDATE trainer_coach_metric_grants SET expires_at = ? WHERE link_id = ?", now, link);
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(call(member, get(SHARING + link)).getContentAsString()).isEqualTo(OFF);

        ok(member, save(link, true, false));
        assertThat(lookup().bodyTrend()).isTrue();
    }

    /** 문구가 바뀐 뒤에는 예전 문구로 한 허락을 쓰지 않는다. */
    @Test
    void aGrantForAnotherNoticeIsNotUsed() throws Exception {
        ok(member, save(link, true, true));
        jdbc.update("UPDATE trainer_coach_metric_grants SET notice_version = '2026-12-28.1' WHERE link_id = ?", link);
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(call(member, get(SHARING + link)).getContentAsString()).isEqualTo(OFF);
    }

    // ---------------------------------------------------------------- 엄격한 요청

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "true", "{}", "not json",
        "{\"bodyTrend\":true,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":true}",
        "{\"version\":\"2026-12-29.1\",\"nutritionTargets\":true}",
        "{\"version\":null,\"bodyTrend\":true,\"nutritionTargets\":true}",
        "{\"version\":20261229.1,\"bodyTrend\":true,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":null,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":\"true\",\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":1,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":true,\"nutritionTargets\":[true]}",
        "{\"version\":\"2026-12-29.1\",\"BodyTrend\":true,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":true,\"nutritionTargets\":true,\"photos\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":false,\"bodyTrend\":true,\"nutritionTargets\":true}",
        "{\"version\":\"2026-12-29.1\",\"bodyTrend\":true,\"nutritionTargets\":true} {}"})
    void anythingButTheThreeExplicitFieldsIsRefusedAndChangesNothing(String body) throws Exception {
        ok(member, save(link, true, false));
        Grant before = lookup();

        MockHttpServletResponse response = call(member, put(SHARING + link).content(body));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(lookup()).isEqualTo(before);
    }

    @Test
    void anOldNoticeAndAnotherContentTypeAreRefused() throws Exception {
        for (String version : List.of("", "2026-12-28.1", "2026-12-29.10", " 2026-12-29.1")) {
            MockHttpServletResponse response = call(member, put(SHARING + link).content(
                "{\"version\":\"%s\",\"bodyTrend\":true,\"nutritionTargets\":true}".formatted(version)));
            assertThat(response.getStatus()).as(version).isEqualTo(409);
            assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        }
        assertThat(perform(member, save(link, true, true).contentType(MediaType.TEXT_PLAIN)).getStatus()).isEqualTo(415);
        assertThat(stored(link)).isZero();
    }

    // ---------------------------------------------------------------- 당사자

    @Test
    void onlyTheMemberOfTheActiveLinkMayReadOrChangeIt() throws Exception {
        ok(member, save(link, true, true));
        Grant before = lookup();
        String stranger = member();
        connect(trainer, stranger);

        assertThat(call(stranger, get(SHARING + link)).getStatus()).isEqualTo(404);
        assertThat(call(stranger, save(link, false, false)).getStatus()).isEqualTo(404);
        assertThat(call(trainer, get(SHARING + link)).getStatus()).isEqualTo(403);
        assertThat(call(trainer, save(link, false, false)).getStatus()).isEqualTo(403);
        assertThat(perform(null, get(SHARING + link)).getStatus()).isEqualTo(401);
        for (String unknown : List.of(link.toUpperCase(), UUID.randomUUID().toString(), "not-a-link")) {
            MockHttpServletResponse response = call(member, get(SHARING + unknown));
            assertThat(response.getStatus()).as(unknown).isEqualTo(404);
            assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(call(member, save(unknown, true, true)).getStatus()).as(unknown).isEqualTo(404);
        }
        assertThat(lookup()).isEqualTo(before);
    }

    @Test
    void theLookupAnswersOnlyTheTrainerOfThatLink() throws Exception {
        ok(member, save(link, true, true));
        String otherTrainer = trainer();
        String otherLink = ApprovedLinkFixture.earlierTrainer(jdbc, otherTrainer, member);
        String otherMember = connect(trainer, member());

        for (String caller : new String[] {otherTrainer, member, null, "", JwtFilter.DEMO_USER_ID, trainer.toUpperCase()}) {
            assertThat(grants.lookup(caller, link)).as(caller).isEqualTo(NONE);
        }
        for (String unknown : new String[] {null, "", "not-a-link", link.toUpperCase(), UUID.randomUUID().toString(),
            otherMember, otherLink}) {
            assertThat(grants.lookup(trainer, unknown)).as(unknown).isEqualTo(NONE);
        }
        assertThat(grants.lookup(otherTrainer, otherLink)).isEqualTo(NONE);
        assertThat(lookup().bodyTrend()).isTrue();
    }

    @Test
    void theRemovedDemoAccountIsRefused() {
        CoachMetricGrantService service = service(links, true, true);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(
            () -> service.save(JwtFilter.DEMO_USER_ID, link, VERSION, true, true))).isNotNull();
        assertThat(org.assertj.core.api.Assertions.catchThrowable(
            () -> service.current(JwtFilter.DEMO_USER_ID, link))).isNotNull();
        assertThat(stored(link)).isZero();
    }

    // ---------------------------------------------------------------- 끊기면 끝나고 되살아나지 않는다

    @Test
    void withdrawingTheSensitiveConsentEndsTheGrantAndAgreeingAgainDoesNotReviveIt() throws Exception {
        ok(member, save(link, true, true));
        Map<String, Object> old = row();
        String revision = lookup().revision();

        ok(member, delete(CONSENTS + "SENSITIVE"));
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(stored(link)).isZero();
        assertThat(call(member, get(SHARING + link)).getContentAsString()).isEqualTo(OFF);
        assertThat(call(member, save(link, true, false)).getStatus()).isEqualTo(409);
        assertThat(call(member, save(link, false, false)).getStatus()).isEqualTo(200);

        agree(member, ConsentPurpose.SENSITIVE);
        assertThat(lookup()).isEqualTo(NONE);
        // 예전 행이 그대로 되돌아와도 동의의 세대가 달라 쓰지 않는다.
        replay(old, link);
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(call(member, get(SHARING + link)).getContentAsString()).isEqualTo(OFF);

        ok(member, save(link, true, true));
        assertThat(lookup().revision()).isNotBlank().isNotEqualTo(revision);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MEMBER_DISCONNECTS", "TRAINER_DISCONNECTS", "SERVICE_WITHDRAWN"})
    void endingTheLinkRemovesTheGrantAndANewLinkStartsOff(String change) throws Exception {
        ok(member, save(link, true, true));
        Map<String, Object> old = row();

        switch (change) {
            case "MEMBER_DISCONNECTS" -> call(member, delete("/api/trainer/links/{id}", link));
            case "TRAINER_DISCONNECTS" -> call(trainer, delete("/api/trainer/links/{id}", link));
            default -> ok(member, delete(CONSENTS + "SERVICE"));
        }
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(stored(link)).isZero();
        assertThat(call(member, get(SHARING + link)).getStatus()).isEqualTo(404);
        assertThat(call(member, save(link, true, true)).getStatus()).isEqualTo(404);

        agree(member, ConsentPurpose.SERVICE);
        agree(member, ConsentPurpose.SENSITIVE);
        String renewed = connect(trainer, member);
        replay(old, link);
        assertThat(lookup()).isEqualTo(NONE);
        assertThat(grants.lookup(trainer, renewed)).isEqualTo(NONE);
        assertThat(call(member, get(SHARING + renewed)).getContentAsString()).isEqualTo(OFF);
    }

    /** 정리가 없었더라도 epoch 가 어긋난 연결의 허락은 역할이나 정지를 되돌려도 살아나지 않는다. */
    @ParameterizedTest
    @CsvSource({"TRAINER,MEMBER,ACTIVE", "TRAINER,TRAINER,BANNED", "MEMBER,TRAINER,ACTIVE", "MEMBER,MEMBER,BANNED"})
    void aRoleOrStatusChangeOnEitherSideEndsTheGrantForGood(String side, String role, String status) throws Exception {
        ok(member, save(link, true, true));
        String changed = side.equals("TRAINER") ? trainer : member;

        account(changed, role, status);
        assertThat(lookup()).isEqualTo(NONE);
        account(changed, side, "ACTIVE");

        assertThat(lookup()).isEqualTo(NONE);
        assertThat(call(member, get(SHARING + link)).getStatus()).isEqualTo(404);
        assertThat(call(member, save(link, true, true)).getStatus()).isEqualTo(404);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leavingTheServiceRemovesTheGrantAtOnceAndPurgingLeavesNothing(boolean memberLeaves) throws Exception {
        ok(member, save(link, true, true));
        String leaving = memberLeaves ? member : trainer;

        assertThat(call(leaving, delete("/api/profile/me")).getStatus()).isBetween(200, 299);

        assertThat(lookup()).isEqualTo(NONE);
        assertThat(stored(link)).isZero();
        purger.purgeUser(leaving, LocalDateTime.now().plusDays(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE link_id = ?", Integer.class, link))
            .isZero();
    }

    /** 계정만 지워도 남지 않는다. 정리 목록이 아니라 연결의 FK 를 따른다. */
    @Test
    void deletingTheLinkRowTakesTheGrantWithIt() throws Exception {
        ok(member, save(link, true, true));
        jdbc.update("DELETE FROM trainer_links WHERE link_id = ?", link);
        assertThat(stored(link)).isZero();
    }

    // ---------------------------------------------------------------- 즉시 반영

    /** MariaDB 의 기본값처럼 처음 읽은 상태에 묶인 트랜잭션 안에서 불러도 방금 커밋된 철회가 보인다. */
    @Test
    void aRevocationIsSeenEvenInsideTheCallersRepeatableReadTransaction() throws Exception {
        ok(member, save(link, true, true));
        TransactionTemplate caller = new TransactionTemplate(transactions);
        caller.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        caller.executeWithoutResult(status -> {
            assertThat(stored(link)).isOne();
            assertThat(lookup().bodyTrend()).isTrue();
            elsewhere(() -> ok(member, save(link, false, false)));
            assertThat(stored(link)).as("부르는 쪽은 예전 상태를 본다").isOne();
            assertThat(lookup()).isEqualTo(NONE);
            assertThat(status.isRollbackOnly()).isFalse();
        });
    }

    /** 저장과 철회가 겹쳐도 철회가 끝난 뒤에 유효한 허락이 남지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"SENSITIVE", "DISCONNECT"})
    void savingWhileItIsBeingRevokedNeverLeavesALiveGrant(String revocation) throws Exception {
        for (int round = 0; round < 5; round++) {
            String racer = member();
            String racing = connect(trainer, racer);
            CyclicBarrier start = new CyclicBarrier(2);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Integer> saved = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return call(racer, save(racing, true, true)).getStatus();
                });
                Future<Integer> revoked = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return call(racer, revocation.equals("SENSITIVE") ? delete(CONSENTS + "SENSITIVE")
                        : delete("/api/trainer/links/{id}", racing)).getStatus();
                });
                assertThat(revoked.get(30, TimeUnit.SECONDS)).isBetween(200, 299);
                assertThat(saved.get(30, TimeUnit.SECONDS)).isIn(200, 404, 409);
            }
            assertThat(grants.lookup(trainer, racing)).isEqualTo(NONE);
            assertThat(stored(racing)).isZero();
        }
    }

    // ---------------------------------------------------------------- 꺼진 기능과 실패

    @Test
    void aDisabledFeatureClosesTheGrantButStillLetsTheMemberTurnItOff() throws Exception {
        ok(member, save(link, true, true));
        for (CoachMetricGrantService off : List.of(service(links, false, true), service(links, true, false))) {
            assertThat(off.lookup(trainer, link)).isEqualTo(NONE);
            assertThat(off.current(member, link).bodyTrend()).isFalse();
        }
        assertThat(service(links, true, false).save(member, link, VERSION, false, false).bodyTrend()).isFalse();
        assertThat(lookup()).isEqualTo(NONE);
    }

    @Test
    void aFailedCheckMeansNoGrantInsteadOfAnError() throws Exception {
        ok(member, save(link, true, true));
        TrainerLinks broken = mock(TrainerLinks.class);
        when(broken.active(anyString())).thenThrow(new DataAccessResourceFailureException("down"));
        assertThat(service(broken, true, true).lookup(trainer, link)).isEqualTo(NONE);
    }

    // ---------------------------------------------------------------- 다른 동의는 그대로

    @Test
    void withdrawingAllSharesOnTheLinkAlsoEndsOptionalGrants() throws Exception {
        String path = "/api/trainer/shares/links/" + link + "/consent";
        String notice = ok(member, get(path)).path("noticeVersion").asText();
        String agreement = "{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice);
        ok(member, put(path).content(agreement));
        ok(member, save(link, true, true));
        assertThat(lookup().bodyTrend()).isTrue();
        assertThat(call(member(), delete(path)).getStatus()).isBetween(400, 499);
        assertThat(lookup().nutritionTargets()).isTrue();
        assertThat(call(member, delete(path)).getStatus()).isEqualTo(204);
        assertThat(lookup()).isEqualTo(NONE);
        ok(member, put(path).content(agreement));
        assertThat(lookup()).isEqualTo(NONE);
    }

    @Test
    void turningItOnOrOffChangesNoOtherConsentOrShare() throws Exception {
        String shareConsent = "/api/trainer/shares/links/" + link + "/consent";
        String notice = ok(member, get(shareConsent)).path("noticeVersion").asText();
        ok(member, put(shareConsent).content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)));
        JsonNode consents = ok(member, get("/api/trainer/privacy/consents"));
        JsonNode sharing = ok(member, get(shareConsent));

        ok(member, save(link, true, true));
        assertThat(ok(member, get("/api/trainer/privacy/consents"))).isEqualTo(consents);
        assertThat(ok(member, get(shareConsent))).isEqualTo(sharing);
        assertThat(ok(trainer, get("/api/trainer/shares/received/" + link))).isEmpty();

        ok(member, save(link, false, false));
        assertThat(ok(member, get("/api/trainer/privacy/consents"))).isEqualTo(consents);
        assertThat(ok(member, get(shareConsent))).isEqualTo(sharing);
    }

    // ---------------------------------------------------------------- 준비

    private Grant lookup() {
        return grants.lookup(trainer, link);
    }

    /** 스프링 프록시가 없는 같은 서비스. */
    private CoachMetricGrantService service(TrainerLinks trainerLinks, boolean help, boolean sharing) {
        return new CoachMetricGrantService(access, trainerLinks, consent, store, help, sharing);
    }

    private int stored(String linkId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coach_metric_grants WHERE link_id = ?", Integer.class,
            linkId);
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM trainer_coach_metric_grants WHERE link_id = ?", link);
    }

    private void replay(Map<String, Object> row, String linkId) {
        jdbc.update("INSERT INTO trainer_coach_metric_grants (link_id, revision, body_trend, nutrition_targets,"
                + " notice_version, sensitive_epoch, owner_epoch, granted_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            linkId, row.get("revision"), row.get("body_trend"), row.get("nutrition_targets"), row.get("notice_version"),
            row.get("sensitive_epoch"), row.get("owner_epoch"), row.get("granted_at"), row.get("expires_at"));
    }

    private static void elsewhere(Callable<?> action) {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(action).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MockHttpServletRequestBuilder save(String linkId, boolean bodyTrend, boolean nutritionTargets) {
        return put(SHARING + linkId).content("{\"version\":\"%s\",\"bodyTrend\":%s,\"nutritionTargets\":%s}"
            .formatted(VERSION, bodyTrend, nutritionTargets));
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private String trainer() {
        String userId = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 20, ?)",
            userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        return userId;
    }

    private String member() throws Exception {
        String userId = user("MEMBER");
        agree(userId, ConsentPurpose.SERVICE);
        agree(userId, ConsentPurpose.SENSITIVE);
        return userId;
    }

    private void account(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private void agree(String userId, ConsentPurpose purpose) throws Exception {
        ok(userId, put(CONSENTS + purpose).content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version())));
    }

    private String connect(String trainerId, String memberId) throws Exception {
        String code = ok(trainerId, post("/api/trainer/members/code")).path("code").asText();
        String applicationId = ok(memberId, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code))).path("applicationId").asText();
        return ok(trainerId, post("/api/trainer/members/{id}/approve", applicationId)).path("linkId").asText();
    }

    private JsonNode ok(String userId, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = call(userId, request);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        return perform(userId, request.contentType(MediaType.APPLICATION_JSON));
    }

    private MockHttpServletResponse perform(String userId, MockHttpServletRequestBuilder request) throws Exception {
        if (userId != null) {
            String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
                new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
            request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        }
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        return response;
    }
}
