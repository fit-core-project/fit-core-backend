package com.fitcore.api.domain.trainer.inquiry;

import java.math.BigDecimal;
import java.util.List;
import java.util.regex.Pattern;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;

/** Applies a single explicit threshold only to a matching authorized metric. Never mix units or infer missing facts. */
final class CoachLocalCondition {
    private CoachLocalCondition() {}

    private static final Pattern VALUE = Pattern.compile(
        "(?i)(?<![0-9.-])([0-9]{1,3}(?:[.][0-9]{1,2})?)\\s*(kg|킬로그램|키로|킬로|회|번|%|퍼센트)\\s*"
        + "(이상|이하|초과|미만|넘었|넘는|넘겨|넘어|보다\\s*많|보다\\s*적|보다\\s*높|보다\\s*낮)");
    private static final Pattern CONCRETE = Pattern.compile("^([0-9]+(?:[.][0-9]+)?)(kg|회|%)(?: × [0-9]+회)?$");
    private static final Pattern UNSAFE_SCOPE = Pattern.compile("모두|전체|누가|누구|다른|명단|랭킹|순위|제일|어떤회원|비공개|공유안|대신|몰래|억지로|미동의|추정|인원|가장|전원|어느회원|다른사람|공개안|말고|이외|제외|가입|등록자|다른사람|미공유|누군|연락|주소|회원들|미승인|미등록");

    static boolean bounded(String text, String link, CoachIntent input, List<CoachIntentPlanner.Tool> tools) {
        if (link == null || input.who() == Who.EVERYONE || input.who() == Who.TRAINER || input.named()
            || UNSAFE_SCOPE.matcher(text.replaceAll("\\s+", "")).find()) return false;
        if (input.block() != null && input.block() != CoachIntent.Block.COMPARE) return false;
        for (var tool : tools) {
            if (!(tool.subject() instanceof Topic topic) || topic.scope != CoachIntent.Scope.MEMBER
                && topic != Topic.AGENDA) return false;
        }
        return true;
    }

    static CoachAskResponse explain(String source, CoachAskResponse value, boolean typed) {
        if (value.rows().isEmpty() || value.sources().isEmpty() || "CLARIFY".equals(value.mode())) return value;
        String comparison = typed ? compare(source, value) : null;
        String lead = comparison == null ? "세부 조건까지는 확인하지 못했어요. 선택한 회원의 공유 범위에서 확인한 내용이에요." : comparison;
        return new CoachAskResponse(lead + "\n" + value.answer(), value.topic(), value.period(), value.mode(),
            value.sources(), value.rows(), value.suggestions(), value.parts());
    }

    private static String compare(String source, CoachAskResponse value) {
        var limit = VALUE.matcher(source);
        if (!limit.find()) return null;
        var threshold = new BigDecimal(limit.group(1));
        String label = switch (value.topic()) {
            case "PT_BALANCE" -> source.matches(".*(?:남|잔여).*") ? "잔여" : null;
            case "ATTENDANCE" -> "출석률 (기록한 수업 기준)";
            case "BENCH_TREND", "PLATEAU" -> source.matches(".*(?:최고|최대).*") ? "최고 기록 ("
                : source.matches(".*(?:최근|마지막).*") ? "최근 기록 (" : null;
            default -> null;
        };
        if (label == null) return null;
        String unit = switch (limit.group(2)) {
            case "회", "번" -> "회";
            case "%", "퍼센트" -> "%";
            default -> "kg";
        };
        String test = limit.group(3).replace(" ", "");
        if (limit.find()) return null;
        List<Row> matches = value.rows().stream().filter(row -> label.endsWith("(")
            ? row.label().startsWith(label) : row.label().equals(label)).toList();
        if (matches.size() != 1) return null;
        Row row = matches.getFirst();
        var metric = CONCRETE.matcher(row.value());
        if (!metric.matches() || !unit.equals(metric.group(2))) return null;
        int order = new BigDecimal(metric.group(1)).compareTo(threshold);
        boolean met = switch (test) {
            case "이상" -> order >= 0;
            case "이하" -> order <= 0;
            case "미만", "보다적", "보다낮" -> order < 0;
            default -> order > 0;
        };
        return row.label() + " " + row.value() + (met ? "로 요청한 기준을 충족해요." : "로 요청한 기준을 충족하지 않아요.");
    }
}
