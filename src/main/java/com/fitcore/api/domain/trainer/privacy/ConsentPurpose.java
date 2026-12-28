package com.fitcore.api.domain.trainer.privacy;

/**
 * 서로 독립된 동의 목적과 회원에게 보여 주는 안내문. 화면은 서버가 준 이 문구를 그대로 보여 준다.
 * 문구를 고치면 version 을 올린다. 그러면 이전 동의는 효력을 잃고 다시 동의를 받는다.
 */
public enum ConsentPurpose {

    SERVICE("2026-12-29.2", new ConsentNotice(
        "트레이너 기능 이용",
        "참여 코드로 연결을 신청하고, 트레이너 승인 후 루틴을 가져오거나 AI 기능을 쓸 수 있어요. 기록 공유에는 별도 동의가 필요해요.",
        "공개 닉네임(없으면 별칭), 연결 상태와 시각, 공유 설정, 동의 기록, 코멘트·일정·알림",
        "Fit Core. 트레이너에게는 공개 닉네임(없으면 별칭), 연결한 시각, 내가 따로 공유한 항목과 함께 작성한 코멘트·일정이 보여요.",
        "동의를 철회할 때까지 써요. 공유가 끝나면 해당 코멘트와 알림을, 연결이 끝나면 일정과 나머지 알림을 지워요."
            + " 동의 기록은 탈퇴하고 30일이 지나면 지워요.",
        "동의하지 않아도 로그인과 직접 기록은 가능해요. 트레이너 연결, 루틴 가져오기, 기록 공유와 유료 AI 기능은 쓸 수 없어요.",
        "철회하면 대기 중인 신청과 기존 연결이 종료되고 민감정보 동의와 기록 공유도 철회돼요. 다시 동의해도 이전 연결은 복구되지 않아요.")),

    SENSITIVE("2026-12-28.1", new ConsentNotice(
        "민감정보 공유",
        "내가 고른 운동·식단 기록에는 건강과 관련된 내용이 들어 있을 수 있어요. 지정한 트레이너에게 보여 주기 위해 따로 동의를 받아요.",
        "내가 항목별로 고른 루틴, 운동일지, 식단 기록. 체성분, 통증, 개인 메모, 상담 내용은 포함하지 않아요.",
        "공유할 때 내가 지정한 트레이너. 누구에게 무엇을 보여 줄지는 항목마다 따로 확인해요.",
        "동의를 철회하거나, 공유 또는 트레이너 연결을 해제할 때까지",
        "동의하지 않아도 기본 기능과 루틴 가져오기는 그대로 쓸 수 있어요. 기록 공유만 쓸 수 없어요.",
        "언제든 철회할 수 있어요. 철회하면 공유가 바로 멈추고, 다시 동의해도 예전 공유는 되살아나지 않아요.")),

    QUALITY("2026-12-28.1", new ConsentNotice(
        "AI 품질 개선 참여",
        "AI가 만든 루틴을 어떤 식으로 고쳤는지 유형만 모아 문제를 찾고, 가상 자료로 테스트를 만들어요.",
        "고친 유형(예: 운동 교체, 세트 수 변경), 기능 이름, 날짜. 운동 이름, 무게와 횟수 값, 메모, 건강 정보, IP는 모으지 않아요.",
        "Fit Core 관리자에게 " + PrivacyPolicy.MIN_COHORT + "명 이상 모인 집계로만 보여요. 외부로 보내거나 AI 학습에 쓰지 않아요.",
        "고친 유형 기록은 " + PrivacyPolicy.RAW_RETENTION_DAYS + "일, 집계 보고서는 "
            + PrivacyPolicy.REPORT_RETENTION_DAYS + "일이 지나면 지워요.",
        "선택 사항이에요. 동의하지 않아도 모든 기능을 똑같이 쓸 수 있어요.",
        "언제든 철회할 수 있어요. 철회하면 바로 모으기를 멈추고 내 기록을 지워요. 이미 만든 집계는 누구의 것인지 구분할 수 없어 남아요."));

    private final String version;
    private final ConsentNotice notice;

    ConsentPurpose(String version, ConsentNotice notice) {
        this.version = version;
        this.notice = notice;
    }

    public String version() {
        return version;
    }

    public ConsentNotice notice() {
        return notice;
    }

    /** 목적, 항목, 받는 곳, 기간, 거부권과 불이익, 철회 방법. */
    public record ConsentNotice(String title, String purpose, String items, String recipient,
                                String retention, String refusal, String withdrawal) {
    }
}
