package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrantService;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrantService.Sharing;
import com.fitcore.api.domain.trainer.sandbox.CoachFixture.Member;
import com.fitcore.api.domain.trainer.sandbox.CoachNutritionPlan.Food;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewView;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;

/**
 * 합성 회원의 식단, 오늘 영양 목표, 체성분을 넣고 회원이 하듯이 공유한다. 부르는 쪽이 소유자를 확인하고 합성 계정을 모두 잠근
 * 트랜잭션 안에서만 쓸 수 있다.
 *
 * <p>기록은 새 행만 넣는다. 기존 행 가운데 바꾸는 것은 합성 회원의 비어 있는 체성분 하나다. 받은 값도 다시 확인해, 합성 계정이
 * 아니거나 식단·목표·체성분·공유가 하나라도 이미 있으면 예외로 전체를 되돌린다. 동의와 공유는 표에 직접 쓰지 않는다. 회원
 * 1~8 의 민감정보 동의와 트레이너별 공유 동의는 먼저 끝나 있어야 한다.
 */
@Component
@RequiredArgsConstructor
class CoachNutritionFixture {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private static final String ACCOUNT = "SELECT COUNT(*) FROM user_profiles WHERE user_id = ? AND sandbox_owner_id = ?"
        + " AND account_role = ? AND status = 'ACTIVE' AND is_deleted = 0";
    private static final String SOCIAL = "SELECT COUNT(*) FROM social_accounts WHERE user_id = ?";
    private static final String LINK = "SELECT COUNT(*) FROM trainer_links WHERE link_id = ? AND trainer_id = ?"
        + " AND member_id = ? AND active_marker = 1 AND revoked_at IS NULL";
    /** 지운 표시만 된 행도 센다. */
    private static final String DIETS = "SELECT COUNT(*) FROM diet_logs WHERE user_id = ?";
    private static final String TARGETS = "SELECT COUNT(*) FROM nutrition_targets WHERE user_id = ?";
    private static final String DIET_SHARES =
        "SELECT COUNT(*) FROM trainer_shares WHERE link_id = ? AND item_type = 'DIET'";
    private static final String METRIC_GRANTS = "SELECT COUNT(*) FROM trainer_coach_metric_grants WHERE link_id = ?";

    private static final String FILL_EMPTY_BODY = "UPDATE user_profiles SET body_composition_snapshot = ?"
        + " WHERE user_id = ? AND sandbox_owner_id = ? AND account_role = 'MEMBER' AND is_deleted = 0"
        + " AND (body_composition_snapshot IS NULL OR body_composition_snapshot IN ('[]', 'null'))";
    private static final String INSERT_TARGET =
        "INSERT INTO nutrition_targets (id, user_id, kcal_goal, protein_g_min) VALUES (?, ?, ?, ?)";
    private static final String INSERT_DIET = "INSERT INTO diet_logs (id, user_id, log_date, meal_type, logged_at,"
        + " food_name, amount_g, kcal, protein_g, carbs_g, fat_g, source) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'manual')";

    private final JdbcTemplate jdbc;
    private final TrainerShareService shares;
    private final CoachMetricGrantService metrics;

    /** 회원이 화면에서 본 고지 버전과 그 회원이 켤 두 값. */
    private record Choice(Member member, String version, boolean bodyTrend, boolean nutritionTargets) {
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void seed(CoachFixture data) {
        requireUntouchedSandbox(data);
        List<Choice> choices = new ArrayList<>();
        for (Member member : data.members()) {
            CoachNutritionPlan plan = CoachNutritionPlan.of(member.number());
            saveBody(data, member, plan);
            jdbc.update(INSERT_TARGET, UUID.randomUUID().toString(), member.userId(), plan.kcalGoal(), plan.proteinGoalG());
            for (CoachNutritionPlan.Day day : plan.days()) {
                for (Food food : day.foods()) {
                    String dietId = saveDiet(member, data.baseDate(), day.daysAgo(), food);
                    if (member.shared()) share(member, dietId);
                }
            }
            if (member.shared()) choices.add(choice(member));
        }
        saveChoicesBeforeCommit(List.copyOf(choices));
    }

    // ---- 확인 ----

    private void requireUntouchedSandbox(CoachFixture data) {
        // 앞날의 기록은 식단·체성분 API 와 코치 도우미가 다루지 않는다.
        require(!data.members().isEmpty() && !data.baseDate().isAfter(LocalDate.now(KST)));
        require(unique(data, Member::number) && unique(data, Member::userId) && unique(data, Member::linkId));
        requireSynthetic(data, data.trainerId(), "TRAINER");
        for (Member member : data.members()) {
            requireSynthetic(data, member.userId(), "MEMBER");
            require(count(LINK, member.linkId(), data.trainerId(), member.userId()) == 1);
            require(count(DIETS, member.userId()) == 0 && count(TARGETS, member.userId()) == 0);
            require(count(DIET_SHARES, member.linkId()) == 0 && count(METRIC_GRANTS, member.linkId()) == 0);
        }
    }

    /** 실제 계정은 sandbox_owner_id 가 없으므로 소유자 본인을 포함해 누구도 통과하지 못한다. */
    private void requireSynthetic(CoachFixture data, String userId, String role) {
        require(count(ACCOUNT, userId, data.ownerId(), role) == 1 && count(SOCIAL, userId) == 0);
    }

    private static boolean unique(CoachFixture data, Function<Member, Object> key) {
        return data.members().stream().map(key).distinct().count() == data.members().size();
    }

    private int count(String sql, Object... args) {
        Integer found = jdbc.queryForObject(sql, Integer.class, args);
        return found == null ? 0 : found;
    }

    /** 어떤 회원의 무엇이 걸렸는지는 오류에 넣지 않는다. */
    private static void require(boolean expected) {
        if (!expected) throw new IllegalStateException("Synthetic nutrition records cannot be added to these accounts.");
    }

    // ---- 기록 ----

    private void saveBody(CoachFixture data, Member member, CoachNutritionPlan plan) {
        String records = plan.bodies().stream().map(body ->
            "{\"measuredAt\":\"%s\",\"bodyWeightKg\":%s,\"skeletalMuscleMassKg\":%s,\"bodyFatPct\":%s}".formatted(
                data.baseDate().minusDays(body.daysAgo()), body.weightKg(), body.muscleKg(), body.fatPct()))
            .collect(Collectors.joining(",", "[", "]"));
        require(jdbc.update(FILL_EMPTY_BODY, records, member.userId(), data.ownerId()) == 1);
    }

    private String saveDiet(Member member, LocalDate baseDate, int daysAgo, Food food) {
        String id = UUID.randomUUID().toString();
        LocalDate date = baseDate.minusDays(daysAgo);
        // 기준일의 끼니는 아직 오지 않은 시각일 수 있어 시각을 비워 둔다.
        LocalDateTime loggedAt = daysAgo == 0 ? null : date.atTime(mealTime(food));
        jdbc.update(INSERT_DIET, id, member.userId(), date, food.mealType(), loggedAt, food.foodName, food.amountG,
            food.kcal(), food.proteinG, food.carbsG, food.fatG);
        return id;
    }

    private static LocalTime mealTime(Food food) {
        return switch (food.mealType()) {
            case "breakfast" -> LocalTime.of(8, 0);
            case "lunch" -> LocalTime.of(12, 30);
            case "dinner" -> LocalTime.of(19, 0);
            default -> LocalTime.of(16, 0);
        };
    }

    // ---- 회원의 공유 ----

    /** 회원 화면과 같은 순서다. 미리 본 내용의 해시로만 승인할 수 있다. */
    private void share(Member member, String dietId) {
        PreviewView preview = shares.preview(member.userId(),
            new PreviewRequest(member.linkId(), ShareItemType.DIET, dietId));
        shares.create(member.userId(), new CreateRequest(member.linkId(), ShareItemType.DIET, dietId,
            preview.previewHash(), preview.noticeVersion(), true));
    }

    /** 1~6 은 둘 다, 7 은 체성분만, 8 은 영양 목표만 켠다. */
    private Choice choice(Member member) {
        Sharing shown = metrics.current(member.userId(), member.linkId());
        return new Choice(member, shown.version(), member.number() != 8, member.number() != 7);
    }

    /**
     * 민감정보 동의를 새로 시작한 트랜잭션에서는 CoachMetricGrantService.beforeGrant 가 커밋 직전에 그 회원의 허락을 모두 지운다.
     * 여기서 바로 저장하면 같은 트랜잭션에서 방금 동의한 회원의 허락까지 조용히 사라진다. 그 정리보다 늦게 등록한 이 저장은
     * 정리 뒤에 실행되고(같은 순서면 등록 순), 실패하면 전체가 되돌아간다.
     */
    private void saveChoicesBeforeCommit(List<Choice> choices) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                choices.forEach(choice -> metrics.save(choice.member().userId(), choice.member().linkId(),
                    choice.version(), choice.bodyTrend(), choice.nutritionTargets()));
            }
        });
    }
}
