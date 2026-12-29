package com.fitcore.api.domain.trainer.paid;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;

/** AI 서버로 보낼 수 있는 POST 경로 전부. 여기 없는 경로는 보내지 않는다. */
public enum PaidAiRoute {
    GENERATE_ROUTINE("/generate-routine", PaidAiFeature.ROUTINE, PaidAiFeature.ROUTINE),
    /**
     * AI 서버는 모델 호출 한 번으로 운동과 식단을 함께 추출한다. 어느 쪽이 나올지 보내기 전에는 알 수 없으므로
     * 항상 복합 요청으로 보고 두 한도를 모두 쓴다. 모델 호출은 한 번이라 금액 예약은 WORKOUT 하나다.
     */
    PARSE_LOG("/parse-log", PaidAiFeature.WORKOUT, PaidAiFeature.WORKOUT, PaidAiFeature.DIET),
    PARSE_DIET("/parse-diet", PaidAiFeature.DIET, PaidAiFeature.DIET),
    SUPPLEMENT_CHAT("/supplement-chat", PaidAiFeature.SUPPLEMENT, PaidAiFeature.SUPPLEMENT),
    /**
     * 트레이너 도우미의 도구 선택. 정해진 영어 낱말만 보낸다. 원장과 비공개 확인 창구가 아는 기능은 넷뿐이라 가장 작은
     * WORKOUT 의 횟수와 금액을 쓴다.
     */
    COACH_PLAN("/coach-plan", PaidAiFeature.WORKOUT, PaidAiFeature.WORKOUT),
    /** AI 서버 안에서 처리하고 외부 모델을 부르지 않는다. 횟수만 센다. */
    STT("/stt", null, PaidAiFeature.WORKOUT);

    private final String path;
    private final PaidAiFeature costFeature;
    private final Set<PaidAiFeature> features;

    PaidAiRoute(String path, PaidAiFeature costFeature, PaidAiFeature first, PaidAiFeature... rest) {
        this.path = "/api/ai" + path;
        this.costFeature = costFeature;
        this.features = Collections.unmodifiableSet(EnumSet.of(first, rest));
    }

    /** 경로가 글자 그대로 같고 쿼리가 없을 때만 찾는다. */
    static PaidAiRoute of(HttpRequest request) {
        String path = request.getURI().getRawPath();
        if (HttpMethod.POST.equals(request.getMethod()) && path != null && request.getURI().getRawQuery() == null) {
            for (PaidAiRoute route : values()) {
                if (path.endsWith(route.path)) {
                    return route;
                }
            }
        }
        throw PaidAiException.unavailable();
    }

    /** 회원이 부른 백엔드 경로가 쓰게 될 AI 경로. 루틴만 부르는 주소가 하나 더 있다. */
    static Optional<PaidAiRoute> inbound(Object pattern) {
        if ("/api/routines/generate".equals(pattern)) {
            return Optional.of(GENERATE_ROUTINE);
        }
        return Arrays.stream(values()).filter(route -> route.path.equals(pattern)).findFirst();
    }

    /** 외부 모델을 불러 비용이 생기는지 */
    boolean external() {
        return costFeature != null;
    }

    /** 금액을 예약할 기능. external() 이 false 면 null. */
    PaidAiFeature costFeature() {
        return costFeature;
    }

    /** 하루 횟수를 한 건씩 쓰는 기능. 비어 있지 않다. */
    Set<PaidAiFeature> features() {
        return features;
    }
}
