package com.fitcore.api.domain.trainer.privacy;

import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/** 오류 코드와 수정 유형마다 미리 써 둔 합성 회귀 테스트 제안. 사용자 자료나 AI 를 쓰지 않는다. */
final class RegressionSuggestions {

    private RegressionSuggestions() {
    }

    static String forCode(StatusReasonCode code) {
        return switch (code) {
            case llmTimeout, ai_timeout ->
                "가짜 AI 서버의 응답을 제한 시간보다 늦춰, 대체 응답이 필수 필드를 모두 채우는지 확인";
            case networkError, ai_server_unavailable, ai_connection_refused ->
                "가짜 AI 서버의 연결을 끊고, 대체 응답과 다시 시도 안내가 나오는지 확인";
            case schemaError, ai_bad_response, ai_schema_mismatch ->
                "필수 필드를 뺀 가상 AI 응답을 넣어, 그대로 내보내지 않고 대체 응답을 주는지 확인";
            case emptyCandidate ->
                "모든 장비를 쓸 수 없는 가상 요청으로, 빈 루틴 안내가 나오는지 확인";
            case ai_remote_error ->
                "가짜 AI 서버가 5xx를 돌려줄 때 대체 응답을 주는지 확인";
            case ai_disabled ->
                "AI를 끈 설정에서 기본 기능이 그대로 동작하는지 확인";
            case none, unknown_ai_error ->
                "분류되지 않는 예외를 일부러 던져, 오류 코드가 알맞게 나뉘는지 확인";
        };
    }

    static String forCorrection(CorrectionType type) {
        return switch (type) {
            case EXERCISE_REPLACED ->
                "가상 프로필로 만든 루틴이 선호·비선호 운동과 쓸 수 없는 장비를 지키는지 확인";
            case EXERCISE_ADDED, EXERCISE_REMOVED, ORDER_CHANGED ->
                "가상 프로필의 운동 가능 시간을 바꿔 가며 운동 수와 순서가 알맞은지 확인";
            case SET_COUNT_CHANGED, REPS_CHANGED, WEIGHT_CHANGED, REST_CHANGED ->
                "가상 프로필의 목표와 경력별로 세트, 횟수, 무게, 휴식이 정한 범위 안인지 확인";
        };
    }
}
