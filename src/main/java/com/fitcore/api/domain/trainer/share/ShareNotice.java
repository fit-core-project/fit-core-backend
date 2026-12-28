package com.fitcore.api.domain.trainer.share;

import java.util.List;

import com.fitcore.api.domain.trainer.share.ShareContract.NoticeLine;

/**
 * 특정 트레이너에게 기록을 제공하는 동의의 고지문. 민감정보 처리 동의(TrainerConsent)와 별개다.
 *
 * <p>문구, 기간, 공유 항목(ShareContent) 중 하나라도 바꾸면 VERSION 을 올린다. 버전이 바뀌면 이전 동의와
 * 그 동의로 승인한 공유는 모두 끝나고, 회원이 다시 동의하고 다시 승인해야 한다.
 */
final class ShareNotice {

    static final String VERSION = "trainer-share-v2";
    static final int SHARE_DAYS = 30;
    static final int AUDIT_DAYS = 90;

    static final List<NoticeLine> LINES = List.of(
        new NoticeLine("받는 사람", "지금 고른 연결의 트레이너 한 명이에요. 다른 트레이너와 회원은 볼 수 없어요."),
        new NoticeLine("쓰는 목적", "트레이너가 내 기록을 보고 운동을 지도하는 데 써요."),
        new NoticeLine("보내는 항목", "내가 미리보기로 확인하고 하나씩 승인한 기록만 보내요."
            + " 루틴은 예상 시간과 운동 이름·세트·횟수·휴식,"
            + " 운동 기록은 날짜·시간·운동 이름·세트·횟수·무게·휴식,"
            + " 식단은 날짜·끼니·음식 이름·양·열량·탄단지예요."),
        new NoticeLine("보내지 않는 항목", "이름과 연락처, 체성분, 통증과 근육통, 메모, 승인하지 않은 기록은 보내지 않아요."),
        new NoticeLine("공유 기간", "항목마다 승인한 때부터 " + SHARE_DAYS + "일이에요."
            + " 원본을 고치거나 지우면 그 항목의 공유가 끝나요."),
        new NoticeLine("거부할 권리", "동의하지 않아도 돼요. 트레이너가 내 기록을 볼 수 없을 뿐, 다른 기능은 그대로 쓸 수 있어요."),
        new NoticeLine("철회", "항목별로 멈추거나 전체 동의를 철회할 수 있고, 그때부터 트레이너가 조회할 수 없어요."
            + " 트레이너가 이미 본 내용까지 되돌릴 수는 없어요."),
        new NoticeLine("보관", "공유가 끝나면 해당 코멘트와 알림, 기록과의 연결은 바로 지우고,"
            + " 동의·승인·철회 시각과 기록 종류만 " + AUDIT_DAYS + "일 뒤에 지워요.")
    );

    private ShareNotice() {
    }
}
