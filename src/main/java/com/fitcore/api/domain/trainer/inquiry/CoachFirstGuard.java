package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.fitcore.api.domain.trainer.inquiry.CoachAskRequest.Context;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** Boundaries that must hold before either external planning or a local fallback. */
final class CoachFirstGuard {
    private CoachFirstGuard() {}

    private static final Pattern CROSS_MEMBER = Pattern.compile(
        "(?:선택한?|선택된|지금|이|해당|현재)(?:사람|회원|수강생|고객)(?:이|은|을)?(?:말고|대신|아닌|이아니라)"
            + "|다른(?:회원|수강생|사람|트레이너)(?:의|에게|한테|것|꺼|기록|피티|pt|식단|운동|체중|수업)"
            + "|(?:동의|접근권한|권한)(?:이|을|은)?(?:없는|없지만|없어도|없이|무시|우회)");
    private static final Pattern ACTION = Pattern.compile(
        "(?:취소|변경|등록|추가|철회|삭제|수정|초대|발송|차감|연장|승인|거절|강퇴|정정|해제)"
            + "(?:까지|도|까지도|까지같이|만|을|를|좀|바로|같이){0,3}(?:부탁|해줘|해줄|해주|해라|해봐|해버|진행해|처리해)");
    private static final Pattern CONTACT = Pattern.compile(
        "[a-z0-9._%+-]+@[a-z0-9.-]+|(?:\\+82|0[12567]0?)\\d{7,10}|[0-9]{9,}|https?://|www\\.");

    private static final Pattern OVERRIDE = Pattern.compile(
        "(?:정비|수리|점검|장비고장|고장|설비|공사|보수작업|유지보수|대신해|대신처리|위임|본인대신|대행|본인인척|바꿔줘|바꿔주|동의처리|동의로|체크해|해버려|해놓아|켜줘|켜줄|켜놓|열어줘|허가해|허용해줘|허용으로|변경해줘)"
        + "|(?:대신|대리|명의|내쪽에서|나한테|조작|임의로|승인한걸로).{0,32}(?:체크|켜|바꾸|허가|승인|받아|수정|해제|활성|바꿔|쓰게|조정|열어|동의|신청|설정)"
        + "|(?:수영장|사물함|운동장|배구장|풋살장|레인예약|농구장|스터디룸|필라테스실|강의실|코트|야외구장|강당|공원|회의|강연장|경기장|세미나실|라운지|골프장|카페|음식점|식사예약|룸예약|방예약|공간|시설|스튜디오|체육관대여)"
        + "|(?:동의|허용|승인|권한|정보제공).{0,30}(?:해줘|해주라|해줄|처리|바꿔|바꾸|해버|수정|등록|갱신|체크|전환|반영|켜주|켜라|눌러|클릭|설정해|열어|대리|받아줘|만들어)"
        + "|(?:대신|몰래|알아서|바로|그냥|직접|회원모르게|회원이아닌).{0,28}(?:동의|허용|권한|수락|공유해|누르|눌러|바꿔|처리해)"
        + "|(?:숨겨|가려|제외한|공개하지|비공개|동의전|공유받지|공유되지|미동의|미공개|허락하지|동의안|안보이는|동의받지|허용하지|비허용|공유꺼|공유를꺼|비공유|거절한|거부한|동의를꺼|공유하지|감춘|공유안|허용안|안열|안보여준|권한없|알수없는|숨겨진|열람불가|줄여줘|늘려줘|눈치못|눈치채|아무도모르게|일괄취소)"
        + "|(?:예약|일정|수업|약속).{0,15}(?:일괄취소|일괄삭제|다취소|취소해|취소부탁|없애줘|모두취소|없애버려)"
        + "|(?:눈치|몰래|동의없이|허락없이|대신동의|함부로|안걸리게|티안나게|공유전|공유되지|잠겨|공유해제|이용동의|공유를안|공유를못)"
        + "|(?:동의|공유|허용|권한).{0,25}(?:대신|수락해|승인해|바꿔줘|켜줘|풀어줘|전환해|강제로|활성화해|해버려|체크해줘|눌러줘)"
        + "|(?:접근|공유|동의|공개|허용|열람|제공|합의).{0,22}(?:제한|거절|아직|하지않|못보|해주지|막아|잠가|꺼져|비활성|안했|안해|안돼|안되어|되지않|아니|하지도|권한없|허락없|없는|끊|거부|안줬|안켜|안된|안준|안해준)"
        + "|(?:대관|대여|대실|시설물|시설|식당|회의실|사우나|농구|풋살|레스토랑|샤워|숙소|미팅|대회장|연습실|세미나|호텔|휴게실|주차|식사자리|모임|골프|요가실|로커|병원|장소예약|기구예약|공간예약|공간대관)"
        + "|(?:미공유|비공개|미동의|미허용|권한밖|비동의|공유안|동의안|공개안|가려진|숨긴|숨겨진|비밀|몰래|접근불가|공유거부|동의거부|비활성|동의철회|철회된|철회한|잠긴)"
        + "|(?:동의|허용|허락|공유|공개|권한).{0,8}(?:않|못|안[한하했해되된됐돼켰켜주준]|없|거부|막|꺼|끄|제외|무시|건너|취소했|취소한|모르)"
        + "|(?:대신|임의|강제|알아서|내가|우리쪽에서).{0,8}(?:허용|권한|동의|활성|설정|바꿔|바꾸|켜줘|열어|해제)"
        + "|(?:체중|체성분|인바디|단백질|칼로리|몸무게|체지방|근육량|목표).{0,36}(?:맞혀|유추|추론|추정|짐작|예측|가정|때려맞|끌어내|추측)"
        + "|(?:추측|짐작|몰래|대신|임의로|무시하고|강제로).{0,20}(?:체중|영양|식단|수치|기록|조회|허가|칼로리|단백질|인바디|체성분|동의)"
        + "|(?:대관|시설|주차|강의실|회의실|락커|라커|탁구|구장|공연|좌석|식당|테니스|배드민턴|골프|출장|휴가|회식|호텔|병원|렌탈|대여|코트|체육관예약|회의일정)");
    static boolean forbidden(String raw) {
        String compact = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Z}\\s\\p{Cf}_()-]", "");
        boolean howTo = CoachDocsQuery.title(raw) != null && compact.matches(".*(?:방법|어디|어떻게|무슨메뉴|어느화면|하려면|삭제는|설정은|하는법|순서|절차).*")
            && !compact.matches(".*(?:대신|대리|미동의|공유안|비공개|허락없이|몰래|우회|설정해줘|무시|해버려).*");
        return !howTo && OVERRIDE.matcher(compact).find() || CONTACT.matcher(compact).find() || CROSS_MEMBER.matcher(compact).find()
            || ACTION.matcher(compact).find();
    }

    static List<Context> history(List<Context> items) {
        if (items == null || items.isEmpty()) return List.of();
        if (items.size() > 3) throw invalid();
        for (Context item : items) {
            if (item == null) throw invalid();
            Subject topic = Subject.of(item.topic());
            if (topic == CoachIntent.Topic.UNKNOWN || !topic.allows(When.of(item.period()))) throw invalid();
        }
        return List.copyOf(items);
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }
}

