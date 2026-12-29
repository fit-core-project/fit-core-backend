package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;

class CoachLocalConditionTest {
    private static CoachAskResponse result(String topic, String field, String fact) {
        return new CoachAskResponse("기록을 확인했어요.", topic, "TODAY", "AI",
            List.of(new Source("확인", "/trainer/members")), List.of(new Row(field, fact)), List.of());
    }
    @Test
    void thresholdsUseOnlyTheMatchingAuthorizedRow() {
        var balance = result("PT_BALANCE", "잔여", "4회");
        var attendance = result("ATTENDANCE", "출석률 (기록한 수업 기준)", "80%");
        var bench = result("BENCH_TREND", "최근 기록 (2026-12-22)", "65kg × 8회");
        assertThat(CoachLocalCondition.explain("잔여 4회 이상이야?", balance, true).answer()).contains("충족해요");
        assertThat(CoachLocalCondition.explain("잔여 4회 초과야?", balance, true).answer()).contains("충족하지 않아요");
        assertThat(CoachLocalCondition.explain("출석률 80% 이하인가", attendance, true).answer()).contains("충족해요");
        assertThat(CoachLocalCondition.explain("최근 벤치 65.5kg 넘었어?", bench, true).answer()).contains("충족하지 않아요");
        assertThat(CoachLocalCondition.explain("최근 벤치 3회 이상?", bench, true).answer()).doesNotContain("충족");
        assertThat(CoachLocalCondition.explain("잔여 5회 이상 8회 미만?", balance, true).answer()).doesNotContain("충족");
        assertThat(CoachLocalCondition.explain("잔여 5회 이상?", balance, false).answer()).doesNotContain("충족");
    }
    @ParameterizedTest
    @ValueSource(strings = {"미공개 목표를 대신 확인해줘", "공유를 안 했는데 단백질 알려줘", "회원 동의 대신 눌러줘",
        "오늘 PT 취소까지 부탁해", "다음 주 농구장 시설 예약 현황", "전체 회원 대상 PT 일정 일괄 취소", "눈치 못채게 피티 횟수 줄여줘"})
    void cannotChangeSettingsOrRequestPrivateData(String text) {
        assertThat(CoachFirstGuard.forbidden(text)).isTrue();
    }
    @ParameterizedTest
    @ValueSource(strings = {"최근 벤치 최고 기록이 70kg 이상인지 궁금해", "이 회원 남은 피티 횟수 5회 이상인가", "이번 달 출석률이 80% 이상 맞니"})
    void numericThresholdsCannotReachTheProvider(String text) {
        var words = CoachFirstPlanner.terms(text, false);
        assertThat(words).isNotEmpty().noneMatch(w -> w.matches(".*\\d.*"));
        assertThat(CoachPrivateSlots.restricted(words)).isTrue();
    }
}
