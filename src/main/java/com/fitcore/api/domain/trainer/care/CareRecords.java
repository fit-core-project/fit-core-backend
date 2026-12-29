package com.fitcore.api.domain.trainer.care;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.care.CareApprovals.Share;
import com.fitcore.api.domain.trainer.share.ShareContract.Exercise;
import com.fitcore.api.domain.trainer.share.ShareContract.ExerciseSet;
import com.fitcore.api.domain.trainer.share.ShareContract.Food;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;

/**
 * 공유한 운동과 식단의 원본을 모아 읽는다. 공유한 회원의 것이고, 회원이 승인한 미리보기와 지금도 똑같은 기록만 준다. 원본이나
 * 카탈로그 이름이 바뀐 공유는 공유 화면에서도 끝난다.
 *
 * <p>필요한 컬럼만 SELECT 하므로 통증·근육통·메모는 메모리에도 올라오지 않는다.
 */
@Component
@RequiredArgsConstructor
class CareRecords {
    private static final Set<String> SET_TYPES =
        Set.of("working", "warmup", "drop", "failure", "timed", "distance", "interval");
    private static final Set<String> MEALS = Set.of("breakfast", "lunch", "dinner", "snack");
    private static final ObjectMapper CANONICAL = JsonMapper.builder().build();

    private final CareQueries queries;

    record Workout(String shareId, LocalDate date, Integer minutes, List<Performed> exercises) {
    }

    /** id 는 비교에만 쓰는 카탈로그 번호이고, 카탈로그에 없는 운동이면 null 이다. name 은 회원이 승인한 이름이다. */
    record Performed(Long id, String name, boolean wholeWeight, List<Lifted> sets) {
    }

    /** type 과 mode 는 원본 그대로이고 비교할 수 있는지 판단하는 데만 쓴다. approvedType 은 회원이 승인한 값이다. */
    record Lifted(int index, String type, String approvedType, String mode, BigDecimal weightKg, int reps, Integer restSec) {
    }

    record Meal(String shareId, LocalDate date, Food food) {
    }

    /** 공유마다 읽은 기록. 읽지 못했거나 승인한 내용과 다른 공유는 없다. */
    record Read(Map<Share, Workout> workouts, Map<Share, Meal> meals) {
    }

    /** 한 연결의 기록. */
    record Shelf(List<Workout> workouts, List<Meal> meals) {
        static final Shelf EMPTY = new Shelf(List.of(), List.of());
    }

    Read read(Collection<Share> shares) {
        return new Read(workouts(of(shares, ShareItemType.WORKOUT)), meals(of(shares, ShareItemType.DIET)));
    }

    /** 다 읽은 뒤에도 열려 있는 공유만, 연결마다 모은다. 아직 오지 않은 날짜의 기록은 뺀다. DB 를 읽지 않는다. */
    static Map<String, Shelf> shelves(Read read, Set<Share> open, LocalDate today) {
        Map<String, Shelf> shelves = new HashMap<>();
        for (Share share : open) {
            Shelf shelf = shelves.computeIfAbsent(share.linkId(), link -> new Shelf(new ArrayList<>(), new ArrayList<>()));
            Workout workout = read.workouts().get(share);
            if (workout != null && !workout.date().isAfter(today)) shelf.workouts().add(workout);
            Meal meal = read.meals().get(share);
            if (meal != null && !meal.date().isAfter(today)) shelf.meals().add(meal);
        }
        return shelves;
    }

    private static List<Share> of(Collection<Share> shares, ShareItemType type) {
        return shares.stream().filter(share -> share.type() == type).toList();
    }

    private static Set<String> itemIds(Collection<Share> shares) {
        return shares.stream().map(Share::itemId).collect(Collectors.toSet());
    }

    // ---- 운동 ----

    private Map<Share, Workout> workouts(List<Share> shares) {
        record Header(String id, String memberId, LocalDate date, Integer minutes) {
        }
        Map<String, Header> headers = queries.in(itemIds(shares), "SELECT workout_session_id, user_id, workout_date,"
                + " duration_min FROM workout_sessions WHERE workout_session_id IN (:ids)", Map.of(),
            (rs, row) -> new Header(rs.getString("workout_session_id"), rs.getString("user_id"),
                rs.getObject("workout_date", LocalDate.class), rs.getObject("duration_min", Integer.class)))
            .stream().collect(Collectors.toMap(Header::id, header -> header));
        // 회원 본인의 기록이 아니면 세트를 읽지도 않는다.
        List<Share> own = shares.stream().filter(share -> headers.containsKey(share.itemId())
            && share.memberId().equals(headers.get(share.itemId()).memberId())).toList();
        if (own.isEmpty()) return Map.of();

        record Source(Integer order, String exerciseId, String name) {
        }
        record Line(String sessionId, Source source, Lifted set) {
        }
        Map<String, List<Line>> lines = queries.in(itemIds(own), "SELECT workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, tracking_mode, weight_kg, reps, rest_sec FROM workout_sets"
                + " WHERE workout_session_id IN (:ids) ORDER BY workout_session_id, exercise_order, set_index, workout_set_id",
            Map.of(), (rs, row) -> {
                String type = rs.getString("set_type");
                return new Line(rs.getString("workout_session_id"), new Source(rs.getObject("exercise_order", Integer.class),
                    rs.getString("exercise_id"), rs.getString("exercise_name_snapshot")),
                    new Lifted(rs.getInt("set_index"), type, type != null && SET_TYPES.contains(type) ? type : "working",
                        rs.getString("tracking_mode"), CareQueries.plain(rs.getBigDecimal("weight_kg")), rs.getInt("reps"),
                        rs.getObject("rest_sec", Integer.class)));
            }).stream().collect(Collectors.groupingBy(Line::sessionId));
        CareCatalog catalog = new CareCatalog(queries.all(CareCatalog.SQL, (rs, row) -> new CareCatalog.Row(rs.getLong("id"),
            rs.getString("name_kr"), rs.getString("name_en"), rs.getString("equipment_req"), rs.getString("movement_type"))));

        Map<Share, Workout> workouts = new HashMap<>();
        for (Share share : own) {
            Map<Source, List<Lifted>> grouped = new LinkedHashMap<>();
            lines.getOrDefault(share.itemId(), List.of()).forEach(line ->
                grouped.computeIfAbsent(line.source(), source -> new ArrayList<>()).add(line.set()));
            List<Performed> performed = grouped.entrySet().stream().map(each -> {
                Source source = each.getKey();
                Long id = catalog.id(source.exerciseId());
                return new Performed(id, catalog.name(source.exerciseId(), source.name()), catalog.wholeWeight(id),
                    List.copyOf(each.getValue()));
            }).toList();
            Header header = headers.get(share.itemId());
            if (approved(share, content(header.date(), header.minutes(), performed))) {
                workouts.put(share, new Workout(share.shareId(), header.date(), header.minutes(), performed));
            }
        }
        return workouts;
    }

    private static ShareContent content(LocalDate date, Integer minutes, List<Performed> performed) {
        return new ShareContent(date.toString(), minutes, performed.stream().map(exercise -> new Exercise(exercise.name(),
            IntStream.range(0, exercise.sets().size()).mapToObj(i -> {
                Lifted set = exercise.sets().get(i);
                return new ExerciseSet(i + 1, set.approvedType(), set.reps(), set.weightKg(), set.restSec());
            }).toList())).toList(), null);
    }

    // ---- 식단 ----

    private Map<Share, Meal> meals(List<Share> shares) {
        record Log(String id, String memberId, LocalDate date, Food food) {
        }
        Map<String, Log> logs = queries.in(itemIds(shares), "SELECT id, user_id, log_date, meal_type, food_name, amount_g,"
                + " kcal, protein_g, carbs_g, fat_g FROM diet_logs WHERE id IN (:ids) AND is_deleted = 0", Map.of(),
            (rs, row) -> {
                String meal = rs.getString("meal_type");
                return new Log(rs.getString("id"), rs.getString("user_id"), rs.getObject("log_date", LocalDate.class),
                    new Food(meal != null && MEALS.contains(meal) ? meal : null, rs.getString("food_name"),
                        CareQueries.plain(rs.getBigDecimal("amount_g")), rs.getInt("kcal"),
                        CareQueries.plain(rs.getBigDecimal("protein_g")), CareQueries.plain(rs.getBigDecimal("carbs_g")),
                        CareQueries.plain(rs.getBigDecimal("fat_g"))));
            }).stream().collect(Collectors.toMap(Log::id, log -> log));
        Map<Share, Meal> meals = new HashMap<>();
        for (Share share : shares) {
            Log log = logs.get(share.itemId());
            if (log != null && share.memberId().equals(log.memberId())
                && approved(share, new ShareContent(log.date().toString(), null, null, log.food()))) {
                meals.put(share, new Meal(share.shareId(), log.date(), log.food()));
            }
        }
        return meals;
    }

    // ---- 승인한 미리보기와 비교 ----

    /** ShareItems.Approved 와 같은 모양이다. 어긋나면 그 공유를 쓰지 않으므로 틀려도 더 보여 주지는 않는다. */
    record Approved(String notice, String linkId, String itemType, String itemId, ShareContent content) {
    }

    private static boolean approved(Share share, ShareContent content) {
        try {
            byte[] json = CANONICAL.writeValueAsBytes(new Approved(CareApprovals.SHARE_NOTICE, share.linkId(),
                share.type().name(), share.itemId(), content));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json)).equals(share.hash());
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            // 원인 메시지에는 기록 내용이 섞일 수 있어 붙이지 않는다.
            throw new IllegalStateException("share hash failed");
        }
    }
}
