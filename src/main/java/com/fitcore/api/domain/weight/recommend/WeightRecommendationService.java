package com.fitcore.api.domain.weight.recommend;

import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.fitcore.api.domain.exercise.repository.ExerciseTierRepository;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.user.components.UserComponent;
import com.fitcore.api.domain.user.dto.PainAreas;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.weight.engine.WeightEngine;
import com.fitcore.api.domain.weight.feedback.WeightFeedbackService;
import com.fitcore.api.domain.weight.gym.WeightEquipmentService;
import com.fitcore.api.domain.weight.history.WeightEvidence;
import com.fitcore.api.domain.weight.history.WeightHistoryService;
import com.fitcore.api.domain.weight.recommend.WeightRecommendRequest.PreviousSet;
import com.fitcore.api.domain.weight.recommend.WeightRecommendation.Recent;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import static com.fitcore.api.domain.weight.recommend.WeightMaps.child;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.flag;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.maps;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.number;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.numbers;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.text;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.whole;

/**
 * 기록, 장비, 트레이너 처방을 모아 WeightEngine 에 묻고 답을 한 번 더 거른다. 중량은 엔진만 정한다. 여기서는 엔진의 답을
 * null 로 바꿀 수만 있고 다른 숫자로 바꾸지 않는다.
 *
 * <p>통증이 있거나 이 운동의 기록이 없으면 엔진이나 트레이너 처방이 무엇을 주든 kg 은 null 이다. AI 는 부르지 않는다.
 *
 * <p>전체 무게, 한 손 무게, 보조 무게는 서로 바꾸지 않는다. 단위를 모르거나 다른 기록은 숫자를 버리고 통증만 본다.
 *
 * <p>트랜잭션을 열지 않는다. 조회 하나가 실패해도 루틴 저장까지 되돌리지 않기 위해서다.
 */
@Slf4j
@Service
public class WeightRecommendationService {
    static final String VERSION = "weight-1";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** WorkoutSetRequest 가 받는 최대 중량. */
    private static final double MAX_KG = 500;
    /** 기록 패키지가 오늘 컨디션에서 피로로 보는 근육통 점수와 같다. */
    private static final int SORE = 4;
    private static final double SHORT_SLEEP_HOURS = 6;
    /** 드는 무게 전체가 아닌 단위. */
    private static final Set<String> LOADS_IN_PART = Set.of("PER_HAND_KG", "ASSIST_KG");

    private final SecurityUtils securityUtils;
    private final UserComponent userComponent;
    private final ExerciseTierRepository exercises;
    private final WeightHistoryService histories;
    private final WeightEquipmentService equipments;
    /** 트레이너 기능이 꺼져 있으면 빈이 없을 수 있다. 그때는 처방도 없고 회원 기록을 볼 트레이너도 없다. */
    private final ObjectProvider<WeightPrescriptionService> trainers;
    private final WeightFeedbackService feedback;
    private final Function<WeightEngine.Request, WeightEngine.Recommendation> engine;

    @Autowired
    public WeightRecommendationService(
        SecurityUtils securityUtils, UserComponent userComponent, ExerciseTierRepository exercises,
        WeightHistoryService histories, WeightEquipmentService equipments,
        ObjectProvider<WeightPrescriptionService> trainers, WeightFeedbackService feedback) {
        this(securityUtils, userComponent, exercises, histories, equipments, trainers, feedback,
            WeightEngine::recommend);
    }

    WeightRecommendationService(
        SecurityUtils securityUtils, UserComponent userComponent, ExerciseTierRepository exercises,
        WeightHistoryService histories, WeightEquipmentService equipments,
        ObjectProvider<WeightPrescriptionService> trainers, WeightFeedbackService feedback,
        Function<WeightEngine.Request, WeightEngine.Recommendation> engine) {
        this.securityUtils = securityUtils;
        this.userComponent = userComponent;
        this.exercises = exercises;
        this.histories = histories;
        this.equipments = equipments;
        this.trainers = trainers;
        this.feedback = feedback;
        this.engine = engine;
    }

    /**
     * 운동 하나를 계산하는 데 쓰는 저장된 사실.
     *
     * @param mixedUnits 이 운동을 한 손 무게나 보조 무게로도 재는지. 그러면 장비를 모르는 기록의 kg 은 전체 무게인지 알 수 없다
     */
    private record Facts(String exerciseId, Map<String, Object> history, Map<String, Object> equipment,
                         Map<String, Object> trainer, boolean painUnchecked, boolean mixedUnits) {

        /** 추천할 중량의 단위. 모르면 null. 시간으로 하는 운동은 어떤 장비로 해도 시간으로 잰다. */
        String unit() {
            String logged = text(history, "unit");
            if ("SECONDS".equals(logged)) return logged;
            if (!equipment.isEmpty()) return text(equipment, "unit");
            return mixedUnits && "KG".equals(logged) ? null : logged;
        }

        /** 숫자를 그대로 비교해도 되는 기록인지. 한 손 무게와 보조 무게는 어느 장비의 기록인지 알 때만 믿는다. */
        boolean comparable(WeightEngine.Session session) {
            return Objects.equals(session.unit(), unit()) && (session.equipmentId() != null || trustsUntraced());
        }

        /** 단위를 적지 않은 세트는 예전 앱이 보낸 것이다. 전체 무게로만 보고 한 손 무게나 보조 무게로 추측하지 않는다. */
        boolean comparable(PreviousSet set) {
            return set.unit() == null ? "KG".equals(unit()) && trustsUntraced() : set.unit().equals(unit());
        }

        /** 어느 장비로 했는지 모르는 숫자를 이 단위로 읽어도 되는지. */
        boolean trustsUntraced() {
            return !("KG".equals(unit()) ? mixedUnits : unit() != null && LOADS_IN_PART.contains(unit()));
        }
    }

    /** 세트 하나에 대해 묻는 것. */
    private record Ask(Integer setIndex, Integer reps, Double rir, String readiness, Double sleepHours,
                       boolean fatigued, boolean pain, List<PreviousSet> today, Integer plannedSets) {
        /** 요청에 적지 않은 오늘의 사실을 오늘 앞서 직접 적은 것으로 채운다. 요청에 있는 값이 먼저다. */
        Ask withToday(Map<String, Object> history, String equipmentId, String unit) {
            Map<String, Object> condition = child(history, "condition");
            Map<String, Object> reported = condition == null ? Map.of() : condition;
            Double sleep = sleepHours == null ? number(reported, "sleepHours") : sleepHours;
            return new Ask(setIndex, reps, rir, readiness == null ? text(reported, "readiness") : readiness, sleep,
                fatigued || sleep != null && sleep < SHORT_SLEEP_HOURS, pain,
                TodaySets.merge(today, maps(history, "today"), equipmentId, unit), plannedSets);
        }
    }

    public WeightRecommendation recommend(WeightRecommendRequest request) {
        if (demo()) {
            // 데모 계정은 방문자가 함께 쓴다. 기록을 읽거나 남기지 않는다.
            return new WeightRecommendation(null, request.exerciseId(), null, "LOW", List.of("NO_HISTORY"), true,
                List.of(), VERSION, false);
        }
        List<PreviousSet> today = request.previousSets() == null ? List.of() : request.previousSets();
        boolean pain = Boolean.TRUE.equals(request.pain()) || today.stream().anyMatch(WeightRecommendationService::hurt);
        boolean fatigued = request.doms() != null && request.doms() >= SORE;
        return decide(facts(request.exerciseId(), request.equipmentId(), profilePainAreas()),
            new Ask(request.setIndex(), request.targetReps(), request.targetRir(), request.readiness(),
                request.sleepHours(), fatigued, pain, today, null));
    }

    /**
     * AI 나 기본 루틴이 적은 중량을 모두 지우고, 계산할 수 있는 본 세트만 다시 채운다. AI 호출이 끝난 뒤에 부르므로 실패해도
     * 던지지 않는다. 그 운동의 중량만 null 로 남고 이미 받은 루틴은 그대로다.
     *
     * @param painAreas 요청과 프로필의 통증 부위. 카탈로그에 있는 운동은 RoutineService 가 이미 걸렀다
     * @return 세트별 추천. 저장하는 루틴에 최근 기록이 들어가지 않도록 세트에 바로 넣지 않는다
     */
    public Map<Prescription, WeightRecommendation> overrideWeights(List<RoutineBlock> blocks, String readiness,
                                                                   Set<String> painAreas) {
        Map<Prescription, WeightRecommendation> decided = new IdentityHashMap<>();
        blocks.forEach(block -> block.getPrescription().forEach(set -> set.setTargetWeightKg(null)));
        if (demo()) {
            return decided;
        }
        for (RoutineBlock block : blocks) {
            List<Prescription> working = block.getPrescription().stream()
                .filter(set -> "working".equalsIgnoreCase(set.getSetType())).toList();
            if (working.isEmpty()) {
                continue;
            }
            try {
                Facts facts = facts(block.getExerciseId(), null, painAreas);
                Map<Prescription, WeightRecommendation> answers = new IdentityHashMap<>();
                for (Prescription set : working) {
                    answers.put(set, decide(facts, new Ask(set.getSetIndex(), set.getTargetReps(),
                        (double) set.getTargetRir(), readiness, null, false, false, List.of(), working.size())));
                }
                // 모든 세트를 정한 뒤에만 채운다. 중간에 실패한 운동에 일부 세트만 중량이 남지 않는다.
                answers.forEach((set, answer) -> set.setTargetWeightKg(
                    answer.weightKg() == null ? null : BigDecimal.valueOf(answer.weightKg())));
                decided.putAll(answers);
            } catch (RuntimeException e) {
                log.warn("event=weight_recommendation_skipped type={}", e.getClass().getSimpleName());
            }
        }
        return decided;
    }

    /** 권한이 없으면 회원의 기록을 읽지 않는다. 읽는 동안 공유가 끝났으면 읽은 것도 내보내지 않는다. */
    public List<Map<String, Object>> memberFeedback(String memberId) {
        WeightPrescriptionService trainer = trainers.getIfAvailable();
        if (trainer == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        trainer.requireTrainerRead(memberId);
        List<Map<String, Object>> found = feedback.forMember(memberId);
        trainer.requireTrainerRead(memberId);
        // 운동 결과만 공유한다. 통증·자세·중단 사유와 자유 메모, 추후 추가되는 필드는 회원에게만 보인다.
        Set<String> shared = Set.of("recommendationId", "exerciseId", "recommendedWeightKg", "decision",
            "actualWeightKg", "actualReps", "actualRir", "failed", "setType", "restSeconds", "recordedAt");
        return found.stream().map(item -> {
            Map<String, Object> safe = new LinkedHashMap<>(item);
            safe.keySet().retainAll(shared);
            return safe;
        }).toList();
    }

    private Facts facts(String exerciseId, String equipmentId, Set<String> painAreas) {
        Map<String, Object> equipment = equipments.current(exerciseId, equipmentId);
        if (equipmentId != null && equipment.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND); // 고른 장비를 모르면 다른 장비로 계산하지 않는다.
        }
        WeightPrescriptionService trainer = trainers.getIfAvailable();
        return new Facts(exerciseId, histories.current(exerciseId), equipment,
            trainer == null ? Map.of() : trainer.current(exerciseId),
            !painAreas.isEmpty() && !inCatalog(exerciseId), equipments.measuredInOtherUnits(exerciseId));
    }

    private WeightRecommendation decide(Facts facts, Ask asked) {
        Map<String, Object> history = facts.history();
        String equipmentId = text(facts.equipment(), "id");
        Ask ask = asked.withToday(history, equipmentId, facts.unit());
        Map<String, Object> condition = child(history, "condition");
        String unit = facts.unit();
        List<WeightEngine.Session> sessions = WeightEvidence.forEquipment(maps(history, "history"), equipmentId)
            .stream().map(source -> session(source, equipmentId, unit)).toList();
        List<WeightEngine.Session> comparable = sessions.stream().filter(facts::comparable).toList();
        boolean pain = ask.pain() || condition != null && flag(condition, "pain");
        Double heaviestKg = comparable.stream().map(WeightRecommendationService::heaviest).filter(Objects::nonNull)
            .max(Double::compare).orElse(null);
        // 컨디션을 읽지 못하면 통증이 없다는 것도 알 수 없으므로 기록이 없는 것과 같이 다룬다.
        boolean known = condition != null && worked(comparable);
        String missing = known ? null : condition == null || !worked(sessions) ? "NO_HISTORY"
            : unit == null || "KG".equals(unit) && facts.mixedUnits() ? "UNIT_UNKNOWN" : "UNIT_MISMATCH";

        WeightLimits limits = WeightLimits.of(facts.trainer(), heaviestKg, LocalDate.now(KST));
        boolean limitsApply = limits.appliesTo(unit, facts.trainer());
        if (!limitsApply) {
            limits = new WeightLimits(null, null, limits.deload()); // 단위가 다른 숫자로 묻지 않는다. 답은 아래에서 거절한다.
        }
        Integer reps = largest(ask.reps(), whole(facts.trainer(), "maxReps"));
        Double rir = largest(ask.rir(), number(facts.trainer(), "targetRir"));
        WeightEngine.Recommendation answer = ask(facts, ask, sessions.stream()
            .map(session -> facts.comparable(session) ? session : painOnly(session, unit)).filter(Objects::nonNull)
            .toList(), condition, pain, limits, reps);

        String refusal = refusal(facts, ask, answer, pain, missing, heaviestKg, limitsApply, limits.maxKg(), reps, rir);
        boolean blocked = pain || answer != null && "STOP".equals(answer.action());
        Set<String> reasons = new LinkedHashSet<>();
        if (answer != null && answer.reasons() != null) {
            reasons.addAll(answer.reasons());
        }
        if (refusal != null) {
            reasons.add(refusal);
        }
        WeightRecommendation result = new WeightRecommendation(null, facts.exerciseId(),
            refusal == null ? answer.targetKg() : null,
            refusal == null ? confidence(answer.confidence()) : "LOW",
            List.copyOf(reasons),
            !blocked && (!known || answer != null && "EXPLORE".equals(answer.action())),
            recent(facts), VERSION, blocked, unit);
        return result.withId(record(facts, asked, answer, result));
    }

    /** 단위가 다른 kg 은 뺀다. 응답에는 단위가 하나뿐이라 60kg 이 한 손 60kg 으로 읽힌다. */
    private static List<Recent> recent(Facts facts) {
        boolean sameUnit = facts.unit() != null
            && facts.unit().equals(text(facts.history(), "unit")) && facts.trustsUntraced();
        String equipmentId = text(facts.equipment(), "id");
        return WeightEvidence.recentOn(maps(facts.history(), "recent"), equipmentId).stream()
            .filter(set -> (facts.unit() != null && equipmentId != null && equipmentId.equals(set.get("equipmentId"))) || sameUnit
                || number(set, "weightKg") == null)
            .map(set -> new Recent(text(set, "date"), number(set, "weightKg"),
            whole(set, "reps"), number(set, "rir"))).toList();
    }

    private static boolean worked(List<WeightEngine.Session> sessions) {
        return sessions.stream().flatMap(session -> session.sets().stream()).anyMatch(set -> !set.warmup());
    }

    /** 무게를 비교할 수 없는 기록이라도 그날 아팠다는 사실은 남긴다. 숫자는 넘기지 않는다. 아프지 않았으면 null. */
    private static WeightEngine.Session painOnly(WeightEngine.Session session, String unit) {
        List<WeightEngine.SetLog> painful = session.sets().stream().filter(WeightEngine.SetLog::pain)
            .map(set -> new WeightEngine.SetLog(null, null, null, null, false, true, false, set.warmup())).toList();
        return painful.isEmpty() ? null : new WeightEngine.Session(
            session.exerciseId(), session.equipmentId(), unit, session.daysAgo(), painful);
    }

    /** 단위를 모르거나 엔진이 받을 수 없는 값이라고 하면 null. 저장된 값의 문제이므로 요청을 실패시키지 않는다. */
    private WeightEngine.Recommendation ask(Facts facts, Ask ask, List<WeightEngine.Session> sessions,
                                            Map<String, Object> condition, boolean pain, WeightLimits limits,
                                            Integer reps) {
        if (facts.unit() == null) return null;
        Map<String, Object> state = condition == null ? Map.of() : condition;
        // 엔진은 중량 목록이나 간격 중 하나만 받는다. 실제 목록이 있으면 간격은 추측일 뿐이다.
        List<Double> weights = numbers(facts.equipment(), "weightsKg");
        Double step = !weights.isEmpty() ? null : facts.equipment().isEmpty()
            ? number(facts.trainer(), "unitKg") : number(facts.equipment(), "unitKg");
        try {
            return engine.apply(new WeightEngine.Request(
                facts.exerciseId(), text(facts.equipment(), "id"),
                goal(text(facts.history(), "goal"), reps), text(facts.history(), "movement"),
                text(facts.history(), "kind"), facts.unit(),
                weights, step, null, null, ask.plannedSets(),
                sessions, today(ask.today().stream().filter(facts::comparable).toList()),
                new WeightEngine.Constraints(null, limits.maxKg(), limits.fixedKg(), false, false),
                new WeightEngine.Condition(
                    ask.readiness() == null ? null : ask.readiness().toUpperCase(Locale.ROOT),
                    flag(state, "returning"), limits.deload(), pain, ask.fatigued() || flag(state, "fatigued"),
                    flag(state, "sameMuscleMaintained"), number(state, "leanMassChangePct"))));
        } catch (IllegalArgumentException e) {
            log.warn("event=weight_engine_refused");
            return null;
        }
    }

    /** kg 을 주지 않을 이유. 없으면 null 이고 엔진의 답을 그대로 쓴다. */
    private static String refusal(Facts facts, Ask ask, WeightEngine.Recommendation answer, boolean pain,
                                  String missing, Double heaviestKg, boolean limitsApply, Double maxKg, Integer reps,
                                  Double rir) {
        if (pain) return "PAIN";
        if (facts.painUnchecked()) return "PAIN_UNCHECKED";
        if (missing != null) return missing;
        if (heaviestKg == null) return "NO_LOAD"; // 맨몸이나 버티는 운동. 기록은 있지만 kg 이 없다.
        if (!limitsApply) return "TRAINER_UNIT_UNKNOWN";
        if (ask.today().stream().anyMatch(WeightRecommendationService::failedWithoutReps)) return "FAILED_SET";
        // 오늘 한 세트를 빼고 물으면 방금 실패한 무게를 다시 권할 수 있다.
        if (today(ask.today().stream().filter(set -> !facts.comparable(set)).toList()).stream()
            .anyMatch(set -> !set.warmup())) return "UNIT_MISMATCH";
        if (answer == null) return "INVALID_INPUT";
        Double kg = answer.targetKg();
        if (kg == null || "STOP".equals(answer.action()) || "NO_LOAD".equals(answer.action())) return "NO_LOAD";
        if (!(kg > 0 && kg <= MAX_KG)) return "OUT_OF_RANGE";
        if (maxKg != null && kg > maxKg) return "OVER_LIMIT";
        // 엔진은 목표 횟수를 받지 않고 자기 범위에 맞는 무게를 준다. 그보다 많이 해야 하면 너무 무겁다.
        if (reps != null && (answer.repsMax() == null || reps > answer.repsMax()
            || rir != null && answer.rirMax() != null && reps + rir > answer.repsMax() + answer.rirMax())) {
            return "TARGET_OUT_OF_RANGE";
        }
        return null;
    }

    /** 목표 횟수에 맞는 범위를 고른다. 초보는 많은 횟수를 할 때가 아니면 초보 기준을 지킨다. */
    private static String goal(String usual, Integer reps) {
        if (reps == null) return usual;
        if (reps > 12) return "ENDURANCE";
        if ("BEGINNER".equals(usual)) return usual;
        return reps <= 5 ? "STRENGTH" : "HYPERTROPHY";
    }

    private static WeightEngine.Session session(Map<String, Object> source, String equipmentId, String unit) {
        Integer daysAgo = whole(source, "daysAgo");
        return new WeightEngine.Session(text(source, "exerciseId"), text(source, "equipmentId"),
            // 장비 ID를 확인한 실제 결과만 등록 시 고정한 단위로 읽는다. 숫자는 환산하지 않는다.
            equipmentId != null && equipmentId.equals(source.get("equipmentId")) ? unit : text(source, "unit"),
            daysAgo == null ? 0 : daysAgo,
            maps(source, "sets").stream().map(set -> new WeightEngine.SetLog(number(set, "kg"), whole(set, "reps"),
                number(set, "rir"), number(set, "rpe"), flag(set, "failure"), flag(set, "pain"),
                flag(set, "poorForm"), flag(set, "warmup"))).toList());
    }

    private static Double heaviest(WeightEngine.Session session) {
        return session.sets().stream()
            .filter(set -> !set.warmup() && set.kg() != null && set.kg() > 0 && set.reps() != null && set.reps() > 0)
            .map(WeightEngine.SetLog::kg).max(Double::compare).orElse(null);
    }

    /** 드롭, 보조, 강제 반복은 혼자 든 능력이 아니라서 엔진에 넘기지 않는다. 통증은 이미 따로 봤다. */
    private static List<WeightEngine.SetLog> today(List<PreviousSet> sets) {
        return sets.stream()
            .filter(set -> set.weightKg() != null && set.reps() != null && set.reps() > 0)
            .filter(set -> set.setType() == null || Set.of("WORKING", "WARMUP").contains(type(set)))
            .map(set -> new WeightEngine.SetLog(set.weightKg(), set.reps(), set.rir(), null,
                Boolean.TRUE.equals(set.failed()), Boolean.TRUE.equals(set.pain()),
                Boolean.TRUE.equals(set.formIssue()), "WARMUP".equals(type(set))))
            .toList();
    }

    private static String type(PreviousSet set) {
        return set.setType() == null ? "WORKING" : set.setType().toUpperCase(Locale.ROOT);
    }

    private static boolean hurt(PreviousSet set) {
        String stop = set.stopReason() == null ? "" : set.stopReason().toLowerCase(Locale.ROOT);
        return Boolean.TRUE.equals(set.pain()) || stop.contains("pain") || stop.contains("통증");
    }

    /** 한 번도 들지 못한 세트는 엔진에 넘길 수 없는데, 빼고 물으면 같은 무게를 다시 권할 수 있다. */
    private static boolean failedWithoutReps(PreviousSet set) {
        return Boolean.TRUE.equals(set.failed()) && (set.reps() == null || set.reps() == 0);
    }

    private static String confidence(String grade) {
        return switch (grade == null ? "" : grade) {
            case "S", "A" -> "HIGH";
            case "B" -> "MEDIUM";
            default -> "LOW";
        };
    }

    /**
     * 추천을 남기고 id 를 받는다. 이유 코드에는 피로나 통증처럼 건강 정보에서 나온 것이 섞이고 recent 는 운동 기록이라서,
     * 자리는 계약대로 두되 값은 비워서 넘긴다. 수면과 컨디션은 이 요청에 직접 적은 값만 넘기고, 체크인이나 앞선 추천에서 읽은 값은
     * 넘기지 않는다.
     */
    private String record(Facts facts, Ask ask, WeightEngine.Recommendation answer, WeightRecommendation result) {
        Integer minReps = whole(facts.trainer(), "minReps");
        Integer maxReps = whole(facts.trainer(), "maxReps");
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("recommendationId", null);
        entry.put("exerciseId", result.exerciseId());
        entry.put("weightKg", result.weightKg());
        entry.put("confidence", result.confidence());
        entry.put("reasons", List.of());
        entry.put("exploration", result.exploration());
        entry.put("recent", List.of());
        entry.put("version", result.version());
        entry.put("blocked", result.blocked());
        entry.put("unit", result.unit());
        entry.put("equipmentId", text(facts.equipment(), "id"));
        entry.put("setIndex", ask.setIndex());
        entry.put("sleepHours", ask.sleepHours());
        entry.put("readiness", ask.readiness() == null ? null : ask.readiness().toUpperCase(Locale.ROOT));
        entry.put("minReps", minReps != null || answer == null ? minReps : answer.repsMin());
        entry.put("maxReps", maxReps != null || answer == null ? maxReps : answer.repsMax());
        return feedback.record(entry);
    }

    private Set<String> profilePainAreas() {
        return userComponent.findById().map(UserProfileEntity::getPainAreas).stream().flatMap(List::stream)
            .filter(Objects::nonNull).map(PainAreas::getArea).filter(StringUtils::hasText)
            .collect(Collectors.toSet());
    }

    /** 기록 패키지가 통증을 확인할 수 있는 id 와 같은 기준이다. "030" 은 30 번 운동으로 보지 않는다. */
    private boolean inCatalog(String exerciseId) {
        return exerciseId.matches("[1-9][0-9]{0,17}") && exercises.existsById(Long.parseLong(exerciseId));
    }

    private boolean demo() {
        return JwtFilter.DEMO_USER_ID.equals(securityUtils.getCurrentUserId());
    }

    @SafeVarargs
    private static <T extends Comparable<T>> T largest(T... values) {
        return Stream.of(values).filter(Objects::nonNull).max(Comparable::compareTo).orElse(null);
    }
}
