package com.fitcore.api.domain.trainer.guide;

import java.util.List;

/**
 * 안내할 수 있는 기능의 목록. 화면이나 API 를 새로 만들면 여기에 넣고 {@link CoachGuides} 에 안내를 쓴다.
 * 빠뜨리면 CoachGuideTest 의 API·화면 점검이 실패한다.
 *
 * <p>path 는 그 일을 실제로 시작하는 화면이다. API 묶음의 이름과 다를 수 있다.
 * <br>flags 는 부모 기능의 플래그까지 모두 적는다. 하나라도 꺼져 있으면 안내가 목록에도 검색에도 나오지 않는다.
 * fit.trainer.enabled 와 fit.trainer.help.enabled 는 {@link CoachGuideService} 의 빈 조건이라 적지 않는다.
 */
enum CoachFeature {
    MEMBERSHIP("/trainer/members"),
    /** 연결 해제 단추는 /trainer 가 아니라 회원 목록과 신청 내역에 있다. */
    LINK("/trainer/members"),
    ROUTINE_INVITE("/trainer"),
    RECORD_SHARING("/trainer/shares", "fit.trainer.sharing-enabled"),
    /** /coaching 에는 코멘트가 이미 있는 기록만 나온다. 첫 코멘트는 공유 기록에서 시작한다. */
    SHARE_COMMENT("/trainer/shares", "fit.trainer.sharing-enabled"),
    ROUTINE_SCHEDULE("/coaching"),
    COACHING_NOTICE("/coaching"),
    CHECK_IN("/coaching"),
    PT_CALENDAR("/pt-calendar", "fit.trainer.pt.enabled"),
    /** 화면이 따로 없고 PT 캘린더와 회원 목록 안에 있다. */
    PT_SESSIONS("/pt-calendar", "fit.trainer.pt.enabled", "fit.trainer.pt.sessions.enabled"),
    HELPER("/trainer/help"),
    HELPER_SHARED_RECORDS("/trainer/help", "fit.trainer.sharing-enabled"),
    HELPER_PT_SCHEDULE("/trainer/help", "fit.trainer.pt.enabled"),
    HELPER_PT_SESSIONS("/trainer/help", "fit.trainer.pt.enabled", "fit.trainer.pt.sessions.enabled"),
    CONSENT("/privacy/trainer"),
    CHALLENGE("/challenge"),
    AI_USAGE("/ai-budget"),
    TRAINER_APPLICATION("/trainer/apply", "app.trainer.applications-enabled");

    private final String path;
    private final List<String> flags;

    CoachFeature(String path, String... flags) {
        this.path = path;
        this.flags = List.of(flags);
    }

    String path() {
        return path;
    }

    List<String> flags() {
        return flags;
    }
}
