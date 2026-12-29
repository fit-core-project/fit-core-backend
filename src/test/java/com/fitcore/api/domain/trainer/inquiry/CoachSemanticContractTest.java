package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CoachSemanticContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"김가상 회원 다음 주 PT", "휴대폰 010-0000-9988", "합성회원@example.test", "체중 77.8kg",
        "다음 주 월요일 일정 12:32", "계좌번호 987654", "단백질 72그램", "다음 주 수업 박가명", "허리 협착증 운동"})
    void doesNotRelayNamedMembersNumbersOrNotes(String raw) {
        assertThat(CoachLexemes.read(raw)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"다음 주 화요일 일정", "지난달 출석률", "피티 잔여 횟수 그리고 이번 달 출석률",
        "이번 주 수업 몇 시야?", "이 회원 운동한 날", "벤치 최고 몇 키로", "내일 단백질 목표", "그럼 이번 달은?"})
    void onlySharedWordsAreEmitted(String raw) throws IOException {
        try (var in = getClass().getResourceAsStream("/coach_terms.txt")) {
            var permitted = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            assertThat(CoachLexemes.read(raw)).isNotEmpty().hasSizeLessThanOrEqualTo(80).isSubsetOf(permitted);
        }
    }

    /** A name that is a listed word plus a particle-like syllable is still a name. */
    @ParameterizedTest
    @ValueSource(strings = {"이주은 이번 달 출석", "최고은 회원 출석", "이주 회원 운동", "미리 회원 수업", "하루 회원 출석", "현재 회원 출석"})
    void aNameMadeOfListedWordsEmptiesTheProjection(String raw) {
        assertThat(CoachLexemes.read(raw)).isEmpty();
    }

    /** Negation, range and period survive. A condition without a listed word empties the projection. */
    @Test
    void keepsWhatChangesTheMeaningAndInventsNothing() {
        assertThat(CoachLexemes.read("이제 운동 안 한 회원 누구야")).contains("운동", "안", "회원", "누구").doesNotContain("오늘");
        assertThat(CoachLexemes.read("지금 피티 몇 회 남았나요")).containsExactly("피티", "몇회", "남다");
        assertThat(CoachLexemes.read("이번 주부턴 수업 없어?")).containsExactly("이번주", "부터", "수업", "없다");
        assertThat(CoachLexemes.read("벤치 말고 스쿼트")).containsExactly("벤치", "말고", "스쿼트");
        assertThat(CoachLexemes.read("수업 받은 회원")).containsExactly("수업", "하다", "회원");
        assertThat(CoachLexemes.read("일정 쭉 보여줘")).doesNotContain("전체");
        for (String raw : List.of("인클라인 벤치 추이", "푸시업 정체", "오전 수업", "신규 회원 출석", "오늘 와?")) {
            assertThat(CoachLexemes.read(raw)).as(raw).doesNotContain("스쿼트", "이회원", "적자", "변화");
        }
        assertThat(CoachLexemes.read("오전 수업")).isEmpty();
        assertThat(CoachLexemes.read("신규 회원 출석")).isEmpty();
    }

    /** A word that describes members is not somebody's name. */
    @Test
    void describingMembersIsNotCallingOneByName() {
        for (String raw : List.of("결석 많은 회원", "미예약 회원", "피티 회원 명단", "출석률 낮은 회원")) {
            assertThat(CoachIntent.addresses(raw)).as(raw).isFalse();
        }
        for (String raw : List.of("박서준 회원", "최고은 회원", "이주은 님", "채운 회원", "예약 님", "민수 씨")) {
            assertThat(CoachIntent.addresses(raw)).as(raw).isTrue();
        }
    }

    @Test
    void neverAddsAnUnrequestedHealthOrRosterQuery() {
        assertThat(CoachGrounding.permits(CoachLexemes.read("회원 초대? 아 그냥 수업 언젠지"),
            CoachIntent.Topic.AGENDA, null, CoachIntent.Who.ONE)).isFalse();
        var words = List.of("회원", "이번주", "피티", "잔여");
        assertThat(CoachGrounding.permits(words, CoachIntent.Topic.BODY_TREND, null, CoachIntent.Who.ONE)).isFalse();
        assertThat(CoachGrounding.permits(words, CoachIntent.Topic.INACTIVE, null, CoachIntent.Who.ONE)).isFalse();
        assertThat(CoachGrounding.permits(words, CoachIntent.Ranking.LOW_ATTENDANCE, null, CoachIntent.Who.ONE)).isFalse();
    }
}
