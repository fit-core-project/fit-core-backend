package com.fitcore.api.domain.trainer.challenge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.fitcore.api.domain.trainer.challenge.ChallengeSources.ScoreMeasurement;
import com.fitcore.api.domain.user.repository.UserRepository;

/** 스프링 컨텍스트 없이 도는 규칙 검사. */
class ChallengeRulesTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);

    // ---------------------------------------------------------------- 닫힌 기본값

    @Test
    void featureIsOffUnlessTheFlagIsExactlyOn() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ChallengeController.class, ChallengeService.class);

        runner.run(context -> assertThat(context)
            .doesNotHaveBean(ChallengeController.class).doesNotHaveBean(ChallengeService.class));
        runner.withPropertyValues("fit.trainer.enabled=false").run(context -> assertThat(context)
            .doesNotHaveBean(ChallengeController.class).doesNotHaveBean(ChallengeService.class));
    }

    @Test
    void withoutAnAccessAdapterEveryEntryPointFailsClosed() {
        ChallengeParticipationRepository participations = mock(ChallengeParticipationRepository.class);
        ChallengeService service = new ChallengeService(
            new StaticListableBeanFactory().getBeanProvider(ChallengeSources.class), participations,
            mock(ChallengeReportRepository.class), mock(ChallengeConsentEventRepository.class),
            mock(UserRepository.class));

        assertThatThrownBy(() -> service.board("member", "link"))
            .isInstanceOfSatisfying(ChallengeException.class, e -> assertThat(e.getStatus().value()).isEqualTo(503));
        assertThatThrownBy(() -> service.report("member", "link", "entry"))
            .isInstanceOfSatisfying(ChallengeException.class, e -> assertThat(e.getStatus().value()).isEqualTo(503));
        verifyNoInteractions(participations);
    }

    // ---------------------------------------------------------------- 별칭과 소개

    @Test
    void aliasesThatLookTheSameShareOneKey() {
        String key = ChallengeText.alias("헬스 왕").key();

        assertThat(ChallengeText.alias("  헬스왕 ").key()).isEqualTo(key);
        assertThat(ChallengeText.alias("헬스_왕").key()).isEqualTo(key);
        // 자모가 분리된 입력(NFD)과 전각 영문도 같은 값으로 모인다.
        assertThat(ChallengeText.alias(java.text.Normalizer.normalize("헬스왕", java.text.Normalizer.Form.NFD)).key())
            .isEqualTo(key);
        assertThat(ChallengeText.alias("ＦＩＴ Kim").key()).isEqualTo(ChallengeText.alias("fitkim").key());
    }

    @ParameterizedTest
    @ValueSource(strings = {"가", "열세글자를넘는아주긴별칭입니다", "a@b.co", "010 1234 5678", "01012345678",
        "\u3164\u3164", "헬\u200B스왕", "\u0430dmin", "<b>왕</b>", "왕  -- 왕"})
    void aliasRejectsContactsInvisibleAndLookalikeCharacters(String raw) {
        assertThatThrownBy(() -> ChallengeText.alias(raw))
            .isInstanceOfSatisfying(ChallengeException.class,
                e -> assertThat(e.getCode()).isEqualTo("CHALLENGE_ALIAS_INVALID"));
    }

    @Test
    void introIsOptionalAndKeepsOrdinaryKorean() {
        assertThat(ChallengeText.intro(null)).isNull();
        assertThat(ChallengeText.intro("   ")).isNull();
        assertThat(ChallengeText.intro("천천히 갑니다 ㅋㅋ")).isEqualTo("천천히 갑니다 ㅋㅋ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"연락 010-1234-5678", "０１０１２３４５６７８", "www.example.com", "https://example.com", "me@example.com", "숨김\u202E글자"})
    void introRejectsContactsAndHiddenControls(String raw) {
        assertThatThrownBy(() -> ChallengeText.intro(raw)).isInstanceOf(ChallengeException.class);
    }

    @Test
    void introLimitCountsVisibleCharacters() {
        assertThat(ChallengeText.intro("가".repeat(40))).hasSize(40);
        assertThatThrownBy(() -> ChallengeText.intro("가".repeat(41))).isInstanceOf(ChallengeException.class);
    }

    @Test
    void accountNameIsNotAcceptedAsAnAlias() {
        assertThat(ChallengeText.revealsName("홍 길동", "홍길동")).isTrue();
        assertThat(ChallengeText.revealsName("홍길동짱", "홍길동")).isTrue();
        assertThat(ChallengeText.revealsName("산책왕", "홍길동")).isFalse();
        assertThat(ChallengeText.revealsName("김민트", "김민")).isFalse();
        assertThat(ChallengeText.revealsName("김민", "김민")).isTrue();
        assertThat(ChallengeText.revealsName("산책왕", null)).isFalse();
    }

    // ---------------------------------------------------------------- 주간 목표

    @Test
    void goalChangesNeverTouchTheCurrentWeek() {
        ChallengeParticipation row = ChallengeParticipation.builder().goalDays(3).goalFrom(MONDAY).build();

        row.changeGoal(1, MONDAY);
        assertThat(row.goalFor(MONDAY)).isEqualTo(3);
        assertThat(row.goalFor(MONDAY.plusWeeks(1))).isEqualTo(1);

        row.changeGoal(5, MONDAY);
        assertThat(row.goalFor(MONDAY)).isEqualTo(3);
        assertThat(row.goalFor(MONDAY.plusWeeks(1))).isEqualTo(5);

        row.changeGoal(2, MONDAY.plusWeeks(1));
        assertThat(row.goalFor(MONDAY.plusWeeks(1))).isEqualTo(5);
        assertThat(row.goalFor(MONDAY.plusWeeks(2))).isEqualTo(2);
    }

    @Test
    void firstWeekHasNoGoalAndCanStillBeAdjusted() {
        ChallengeParticipation row = ChallengeParticipation.builder().goalDays(3).goalFrom(MONDAY.plusWeeks(1)).build();
        assertThat(row.goalFor(MONDAY)).isNull();

        row.changeGoal(4, MONDAY);

        assertThat(row.goalFor(MONDAY)).isNull();
        assertThat(row.goalFor(MONDAY.plusWeeks(1))).isEqualTo(4);
    }

    // ---------------------------------------------------------------- 점수 변화

    private static ScoreMeasurement score(int daysAgo, int score) {
        return new ScoreMeasurement(TODAY.minusDays(daysAgo), score, "inbody");
    }

    @Test
    void deltaUsesTheMeasurementClosestToFourWeeksBeforeTheLatest() {
        assertThat(ScoreDelta.fourWeeks(List.of(score(2, 78), score(25, 90), score(31, 75), score(200, 10)), TODAY))
            .hasValue(new ScoreDelta(3, TODAY.minusDays(31), TODAY.minusDays(2)));
    }

    @Test
    void deltaIsEmptyWhenTheTwoMeasurementsAreNotComparable() {
        assertThat(ScoreDelta.fourWeeks(List.of(), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78)), TODAY)).isEmpty();
        // 간격이 21~35일을 벗어남
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(20, 70)), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(36, 70)), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(21, 70)), TODAY)).isPresent();
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(35, 70)), TODAY)).isPresent();
        // 최근 측정이 오래됨
        assertThat(ScoreDelta.fourWeeks(List.of(score(29, 78), score(57, 70)), TODAY)).isEmpty();
        // 기기가 다르거나 알 수 없음
        assertThat(ScoreDelta.fourWeeks(
            List.of(score(0, 78), new ScoreMeasurement(TODAY.minusDays(28), 70, "other")), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(new ScoreMeasurement(TODAY, 78, null),
            new ScoreMeasurement(TODAY.minusDays(28), 70, null)), TODAY)).isEmpty();
        // 0점은 측정값이 아님, 미래 날짜, 같은 날 서로 다른 값
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(28, 0)), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(score(-1, 78), score(27, 70)), TODAY)).isEmpty();
        assertThat(ScoreDelta.fourWeeks(List.of(score(0, 78), score(28, 70), score(28, 71)), TODAY)).isEmpty();
    }

    // ---------------------------------------------------------------- 횟수 제한

    @Test
    void writeLimitIsPerUserAndResetsEachMinute() {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(15_000L);
        ChallengeRateLimiter limiter = new ChallengeRateLimiter(2, clock);
        limiter.check("a");
        limiter.check("a");

        assertThatThrownBy(() -> limiter.check("a"))
            .isInstanceOfSatisfying(ChallengeException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(429);
                assertThat(e.getRetryAfterSeconds()).isEqualTo(45);
            });
        limiter.check("b");
        when(clock.millis()).thenReturn(60_000L);
        limiter.check("a");
    }
}
