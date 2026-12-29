package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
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
 * <p>체성분과 영양 목표는 공유 고지(ShareNotice)의 보내는 항목에 없다. DB 에 값이 있어도 읽지 않고, 있는지도 알리지 않는다.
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

    private static final Source WORKOUTS = new Source("회원이 공유한 운동 기록", "/trainer/shares");
    private static final Source DIETS = new Source("회원이 공유한 식단 기록", "/trainer/shares");
    private static final Source ENERGY = new Source(CoachInquiryService.ENERGY_SOURCE, "/trainer/help");
    private static final Source SHARING = new Source("기록 공유 항목", "/trainer/shares");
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

    public CoachToolResult answer(String trainerId, String linkId, String topic, String period) {
        Topic asked = of(Topic.class, topic);
        Period when = of(Period.class, period);
        Party party = enter(trainerId, linkId);
        LocalDate today = LocalDate.now(clock.withZone(KST));
        Range range = range(when, today);
        CoachToolResult result;
        if (asked == Topic.BODY_TREND) {
            result = bodyTrend();
        } else if (range.from().isAfter(today)) {
            result = new CoachToolResult(range + "는 아직 오지 않아 기록이 없어요. 지난 기간으로 다시 물어봐 주세요.",
                List.of(), List.of(), List.of(TREND_QUESTION, PROTEIN_QUESTION));
        } else {
            result = switch (asked) {
                case BENCH_TREND, PLATEAU -> bench(asked, trainerId, linkId, range);
                case PROTEIN_GOAL -> protein(trainerId, linkId, range);
                default -> deficit(trainerId, linkId, when);
            };
        }
        if (!party.equals(enter(trainerId, linkId))) throw notFound();
        return result;
    }

    /** 트레이너가 아니면 403, 남의 연결·끝난 연결·없는 동의·합성 계정은 모두 같은 404 다. */
    private Party enter(String trainerId, String linkId) {
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long trainerEpoch = access.epoch(trainerId);
        access.requireTrainer(trainerId);
        if (linkId == null || !linkId.matches(LINK_ID) || !links.active(linkId)
            || !trainerId.equals(links.trainerId(linkId))) {
            throw notFound();
        }
        String memberId = links.memberId(linkId);
        long memberEpoch = access.epoch(memberId);
        Integer synthetic = jdbc.queryForObject(
            "SELECT COUNT(*) FROM user_profiles WHERE user_id IN (?, ?) AND sandbox_owner_id IS NOT NULL",
            Integer.class, trainerId, memberId);
        if (synthetic == null || synthetic > 0) throw notFound();
        return new Party(memberId, trainerEpoch, memberEpoch,
            consent.sensitiveEpoch(memberId).orElseThrow(CoachHealthTools::notFound));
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

    private CoachToolResult protein(String trainerId, String linkId, Range range) {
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
        return new CoachToolResult(answer + " 단백질 목표는 공유 항목이 아니라서 달성 여부는 판단하지 않아요.",
            List.of(DIETS), days.entrySet().stream().limit(MAX_DAY_ROWS)
                .map(day -> new Row(day.getKey().toString(), day.getValue().text())).toList(),
            List.of(DEFICIT_QUESTION));
    }

    /** 근거 확인은 CoachInquiryService 가 한다. 그 서비스는 이번 주만 계산하므로 다른 기간을 이번 주 값으로 답하지 않는다. */
    private CoachToolResult deficit(String trainerId, String linkId, Period period) {
        if (period != Period.THIS_WEEK) {
            return new CoachToolResult("칼로리 적자는 지금 이번 주만 확인할 수 있어요. 하루 전체 섭취량과 총소모 추정치가 함께 공유된"
                + " 날만 계산하고, 목표 칼로리나 일부 식단으로 추정하지 않아요.", List.of(ENERGY), List.of(),
                List.of(DEFICIT_QUESTION));
        }
        CoachInsight insight = inquiries.answer(trainerId, linkId, CoachInsight.Topic.ENERGY_DEFICIT.name());
        if (!insight.available()) {
            return new CoachToolResult(insight.reason(), List.of(ENERGY), List.of(), List.of(PROTEIN_QUESTION));
        }
        int kcal = insight.deficitKcal();
        String total = kcal == 0 ? "섭취와 총소모 추정치가 같아요"
            : "%,dkcal %s".formatted(Math.abs(kcal), kcal > 0 ? "적자예요" : "초과 섭취예요");
        return new CoachToolResult("이번 주(%s~%s)에 하루 전체 자료가 공유된 %d일을 합하면 %s. 총소모는 추정치예요."
            .formatted(insight.from(), insight.to(), insight.evidenceDays(), total), List.of(ENERGY),
            List.of(new Row("계산한 날", String.join(", ", insight.dates()))), List.of(PROTEIN_QUESTION));
    }

    // ---- 체성분 ----

    /** 체성분은 공유 종류에 없다. 회원 프로필을 읽지 않으므로 기록이 있든 없든 답이 같다. */
    private static CoachToolResult bodyTrend() {
        return new CoachToolResult("체성분(인바디)은 회원이 트레이너에게 공유하는 항목에 없어 추세를 볼 수 없어요."
            + " 기록이 있는지도 확인하지 않았어요. 회원과 함께 결과지를 확인해 주세요.",
            List.of(SHARING), List.of(), List.of(TREND_QUESTION, PROTEIN_QUESTION));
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

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }
}
