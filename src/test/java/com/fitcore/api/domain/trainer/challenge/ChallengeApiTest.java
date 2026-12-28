package com.fitcore.api.domain.trainer.challenge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fitcore.api.domain.trainer.challenge.ChallengeSources.ScoreMeasurement;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 실제 보안 필터, H2, V18 스키마로 도는 API 검사. 계정·연결 모듈만 가짜로 둔다.
 * 참가는 12/23(수)에 하고 조회는 12/30(수)에 해서 목표가 고정된 주를 본다.
 */
@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.challenge.delta-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChallengeApiTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate JOIN_DAY = LocalDate.of(2026, 12, 23);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    private record Link(String memberId, String trainerId) {
    }

    private record Member(String userId, String linkId, String token, String email, String name) {
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ChallengeService service;
    @Autowired
    private ChallengeParticipationRepository participations;
    @Autowired
    private ChallengeConsentEventRepository consentEvents;
    @Autowired
    private UserRepository users;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private JdbcTemplate jdbc;
    @MockitoBean
    private ChallengeSources sources;

    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final Set<String> members = ConcurrentHashMap.newKeySet();
    private final Set<String> trainers = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> epochs = new ConcurrentHashMap<>();
    private final Map<String, List<LocalDate>> workouts = new ConcurrentHashMap<>();
    private final Map<String, List<ScoreMeasurement>> scores = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        doAnswer(call -> {
            if (!members.contains(call.<String>getArgument(0))) {
                throw new BusinessException(ErrorCode.ACCESS_DENIED);
            }
            return null;
        }).when(sources).requireMember(anyString());
        when(sources.activeMember(anyString())).thenAnswer(call -> members.contains(call.<String>getArgument(0)));
        when(sources.activeTrainer(anyString())).thenAnswer(call -> trainers.contains(call.<String>getArgument(0)));
        when(sources.epoch(anyString())).thenAnswer(call -> epochs.getOrDefault(call.<String>getArgument(0), 1L));
        when(sources.activeLink(anyString())).thenAnswer(call -> links.containsKey(call.<String>getArgument(0)));
        when(sources.memberId(anyString())).thenAnswer(call -> {
            Link link = links.get(call.<String>getArgument(0));
            return link == null ? null : link.memberId();
        });
        when(sources.trainerId(anyString())).thenAnswer(call -> {
            Link link = links.get(call.<String>getArgument(0));
            return link == null ? null : link.trainerId();
        });
        when(sources.completedWorkoutDates(anyString(), any(), any()))
            .thenAnswer(call -> workouts.getOrDefault(call.<String>getArgument(0), List.of()));
        when(sources.inBodyScores(anyString()))
            .thenAnswer(call -> scores.getOrDefault(call.<String>getArgument(0), List.of()));
        setDate(TODAY);
        ReflectionTestUtils.setField(service, "deltaEnabled", true);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM trainer_challenge_participations");
        jdbc.update("DELETE FROM trainer_challenge_consent_events");
    }

    // ---------------------------------------------------------------- 인증과 격리

    @Test
    void requiresLoginAndActiveMemberRole() throws Exception {
        String trainer = trainer();
        Member member = member(trainer, "김하나");

        mockMvc.perform(get(path(member.linkId()))).andExpect(status().isUnauthorized());

        members.remove(member.userId());
        board(member).andExpect(status().isForbidden());
        send(member, post(path(member.linkId()) + "/participation"), joinBody("산책", 3, "GROUP"))
            .andExpect(status().isForbidden());
        assertThat(participations.findByTrainerId(trainer)).isEmpty();
    }

    @Test
    void beforeJoiningNothingAboutTheGroupIsReturned() throws Exception {
        String trainer = trainer();
        Member viewer = member(trainer, "김하나");
        List<Member> others = joined(trainer, "하나", "두리", "세찌");

        board(viewer).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.status").value("NOT_JOINED"))
            .andExpect(jsonPath("$.me").value(Matchers.nullValue()))
            .andExpect(jsonPath("$.delta").value(Matchers.nullValue()))
            .andExpect(jsonPath("$.entries.length()").value(0));
        verify(sources, never()).completedWorkoutDates(eq(others.get(0).userId()), any(), any());
    }

    @Test
    void membersOfAnotherTrainerAndForeignLinksAreIsolated() throws Exception {
        String trainerA = trainer();
        String trainerB = trainer();
        List<Member> groupA = joined(trainerA, "하나", "두리", "세찌");
        List<Member> groupB = joined(trainerB, "하나", "네모", "다솜");

        board(groupA.get(0)).andExpect(jsonPath("$.entries.length()").value(3))
            .andExpect(jsonPath("$.entries[*].alias").value(Matchers.containsInAnyOrder("하나", "두리", "세찌")));

        // 남의 연결 ID로는 조회도 쓰기도 할 수 없고, 없는 연결과 같은 응답을 받는다.
        String foreign = path(groupB.get(0).linkId());
        send(groupA.get(0), get(foreign), null).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("CHALLENGE_NOT_FOUND"));
        send(groupA.get(0), get(path(UUID.randomUUID().toString())), null).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("CHALLENGE_NOT_FOUND"));
        send(groupA.get(0), post(foreign + "/participation"), joinBody("침입", 3, "GROUP"))
            .andExpect(status().isNotFound());
        send(groupA.get(0), delete(foreign + "/participation"), null).andExpect(status().isNoContent());
        assertThat(participations.findByTrainerId(trainerB)).hasSize(3);

        // 다른 그룹의 항목은 신고 대상으로도 찾을 수 없다.
        String entryB = participations.findByTrainerId(trainerB).get(0).getId();
        send(groupA.get(0), post(path(groupA.get(0).linkId()) + "/reports"), "{\"entryId\":\"" + entryB + "\"}")
            .andExpect(status().isNotFound());
    }

    @Test
    void responseNeverCarriesIdentifiersOrOtherMembersRawRecords() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");
        workouts.put(group.get(1).userId(), List.of(MONDAY));

        String json = board(group.get(0)).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);

        assertThat(json).contains("두리").doesNotContain(trainer);
        for (Member member : group) {
            assertThat(json).doesNotContain(member.userId(), member.linkId(), member.email(), member.name());
        }
        board(group.get(0))
            .andExpect(jsonPath("$.entries[0].completedDays").doesNotExist())
            .andExpect(jsonPath("$.entries[0].weeklyGoal").doesNotExist())
            .andExpect(jsonPath("$.entries[0].userId").doesNotExist());
    }

    // ---------------------------------------------------------------- 참가 동의

    @Test
    void joiningNeedsExplicitConsentToTheCurrentNotice() throws Exception {
        String trainer = trainer();
        Member member = member(trainer, "김하나");
        String url = path(member.linkId()) + "/participation";
        String valid = joinBody("산책", 3, "GROUP");

        send(member, post(url), valid.replace("\"confirmed\":true", "\"confirmed\":false"))
            .andExpect(status().isBadRequest());
        send(member, post(url), valid.replace(",\"confirmed\":true", "")).andExpect(status().isBadRequest());
        send(member, post(url), valid.replace(ChallengeService.JOIN_NOTICE_VERSION, "old"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHALLENGE_NOTICE_CHANGED"));
        send(member, post(url), valid.replace("\"weeklyGoal\":3", "\"weeklyGoal\":8"))
            .andExpect(status().isBadRequest());
        send(member, post(url), valid.replace("\"weeklyGoal\":3", "\"weeklyGoal\":0"))
            .andExpect(status().isBadRequest());
        send(member, post(url), valid.replace("\"visibility\":\"GROUP\",", "")).andExpect(status().isBadRequest());
        send(member, post(url), joinBody("김하나", 3, "GROUP"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHALLENGE_REAL_NAME"));
        assertThat(participations.findByTrainerId(trainer)).isEmpty();
        assertThat(consentEvents.findByUserId(member.userId())).isEmpty();

        send(member, post(url), valid).andExpect(status().isNoContent());
        send(member, post(url), valid).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CHALLENGE_ALREADY_JOINED"));
        assertThat(consentEvents.findByUserId(member.userId())).singleElement()
            .satisfies(event -> assertThat(event.getNoticeVersion()).isEqualTo(ChallengeService.JOIN_NOTICE_VERSION));
    }

    @Test
    void joiningMidweekIsRankedOnlyFromNextMonday() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");
        Member late = member(trainer, "박늦음");
        workouts.put(late.userId(), List.of(MONDAY, MONDAY.plusDays(1)));

        join(late, "늦둥이", 1, "GROUP").andExpect(status().isNoContent());

        board(late).andExpect(jsonPath("$.me.weeklyGoal").value(Matchers.nullValue()))
            .andExpect(jsonPath("$.me.nextWeeklyGoal").value(1))
            .andExpect(jsonPath("$.me.completedDays").value(2))
            .andExpect(jsonPath("$.me.achievementPercent").value(Matchers.nullValue()));
        board(group.get(0)).andExpect(jsonPath("$.entries.length()").value(3));

        setDate(MONDAY.plusWeeks(1));
        board(group.get(0)).andExpect(jsonPath("$.entries.length()").value(4));
    }

    // ---------------------------------------------------------------- 순위

    @Test
    void ranksByCappedRateWithSharedPlacesAndIgnoresDuplicateAndFutureDates() throws Exception {
        String trainer = trainer();
        Member half = joined(trainer, "반절", 2);
        Member doneSmall = joined(trainer, "가득", 1);
        Member over = joined(trainer, "넘침", 2);
        Member rest = joined(trainer, "휴식", 3);
        // 같은 날 두 번, 지난주, 미래 날짜는 세지 않는다.
        workouts.put(half.userId(), List.of(MONDAY, MONDAY, MONDAY.minusDays(1), TODAY.plusDays(1)));
        workouts.put(doneSmall.userId(), List.of(MONDAY));
        workouts.put(over.userId(), List.of(MONDAY, MONDAY.plusDays(1), TODAY));

        board(half).andExpect(jsonPath("$.status").value("OPEN"))
            .andExpect(jsonPath("$.weekStart").value("2026-12-28"))
            .andExpect(jsonPath("$.weekEnd").value("2027-01-03"))
            .andExpect(jsonPath("$.countedThrough").value("2026-12-30"))
            .andExpect(jsonPath("$.entries[0].alias").value("가득"))
            .andExpect(jsonPath("$.entries[0].rank").value(1))
            .andExpect(jsonPath("$.entries[1].alias").value("넘침"))
            .andExpect(jsonPath("$.entries[1].rank").value(1))
            .andExpect(jsonPath("$.entries[1].achievementPercent").value(100))
            .andExpect(jsonPath("$.entries[2].alias").value("반절"))
            .andExpect(jsonPath("$.entries[2].rank").value(3))
            .andExpect(jsonPath("$.entries[2].achievementPercent").value(50))
            .andExpect(jsonPath("$.entries[2].mine").value(true))
            .andExpect(jsonPath("$.entries[3].alias").value("휴식"))
            .andExpect(jsonPath("$.entries[3].rank").value(Matchers.nullValue()))
            .andExpect(jsonPath("$.me.completedDays").value(1));
        board(over).andExpect(jsonPath("$.me.completedDays").value(3))
            .andExpect(jsonPath("$.me.achievementPercent").value(100));
        verify(sources, org.mockito.Mockito.atLeastOnce()).completedWorkoutDates(over.userId(), MONDAY, TODAY);

        // 기록을 지우면 다음 조회에서 바로 빠진다.
        workouts.remove(doneSmall.userId());
        board(half).andExpect(jsonPath("$.entries[0].alias").value("넘침"))
            .andExpect(jsonPath("$.entries[1].rank").value(2));
    }

    @Test
    void goalChangeAppliesNextWeekOnly() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");
        Member member = group.get(0);
        workouts.put(member.userId(), List.of(MONDAY));

        send(member, put(path(member.linkId()) + "/participation"), profileBody("하나", 1, "GROUP"))
            .andExpect(status().isNoContent());

        board(member).andExpect(jsonPath("$.me.weeklyGoal").value(3))
            .andExpect(jsonPath("$.me.nextWeeklyGoal").value(1))
            .andExpect(jsonPath("$.me.achievementPercent").value(33));
    }

    @Test
    void smallGroupsShowOnlyTheViewersOwnProgress() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리");

        board(group.get(0)).andExpect(jsonPath("$.status").value("SUPPRESSED"))
            .andExpect(jsonPath("$.entries.length()").value(0))
            .andExpect(jsonPath("$.me.alias").value("하나"));
    }

    // ---------------------------------------------------------------- 비공개, 철회, 정지, 삭제

    @Test
    void privateMembersDisappearAndSeeOnlyThemselves() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌", "네모");
        Member hidden = group.get(3);

        send(hidden, put(path(hidden.linkId()) + "/participation"), profileBody("네모", 3, "PRIVATE"))
            .andExpect(status().isNoContent());

        board(group.get(0)).andExpect(jsonPath("$.entries.length()").value(3))
            .andExpect(jsonPath("$.entries[*].alias").value(Matchers.not(Matchers.hasItem("네모"))));
        board(hidden).andExpect(jsonPath("$.status").value("PRIVATE"))
            .andExpect(jsonPath("$.me.alias").value("네모"))
            .andExpect(jsonPath("$.entries.length()").value(0));
    }

    @Test
    void unlinkSuspensionAndRoleChangeHideTheMemberAtOnceAndDoNotRestoreConsent() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌", "네모", "다솜", "여울");
        Member viewer = group.get(0);

        Link removed = links.remove(group.get(1).linkId());
        members.remove(group.get(2).userId());
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", group.get(3).userId());

        board(viewer).andExpect(jsonPath("$.entries.length()").value(3))
            .andExpect(jsonPath("$.entries[*].alias").value(Matchers.containsInAnyOrder("하나", "다솜", "여울")));
        board(group.get(1)).andExpect(status().isNotFound());
        board(group.get(2)).andExpect(status().isForbidden());

        // 정지 뒤 복구: epoch 가 커졌으므로 다시 참가하기 전에는 보이지 않는다.
        members.add(group.get(2).userId());
        epochs.put(group.get(2).userId(), 2L);
        board(group.get(2)).andExpect(jsonPath("$.status").value("NOT_JOINED"));

        // 재연결은 새 연결이므로 예전 참가가 살아나지 않고, 다시 참가하면 옛 행을 대체한다.
        String newLink = UUID.randomUUID().toString();
        links.put(newLink, removed);
        Member relinked = new Member(group.get(1).userId(), newLink, group.get(1).token(), group.get(1).email(),
            group.get(1).name());
        board(relinked).andExpect(jsonPath("$.status").value("NOT_JOINED"));
        join(relinked, "두리", 3, "GROUP").andExpect(status().isNoContent());
        assertThat(participations.findByTrainerIdAndUserId(trainer, relinked.userId()))
            .hasValueSatisfying(row -> assertThat(row.getLinkId()).isEqualTo(newLink));
    }

    @Test
    void trainerSuspensionClosesTheGroupAndRestoreNeedsNewConsent() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");

        trainers.remove(trainer);
        board(group.get(0)).andExpect(status().isNotFound());

        trainers.add(trainer);
        epochs.put(trainer, 2L);
        board(group.get(0)).andExpect(jsonPath("$.status").value("NOT_JOINED"));
    }

    @Test
    void leavingDeletesTheRowFreesTheAliasAndWorksAfterUnlink() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");
        Member leaver = group.get(0);
        links.remove(leaver.linkId());

        send(leaver, delete(path(leaver.linkId()) + "/participation"), null).andExpect(status().isNoContent());
        send(leaver, delete(path(leaver.linkId()) + "/participation"), null).andExpect(status().isNoContent());

        assertThat(participations.findByTrainerIdAndUserId(trainer, leaver.userId())).isEmpty();
        assertThat(consentEvents.findByUserId(leaver.userId())).extracting(ChallengeConsentEvent::getAction)
            .containsExactlyInAnyOrder(ChallengeConsentEvent.Action.GRANTED, ChallengeConsentEvent.Action.WITHDRAWN);
        join(member(trainer, "최새로"), "하나", 3, "GROUP").andExpect(status().isNoContent());
    }

    @Test
    void dailyCleanupErasesRowsWhoseLinkOrTrainerIsGone() throws Exception {
        String trainer = trainer();
        String closedTrainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리");
        joined(closedTrainer, "세찌");
        links.remove(group.get(1).linkId());
        trainers.remove(closedTrainer);

        service.removeInactive();

        assertThat(participations.findByTrainerId(trainer)).extracting(ChallengeParticipation::getAlias)
            .containsExactly("하나");
        assertThat(participations.findByTrainerId(closedTrainer)).isEmpty();
        assertThat(consentEvents.findByUserId(group.get(1).userId())).extracting(ChallengeConsentEvent::getAction)
            .containsExactlyInAnyOrder(ChallengeConsentEvent.Action.GRANTED, ChallengeConsentEvent.Action.EXPIRED);
    }

    @Test
    void withdrawnAccountsAreHiddenAndHardDeleteRemovesEveryRow() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌", "네모");
        Member gone = group.get(3);
        String entryId = participations.findByTrainerIdAndUserId(trainer, gone.userId()).orElseThrow().getId();
        send(group.get(0), post(path(group.get(0).linkId()) + "/reports"), "{\"entryId\":\"" + entryId + "\"}")
            .andExpect(status().isNoContent());

        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", gone.userId());
        board(group.get(0)).andExpect(jsonPath("$.entries.length()").value(3));

        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", gone.userId());
        assertThat(count("trainer_challenge_participations", "user_id", gone.userId())).isZero();
        assertThat(count("trainer_challenge_consent_events", "user_id", gone.userId())).isZero();
        assertThat(count("trainer_challenge_reports", "participation_id", entryId)).isZero();
    }

    // ---------------------------------------------------------------- 별칭

    @Test
    void aliasIsUniquePerGroupAfterNormalization() throws Exception {
        String trainer = trainer();
        joined(trainer, "헬스 왕", 3);

        join(member(trainer, "박둘"), "헬스왕", 3, "PRIVATE").andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CHALLENGE_ALIAS_TAKEN"));
        join(member(trainer(), "이셋"), "헬스왕", 3, "PRIVATE").andExpect(status().isNoContent());
    }

    @Test
    void concurrentJoinsWithTheSameAliasLetExactlyOneIn() throws Exception {
        String trainer = trainer();
        List<Member> racers = List.of(member(trainer, "가나다"), member(trainer, "라마바"), member(trainer, "사아자"),
            member(trainer, "차카타"));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(racers.size());
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (Member racer : racers) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        service.join(racer.userId(), racer.linkId(), new ChallengeRequests.Join("번개",
                            ChallengeParticipation.Color.BLUE, ChallengeParticipation.Avatar.STAR, null, 3,
                            ChallengeParticipation.Visibility.GROUP, ChallengeService.JOIN_NOTICE_VERSION, true));
                        return true;
                    } catch (ChallengeException e) {
                        assertThat(e.getStatus().value()).isEqualTo(409);
                        return false;
                    }
                }));
            }
            start.countDown();
            int joined = 0;
            for (Future<Boolean> result : results) {
                joined += result.get(20, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(joined).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(participations.findByTrainerId(trainer)).hasSize(1);
    }

    @Test
    void reportsHideTheProfileForTheReporterThenForEveryoneUntilItIsRewritten() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "나쁜말", "네모");
        Member target = group.get(2);
        String entryId = participations.findByTrainerIdAndUserId(trainer, target.userId()).orElseThrow().getId();
        String body = "{\"entryId\":\"" + entryId + "\"}";

        send(group.get(0), post(path(group.get(0).linkId()) + "/reports"), body).andExpect(status().isNoContent());
        send(group.get(0), post(path(group.get(0).linkId()) + "/reports"), body).andExpect(status().isNoContent());
        board(group.get(0)).andExpect(jsonPath("$.entries[*].alias").value(Matchers.not(Matchers.hasItem("나쁜말"))));
        board(group.get(3)).andExpect(jsonPath("$.entries[*].alias").value(Matchers.hasItem("나쁜말")));

        send(group.get(1), post(path(group.get(1).linkId()) + "/reports"), body).andExpect(status().isNoContent());
        board(group.get(3)).andExpect(jsonPath("$.entries[*].alias").value(Matchers.not(Matchers.hasItem("나쁜말"))));
        board(target).andExpect(jsonPath("$.me.profileHidden").value(true));

        send(target, put(path(target.linkId()) + "/participation"), profileBody("고운말", 3, "GROUP"))
            .andExpect(status().isNoContent());
        board(group.get(3)).andExpect(jsonPath("$.entries[*].alias").value(Matchers.hasItem("고운말")));
        board(group.get(0)).andExpect(jsonPath("$.entries[*].alias").value(Matchers.not(Matchers.hasItem("고운말"))));
    }

    // ---------------------------------------------------------------- 인바디 점수 변화

    @Test
    void deltaStaysPrivateUntilEnoughMembersSeparatelyConsent() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌", "네모", "다솜", "여울");
        for (int i = 0; i < group.size(); i++) {
            scores.put(group.get(i).userId(), measured(171, 171 + i));
        }

        // 챌린지 참가는 변화량 공유 동의가 아니다.
        board(group.get(0)).andExpect(jsonPath("$.delta.status").value("NOT_SHARED"))
            .andExpect(jsonPath("$.delta.myDelta").value(0))
            .andExpect(jsonPath("$.delta.entries.length()").value(0));

        for (Member member : group.subList(0, 4)) {
            shareDelta(member).andExpect(status().isNoContent());
        }
        board(group.get(0)).andExpect(jsonPath("$.delta.status").value("SUPPRESSED"))
            .andExpect(jsonPath("$.delta.entries.length()").value(0));

        shareDelta(group.get(4)).andExpect(status().isNoContent());
        String json = board(group.get(0)).andExpect(jsonPath("$.delta.status").value("OPEN"))
            .andExpect(jsonPath("$.delta.entries.length()").value(5))
            .andExpect(jsonPath("$.delta.entries[*].alias").value(Matchers.not(Matchers.hasItem("여울"))))
            .andExpect(jsonPath("$.delta.entries[0].rank").doesNotExist())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        // 원점수(171~176)는 본인에게도 돌려주지 않는다. entryId 의 UUID 와 겹치지 않게 숫자 값만 본다.
        assertThat(json).doesNotContainPattern(":\\s*17[1-6]\\b");
        // 동의하지 않은 회원은 다른 사람의 변화량을 볼 수 없다.
        board(group.get(5)).andExpect(jsonPath("$.delta.status").value("NOT_SHARED"))
            .andExpect(jsonPath("$.delta.entries.length()").value(0));

        // 한 명이 철회하면 바로 기준 아래로 내려가 모두에게 닫힌다.
        send(group.get(4), delete(path(group.get(4).linkId()) + "/delta-consent"), null)
            .andExpect(status().isNoContent());
        board(group.get(0)).andExpect(jsonPath("$.delta.status").value("SUPPRESSED"));
    }

    @Test
    void deltaConsentNeedsOwnMeasurementsPublicModeAndTheSeparateGate() throws Exception {
        String trainer = trainer();
        List<Member> group = joined(trainer, "하나", "두리", "세찌");
        Member member = group.get(0);

        shareDelta(member).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CHALLENGE_DELTA_NOT_READY"));
        board(member).andExpect(jsonPath("$.delta.status").value("NO_DATA"))
            .andExpect(jsonPath("$.delta.myDelta").value(Matchers.nullValue()));

        scores.put(member.userId(), measured(70, 74));
        shareDelta(member).andExpect(status().isNoContent());
        for (String visibility : List.of("PRIVATE", "GROUP")) {
            send(member, put(path(member.linkId()) + "/participation"), profileBody("하나", 3, visibility))
                .andExpect(status().isNoContent());
        }
        // 비공개로 바꿨다가 돌아와도 예전 동의는 살아나지 않는다.
        board(member).andExpect(jsonPath("$.delta.status").value("NOT_SHARED"));

        ReflectionTestUtils.setField(service, "deltaEnabled", false);
        shareDelta(member).andExpect(status().isForbidden());
        board(member).andExpect(jsonPath("$.delta.status").value("OFF"))
            .andExpect(jsonPath("$.delta.myDelta").value(Matchers.nullValue()));
    }

    // ---------------------------------------------------------------- 횟수 제한

    @Test
    void repeatedWritesAreLimitedButLeavingIsNot() throws Exception {
        String trainer = trainer();
        Member member = member(trainer, "김하나");
        int limited = 0;
        // 분 경계를 한 번 넘어도 한쪽 창에는 반드시 제한을 넘는 요청이 들어간다.
        for (int i = 0; i < ChallengeController.WRITES_PER_MINUTE * 2 + 1 && limited == 0; i++) {
            var result = send(member, post(path(member.linkId()) + "/reports"), "{\"entryId\":\"none\"}").andReturn();
            if (result.getResponse().getStatus() == 429) {
                assertThat(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
                limited++;
            }
        }
        assertThat(limited).isEqualTo(1);
        send(member, delete(path(member.linkId()) + "/participation"), null).andExpect(status().isNoContent());
    }

    // ---------------------------------------------------------------- helpers

    private static String path(String linkId) {
        return "/api/trainer/challenges/" + linkId;
    }

    private static String profileBody(String alias, int goal, String visibility) {
        return "{\"alias\":\"" + alias + "\",\"color\":\"BLUE\",\"avatar\":\"LEAF\",\"intro\":\"천천히\",\"weeklyGoal\":"
            + goal + ",\"visibility\":\"" + visibility + "\"}";
    }

    private static String joinBody(String alias, int goal, String visibility) {
        String profile = profileBody(alias, goal, visibility);
        return profile.substring(0, profile.length() - 1) + ",\"noticeVersion\":\""
            + ChallengeService.JOIN_NOTICE_VERSION + "\",\"confirmed\":true}";
    }

    private static List<ScoreMeasurement> measured(int before, int after) {
        return List.of(new ScoreMeasurement(TODAY.minusDays(29), before, "inbody"),
            new ScoreMeasurement(TODAY.minusDays(1), after, "inbody"));
    }

    private void setDate(LocalDate date) {
        ReflectionTestUtils.setField(service, "clock",
            Clock.fixed(date.atTime(12, 0).atZone(KST).toInstant(), KST));
    }

    private String trainer() {
        String userId = account("트레이너").getUserId();
        trainers.add(userId);
        return userId;
    }

    private Member member(String trainerId, String name) {
        UserProfileEntity user = account(name);
        members.add(user.getUserId());
        String linkId = UUID.randomUUID().toString();
        links.put(linkId, new Link(user.getUserId(), trainerId));
        String token = tokenProvider.createToken(new UsernamePasswordAuthenticationToken(new PrincipalDetails(user),
            null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);
        return new Member(user.getUserId(), linkId, token, user.getEmail(), user.getName());
    }

    private UserProfileEntity account(String name) {
        return users.saveAndFlush(UserProfileEntity.builder()
            .email("challenge-" + UUID.randomUUID() + "@fitcore.test").name(name).status(UserStatus.ACTIVE).build());
    }

    /** 지난주에 참가해 이번 주 목표가 고정된 회원. */
    private Member joined(String trainerId, String alias, int goal) throws Exception {
        Member member = member(trainerId, "실명" + alias);
        setDate(JOIN_DAY);
        join(member, alias, goal, "GROUP").andExpect(status().isNoContent());
        setDate(TODAY);
        return member;
    }

    private List<Member> joined(String trainerId, String... aliases) throws Exception {
        List<Member> result = new ArrayList<>();
        for (String alias : aliases) {
            result.add(joined(trainerId, alias, 3));
        }
        return result;
    }

    private ResultActions join(Member member, String alias, int goal, String visibility) throws Exception {
        return send(member, post(path(member.linkId()) + "/participation"), joinBody(alias, goal, visibility));
    }

    private ResultActions shareDelta(Member member) throws Exception {
        return send(member, put(path(member.linkId()) + "/delta-consent"),
            "{\"noticeVersion\":\"" + ChallengeService.DELTA_NOTICE_VERSION + "\",\"confirmed\":true}");
    }

    private ResultActions board(Member member) throws Exception {
        return send(member, get(path(member.linkId())), null);
    }

    private ResultActions send(Member member, MockHttpServletRequestBuilder request, String body) throws Exception {
        request.header(HttpHeaders.AUTHORIZATION, "Bearer " + member.token());
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(request);
    }

    private int count(String table, String column, String value) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class,
            value);
        return n == null ? 0 : n;
    }
}
