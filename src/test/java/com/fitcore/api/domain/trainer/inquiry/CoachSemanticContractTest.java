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
