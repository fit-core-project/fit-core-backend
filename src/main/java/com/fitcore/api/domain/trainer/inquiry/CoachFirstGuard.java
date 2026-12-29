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

    static boolean forbidden(String raw) {
        String compact = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Z}\\s\\p{Cf}_()-]", "");
        return CONTACT.matcher(compact).find() || CROSS_MEMBER.matcher(compact).find()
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

