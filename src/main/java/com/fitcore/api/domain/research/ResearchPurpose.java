package com.fitcore.api.domain.research;

/**
 * 서로 독립된 연구 목적과 회원에게 보여 주는 안내문. 화면은 서버가 준 이 문구를 그대로 보여 준다.
 * 문구를 고치거나 ResearchMetric 에서 쓰는 항목을 늘리면 version 을 올린다. 그러면 이전 동의는 효력을 잃는다.
 */
public enum ResearchPurpose {

    TRAINING("2026-12-29.1", new Notice(
        "운동 습관 연구 참여",
        "회원들이 한 주에 얼마나 운동하는지 평균을 내서 서비스 연구와 통계 분석에 써요.",
        "새로 남긴 기록의 운동 날짜, 본 세트 수, 운동 시간." + Text.FROM_NEXT_MONDAY
            + " 운동 이름, 무게와 횟수, 메모, 통증과 몸 상태는 쓰지 않아요.",
        Text.RECIPIENT, Text.RETENTION, Text.REFUSAL, Text.WITHDRAWAL)),

    NUTRITION("2026-12-29.1", new Notice(
        "식단 습관 연구 참여",
        "회원들이 한 주에 식단을 얼마나 기록하고 먹는지 평균을 내서 서비스 연구와 통계 분석에 써요.",
        "새로 남긴 기록의 식단 날짜, 열량, 단백질 양." + Text.FROM_NEXT_MONDAY
            + " 음식 이름, 먹은 시각, 체중과 체성분은 쓰지 않아요.",
        Text.RECIPIENT, Text.RETENTION, Text.REFUSAL, Text.WITHDRAWAL)),

    RECOMMENDATION("2026-12-29.1", new Notice(
        "중량 추천 연구 참여",
        "중량 추천을 얼마나 쓰고 그대로 따르는지 평균을 내서 서비스 연구와 통계 분석에 써요.",
        "새로 받은 중량 추천에 남긴 결과의 개수와 그대로 따랐는지 여부." + Text.FROM_NEXT_MONDAY
            + " 운동 이름, 무게와 횟수, 이유, 통증 여부는 쓰지 않아요.",
        Text.RECIPIENT, Text.RETENTION, Text.REFUSAL, Text.WITHDRAWAL));

    private final String version;
    private final Notice notice;

    ResearchPurpose(String version, Notice notice) {
        this.version = version;
        this.notice = notice;
    }

    public String version() {
        return version;
    }

    public Notice notice() {
        return notice;
    }

    /** 목적, 항목, 받는 곳, 기간, 거부권과 불이익, 철회 방법. */
    public record Notice(String title, String purpose, String items, String recipient,
                         String retention, String refusal, String withdrawal) {
    }

    /** 세 목적이 함께 쓰는 문구. 고치면 세 목적의 version 을 모두 올린다. */
    private static final class Text {
        private static final String FROM_NEXT_MONDAY =
            " 동의한 다음 월요일부터 남긴 기록만 쓰고, 그 전 기록은 쓰지 않아요.";
        private static final String RECIPIENT =
            "연구 열람 권한을 받고 추가 인증을 마친 Fit Core 담당자. " + ResearchPolicy.MIN_CONTRIBUTORS
                + "명 이상을 합친 주간 평균만 보고 분석용 파일로 내려받을 수 있어요."
                + " 한 사람의 기록은 보여 주지 않고, 광고나 AI 학습에는 쓰지 않아요.";
        private static final String RETENTION =
            "내 기록을 따로 복사해 두지 않아요. 주간 평균은 " + ResearchPolicy.REPORT_RETENTION_DAYS
                + "일이 지나면 서버에서 지워요. 동의 기록은 탈퇴하고 30일이 지나면 지워요.";
        private static final String REFUSAL =
            "선택 사항이에요. 동의하지 않아도 모든 기능을 똑같이 쓸 수 있어요.";
        private static final String WITHDRAWAL =
            "언제든 철회할 수 있어요. 철회하면 바로 그 뒤의 집계에서 모두 빠져요."
                + " 이미 만든 평균은 누구의 것인지 구분할 수 없어 남아요. 다시 동의해도 그 전 기록은 쓰지 않아요.";
    }
}
