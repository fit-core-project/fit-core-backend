package com.fitcore.api.domain.trainer.sandbox;

import static com.fitcore.api.domain.trainer.sandbox.CoachNutritionPlan.Food.*;

import java.util.List;

/**
 * 합성 회원 열 명의 식단, 오늘 목표, 체성분. 모두 지어낸 값이고 실제 사람의 기록이나 건강 조언이 아니다.
 *
 * <p>날짜는 기준일에서 며칠 전인지로만 적는다. 기준일의 식단이 늘 있어 무슨 요일에 만들어도 이번 주 기록이 있다. 체성분은
 * 코치 도우미가 "최근 3개월"로 보는 가장 짧은 기간(89일) 안에 들도록 84일 전까지만 적는다.
 */
record CoachNutritionPlan(int kcalGoal, int proteinGoalG, List<Day> days, List<Body> bodies) {

    record Day(int daysAgo, List<Food> foods) {
    }

    record Body(int daysAgo, String weightKg, String muscleKg, String fatPct) {
    }

    /** 이름의 첫 글자가 끼니다. 단백질이 null 이면 0g 이 아니라 적지 않은 것이다. */
    enum Food {
        B1("현미밥과 계란국", 420, 18, 62, 9),
        B2("그릭요거트와 바나나", 300, 20, 42, 6),
        B3("통밀 토스트와 삶은 계란", 200, 21, 38, 13),
        B4("오트밀과 우유", 350, 16, 54, 10),
        B5("닭가슴살 샌드위치", 450, 36, 70, 18),
        L1("닭가슴살 비빔밥", 480, 42, 84, 12),
        L2("제육볶음 정식", 550, 38, 92, 26),
        L3("연어 샐러드와 호밀빵", 380, 34, 40, 20),
        L4("소고기 국밥", 600, 32, 78, 16),
        L5("김밥과 우동", 620, 22, 118, 14),
        L6("소불고기 덮밥 곱빼기", 700, 55, 130, 28),
        D1("닭가슴살 구이와 고구마", 400, 48, 52, 8),
        D2("두부조림과 현미밥", 430, 28, 66, 16),
        D3("삼겹살 구이와 쌈채소", 420, 40, 30, 48),
        D4("고등어구이 정식", 500, 40, 70, 22),
        D5("채소 카레라이스", 480, 14, 98, 14),
        D6("안심 스테이크와 파스타", 650, 62, 98, 34),
        S1("단백질 셰이크", 300, 25, 8, 3),
        S2("아메리카노와 견과류", 230, 6, 9, 15),
        S3("사과와 탄산수", 380, null, 26, 0),
        S4("초콜릿 케이크", 120, 5, 56, 22);

        final String foodName;
        final int amountG;
        final Integer proteinG;
        final int carbsG;
        final int fatG;

        Food(String foodName, int amountG, Integer proteinG, int carbsG, int fatG) {
            this.foodName = foodName;
            this.amountG = amountG;
            this.proteinG = proteinG;
            this.carbsG = carbsG;
            this.fatG = fatG;
        }

        String mealType() {
            return switch (name().charAt(0)) {
                case 'B' -> "breakfast";
                case 'L' -> "lunch";
                case 'D' -> "dinner";
                default -> "snack";
            };
        }

        /** 식단 API 가 열량을 정하는 방식(4·4·9)과 같다. */
        int kcal() {
            return 4 * (proteinG == null ? 0 : proteinG) + 4 * carbsG + 9 * fatG;
        }
    }

    static CoachNutritionPlan of(int number) {
        return switch (number) {
            // 단백질 목표를 대체로 채우고 체지방률이 내려간다.
            case 1 -> new CoachNutritionPlan(1800, 110, List.of(day(0, B2, L1), day(1, B1, L1, D1, S1),
                day(2, B3, L4, D1, S1), day(3, B2, L1, D4, S1), day(4, B1, L3, D2), day(5, B4, L1, D1, S1),
                day(6, B3, L2, D3), day(7, B1, L1, D4, S1)),
                List.of(body(84, "74.2", "31.0", "24.1"), body(56, "73.1", "31.1", "23.0"),
                    body(28, "72.0", "31.3", "21.8"), body(2, "70.9", "31.5", "20.6")));
            // 단백질과 열량이 모두 목표에 못 미친다.
            case 2 -> new CoachNutritionPlan(1900, 120, List.of(day(0, B2), day(1, B2, L5, D2), day(2, B4, L5, D5),
                day(3, L4, D2), day(4, B2, L3, D5), day(5, B4, L4, D2, S2), day(6, B2, L5, D4)),
                List.of(body(80, "62.4", "22.8", "29.5"), body(45, "62.6", "22.6", "29.9"),
                    body(5, "62.9", "22.5", "30.2")));
            // 열량이 목표를 자주 넘는다.
            case 3 -> new CoachNutritionPlan(2000, 100, List.of(day(0, B1, L2), day(1, B1, L2, D3, S4),
                day(2, B3, L5, D3, S4), day(3, B4, L2, D4), day(4, B1, L2, D3, S2), day(5, B3, L2, D3, S4),
                day(6, B4, L5, D4, S4)),
                List.of(body(82, "81.5", "34.0", "25.2"), body(54, "82.3", "34.1", "25.9"),
                    body(26, "83.0", "34.1", "26.6"), body(3, "83.6", "34.2", "27.1")));
            // 기록하지 않은 날이 있다.
            case 4 -> new CoachNutritionPlan(2200, 130, List.of(day(0, L1), day(1, B1, D1), day(3, B3, L2, D1, S1),
                day(6, L4, D3), day(8, B4, L1, D3, S1), day(9, B1, L2, D4, S1)),
                List.of(body(78, "77.8", "33.5", "22.4"), body(40, "77.5", "33.6", "22.1"),
                    body(6, "77.6", "33.6", "22.1")));
            // 단백질을 적지 않은 식단이 섞여 있고, 하루는 전부 적지 않았다.
            case 5 -> new CoachNutritionPlan(1700, 95, List.of(day(0, B2, S3), day(1, B4, L4, D1, S3), day(2, S3),
                day(3, B3, L3, D4), day(4, B2, L2, D2, S3), day(5, B4, L1, D4, S2), day(6, B1, L4, D2)),
                List.of(body(84, "58.8", "21.4", "30.6"), body(57, "58.0", "21.6", "29.4"),
                    body(30, "57.3", "21.7", "28.3"), body(4, "56.9", "21.9", "27.6")));
            // 목표가 높고 체중과 골격근량이 함께 오른다.
            case 6 -> new CoachNutritionPlan(2600, 160, List.of(day(0, B5, L6), day(1, B5, L6, D6, S1),
                day(2, B5, L1, D6, S1), day(3, B1, L6, D6), day(4, B5, L6, D3, S1), day(5, B5, L6, D6, S1),
                day(6, B3, L6, D1, S1)),
                List.of(body(83, "70.3", "33.2", "15.8"), body(55, "71.4", "33.9", "16.0"),
                    body(27, "72.6", "34.5", "16.3"), body(1, "73.5", "35.1", "16.5")));
            // 체성분만 허락한다. 목표는 저장되어 있지만 트레이너에게 보이지 않는다.
            case 7 -> new CoachNutritionPlan(1900, 105, List.of(day(0, B1), day(1, B2, L1, D2), day(2, B1, L4, D4),
                day(3, B3, L3, D1), day(4, B4, L2, D2), day(5, B2, L1, D1, S1), day(6, B1, L5, D2)),
                List.of(body(79, "66.7", "27.5", "26.9"), body(50, "66.0", "27.7", "26.0"),
                    body(21, "65.4", "27.9", "25.1"), body(2, "64.8", "28.0", "24.4")));
            // 영양 목표만 허락한다. 체성분은 저장되어 있지만 트레이너에게 보이지 않는다.
            case 8 -> new CoachNutritionPlan(1600, 90, List.of(day(0, B2, L3), day(1, B2, L3, D1), day(2, B4, L3, D2, S2),
                day(3, B2, L4, D1), day(4, B2, L5, D5, S4), day(5, B3, L3, D1), day(6, B4, L4, D5), day(7, B2, L2, D4)),
                List.of(body(77, "60.1", "23.0", "28.7"), body(38, "59.6", "23.1", "28.0"),
                    body(5, "59.2", "23.1", "27.6")));
            // 9 와 10 은 아무것도 공유하지 않는다. 본인 화면에만 보인다.
            case 9 -> new CoachNutritionPlan(2000, 100, List.of(day(0, B1), day(1, B1, L1, D2), day(2, B2, L4, D4),
                day(3, B3, L1, D1), day(4, B4, L5, D3), day(5, B2, L2, D1), day(6, B1, L3, D4)),
                List.of(body(81, "75.0", "32.0", "23.5"), body(43, "74.6", "32.1", "23.0"),
                    body(7, "74.1", "32.2", "22.5")));
            case 10 -> new CoachNutritionPlan(1800, 90, List.of(day(0, B4), day(2, L2, D2), day(3, B2, L1, D1, S3),
                day(5, B3, L5, D5), day(7, B1, L4, D4), day(8, B4, L1, D3)),
                List.of(body(84, "68.0", "28.4", "25.0"), body(60, "68.2", "28.3", "25.3"),
                    body(33, "68.1", "28.4", "25.1"), body(8, "68.3", "28.4", "25.3")));
            default -> throw new IllegalArgumentException("Unknown synthetic member number.");
        };
    }

    private static Day day(int daysAgo, Food... foods) {
        return new Day(daysAgo, List.of(foods));
    }

    private static Body body(int daysAgo, String weightKg, String muscleKg, String fatPct) {
        return new Body(daysAgo, weightKg, muscleKg, fatPct);
    }
}
