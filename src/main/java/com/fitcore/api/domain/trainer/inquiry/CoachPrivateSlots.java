package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** No quantities or member facts are put in a remote request. Keep their role and position in the sentence. */
final class CoachPrivateSlots {
    private CoachPrivateSlots() {}
    private static final Pattern IDENTIFIER = Pattern.compile("(?i)@|(?:^|\\D)\\d{4,}(?:$|\\D)|(?:\\d[- .]?){7,}|주민|식별|회원번호|혈압|주소|전화|메신저|\\p{IsHan}");
    private static final Pattern MEASURE = Pattern.compile("(?i)(?<![0-9])(?:[0-9]{1,3}(?:[.][0-9]{1,2})?|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열) *(kg|킬로그램|키로|킬로|키로그램|g|그램|kcal|칼로리|퍼센트|%|시(?!간)|분|회|개|명|세트|번|점|일|주|개월|달)");
    private static final Pattern TIME = Pattern.compile("오전|오후|아침|저녁|점심|새벽|주말|평일|월초|월말|초순|중순|하순|분기|지난주|저번주|작년|올해|예전|이후|이전부터|지지난주|다음달|그저께|어제");
    private static final Pattern ANCHOR = Pattern.compile("(?i)pt|피티|수업|운동|벤치|출석|중량|무게|칼로리|영양|단백질|프로틴|열량|기간|근육|골격근|체중|감량|몸무게|체지방|정체|인바디|체성분|남은|횟수|수강|회차|잔여|예약|일정|스케[줄쥴]|운동일|세트");
    private static final Map<String,String> SLOT = Map.ofEntries(
        Map.entry("중량조건","중량"), Map.entry("단위조건","섭취"), Map.entry("열량조건","칼로리"),
        Map.entry("비율조건","달성률"), Map.entry("시간조건","시간"), Map.entry("횟수조건","횟수"),
        Map.entry("수량조건","몇명"), Map.entry("기간조건","동안"), Map.entry("기타조건","내용"));
    private static String key(String unit) {
        return switch (unit.toLowerCase(Locale.ROOT)) {
            case "kg","킬로그램","키로","킬로","키로그램" -> "중량조건";
            case "g","그램" -> "단위조건";
            case "칼로리","kcal" -> "열량조건";
            case "%","퍼센트" -> "비율조건";
            case "시","분" -> "시간조건";
            case "회","세트","번" -> "횟수조건";
            case "개","명" -> "수량조건";
            case "일","주","개월","달" -> "기간조건";
            default -> "기타조건";
        };
    }
    private static final Pattern CONTEXT = Pattern.compile(
        "(?i)pt|피티|수업일|출석률|등록|잔여|남은|벤치|스케[줄쥴]|일정|근력|최근|이번|지난|다음|누적|평균|언제|요일|금주|금일|최고|최대|기준|비교|목표|인바디|몸무게|선택|회원|누구|오늘|달성|날짜|목록|기간|추세|추이|요즘|지금|그동안|정체|개인운동|체지방|골격근|월간|주간|일주일|저번|현재|다음|그날");
    static boolean hasScope(String text) {
        return !text.matches(".*(?:작년|재작년|올해|내년|지난해|상반기|하반기).*") && CONTEXT.matcher(text).find() && !text.matches(".*(?:\\d[.]\\d+|[0-9]+) *[가-힣a-zA-Z]* *이름.*");
    }
    static boolean privateTerm(String word) { return SLOT.containsKey(word); }
    static boolean restricted(List<String> words) { return words.stream().anyMatch(CoachPrivateSlots::privateTerm); }
    static List<String> parse(String source) {
        if (source.length() > 300 || IDENTIFIER.matcher(source).find() || !ANCHOR.matcher(source).find()
            || CoachFirstGuard.forbidden(source) || CoachQuestionBoundary.outside(source)) return List.of();
        String text = source.replaceAll("(?i)pt", "피티")
            .replaceAll("(?<!\\d)(?:3 *개월|90 *일|세 *달|석 *달)(?:간|치)?", " 삼개월 ")
            .replaceAll("(?<!\\d)(?:2 *주|14 *일|두 *주)(?:간|치)?", " 이주 ")
            .replaceAll("(?<!\\d)(?:1 *주|7 *일|한 *주)(?:간|치)?", " 일주일 ")
            .replaceAll("(?<!\\d)(?:한 *달|1 *개월|30 *일)(?:간|치)?", " 한달 ")
            .replaceAll("(?i)(?<![0-9])1rm", "최고 중량");
        var masked = MEASURE.matcher(text).replaceAll(m -> " " + key(m.group(1)) + " ");
        masked = TIME.matcher(masked).replaceAll(" 시간조건 ");
        if (masked.equals(text)) return List.of();
        return CoachSpeech.parse(masked, false);
    }
}

