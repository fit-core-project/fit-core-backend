package com.fitcore.api.domain.trainer.care;

import java.math.BigDecimal;
import java.util.List;

/**
 * 트레이너 회원 관리 화면의 응답 모양. 연결·공유 ID 말고는 식별자를 넣지 않는다. 날짜는 KST {@code YYYY-MM-DD}, 시각은
 * {@code HH:mm} 이다.
 *
 * <p>허락하지 않은 항목은 수와 날짜가 null, 목록이 빈 배열이다. 기록이 숨겨져 있는지는 어디에도 드러내지 않는다. 모르는 값은 0 이
 * 아니라 null 이다.
 *
 * <p>Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 응답 둘의 toString 을 가린다.
 */
public final class CareContract {
    private static final String REDACTED = "[redacted]";

    private CareContract() {
    }

    public record CareList(String today, List<CareMember> members) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** targets 는 허락하지 않았으면 null 이고, 허락했지만 저장한 목표가 없으면 값이 모두 null 이다. */
    public record CareDetail(
        String today, int days, CareMember member, List<CareWorkout> workouts, List<CareDietDay> dietDays,
        List<CareBody> body, CareTargets targets
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /**
     * sharing 은 지금 유효한 기록 제공 동의가 있는지이고, 공유한 기록이 있다는 뜻이 아니다. 7일은 오늘을 포함한다.
     *
     * @param workouts7d 공유한 운동의 수
     * @param dietDays7d 공유한 식단이 있는 날의 수
     */
    public record CareMember(
        String linkId, String name, boolean sharing, boolean bodyAllowed, boolean targetsAllowed, List<String> attention,
        String lastWorkoutDate, String lastDietDate, Integer workouts7d, Integer dietDays7d, CarePt pt
    ) {
    }

    /**
     * remaining 은 등록한 횟수가 없으면 null 이고 0(소진)과 다르다. 확정과 대기는 섞지 않는다.
     *
     * @param today 오늘의 확정 수업과 아직 시작하지 않은 대기 예약, 이른 시각부터
     */
    public record CarePt(
        Long remaining, Long completed, CareSlot nextConfirmed, CareSlot nextPending, int pendingCount,
        List<CareSlot> today
    ) {
    }

    /** status 는 CONFIRMED 나 PENDING. */
    public record CareSlot(String date, String startTime, String endTime, String status) {
    }

    public record CareWorkout(String date, String shareId, Integer durationMinutes, List<CareExercise> exercises) {
    }

    /** comparison 이 UNKNOWN 이면 previousDate 는 null, previousSets 는 비어 있다. */
    public record CareExercise(
        String name, String unit, List<CareSet> sets, String previousDate, List<CareSet> previousSets, String comparison
    ) {
    }

    public record CareSet(BigDecimal kg, Integer reps, String kind) {
    }

    /** 공유한 음식만의 합이고 하루 전체 섭취량이 아니다. 단백질을 모르는 음식이 하나라도 있으면 proteinG 는 null 이다. */
    public record CareDietDay(String date, Integer kcal, BigDecimal proteinG, List<CareFood> items) {
    }

    public record CareFood(String shareId, String meal, String name, Integer kcal, BigDecimal proteinG) {
    }

    public record CareBody(String date, BigDecimal weightKg, BigDecimal bodyFatPct, BigDecimal muscleKg) {
    }

    public record CareTargets(BigDecimal kcal, BigDecimal proteinG) {
    }
}
