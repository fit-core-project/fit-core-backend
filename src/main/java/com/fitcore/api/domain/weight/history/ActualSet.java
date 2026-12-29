package com.fitcore.api.domain.weight.history;

import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 추천 하나에 회원이 남긴 실제 결과. 회원이 적은 값만 있고, 적지 않은 값은 추천 중량으로 채우지 않고 null 로 둔다.
 *
 * @param effort 본 세트. 준비, 드롭, 보조, 강제 세트는 능력도 실패도 아니며 통증만 본다
 * @param pain   true 는 통증, false 는 실제로 한 본 세트에 통증이 없었다고 직접 적은 것, null 은 모름
 */
record ActualSet(LocalDate date, String equipmentId, boolean effort, Double kg, Integer reps, Double rir,
                 boolean failed, boolean poorForm, Boolean pain, Integer restSec) {
    /** 멈춘 이유는 자유 입력이다. 잘못 읽어도 더 가벼워질 뿐이라 부정문을 따로 가리지 않는다. */
    private static final Pattern PAIN = Pattern.compile("pain|hurt|injur|통증|아프|아파|아픔|부상|다쳤|다침");
    private static final Pattern FAILURE = Pattern.compile("\\bfail|실패");
    private static final Pattern FORM = Pattern.compile("\\bform\\b|자세");
    private static final int MAX_REST_SEC = 600;

    static ActualSet of(LocalDate date, String equipmentId, String setType, Double kg, Integer reps, Double rir,
                        Boolean failed, Boolean formIssue, Boolean pain, String stopReason, Integer restSec) {
        boolean effort = setType == null || "WORKING".equals(setType);
        String stop = stopReason == null ? "" : stopReason.toLowerCase(Locale.ROOT);
        Boolean hurt = null;
        if (Boolean.TRUE.equals(pain) || PAIN.matcher(stop).find()) {
            hurt = true;
        } else if (effort && Boolean.FALSE.equals(pain) && reps != null && reps > 0) {
            hurt = false;
        }
        return new ActualSet(date, equipmentId, effort, kg == null || kg <= 0 ? null : kg, reps, rir,
            effort && (Boolean.TRUE.equals(failed) || FAILURE.matcher(stop).find()),
            effort && (Boolean.TRUE.equals(formIssue) || FORM.matcher(stop).find()), hurt,
            !effort || restSec == null || restSec <= 0 || restSec > MAX_REST_SEC ? null : restSec);
    }

    /** 실제로 든 무게와 횟수를 모두 적은 본 세트. 이것만 능력의 근거다. */
    boolean load() {
        return effort && kg != null && reps != null && reps > 0;
    }

    boolean hurt() {
        return Boolean.TRUE.equals(pain);
    }

    boolean flagged() {
        return failed || poorForm || hurt();
    }

    /** 문제가 있던 세트가 보여 준 한계. 한 번도 들지 못했거나 몇 번 들었는지 모르면 그 무게도 할 수 있는 무게가 아니다. */
    Double limitKg() {
        if (!flagged() || kg == null) {
            return null;
        }
        return failed && (reps == null || reps == 0) ? Double.valueOf(Math.nextDown(kg)) : kg;
    }
}
