package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.ExerciseSet;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 담당 회원의 벤치 추세, 정체, 칼로리 적자, 단백질, 체성분 질문에 답한다. 회원이 이 트레이너에게 하나씩 공유한 기록만
 * TrainerShareService 로 읽는다. 질문과 답, 식별자는 저장하거나 로그로 남기지 않는다.
 *
 * <p>체성분과 영양 목표는 항목 공유(ShareNotice)에 들어 있지 않다. 회원이 이 연결에 따로 켰을 때만(CoachMetricGrants) 읽고,
 * 아니면 DB 에 값이 있어도 조회하지 않으며 있는지도 알리지 않는다.
 *
 * <p>역할·연결·동의를 읽기 전과 답하기 직전에 모두 확인한다. 트랜잭션을 열지 않는 이유는 CoachInquiryService 와 같다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachHealthTools {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 소문자 UUID. 대소문자만 다른 값이 DB 에서 같은 연결로 잡히지 않게 한다. */
    private static final String LINK_ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    /** 변형 동작은 무게가 크게 달라 섞지 않는다 (weight.history.Exercise 의 BENCH 와 같은 기준). */
    private static final Set<String> BENCH = Set.of("바벨 벤치프레스", "barbell bench press");
    private static final Set<String> WORK_SETS = Set.of("working", "failure");
    /** 운동 기록 API 가 받는 상한. 이보다 크면 단위 착오로 보고 쓰지 않는다. */
    private static final BigDecimal MAX_WEIGHT_KG = BigDecimal.valueOf(500);
    private static final int MAX_REPS = 50;

    /** 어느 하루가 잘못 적혀도 두 날씩 비교한 기울기의 중앙값이 뒤집히지 않는 가장 작은 수. */
    private static final int MIN_DAYS = 5;
    private static final int MIN_TREND_SPAN = 7;
    /** 전체 기간의 변화가 중앙값의 2.5% 보다 작으면 변화로 보지 않는다. */
    private static final double MIN_CHANGE = 0.025;
    private static final int PLATEAU_SPAN = 21;
    private static final int PLATEAU_SESSIONS = 3;
    private static final int MAX_DAY_ROWS = 10;

    /** 회원이 공유에 동의하는 체성분 기간. 오늘을 포함한다. */
    private static final int BODY_DAYS = 90;
    /** 목표 저장 API 가 받는 상한. 벗어난 값은 믿지 않는다. */
    private static final BigDecimal MAX_KCAL_TARGET = BigDecimal.valueOf(10_000);
    private static final BigDecimal MAX_PROTEIN_TARGET_G = BigDecimal.valueOf(1_000);
    private static final String BODY_RECORDS =
        "SELECT body_composition_snapshot FROM user_profiles WHERE user_id = ? AND is_deleted = 0";
    private static final String KCAL_TARGET =
        "SELECT kcal_goal FROM nutrition_targets WHERE user_id = ? AND is_deleted = 0";
    private static final String PROTEIN_TARGET =
        "SELECT protein_g_min FROM nutrition_targets WHERE user_id = ? AND is_deleted = 0";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Source WORKOUTS = new Source("회원이 공유한 운동 기록", "/trainer/shares");
    private static final Source DIETS = new Source("회원이 공유한 식단 기록", "/trainer/shares");
    private static final Source ENERGY = new Source(CoachInquiryService.ENERGY_SOURCE, "/trainer/help");
    private static final Source SHARING = new Source("기록 공유 항목", "/trainer/shares");
    private static final Source BODY = new Source("회원이 공유한 체성분 변화", "/trainer/shares");
    private static final Source TARGETS = new Source("회원이 공유한 오늘 영양 목표", "/trainer/shares");
    private static final String TREND_QUESTION = "최근 3개월 벤치 추세";
    private static final String PLATEAU_QUESTION = "최근 3개월 벤치 정체 여부";
    private static final String PROTEIN_QUESTION = "최근 14일 단백질 기록";
    private static final String DEFICIT_QUESTION = "이번 주 칼로리 적자";

    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final TrainerShareService shares;
    private final CoachInquiryService inquiries;
    private final JdbcTemplate jdbc;

    private Clock clock = Clock.system(KST);
    /** 없으면 두 지표 모두 꺼진 것이다. */
    private CoachMetricGrants grants;

    @Autowired(required = false)
    void setGrants(CoachMetricGrants grants) {
        this.grants = grants;
    }

    private enum Topic { BENCH_TREND, PLATEAU, CALORIE_DEFICIT, PROTEIN_GOAL, BODY_TREND }

    private enum Period { TODAY, THIS_WEEK, NEXT_WEEK, THIS_MONTH, LAST_MONTH, LAST_14_DAYS, LAST_3_MONTHS }

    /** 확인할 때의 상대와 권한·동의 세대. 끊겼다가 바로 이어져도 세대가 달라 같지 않다. */
    private record Party(String memberId, long trainerEpoch, long memberEpoch, long sensitiveEpoch) {
    }

    /** 양 끝을 포함하는 KST 날짜. */
    private record Range(String label, LocalDate from, LocalDate to) {
        boolean contains(LocalDate date) {
            return !date.isBefore(from) && !date.isAfter(to);
        }

        @Override
        public String toString() {
            return "%s(%s)".formatted(label, from.equals(to) ? from : from + "~" + to);
        }
    }

    /** 하루의 최고 세트. 무게가 같으면 횟수가 많은 쪽이다. */
    private record Top(LocalDate date, BigDecimal weightKg, int reps) {
        static final BinaryOperator<Top> BEST =
            BinaryOperator.maxBy(Comparator.comparing(Top::weightKg).thenComparingInt(Top::reps));

        Row row(String label) {
            return new Row("%s (%s)".formatted(label, date), "%skg × %d회".formatted(plain(weightKg), reps));
        }
    }

    /** 하루의 공유 식단. 단백질을 적지 않은 식단은 0g 이 아니라 모르는 값으로 센다. */
    private record Protein(BigDecimal grams, int known, int unknown) {
        Protein plus(Protein other) {
            return new Protein(grams.add(other.grams), known + other.known, unknown + other.unknown);
        }

        String text() {
            if (known == 0) return "단백질 미기록 (식단 %d개)".formatted(unknown);
            return "%sg (식단 %d개)".formatted(plain(grams), known) + (unknown == 0 ? "" : " + 미기록 %d개".formatted(unknown));
        }
    }

    /** 하루의 공유 식단 열량. 열량은 식단마다 반드시 적혀 있으므로 0 도 적힌 값이다. */
    private record Meals(BigDecimal kcal, int count) {
        Meals plus(Meals other) {
            return new Meals(kcal.add(other.kcal), count + other.count);
        }
    }

    /** 지금 저장된 목표. null 은 정하지 않았다는 뜻이고 0 과 다르다. 지난 날의 목표는 저장되어 있지 않다. */
    private record Target(BigDecimal value) {
        boolean comparable() {
            return value != null && value.signum() > 0;
        }
    }

    private record Budget(Target target, Map<LocalDate, Meals> days) {
    }

    /** 회원이 공유하는 체성분 세 가지. 범위는 저장할 때의 검증(BodyComposition)과 같고, 벗어난 값은 모르는 값이다. */
    private enum Metric {
        WEIGHT("체중", "bodyWeightKg", "kg", "kg", 20, 300),
        MUSCLE("골격근량", "skeletalMuscleMassKg", "kg", "kg", 5, 100),
        FAT("체지방률", "bodyFatPct", "%", "%p", 1, 60);

        private final String label;
        private final String field;
        private final String unit;
        private final String changeUnit;
        private final BigDecimal min;
        private final BigDecimal max;

        Metric(String label, String field, String unit, String changeUnit, int min, int max) {
            this.label = label;
            this.field = field;
            this.unit = unit;
            this.changeUnit = changeUnit;
            this.min = BigDecimal.valueOf(min);
            this.max = BigDecimal.valueOf(max);
        }

        Optional<BigDecimal> read(JsonNode record) {
            return Optional.of(record.path(field)).filter(JsonNode::isNumber).map(JsonNode::decimalValue)
                .filter(value -> value.compareTo(min) >= 0 && value.compareTo(max) <= 0);
        }

        /** 첫 측정과 마지막 측정만 비교한다. 측정이 하나면 변화는 0 이 아니라 모르는 값이다. */
        Row row(TreeMap<LocalDate, BigDecimal> values) {
            if (values.isEmpty()) return new Row(label, "확인할 수 있는 기록 없음");
            LocalDate from = values.firstKey();
            LocalDate to = values.lastKey();
            String first = plain(values.get(from)) + unit;
            if (from.equals(to)) return new Row("%s (%s)".formatted(label, from), first + " (비교할 다른 날 기록 없음)");
            BigDecimal change = values.get(to).subtract(values.get(from));
            return new Row("%s (%s → %s)".formatted(label, from, to), "%s → %s (%s%s)".formatted(first,
                plain(values.get(to)) + unit, change.signum() > 0 ? "+" : "", plain(change) + changeUnit));
        }
    }

    public CoachToolResult answer(String trainerId, String linkId, String topic, String period) {
        Topic asked = of(Topic.class, topic);
        Period when = of(Period.class, period);
        Party party = enter(trainerId, linkId);
        LocalDate today = LocalDate.now(clock.withZone(KST));
        Range range = range(when, today);
        CoachToolResult result;
        if (range.from().isAfter(today)) {
            result = new CoachToolResult(range + "는 아직 오지 않아 기록이 없어요. 지난 기간으로 다시 물어봐 주세요.",
                List.of(), List.of(), List.of(TREND_QUESTION, PROTEIN_QUESTION));
        } else {
            result = switch (asked) {
                case BENCH_TREND, PLATEAU -> bench(asked, trainerId, linkId, range);
                case PROTEIN_GOAL -> protein(trainerId, linkId, party.memberId(), range, today);
                case CALORIE_DEFICIT -> deficit(trainerId, linkId, party.memberId(), when, range, today);
                case BODY_TREND -> bodyTrend(trainerId, linkId, party.memberId(), range, today);
            };
        }
        if (!party.equals(enter(trainerId, linkId))) throw notFound();
        return result;
    }

    /** 트레이너가 아니면 403, 남의 연결·끝난 연결·없는 동의·샌드박스 경계를 넘는 요청은 모두 같은 404 다. */
    private Party enter(String trainerId, String linkId) {
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long trainerEpoch = access.epoch(trainerId);
        access.requireTrainer(trainerId);
        if (access.outsideOwnSandbox(trainerId)) throw notFound();
        if (linkId == null || !linkId.matches(LINK_ID) || !links.active(linkId)
            || !trainerId.equals(links.trainerId(linkId))) {
            throw notFound();
        }
        String memberId = links.memberId(linkId);
        long memberEpoch = access.epoch(memberId);
        if (access.separatedBySandbox(trainerId, memberId)) throw notFound();
        return new Party(memberId, trainerEpoch, memberEpoch,
            consent.sensitiveEpoch(memberId).orElseThrow(CoachHealthTools::notFound));
    }

    /**
     * 회원이 따로 켠 지표만 읽는다. 꺼져 있으면 read 를 부르지 않아 원본을 조회하지 않는다. 읽은 뒤에도 같은 revision 으로 켜져
     * 있어야 내보내므로 그 사이의 철회와 다시 켜기가 모두 걸린다. 꺼짐, 확인 실패, 읽기 실패는 모두 빈 값이라 답에서 구분되지
     * 않는다. 원인 메시지에는 기록이 섞일 수 있어 남기지 않는다.
     */
    private <T> Optional<T> granted(String trainerId, String linkId, Predicate<Grant> metric, Supplier<T> read) {
        if (grants == null) return Optional.empty();
        try {
            Grant before = grants.lookup(trainerId, linkId);
            if (before == null || !metric.test(before) || before.revision() == null || before.revision().isBlank()) {
                return Optional.empty();
            }
            T value = read.get();
            return before.equals(grants.lookup(trainerId, linkId)) ? Optional.of(value) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    // ---- 벤치 ----

    private CoachToolResult bench(Topic topic, String trainerId, String linkId, Range range) {
        List<ShareContent> workouts;
        try {
            workouts = shared(trainerId, linkId, ShareItemType.WORKOUT, range);
        } catch (RuntimeException e) {
            return unreadable(WORKOUTS);
        }
        Map<LocalDate, Top> byDay = new TreeMap<>();
        Set<LocalDate> unknown = new HashSet<>();
        for (ShareContent workout : workouts) {
            LocalDate date = LocalDate.parse(workout.date());
            workout.exercises().stream().filter(exercise -> BENCH.contains(key(exercise.name())))
                .flatMap(exercise -> exercise.sets().stream()).filter(set -> WORK_SETS.contains(set.setType()))
                .forEach(set -> {
                    if (measured(set)) byDay.merge(date, new Top(date, set.weightKg(), set.reps()), Top.BEST);
                    else unknown.add(date);
                });
        }
        unknown.removeAll(byDay.keySet());
        List<Row> rows = new ArrayList<>();
        List<Top> tops = List.copyOf(byDay.values());
        String answer;
        if (tops.isEmpty()) {
            answer = range + " 공유 기록에 무게를 확인할 수 있는 바벨 벤치프레스가 없어 판단하지 않았어요."
                + " 벤치를 하지 않았다는 뜻은 아니에요.";
        } else {
            answer = (topic == Topic.PLATEAU ? plateau(tops, range) : trend(tops, range))
                + " 공유한 기록만 비교했고 다른 벤치 변형은 섞지 않았어요.";
            if (tops.size() > 1) rows.add(tops.getFirst().row("첫 기록"));
            if (tops.size() > 1) {
                BigDecimal latest = tops.getLast().weightKg();
                BigDecimal gap = best(tops).weightKg().subtract(latest);
                answer += " 최근 %skg, 기간 최고 %skg, 차이 %skg이에요."
                    .formatted(plain(latest), plain(best(tops).weightKg()), plain(gap));
            }
            rows.add(tops.getLast().row("최근 기록"));
            rows.add(best(tops).row("최고 기록"));
            rows.add(new Row("비교한 날", tops.size() + "일"));
        }
        if (!unknown.isEmpty()) rows.add(new Row("무게를 알 수 없어 뺀 날", unknown.size() + "일"));
        return new CoachToolResult(answer, List.of(WORKOUTS), List.copyOf(rows),
            List.of(topic == Topic.PLATEAU ? TREND_QUESTION : PLATEAU_QUESTION));
    }

    private static String trend(List<Top> tops, Range range) {
        if (tops.size() < MIN_DAYS || span(tops.getFirst(), tops.getLast()) < MIN_TREND_SPAN) {
            return "%s 바벨 벤치프레스 기록이 %d일뿐이라 추세는 판단하지 않았어요. %d일 이상에 걸친 기록이 %d일 이상 필요해요."
                .formatted(range, tops.size(), MIN_TREND_SPAN, MIN_DAYS);
        }
        return "%s 바벨 벤치프레스 하루 최고 중량은 ".formatted(range) + switch (direction(tops)) {
            case 1 -> "오르는 흐름이에요.";
            case -1 -> "내려가는 흐름이에요.";
            default -> "큰 변화가 없어요.";
        };
    }

    /** 마지막으로 최고 기록을 넘긴 뒤 3주 이상, 세 번 이상 운동했는데도 넘기지 못했고 전체 흐름도 오르지 않을 때만 정체다. */
    private static String plateau(List<Top> tops, Range range) {
        Top best = best(tops);
        int after = tops.size() - 1 - tops.indexOf(best);
        long stale = span(best, tops.getLast());
        if (tops.size() < MIN_DAYS || span(tops.getFirst(), tops.getLast()) < PLATEAU_SPAN) {
            return "%s 바벨 벤치프레스 기록이 부족해 정체인지 판단하지 않았어요. %d일 이상에 걸친 기록이 %d일 이상 필요해요."
                .formatted(range, PLATEAU_SPAN, MIN_DAYS);
        }
        if (stale < PLATEAU_SPAN) {
            return "%s 바벨 벤치프레스는 정체로 보이지 않아요. %s에 이 기간의 최고 기록을 새로 세웠어요."
                .formatted(range, best.date());
        }
        if (after < PLATEAU_SESSIONS) {
            return "%s 바벨 벤치프레스 최고 기록 뒤에 기록된 날이 %d일뿐이라 정체인지 판단하지 않았어요.".formatted(range, after);
        }
        String since = "%s 바벨 벤치프레스는 %s 뒤로 %d일 동안 %d번 운동했지만 최고 기록을 넘지 못했어요."
            .formatted(range, best.date(), stale, after);
        return since + switch (direction(tops)) {
            case 1 -> " 다만 전체 흐름은 오르고 있어 정체로 보지 않았어요.";
            case -1 -> " 전체 흐름은 내려가고 있어요.";
            default -> " 기록상 정체로 볼 수 있어요. 원인은 이 기록만으로 알 수 없어요.";
        };
    }

    /** 두 날씩 비교한 기울기의 중앙값(Theil–Sen)으로 본 방향. 1 은 오름, -1 은 내림, 0 은 변화가 작음. */
    private static int direction(List<Top> tops) {
        double slope = median(IntStream.range(0, tops.size()).boxed()
            .flatMap(i -> IntStream.range(i + 1, tops.size()).mapToObj(j ->
                (tops.get(j).weightKg().doubleValue() - tops.get(i).weightKg().doubleValue())
                    / span(tops.get(i), tops.get(j))))
            .toList());
        double change = slope * span(tops.getFirst(), tops.getLast());
        double typical = median(tops.stream().map(top -> top.weightKg().doubleValue()).toList());
        return Math.abs(change) < typical * MIN_CHANGE ? 0 : (int) Math.signum(change);
    }

    private static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int middle = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(middle) : (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }

    /** 같은 기록이면 먼저 세운 날. */
    private static Top best(List<Top> tops) {
        return tops.stream().reduce(Top.BEST).orElseThrow();
    }

    private static long span(Top from, Top to) {
        return ChronoUnit.DAYS.between(from.date(), to.date());
    }

    /** 비어 있거나 0 인 무게는 0kg 을 들었다는 뜻이 아니다. */
    private static boolean measured(ExerciseSet set) {
        return set.weightKg() != null && set.weightKg().signum() > 0 && set.weightKg().compareTo(MAX_WEIGHT_KG) <= 0
            && set.reps() > 0 && set.reps() <= MAX_REPS;
    }

    // ---- 식단 ----

    private CoachToolResult protein(String trainerId, String linkId, String memberId, Range range, LocalDate today) {
        List<ShareContent> diets;
        try {
            diets = shared(trainerId, linkId, ShareItemType.DIET, range);
        } catch (RuntimeException e) {
            return unreadable(DIETS);
        }
        Map<LocalDate, Protein> days = new TreeMap<>(Comparator.reverseOrder());
        for (ShareContent diet : diets) {
            BigDecimal grams = diet.food().proteinG();
            days.merge(LocalDate.parse(diet.date()),
                grams == null ? new Protein(BigDecimal.ZERO, 0, 1) : new Protein(grams, 1, 0), Protein::plus);
        }
        String answer;
        if (days.isEmpty()) {
            answer = range + "에 공유된 식단이 없어 단백질을 계산하지 않았어요. 먹지 않았다는 뜻은 아니에요.";
        } else if (days.values().stream().allMatch(day -> day.known() == 0)) {
            answer = range + "에 공유된 식단에는 단백질이 적혀 있지 않아 계산하지 않았어요. 0g이라는 뜻은 아니에요.";
        } else {
            answer = "%s에 식단이 공유된 %d일의 단백질 합계예요. 공유한 식단만 더해 하루 전체 섭취량이 아닐 수 있어요."
                .formatted(range, days.size());
        }
        if (days.size() > MAX_DAY_ROWS) answer += " 최근 %d일만 보여 드려요.".formatted(MAX_DAY_ROWS);
        Target target = granted(trainerId, linkId, Grant::nutritionTargets,
            () -> target(memberId, PROTEIN_TARGET, MAX_PROTEIN_TARGET_G)).orElse(null);
        BigDecimal goal = target != null && target.comparable() ? target.value() : null;
        List<Row> rows = new ArrayList<>();
        if (target == null) {
            answer += " 단백질 목표는 지금 볼 수 있게 공유하는 항목에 없어 달성 여부는 판단하지 않아요.";
        } else if (goal == null) {
            answer += noTarget("단백질", target, "g");
        } else {
            rows.add(new Row("오늘 단백질 목표 (%s)".formatted(today), "하루 최소 " + amount(goal, "g")));
            List<Protein> known = days.values().stream().filter(day -> day.known() > 0).toList();
            if (!known.isEmpty()) {
                answer += " 단백질이 적힌 %d일 중 %d일은 공유한 식단만으로 오늘 목표 이상이에요."
                    .formatted(known.size(), known.stream().filter(day -> day.grams().compareTo(goal) >= 0).count())
                    + " 목표보다 적은 날도 공유하지 않은 식단이 있을 수 있어 미달로 판단하지 않아요." + assumed(range, today);
            }
        }
        days.entrySet().stream().limit(MAX_DAY_ROWS).forEach(day -> rows.add(new Row(day.getKey().toString(),
            day.getValue().text() + (goal == null || day.getValue().known() == 0 ? ""
                : against(day.getValue().grams(), goal, "g")))));
        return new CoachToolResult(answer, target == null ? List.of(DIETS) : List.of(DIETS, TARGETS), List.copyOf(rows),
            List.of(DEFICIT_QUESTION));
    }

    /** 근거 확인은 CoachInquiryService 가 한다. 그 서비스는 이번 주만 계산하므로 다른 기간을 이번 주 값으로 답하지 않는다. */
    private CoachToolResult deficit(String trainerId, String linkId, String memberId, Period period, Range range,
                                    LocalDate today) {
        if (period != Period.THIS_WEEK) {
            return budget(new CoachToolResult("칼로리 적자는 지금 이번 주만 확인할 수 있어요. 하루 전체 섭취량과 총소모 추정치가 함께"
                + " 공유된 날만 계산하고, 목표 칼로리나 일부 식단으로 추정하지 않아요.", List.of(ENERGY), List.of(),
                List.of(DEFICIT_QUESTION)), trainerId, linkId, memberId, range, today);
        }
        CoachInsight insight = inquiries.answer(trainerId, linkId, CoachInsight.Topic.ENERGY_DEFICIT.name());
        if (!insight.available()) {
            return budget(new CoachToolResult(insight.reason(), List.of(ENERGY), List.of(), List.of(PROTEIN_QUESTION)),
                trainerId, linkId, memberId, range, today);
        }
        int kcal = insight.deficitKcal();
        String total = kcal == 0 ? "섭취와 총소모 추정치가 같아요"
            : "%,dkcal %s".formatted(Math.abs(kcal), kcal > 0 ? "적자예요" : "초과 섭취예요");
        return new CoachToolResult("이번 주(%s~%s)에 하루 전체 자료가 공유된 %d일을 합하면 %s. 총소모는 추정치예요."
            .formatted(insight.from(), insight.to(), insight.evidenceDays(), total), List.of(ENERGY),
            List.of(new Row("계산한 날", String.join(", ", insight.dates()))), List.of(PROTEIN_QUESTION));
    }

    /**
     * 총소모를 모르면 적자는 계산할 수 없다. 회원이 목표를 공유했을 때만 공유된 식단의 열량을 오늘 목표와 비교해 덧붙이고, 그
     * 차이를 적자라고 부르지 않는다. 목표가 공유되지 않았거나 하나라도 읽지 못하면 unknown 그대로 답한다.
     */
    private CoachToolResult budget(CoachToolResult unknown, String trainerId, String linkId, String memberId, Range range,
                                   LocalDate today) {
        Budget budget = granted(trainerId, linkId, Grant::nutritionTargets, () -> {
            Target target = target(memberId, KCAL_TARGET, MAX_KCAL_TARGET);
            Map<LocalDate, Meals> days = new TreeMap<>(Comparator.reverseOrder());
            if (target.comparable()) {
                shared(trainerId, linkId, ShareItemType.DIET, range).forEach(diet -> days.merge(LocalDate.parse(diet.date()),
                    new Meals(BigDecimal.valueOf(diet.food().kcal()), 1), Meals::plus));
            }
            return new Budget(target, days);
        }).orElse(null);
        if (budget == null) return unknown;
        if (!budget.target().comparable()) {
            return new CoachToolResult(unknown.answer() + noTarget("칼로리", budget.target(), "kcal"), List.of(ENERGY, TARGETS),
                List.of(), unknown.suggestions());
        }
        BigDecimal goal = budget.target().value();
        Map<LocalDate, Meals> days = budget.days();
        String answer = unknown.answer();
        if (days.isEmpty()) {
            answer += " %s에 공유된 식단이 없어 오늘 목표와 비교하지 않았어요. 먹지 않았다는 뜻은 아니에요.".formatted(range);
        } else {
            answer += " 대신 %s에 공유된 식단의 칼로리를 오늘 목표와 비교했어요. 목표와의 차이일 뿐 실제 칼로리 적자가 아니에요."
                .formatted(range) + " 식단이 공유된 %d일 중 %d일은 공유한 식단만으로 오늘 목표를 넘었어요."
                .formatted(days.size(), days.values().stream().filter(day -> day.kcal().compareTo(goal) > 0).count())
                + " 목표보다 적은 날도 공유하지 않은 식단이 있을 수 있어 덜 먹었다고 판단하지 않아요." + assumed(range, today);
        }
        if (days.size() > MAX_DAY_ROWS) answer += " 최근 %d일만 보여 드려요.".formatted(MAX_DAY_ROWS);
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("오늘 칼로리 목표 (%s)".formatted(today), "하루 " + amount(goal, "kcal")));
        days.entrySet().stream().limit(MAX_DAY_ROWS).forEach(day -> rows.add(new Row(day.getKey().toString(),
            "%s (식단 %d개)".formatted(amount(day.getValue().kcal(), "kcal"), day.getValue().count())
                + against(day.getValue().kcal(), goal, "kcal"))));
        return new CoachToolResult(answer, List.of(ENERGY, DIETS, TARGETS), List.copyOf(rows), unknown.suggestions());
    }

    /** 질문에 필요한 목표 하나만 읽는다. */
    private Target target(String memberId, String sql, BigDecimal max) {
        List<BigDecimal> stored = jdbc.queryForList(sql, BigDecimal.class, memberId);
        BigDecimal value = stored.isEmpty() ? null : stored.getFirst();
        if (value != null && (value.signum() < 0 || value.compareTo(max) > 0)) {
            throw new IllegalStateException("untrusted nutrition target");
        }
        return new Target(value);
    }

    private static String noTarget(String name, Target target, String unit) {
        return target.value() == null ? " 저장된 %s 목표가 없어 비교하지 않았어요.".formatted(name)
            : " 저장된 %s 목표(0%s)로는 비교할 수 없어요.".formatted(name, unit);
    }

    private static String assumed(Range range, LocalDate today) {
        return range.from().equals(today) ? "" : " 다른 날의 목표도 오늘과 같다고 가정했어요.";
    }

    private static String against(BigDecimal total, BigDecimal goal, String unit) {
        int sign = total.compareTo(goal);
        return sign == 0 ? " · 오늘 목표와 같음"
            : " · 오늘 목표보다 %s %s".formatted(amount(total.subtract(goal).abs(), unit), sign > 0 ? "많음" : "적음");
    }

    // ---- 체성분 ----

    /** 회원이 따로 켠 최근 90일의 측정만 본다. 꺼져 있으면 체성분을 읽지 않으므로 기록이 있든 없든 답이 같다. */
    private CoachToolResult bodyTrend(String trainerId, String linkId, String memberId, Range asked, LocalDate today) {
        LocalDate oldest = today.minusDays(BODY_DAYS - 1);
        Range range = asked.from().isBefore(oldest)
            ? new Range("최근 %d일".formatted(BODY_DAYS), oldest, asked.to()) : asked;
        return granted(trainerId, linkId, Grant::bodyTrend, () -> bodyChange(memberId, range)).orElseGet(() ->
            new CoachToolResult("체성분(인바디)은 지금 트레이너가 볼 수 있게 공유하는 항목에 없어 추세를 볼 수 없어요. 회원이 공유를"
                + " 켜지 않았거나 지금 확인할 수 없는 경우예요. 기록이 없다는 뜻은 아니에요. 회원과 함께 결과지를 확인해 주세요.",
                List.of(SHARING), List.of(), List.of(TREND_QUESTION, PROTEIN_QUESTION)));
    }

    /**
     * 측정일과 세 지표만 꺼낸다. 프로필의 현재 체중·체지방률은 언제 잰 값인지 알 수 없어 쓰지 않는다. 날짜를 알 수 없는 기록은
     * 빼고, 같은 날 같은 지표의 값이 서로 다르면 어느 쪽이 맞는지 알 수 없어 그 값도 뺀다.
     */
    private CoachToolResult bodyChange(String memberId, Range range) {
        Map<Metric, Map<LocalDate, Set<BigDecimal>>> found = new TreeMap<>();
        for (JsonNode record : bodyRecords(memberId)) {
            measuredOn(record).filter(range::contains).ifPresent(date -> {
                for (Metric metric : Metric.values()) {
                    // TreeSet 은 compareTo 로 비교해 80 과 80.0 을 같은 값으로 본다.
                    metric.read(record).ifPresent(value -> found.computeIfAbsent(metric, key -> new TreeMap<>())
                        .computeIfAbsent(date, key -> new TreeSet<>()).add(value));
                }
            });
        }
        Set<LocalDate> measured = new HashSet<>();
        Set<LocalDate> conflicting = new HashSet<>();
        boolean compared = false;
        List<Row> rows = new ArrayList<>();
        for (Metric metric : Metric.values()) {
            TreeMap<LocalDate, BigDecimal> values = new TreeMap<>();
            found.getOrDefault(metric, Map.of()).forEach((date, same) -> {
                if (same.size() == 1) values.put(date, same.iterator().next());
                else conflicting.add(date);
            });
            measured.addAll(values.keySet());
            compared |= values.size() > 1;
            rows.add(metric.row(values));
        }
        String answer;
        if (measured.isEmpty()) {
            rows.clear();
            answer = range + "에 확인할 수 있는 체성분 측정 기록이 없어 변화를 계산하지 않았어요. 변화가 없었다는 뜻은 아니에요.";
        } else {
            rows.add(new Row("측정한 날", measured.size() + "일"));
            answer = "%s에 체성분을 측정한 %d일의 기록이에요.".formatted(range, measured.size()) + (compared
                ? " 지표마다 첫 측정과 마지막 측정의 차이만 계산했어요. 측정 조건에 따라 달라질 수 있어 원인이나 좋고 나쁨은 판단하지 않아요."
                : " 같은 지표를 이틀 이상 측정한 기록이 없어 변화는 계산하지 않았어요.");
        }
        if (!conflicting.isEmpty()) rows.add(new Row("같은 날 값이 서로 달라 일부를 뺀 날", conflicting.size() + "일"));
        return new CoachToolResult(answer, List.of(BODY), List.copyOf(rows), List.of(TREND_QUESTION, PROTEIN_QUESTION));
    }

    /** 저장된 적이 없으면 빈 목록이고, 목록이 아니거나 읽을 수 없으면 예외다. */
    private JsonNode bodyRecords(String memberId) {
        List<String> stored = jdbc.queryForList(BODY_RECORDS, String.class, memberId);
        String records = stored.isEmpty() ? null : stored.getFirst();
        if (records == null) return JSON.createArrayNode();
        try {
            JsonNode read = JSON.readTree(records);
            if (read.isNull()) return JSON.createArrayNode();
            if (read.isArray()) return read;
        } catch (JsonProcessingException e) {
            // 원래 예외의 문구에는 저장된 값이 들어 있어 원인으로도 넘기지 않는다.
        }
        throw new IllegalStateException("unreadable body records");
    }

    private static Optional<LocalDate> measuredOn(JsonNode record) {
        try {
            return Optional.ofNullable(record.path("measuredAt").textValue()).map(LocalDate::parse);
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    // ---- 공유 기록 ----

    /**
     * 지금 공유 중인 기간 안의 기록. 하나씩 읽는 사이에 끝났거나 날짜가 바뀐 공유는 이미 읽었어도 뺀다. 하나라도 읽지 못하면
     * 예외를 던져 일부를 전체처럼 답하지 않게 한다.
     */
    private List<ShareContent> shared(String trainerId, String linkId, ShareItemType type, Range range) {
        Map<String, ShareContent> read = new TreeMap<>();
        Map<String, String> listed = listed(trainerId, linkId, type, range);
        listed.forEach((shareId, date) -> {
            ShareContent content = shares.receivedOne(trainerId, linkId, shareId).content();
            if (!date.equals(content.date())) throw new IllegalStateException("conflicting share dates");
            read.put(shareId, content);
        });
        Map<String, String> now = listed(trainerId, linkId, type, range);
        read.keySet().removeIf(shareId -> !listed.get(shareId).equals(now.get(shareId)));
        return List.copyOf(read.values());
    }

    private Map<String, String> listed(String trainerId, String linkId, ShareItemType type, Range range) {
        return shares.received(trainerId, linkId).stream()
            .filter(share -> share.itemType() == type && range.contains(LocalDate.parse(share.date())))
            .collect(Collectors.toMap(share -> share.shareId(), share -> share.date()));
    }

    /** 끝난 공유, 꺼진 공유 기능, 조회 실패를 구분하지 않는다. 원인 메시지에는 기록이 섞일 수 있어 남기지 않는다. */
    private static CoachToolResult unreadable(Source source) {
        return new CoachToolResult("지금은 공유 기록을 확인할 수 없어 계산하지 않았어요.", List.of(source), List.of(), List.of());
    }

    // ---- 공통 ----

    private static Range range(Period period, LocalDate today) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate first = today.withDayOfMonth(1);
        return switch (period) {
            case TODAY -> new Range("오늘", today, today);
            case THIS_WEEK -> new Range("이번 주", monday, today);
            case NEXT_WEEK -> new Range("다음 주", monday.plusDays(7), monday.plusDays(13));
            case THIS_MONTH -> new Range("이번 달", first, today);
            case LAST_MONTH -> new Range("지난달", first.minusMonths(1), first.minusDays(1));
            case LAST_14_DAYS -> new Range("최근 14일", today.minusDays(13), today);
            case LAST_3_MONTHS -> new Range("최근 3개월", today.minusMonths(3).plusDays(1), today);
        };
    }

    /** 받은 값은 오류에 넣지 않는다. */
    private static <E extends Enum<E>> E of(Class<E> type, String name) {
        return Arrays.stream(type.getEnumConstants()).filter(value -> value.name().equals(name)).findFirst()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT_VALUE));
    }

    private static String key(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String amount(BigDecimal value, String unit) {
        return (value.stripTrailingZeros().scale() <= 0 ? "%,d".formatted(value.toBigInteger()) : plain(value)) + unit;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }
}
