package com.fitcore.api.domain.trainer.sandbox;

import java.util.List;

/**
 * 손으로 계산해 둔 합성 회원별 기대값. 계획의 코드로 만들지 않는다.
 *
 * @param days     최근 날부터 "며칠 전:열량/적힌 단백질/식단 수", 단백질을 적지 않은 식단이 있으면 "+개수"
 * @param metKcal  공유한 식단만으로 열량 목표를 넘은 날
 * @param metProtein 공유한 식단만으로 단백질 목표 이상인 날
 * @param knownProtein 단백질이 하나라도 적힌 날
 * @param body     코치 도우미가 보여 주는 체중, 골격근량, 체지방률, 측정한 날
 */
record CoachNutritionExpected(int number, int kcalGoal, int proteinGoalG, String days, int metKcal, int metProtein,
                              int knownProtein, List<String> body) {

    static final List<CoachNutritionExpected> ALL = List.of(
        new CoachNutritionExpected(1, 1800, 110, "0:914/62/2 1:1644/133/4 2:1568/126/4 3:1711/127/4 4:1397/80/3"
            + " 5:1613/131/4 6:1819/99/3 7:1810/125/4", 2, 5, 8,
            List.of("74.2kg → 70.9kg (-3.3kg)", "31kg → 31.5kg (+0.5kg)", "24.1% → 20.6% (-3.5%p)", "4일")),
        new CoachNutritionExpected(2, 1900, 120, "0:302/20/1 1:1508/70/3 2:1630/52/3 3:1104/60/2 4:1352/68/3"
            + " 5:1669/82/4 6:1626/82/3", 0, 0, 7,
            List.of("62.4kg → 62.9kg (+0.5kg)", "22.8kg → 22.5kg (-0.3kg)", "29.5% → 30.2% (+0.7%p)", "3일")),
        new CoachNutritionExpected(3, 2000, 100, "0:1155/56/2 1:2309/101/4 2:2193/88/4 3:1762/94/3 4:2062/102/4"
            + " 5:2261/104/4 6:2136/83/4", 5, 3, 7,
            List.of("81.5kg → 83.6kg (+2.1kg)", "34kg → 34.2kg (+0.2kg)", "25.2% → 27.1% (+1.9%p)", "4일")),
        new CoachNutritionExpected(4, 2200, 130, "0:612/42/1 1:873/66/2 3:1738/132/4 6:1296/72/2 8:1853/123/4"
            + " 9:1952/121/4", 0, 1, 6,
            List.of("77.8kg → 77.6kg (-0.2kg)", "33.5kg → 33.6kg (+0.1kg)", "22.4% → 22.1% (-0.3%p)", "3일")),
        new CoachNutritionExpected(5, 1700, 95, "0:406/20/2+1 1:1530/96/4+1 2:104/0/1+1 3:1467/95/3 4:1680/86/4+1"
            + " 5:1815/104/4 6:1505/78/3", 1, 3, 6,
            List.of("58.8kg → 56.9kg (-1.9kg)", "21.4kg → 21.9kg (+0.5kg)", "30.6% → 27.6% (-3%p)", "4일")),
        new CoachNutritionExpected(6, 2600, 160, "0:1578/91/2 1:2683/178/4 2:2303/165/4 3:2339/135/3 4:2449/156/4"
            + " 5:2683/178/4 6:1976/149/4", 2, 3, 7,
            List.of("70.3kg → 73.5kg (+3.2kg)", "33.2kg → 35.1kg (+1.9kg)", "15.8% → 16.5% (+0.7%p)", "4일")),
        new CoachNutritionExpected(7, 1900, 105, "0:401/18/1 1:1434/90/3 2:1623/90/3 3:1301/103/3 4:1644/82/3"
            + " 5:1545/135/4 6:1607/68/3", 0, 1, 7,
            List.of("66.7kg → 64.8kg (-1.9kg)", "27.5kg → 28kg (+0.5kg)", "26.9% → 24.4% (-2.5%p)", "4일")),
        new CoachNutritionExpected(8, 1600, 90, "0:778/54/2 1:1250/102/3 2:1561/84/4 3:1358/100/3 4:2004/61/4"
            + " 5:1301/103/3 6:1528/62/3 7:1694/98/3", 2, 4, 8,
            List.of("60.1kg → 59.2kg (-0.9kg)", "23kg → 23.1kg (+0.1kg)", "28.7% → 27.6% (-1.1%p)", "3일")),
        new CoachNutritionExpected(9, 2000, 100, "0:401/18/1 1:1533/88/3 2:1524/92/3 3:1437/111/3 4:1768/78/3"
            + " 5:1528/106/3 6:1515/92/3", 0, 2, 7,
            List.of("75kg → 74.1kg (-0.9kg)", "32kg → 32.2kg (+0.2kg)", "23.5% → 22.5% (-1%p)", "3일")),
        new CoachNutritionExpected(10, 1800, 90, "0:370/16/1 2:1274/66/2 3:1490/110/4+1 5:1613/57/3 7:1623/90/3"
            + " 8:1694/98/3", 0, 3, 6,
            List.of("68kg → 68.3kg (+0.3kg)", "28.4kg → 28.4kg (0kg)", "25% → 25.3% (+0.3%p)", "4일")));

    static CoachNutritionExpected of(int number) {
        return ALL.get(number - 1);
    }

    int dietCount() {
        return List.of(days.split(" ")).stream().mapToInt(day ->
            Integer.parseInt(day.substring(day.lastIndexOf('/') + 1).split("\\+")[0])).sum();
    }

    int dayCount() {
        return days.split(" ").length;
    }

    boolean bodyShared() {
        return number <= 7;
    }

    boolean targetsShared() {
        return number <= 6 || number == 8;
    }
}
