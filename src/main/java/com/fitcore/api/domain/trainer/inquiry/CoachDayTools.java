package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.time.DayOfWeek;
import java.time.format.TextStyle;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 이번 주나 다음 주의 한 요일에 잡힌 PT 일정을 답한다. 요일을 KST 날짜로 바꾸기만 하고, 읽기 전후의 권한 확인과 조회, 문구는
 * CoachRosterTools 의 AGENDA 를 그대로 쓴다. 질문 문장은 해석하지 않는다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
class CoachDayTools {
    private final CoachRosterTools rosterTools;

    private enum Week {
        THIS_WEEK("이번 주", 0), NEXT_WEEK("다음 주", 1);

        private final String label;
        private final int ahead;

        Week(String label, int ahead) {
            this.label = label;
            this.ahead = ahead;
        }
    }

    /**
     * @param trainerId 로그인한 트레이너 본인이어야 한다.
     * @param linkId    지금 고른 회원. null 이면 트레이너의 전체 일정이다.
     * @param period    THIS_WEEK_MON ~ THIS_WEEK_SUN, NEXT_WEEK_MON ~ NEXT_WEEK_SUN. 한 주는 월요일부터 일요일까지다.
     * @throws BusinessException 모르는 기간은 400, 볼 수 없는 연결은 이유와 관계없이 404
     */
    public CoachToolResult answer(String trainerId, String linkId, String period) {
        for (Week week : Week.values()) {
            for (DayOfWeek day : DayOfWeek.values()) {
                if (!(week.name() + "_" + day.name().substring(0, 3)).equals(period)) continue;
                return rosterTools.agendaOn(trainerId, linkId,
                    week.label + " " + day.getDisplayName(TextStyle.FULL, Locale.KOREAN),
                    today -> today.with(day).plusWeeks(week.ahead));
            }
        }
        // 받은 값은 오류에 넣지 않는다. 자유 입력이 응답이나 로그에 남지 않게 한다.
        throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }
}
