package com.fitcore.api.domain.trainer.challenge;

import java.time.LocalDate;
import java.util.List;

/**
 * 챌린지가 다른 모듈에서 읽는 값 전부. 계정·연결 모듈(V14, V15)이 합쳐질 때 어댑터 하나로 연결한다
 * (group-wiring.md). 구현 빈이 없으면 챌린지는 503으로 닫힌다.
 */
public interface ChallengeSources {

    /** 결과지에 실제로 찍힌 점수. device 는 기기 구분 값이며 비어 있으면 비교에 쓰지 않는다. */
    record ScoreMeasurement(LocalDate measuredOn, int score, String device) {
    }

    /** 승인된 활성 회원이 아니면 예외를 던진다. */
    void requireMember(String userId);

    boolean activeMember(String userId);

    boolean activeTrainer(String userId);

    /** 역할·정지 상태가 바뀔 때마다 커지는 값. 참가 당시와 다르면 과거 동의를 쓰지 않는다. */
    long epoch(String userId);

    boolean activeLink(String linkId);

    String memberId(String linkId);

    String trainerId(String linkId);

    /** 유효 세트가 있는 KST 운동 날짜. 양 끝 날짜를 포함한다. */
    List<LocalDate> completedWorkoutDates(String userId, LocalDate since, LocalDate through);

    /** 점수가 없는 기록은 빼고 돌려준다. 추정값이나 0을 넣지 않는다. */
    List<ScoreMeasurement> inBodyScores(String userId);
}
