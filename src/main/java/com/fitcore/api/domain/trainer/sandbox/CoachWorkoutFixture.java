package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fitcore.api.domain.exercise.entity.ExerciseTierEntity;
import com.fitcore.api.domain.exercise.repository.ExerciseTierRepository;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.sandbox.CoachFixture.Member;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewView;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;

/**
 * 샌드박스 합성 회원의 최근 석 달 운동 기록을 새로 넣는다. 모두 지어낸 값이고 실제 회원의 기록이 아니다.
 *
 * <p>부르는 쪽이 소유자를 확인하고 합성 계정을 잠근 트랜잭션 안에서 한 번만 부른다. 여기서도 계정, 연결, 빈 기록, 운동 카탈로그를
 * 모두 다시 확인한 뒤에만 쓰고, 하나라도 다르면 예외로 전체를 되돌리게 한다. 이미 있는 행은 고치거나 지우지 않는다.
 *
 * <p>공유는 회원이 화면에서 하는 것과 같은 미리보기와 승인을 거친다. 동의는 만들지 않으므로 없으면 승인에서 실패한다.
 */
@Component
@RequiredArgsConstructor
class CoachWorkoutFixture {
    private static final String ACCOUNT = "SELECT COUNT(*) FROM user_profiles WHERE user_id = ? AND sandbox_owner_id = ?"
        + " AND account_role = ? AND status = 'ACTIVE' AND is_deleted = 0"
        + " AND NOT EXISTS (SELECT 1 FROM social_accounts s WHERE s.user_id = ?)";
    private static final String HISTORY = "SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?";
    private static final String INSERT_SESSION = "INSERT INTO workout_sessions (workout_session_id, user_id, workout_date,"
        + " split_label, time_available_min, duration_min, readiness_level, session_note, created_at, updated_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_SET = "INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order,"
        + " exercise_id, exercise_name_snapshot, set_index, set_type, tracking_mode, weight_kg, reps, rpe, rir, is_failure,"
        + " rest_sec, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'weightReps', ?, ?, ?, ?, ?, ?, ?)";

    private static final double PLATE_KG = 2.5;
    private static final double EMPTY_BAR_KG = 20;
    private static final int SECONDS_PER_SET = 45;
    private static final int PREPARATION_MIN = 10;

    /** 운동 카탈로그(V6)의 번호와 이름. 벤치 말고는 그 회원의 벤치 무게에 비례한다. 덤벨은 한 손 무게다. */
    enum Lift {
        BENCH(30, "바벨 벤치프레스", 1, PLATE_KG, 3, 5, 150),
        INCLINE_PRESS(35, "인클라인 덤벨 체스트프레스", 0.3, 2, 3, 10, 90),
        SHOULDER_PRESS(76, "덤벨 숄더 프레스", 0.22, 2, 3, 10, 90),
        LATERAL_RAISE(82, "덤벨 레터럴 레이즈", 0.1, 1, 3, 15, 60),
        TRICEPS(97, "케이블 트라이셉스 익스텐션", 0.3, PLATE_KG, 3, 12, 60),
        PULLDOWN(52, "랫풀다운", 0.75, PLATE_KG, 4, 10, 90),
        ROW(56, "바벨 로우", 0.75, PLATE_KG, 4, 8, 120),
        CURL(16, "덤벨 컬", 0.14, 1, 3, 12, 60),
        SQUAT(98, "백 스쿼트", 1.2, PLATE_KG, 4, 6, 180),
        ROMANIAN_DEADLIFT(67, "루마니안 데드리프트", 1, PLATE_KG, 3, 8, 150),
        LEG_PRESS(100, "레그 프레스", 1.9, 5, 3, 10, 120),
        LEG_CURL(105, "라잉 레그 컬", 0.45, PLATE_KG, 3, 12, 75),
        CALF_RAISE(111, "스탠딩 카프 레이즈", 0.8, 5, 3, 15, 60);

        final long id;
        final String catalogName;
        private final double ofBench;
        private final double stepKg;
        private final int sets;
        private final int reps;
        private final int restSec;

        Lift(long id, String catalogName, double ofBench, double stepKg, int sets, int reps, int restSec) {
            this.id = id;
            this.catalogName = catalogName;
            this.ofBench = ofBench;
            this.stepKg = stepKg;
            this.sets = sets;
            this.reps = reps;
            this.restSec = restSec;
        }
    }

    /** 앱이 쓰는 분할 이름. 같은 분할도 두 구성을 번갈아 한다. */
    enum Split {
        PUSH("push", List.of(Lift.BENCH, Lift.INCLINE_PRESS, Lift.SHOULDER_PRESS, Lift.TRICEPS),
            List.of(Lift.BENCH, Lift.SHOULDER_PRESS, Lift.LATERAL_RAISE, Lift.TRICEPS)),
        PULL("pull", List.of(Lift.PULLDOWN, Lift.ROW, Lift.CURL), List.of(Lift.ROW, Lift.PULLDOWN, Lift.CURL)),
        LEGS("legs", List.of(Lift.SQUAT, Lift.ROMANIAN_DEADLIFT, Lift.CALF_RAISE),
            List.of(Lift.LEG_PRESS, Lift.LEG_CURL, Lift.CALF_RAISE));

        private final String label;
        private final List<Lift> first;
        private final List<Lift> second;

        Split(String label, List<Lift> first, List<Lift> second) {
            this.label = label;
            this.first = first;
            this.second = second;
        }
    }

    /** 기준일에서 daysAgo 일 전의 운동. bench 는 PUSH 날의 최고 세트이고 다른 날은 0 이다. */
    record Day(int daysAgo, Split split, double benchKg, int benchReps) {
    }

    record Plan(String note, List<Day> days) {
    }

    record WorkSet(int order, Lift lift, int index, String type, BigDecimal weightKg, int reps, int rir, int restSec) {
    }

    record Workout(LocalDate date, String split, int minutes, int availableMin, String readiness, String note,
                   List<WorkSet> sets) {
    }

    /**
     * 회원 번호마다 한 가지 상황. 날짜는 모두 기준일보다 앞이고 가장 오래된 것도 84일 전이라 언제 넣어도 최근 3개월 안이다.
     * 회원마다 14개를 넘지 않는다. 식단 공유와 합해 연결마다 50개까지만 공유할 수 있다.
     */
    static final Map<Integer, Plan> PLANS = Map.of(
        1, new Plan("합성 데모 기록 · 벤치 증량 중", List.of(
            push(84, 60, 6), pull(78), push(73, 62.5, 5), legs(67), push(62, 62.5, 6), pull(55), push(50, 65, 5),
            legs(44), push(38, 67.5, 5), pull(32), push(27, 67.5, 6), push(15, 70, 5), legs(8), push(3, 72.5, 5))),
        2, new Plan("합성 데모 기록 · 벤치 80kg 유지", List.of(
            push(84, 77.5, 5), legs(79), push(74, 77.5, 6), pull(68), push(62, 80, 5), legs(56), push(51, 80, 4),
            push(40, 77.5, 6), pull(34), push(29, 80, 4), push(18, 77.5, 6), push(9, 80, 4), legs(6), push(3, 77.5, 5))),
        3, new Plan("합성 데모 기록 · 벤치 45kg 유지", List.of(
            push(82, 42.5, 8), pull(77), push(72, 42.5, 9), legs(66), push(60, 45, 6), push(48, 45, 8), pull(42),
            push(36, 45, 7), push(25, 42.5, 9), legs(20), push(14, 45, 6), pull(10), push(5, 45, 7))),
        4, new Plan("합성 데모 기록 · 꾸준히 하다가 쉬는 중", List.of(
            push(84, 50, 8), legs(80), push(74, 52.5, 6), pull(69), push(62, 52.5, 8), legs(57), push(50, 55, 6),
            pull(45), push(38, 55, 8), push(27, 57.5, 7), legs(19))),
        5, new Plan("합성 데모 기록 · 한 달째 쉬는 중", List.of(
            push(84, 40, 8), pull(79), push(73, 40, 9), legs(67), push(61, 40, 10), push(48, 40, 11), pull(42),
            push(35, 40, 12), legs(31))),
        6, new Plan("합성 데모 기록 · 운동을 막 시작함", List.of(push(11, 30, 10), legs(7), push(3, 32.5, 8))),
        7, new Plan("합성 데모 기록 · 횟수를 채운 뒤 증량", List.of(
            push(83, 45, 8), legs(78), push(70, 45, 10), pull(64), push(57, 47.5, 8), push(44, 47.5, 10), legs(37),
            push(30, 50, 8), pull(24), push(16, 50, 10), legs(9), push(2, 52.5, 9))),
        8, new Plan("합성 데모 기록 · 강도를 낮춰 진행", List.of(
            push(84, 90, 5), pull(79), push(73, 90, 4), legs(68), push(61, 87.5, 5), push(49, 87.5, 4), pull(43),
            push(37, 85, 5), legs(31), push(25, 85, 4), push(13, 82.5, 5), pull(8), push(4, 80, 6))),
        9, new Plan("합성 데모 기록 · 공유하지 않음", List.of(
            push(82, 65, 6), legs(76), push(69, 67.5, 5), pull(63), push(55, 67.5, 6), push(41, 70, 5), legs(34),
            push(22, 70, 6), pull(12), push(6, 72.5, 5))),
        10, new Plan("합성 데모 기록 · 공유하지 않음", List.of(
            push(80, 35, 10), legs(71), push(59, 35, 12), pull(50), push(39, 37.5, 8), legs(28), push(17, 37.5, 10),
            push(5, 40, 8))));

    private final JdbcTemplate jdbc;
    private final TrainerLinks links;
    private final ExerciseTierRepository catalog;
    private final TrainerShareService shares;

    void seed(CoachFixture data) {
        requireEmptySandbox(data);
        requireCatalog();
        for (Member member : data.members()) {
            List<String> sessionIds = workouts(member.number(), data.baseDate()).stream()
                .map(workout -> insert(member.userId(), workout)).toList();
            if (member.shared()) sessionIds.forEach(sessionId -> share(member, sessionId));
        }
    }

    // ---------------------------------------------------------------- 확인. 문구에 식별자를 넣지 않는다.

    /** 회원이 모두 열 명인지는 부르는 쪽이 보장한다. 여기서는 받은 회원이 모두 이 소유자의 빈 합성 계정인지 본다. */
    private void requireEmptySandbox(CoachFixture data) {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "a transaction is required");
        require(data.baseDate() != null && !data.members().isEmpty(), "the fixture is incomplete");
        require(synthetic(data.trainerId(), data.ownerId(), "TRAINER"), "the trainer is not synthetic");
        Set<Integer> numbers = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        for (Member member : data.members()) {
            require(PLANS.containsKey(member.number()) && numbers.add(member.number()) && userIds.add(member.userId()),
                "the members are not distinct");
            require(synthetic(member.userId(), data.ownerId(), "MEMBER"), "a member is not synthetic");
            require(links.active(member.linkId()) && data.trainerId().equals(links.trainerId(member.linkId()))
                && member.userId().equals(links.memberId(member.linkId())), "a link does not match");
            require(count(HISTORY, member.userId()) == 0, "workouts already exist");
        }
    }

    /** 소유자와 실제 계정은 sandbox_owner_id 가 없어 통과하지 못한다. */
    private boolean synthetic(String userId, String ownerId, String role) {
        return userId != null && ownerId != null && count(ACCOUNT, userId, ownerId, role, userId) == 1;
    }

    /** 공유 화면의 운동 이름은 번호로 카탈로그에서 찾는다. 번호의 뜻이 달라졌으면 다른 운동으로 보이므로 넣지 않는다. */
    private void requireCatalog() {
        Map<Long, ExerciseTierEntity> found = catalog.findAllById(Arrays.stream(Lift.values()).map(lift -> lift.id).toList())
            .stream().collect(Collectors.toMap(ExerciseTierEntity::getId, exercise -> exercise));
        for (Lift lift : Lift.values()) {
            require(found.containsKey(lift.id) && lift.catalogName.equals(found.get(lift.id).getNameKr()),
                "the exercise catalog has changed");
        }
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException("Sandbox workouts were not created: " + reason + ".");
    }

    // ---------------------------------------------------------------- 저장과 공유

    /** 운동 저장 API 처럼 끝난 뒤 한 번에 저장한 시각을 쓴다. 정오라 서버 시간대가 UTC 여도 미래가 되지 않는다. */
    private String insert(String userId, Workout workout) {
        String sessionId = UUID.randomUUID().toString();
        LocalDateTime savedAt = workout.date().atTime(12, 0);
        jdbc.update(INSERT_SESSION, sessionId, userId, workout.date(), workout.split(), workout.availableMin(),
            workout.minutes(), workout.readiness(), workout.note(), savedAt, savedAt);
        jdbc.batchUpdate(INSERT_SET, workout.sets().stream().map(set -> new Object[] {
            UUID.randomUUID().toString(), sessionId, set.order(), Long.toString(set.lift().id), set.lift().catalogName,
            set.index(), set.type(), set.weightKg(), set.reps(), 10 - set.rir(), set.rir(), set.rir() == 0 ? 1 : 0,
            set.restSec(), savedAt}).toList());
        return sessionId;
    }

    private void share(Member member, String sessionId) {
        PreviewView preview = shares.preview(member.userId(),
            new PreviewRequest(member.linkId(), ShareItemType.WORKOUT, sessionId));
        shares.create(member.userId(), new CreateRequest(member.linkId(), ShareItemType.WORKOUT, sessionId,
            preview.previewHash(), preview.noticeVersion(), true));
    }

    // ---------------------------------------------------------------- 계획

    static List<Workout> workouts(int number, LocalDate baseDate) {
        Plan plan = PLANS.get(number);
        List<Workout> workouts = new ArrayList<>();
        double benchKg = 0;
        for (int i = 0; i < plan.days().size(); i++) {
            Day day = plan.days().get(i);
            // 벤치를 하지 않은 날의 무게는 마지막 벤치를 따른다. 계획은 언제나 PUSH 로 시작한다.
            if (day.split() == Split.PUSH) benchKg = day.benchKg();
            List<WorkSet> sets = sets(i % 2 == 0 ? day.split().first : day.split().second, benchKg, day.benchReps());
            int seconds = sets.stream().mapToInt(set -> SECONDS_PER_SET + set.restSec()).sum();
            int minutes = PREPARATION_MIN + Math.ceilDiv(seconds, 60);
            workouts.add(new Workout(baseDate.minusDays(day.daysAgo()), day.split().label, minutes,
                Math.ceilDiv(minutes, 15) * 15, i % 5 == 3 ? "high" : i % 7 == 5 ? "low" : "normal", plan.note(), sets));
        }
        return workouts;
    }

    private static List<WorkSet> sets(List<Lift> lifts, double benchKg, int benchReps) {
        List<WorkSet> sets = new ArrayList<>();
        for (int order = 1; order <= lifts.size(); order++) {
            Lift lift = lifts.get(order - 1);
            if (lift == Lift.BENCH) {
                addBench(sets, order, benchKg, benchReps);
                continue;
            }
            BigDecimal weight = rounded(benchKg * lift.ofBench, lift.stepKg);
            for (int index = 1; index <= lift.sets; index++) {
                boolean last = index == lift.sets;
                // 그날의 마지막 세트만 더 못 할 때까지 한다.
                boolean failure = last && order == lifts.size();
                sets.add(new WorkSet(order, lift, index, failure ? "failure" : "working", weight,
                    failure ? lift.reps - 2 : last ? lift.reps - 1 : lift.reps, failure ? 0 : 2, lift.restSec));
            }
        }
        return sets;
    }

    /** 준비 세트 둘, 그날의 최고 세트 하나, 무게를 낮춘 세트 둘. 최고 세트만 계획의 무게와 횟수다. */
    private static void addBench(List<WorkSet> sets, int order, double benchKg, int benchReps) {
        int rest = Lift.BENCH.restSec;
        BigDecimal lighter = rounded(benchKg * 0.9, PLATE_KG);
        BigDecimal half = rounded(Math.max(EMPTY_BAR_KG, benchKg * 0.5), PLATE_KG);
        BigDecimal most = rounded(Math.max(EMPTY_BAR_KG, benchKg * 0.7), PLATE_KG);
        sets.add(new WorkSet(order, Lift.BENCH, 1, "warmup", half, 8, 6, 60));
        sets.add(new WorkSet(order, Lift.BENCH, 2, "warmup", most, 5, 5, 60));
        sets.add(new WorkSet(order, Lift.BENCH, 3, "working", BigDecimal.valueOf(benchKg), benchReps, 1, rest));
        sets.add(new WorkSet(order, Lift.BENCH, 4, "working", lighter, benchReps + 1, 2, rest));
        sets.add(new WorkSet(order, Lift.BENCH, 5, "working", lighter, benchReps, 2, rest));
    }

    private static BigDecimal rounded(double kg, double stepKg) {
        return BigDecimal.valueOf(Math.max(1, Math.round(kg / stepKg)) * stepKg);
    }

    private static Day push(int daysAgo, double benchKg, int benchReps) {
        return new Day(daysAgo, Split.PUSH, benchKg, benchReps);
    }

    private static Day pull(int daysAgo) {
        return new Day(daysAgo, Split.PULL, 0, 0);
    }

    private static Day legs(int daysAgo) {
        return new Day(daysAgo, Split.LEGS, 0, 0);
    }
}
