package com.fitcore.api.domain.trainer.inquiry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Expand input morphology only. Every outbound word still has to be in the shared provider dictionary. */
final class CoachLexemes {
    private CoachLexemes() {}

    private static final String LOCAL = """
        며칠=날짜 몇
        몇시=시간
        개=회
        첫=시간
        앞으로=예정
        리스트업하다=목록
        지속=계속
        최신=최근
        주다=해줘
        몇건=몇
        몇개=몇
        몇일=날짜 몇
        번=회
        시=시간
        건수=횟수
        출결=출석
        오다=방문
        다니다=방문
        다녀가다=방문
        불출석=결석
        펑크=노쇼
        빼먹다=빠지다
        말없이=없이
        잠수=미운동
        뜸하다=미운동
        활동=운동
        꾸준히=계속
        꾸준하다=계속
        푹=계속
        내내=동안
        사람=회원
        회원들=전체 회원
        우리=담당
        내가=내
        고르다=선택
        꼴찌=가장 낮다
        꼴등=가장 낮다
        최저=가장 낮다
        저조하다=낮다
        바닥=낮다
        통틀다=전체
        재등록=등록
        피티권=피티 이용권
        수강권=이용권
        이용횟수=횟수
        쓰다=사용
        받다=하다
        시작=시간
        타임=시간
        잡히다=잡힌
        비어있다=비어
        비어있는=비어
        없다면=없다
        잡아놓다=잡다
        남기다=남다
        횟수권=이용권
        최고기록=최고 기록
        마지막=최근
        최종=최근
        차이=비교
        대비=비교
        kg=무게
        킬로=무게
        키로=무게
        그램=섭취
        들다=중량
        재다=기록
        결과=기록
        바뀌다=변화
        변하다=변화
        달라지다=변화
        몸무게변화=체중 변화
        날=날짜
        일수=날짜
        운동일=운동 날짜
        섭취량=섭취
        섭취하다=섭취
        프로틴=단백질
        목표치=목표
        계산=합계
        합치다=합계
        넘기다=초과
        넘다=초과
        쭉=계속
        세다=몇
        세어보다=몇
        리스트업=목록
        훑다=조회
        궁금하다=궁금해
        가르쳐주다=알려줘
        알려주다=알려줘
        보여주다=보여줘
        부탁=알려줘
        아니다=안
        않다=안
        퍼센트=얼마나
        좋아지다=개선
        나아지다=개선
        향상=개선
        올라가다=오르다
        내려가다=떨어지다
        같다=비슷
        충분히=잘
        제대로=잘
        열심히=잘
        챙기다=채우다
        지키다=달성
        빼고=제외
        멤버=회원
        쌤=트레이너
        코치=트레이너
        선생님=트레이너
        강사=트레이너
        캘린더=달력
        시간표=일정
        알다=궁금해
        물어보다=궁금해
        어디서=어디
        법=방법
        절차=방법
        방식=방법
        이용법=사용법
        페이지=화면
        처리=관리
        만들다=추가
        생성=추가
        지우다=삭제
        고치다=수정
        바꾸다=변경
        옮기다=변경
        """;
    /**
     * Discourse words. They name no subject, person, negation, range or period, so leaving them out changes nothing. A word
     * that narrows the question ("오전", "신규") must never be listed here: it has to empty the whole projection instead.
     */
    private static final Set<String> SPOKEN = Set.of("지금", "현재", "이제", "이미", "벌써", "위주", "대해", "대해서", "관련",
        "관련해서", "아무튼", "암튼", "솔직히", "사실", "아마", "약간", "살짝");
    /** Words the normalizers add for the local classifier. Relaying one that was not said would be our invention. */
    private static final Set<String> ADDED = Set.of("스쿼트", "적자", "변화", "중량");
    private static final Pattern POINTED = Pattern.compile("[이그] ?(?:회원|사람|친구|분)|[얘걔쟤]");
    private static final Set<String> ALLOWED = vocabulary();
    private static final Map<String, String> MAP = LOCAL.lines().map(String::strip).filter(s -> !s.isBlank())
        .map(s -> s.split("=")).collect(Collectors.toMap(p -> p[0], p -> p[1]));
    private static final CoachTerms EXTENDED = extension();

    private static Set<String> vocabulary() {
        try (var in = CoachLexemes.class.getResourceAsStream("/coach_terms.txt")) {
            if (in == null) return Set.of();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).collect(Collectors.toSet());
        } catch (IOException ignored) {
            return Set.of();
        }
    }

    private static CoachTerms extension() {
        var all = new java.util.TreeSet<>(ALLOWED);
        all.addAll(MAP.keySet());
        all.addAll(SPOKEN);
        return new CoachTerms(all);
    }

    static List<String> read(String question) {
        var base = CoachTerms.read(question);
        if (!base.isEmpty()) return base;
        var words = EXTENDED.terms(question);
        if (words.isEmpty() && question != null && question.length() <= 300) {
            String normalized = CoachRecordLanguage.normalize(CoachLessonLanguage.normalize(question));
            if (!question.equals(normalized)) words = EXTENDED.terms(normalized);
            if (words.stream().anyMatch(word -> ADDED.contains(word) && !question.contains(word))
                || words.contains("이회원") && !POINTED.matcher(question).find()) return List.of();
        }
        var out = new ArrayList<String>();
        for (String word : words) {
            if (ALLOWED.contains(word)) out.add(word);
            else if (SPOKEN.contains(word)) continue;
            else if (MAP.containsKey(word)) out.addAll(List.of(MAP.get(word).split(" ")));
            else return List.of();
        }
        if (out.size() > 80 || !ALLOWED.containsAll(out)) return List.of();
        return List.copyOf(out);
    }
}
