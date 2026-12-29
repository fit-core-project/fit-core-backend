package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;

/** The model can propose tools, never additional subjects, members or periods without evidence. */
final class CoachGrounding {
    private CoachGrounding() {}

    private static boolean has(List<String> terms, String words) {
        for (String word : words.split(" ")) if (terms.contains(word)) return true;
        return false;
    }

    static boolean permits(List<String> words, Subject subject, Subject last, Who who) {
        if (words.isEmpty() || has(words, "다른 취소 변경 수정 승인 삭제 추가 철회 초대 신청")) return false;
        boolean continuation = subject == last && !has(words,
            "피티 수업 세션 출석 운동 일정 스케줄 예약 식단 단백질 칼로리 체중 인바디 중량 벤치 벤치프레스 체성분");
        if (subject instanceof Ranking || subject == Topic.INACTIVE || subject == Topic.PT_UNSCHEDULED) {
            if (who == Who.ONE || who == Who.TRAINER) return false;
            if (!continuation && who != Who.EVERYONE && !has(words, "전체 누가 누구 명단 목록 몇명 모두 전부 어떤 회원")) {
                return false;
            }
        }
        if (continuation && has(words, "그럼 그러면 그때 그중 그리고 다시 도 이번에는 이전 그대로 오늘 다음주 이번주 이번달 지난달"
            + " 세달 삼개월 이주 보름 월요일 화요일 수요일 목요일 금요일 토요일 일요일")) return true;
        boolean attendance = has(words, "출석 참석 출석률 참석률 불참 노쇼 결석 참여율")
            || has(words, "피티 레슨 수업") && has(words, "방문 나오다 빠지다")
            || has(words, "안 못") && words.contains("나오다");
        boolean stall = has(words, "제자리 정체 정체기 멈춤 안늘다 부진 그대로") || has(words, "안 못")
            && has(words, "증량 늘다 오르다 증가 중량 무게");
        if (subject == Ranking.LOW_ATTENDANCE) return attendance && has(words, "낮다 적다 못 안 부진");
        if (subject == Ranking.ROSTER_PLATEAU) return stall;
        return switch ((Topic) subject) {
            case PT_BALANCE -> has(words, "잔여 잔량 차감 소진 남다 남은 남았어 횟수 회차 이용권 사용 몇회 몇번 회 보유 등록");
            case PT_UNSCHEDULED -> has(words, "미예약 무예약 안 못 없다 비다 비어 아직 없이");
            case INACTIVE -> has(words, "공백 미운동 미방문 쉬다 미참여 미출석 나오다 안 못 없다");
            case AGENDA -> has(words, "일정 예약 피티 수업 세션 레슨 스케줄 시간 약속 달력 잡힌 예정 날짜 잡혀 방문");
            case ATTENDANCE -> attendance;
            case WORKOUT_DATES -> has(words, "운동 훈련 헬스 헬스장 방문 한날 다녀오다");
            case BENCH_TREND -> has(words, "벤치 벤치프레스");
            case PLATEAU -> stall || has(words, "중량 무게 볼륨 근력");
            case CALORIE_DEFICIT -> has(words, "칼로리 열량 적자 마이너스 에너지 소모");
            case PROTEIN_GOAL -> words.contains("단백질");
            case BODY_TREND -> has(words, "체성분 인바디 체중 몸무게 체지방 체지방률 골격근량 근육량 감량");
            default -> false;
        };
    }

    static boolean period(List<String> words, When period, CoachIntent input, boolean multiple, When last, Subject subject) {
        if (has(words, "지난주 어제 모레 한달 두달 일주일 주말 평일 분기")) return false;
        if (period instanceof Day day) {
            if (day == input.period() || day == last && words.contains("그때")) return true;
            String name = "월화수목금토일".charAt(day.ordinal() % 7) + "요일";
            return words.contains(name) && words.contains(day.ordinal() < 7 ? "이번주" : "다음주");
        }
        if (!multiple && input.block() == CoachIntent.Block.PERIOD) return false;
        if (period == input.period() || period == subject.usual() || period == last
            && has(words, "그럼 그러면 그때 그중 이어서 그리고 그대로 다시")) return true;
        return switch ((Period) period) {
            case NEXT_WEEK -> words.contains("다음주");
            case LAST_MONTH -> has(words, "지난달 저번달");
            case TODAY -> words.contains("오늘");
            case THIS_WEEK -> has(words, "이번주 주간");
            case THIS_MONTH -> has(words, "이번달 이달 월간");
            case LAST_14_DAYS -> has(words, "이주 이주일 보름 십사일");
            case LAST_3_MONTHS -> has(words, "세달 삼개월");
        };
    }
}
