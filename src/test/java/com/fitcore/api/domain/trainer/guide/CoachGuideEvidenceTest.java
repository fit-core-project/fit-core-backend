package com.fitcore.api.domain.trainer.guide;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.guide.CoachGuide.Role;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 기능이 일부만 켜졌거나 없는 일을 물었을 때, 낱말만 비슷한 안내가 답이 되지 않는지 짝을 지어 확인한다.
 * 질문은 모두 합성이고 회원 정보는 없다.
 */
class CoachGuideEvidenceTest {
    private static final String SHARING = "fit.trainer.sharing-enabled";
    private static final String PT = "fit.trainer.pt.enabled";
    private static final String SESSIONS = "fit.trainer.pt.sessions.enabled";

    private static final Map<String, List<String>> FLAGS = Map.of(
        "none", List.of(), "sharing", List.of(SHARING), "pt", List.of(PT), "sessions", List.of(PT, SESSIONS),
        "all", List.of(SHARING, PT, SESSIONS));

    /** 꺼진 기능이나 없는 일을 물으면, 문장 부호를 어떻게 섞어도 비운다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        none     | 회원 루틴 보는 방법
        none     | 회원 루틴, 어디서 확인해요
        pt       | 회원 루틴은 어디서 봐요?
        none     | 승인한 회원의 기록을 공유받는 방법
        sessions | 연결된 회원 기록 공유는 어디서 봐요?
        none     | 예약 잡는 방법
        none     | 예약 취소하려면?
        none     | 회원 예약은 어디서 변경해요?
        sharing  | 예약 확인하는 방법
        all      | 알림 해제하는 방법
        all      | 알림 끊는 방법
        all      | 알림을 해제할 수 있나요?
        all      | 루틴 해제하려면?
        all      | 루틴 일정 해제하는 방법
        all      | 참여 코드 해제하는 방법
        all      | 알림 취소하는 방법
        all      | 회원에게 메모 보내는 방법
        all      | PT 횟수 결제하는 방법
        all      | 코치 도우미에서 목표 칼로리 확인하는 방법
        sharing  | 공유한 체성분 기록 보는 방법
        sharing  | 공유한 통증 기록은 어디서 확인해요?
        """)
    void anUnavailableActionNeverBecomesAnotherGuide(String flags, String question) {
        for (String asked : List.of(question, "「" + question + "」…?!", question.replace(" ", " · "))) {
            assertThat(ids(service(flags).search(asked))).as(asked).isEmpty();
        }
    }

    /** 위와 낱말이 겹치지만 안내에 근거가 있는 질문. 순서와 출처까지 원문 그대로 나와야 한다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        sharing  | 회원 루틴 보는 방법                          | shared-records            | /trainer/shares
        sharing  | 연결된 회원 기록 공유는 어디서 봐요?         | shared-records            | /trainer/shares
        pt       | 예약 잡는 방법                               | pt-propose                | /pt-calendar
        pt       | 예약 변경하는 방법                           | pt-change                 | /pt-calendar
        pt       | 끝난 PT 일정도 변경할 수 있나요?             | pt-change                 | /pt-calendar
        none     | 루틴 예약 잡는 방법                          | routine-schedule          | /coaching
        none     | 회원 연결 끊는 방법                          | member-disconnect         | /trainer/members
        none     | 회원을 다시 연결하려면?                      | member-disconnect         | /trainer/members
        none     | 참여 코드 새로 발급하는 방법                 | member-code               | /trainer/members
        none     | 참여 코드로 회원을 연결하는 방법             | member-code               | /trainer/members
        none     | 승인하면 회원 기록이 공유되나요?             | member-approve            | /trainer/members
        none     | 승인했는데 기록 공유가 안 돼요               | member-approve            | /trainer/members
        none     | 일정 거절 알림은 어디서 확인해요?            | coaching-notices          | /coaching
        none     | 코치 도우미가 질문을 저장하나요?             | helper-ask                | /trainer/help
        sessions | 횟수를 연장하면 결제되나요?                  | pt-session-grant          | /pt-calendar
        sessions | 완료로 잘못 기록한 수업을 다시 기록하는 방법 | pt-session-correct        | /pt-calendar
        """)
    void aGroundedQuestionStillGetsItsStepsAndSource(String flags, String question, String id, String path) {
        CoachGuide original = CoachGuides.ALL.stream().map(CoachGuides.Entry::guide)
            .filter(guide -> guide.id().equals(id)).findFirst().orElseThrow();

        for (String asked : List.of(question, "「" + question + "」…?!")) {
            List<CoachGuide> found = service(flags).search(asked);
            assertThat(ids(found)).as(asked).startsWith(id);
            assertThat(found.getFirst()).isEqualTo(original);
            assertThat(found.getFirst().steps()).isNotEmpty();
            assertThat(found.getFirst().path()).isEqualTo(path);
            assertThat(found.getFirst().source()).isEqualTo("/trainer/help#guide-" + id);
        }
    }

    /** 주소나 안내 번호를 그대로 적어도 꺼진 화면이 있다는 사실을 알려 주지 않는다. */
    @Test
    void exactPathsAndAnchorsRevealNothing() {
        for (String flags : FLAGS.keySet()) {
            for (String question : List.of("/pt-calendar 에서 PT 일정 제안하는 방법", "`/trainer/shares` 어디서 봐요?",
                "/trainer/help#guide-pt-session-grant 사용법", "guide-share-comment: 코멘트 남기는 방법")) {
                assertThat(service(flags).search(question)).as(flags + " " + question).isEmpty();
            }
        }
    }

    /** 넓은 질문은 켜진 기능의 안내만 늘어놓는다. */
    @Test
    void ambiguousQuestionsListOnlyEnabledFeatures() {
        assertThat(ids(service("none").search("일정 제안하는 방법")))
            .containsExactly("routine-schedule", "routine-schedule-withdraw");
        assertThat(ids(service("pt").search("일정 제안하는 방법"))).hasSizeLessThanOrEqualTo(3)
            .contains("routine-schedule", "pt-propose");

        for (String flags : FLAGS.keySet()) {
            CoachGuideService service = service(flags);
            for (String question : List.of("일정", "공유", "기록 공유", "회원 기록 확인", "알림", "코드", "PT", "수업", "예약",
                "코멘트", "횟수")) {
                List<CoachGuide> found = service.search(question);
                assertThat(service.guides()).as(flags + " " + question).containsAll(found);
                if (!FLAGS.get(flags).contains(PT)) {
                    assertThat(found).as(flags + " " + question).noneMatch(guide -> guide.path().equals("/pt-calendar"));
                }
                if (!FLAGS.get(flags).contains(SHARING)) {
                    assertThat(found).as(flags + " " + question)
                        .noneMatch(guide -> guide.path().equals("/trainer/shares"));
                }
            }
        }
    }

    /** 지금 문구에만 맞춘 규칙이 아닌지, 실제 안내와 무관한 합성 안내로 확인한다. */
    @Test
    void sideEffectsAndExclusionsAreNotInstructionsInAnyManual() {
        CoachGuide cabinet = new CoachGuide("sample-cabinet", "캐비닛 잠금 해제하기", Role.TRAINER, "sample", "/sample",
            "배정된 캐비닛이 있어야 해요.", List.of("캐비닛 화면에서 번호를 골라요.", "잠금 해제를 눌러요."),
            "해제하면 쿠폰과 이용권이 모두 끝나요. 영수증은 발급되지 않아요. 다시 잠그려면 비밀번호를 새로 적어야 해요.",
            "/sample#cabinet");
        List<CoachGuide> manual = List.of(cabinet);

        for (String unavailable : List.of("쿠폰 해제하는 방법", "이용권 해제할 수 있나요?", "비밀번호 해제하는 방법",
            "캐비닛 영수증 발급하는 방법")) {
            assertThat(CoachGuideSearch.find(unavailable, manual)).as(unavailable).isEmpty();
        }
        for (String grounded : List.of("캐비닛 잠금 해제하는 방법", "캐비닛 번호는 어디서 봐요?", "캐비닛 영수증도 발급되나요?")) {
            assertThat(CoachGuideSearch.find(grounded, manual)).as(grounded).containsExactly(cabinet);
        }
    }

    private static CoachGuideService service(String flags) {
        MockEnvironment environment = new MockEnvironment();
        FLAGS.get(flags).forEach(flag -> environment.setProperty(flag, "true"));
        SecurityUtils securityUtils = mock(SecurityUtils.class);
        when(securityUtils.getCurrentUserId()).thenReturn("synthetic-trainer");
        return new CoachGuideService(securityUtils, mock(TrainerAccess.class), environment);
    }

    private static List<String> ids(List<CoachGuide> guides) {
        return guides.stream().map(CoachGuide::id).toList();
    }
}
