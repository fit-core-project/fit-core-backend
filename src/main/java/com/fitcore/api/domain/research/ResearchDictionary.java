package com.fitcore.api.domain.research;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

/** 내려받은 파일을 나중에 분석할 때 보는 설명. 사람이 읽는 문서는 docs/research-data-dictionary.md 다. */
public record ResearchDictionary(String version, int minContributors, int contributorRounding, String usage,
                                 List<String> limitations, List<Field> fields, List<Metric> metrics) {

    /** 항목의 정의나 열이 바뀌면 올린다. 보고서마다 만들 때의 값이 함께 저장된다. */
    static final String VERSION = "2026-12-29.1";

    public record Field(String name, String type, String description) {
    }

    /** 한 사람의 값은 min 과 max 사이로 자르고, 평균은 roundingStep 단위로 반올림한다. */
    public record Metric(String metric, ResearchPurpose purpose, String unit, int min, int max, BigDecimal roundingStep,
                         String description) {
    }

    /** 파일의 열 순서 그대로다. */
    static final List<Field> FIELDS = List.of(
        new Field("purpose", "code", "Research purpose the members opted in to."),
        new Field("week_start", "date", "Monday of the week, KST."),
        new Field("week_end", "date", "Sunday of the week, KST."),
        new Field("metric", "code", "Metric code. See the metric list."),
        new Field("unit", "text", "Unit of mean."),
        new Field("suppressed", "boolean", "true if the value cannot be shown safely. The reason is not recorded."),
        new Field("contributors", "integer",
            "Members with a value, rounded down to a multiple of " + ResearchPolicy.CONTRIBUTOR_ROUNDING
                + ". Empty if suppressed."),
        new Field("mean", "decimal", "Mean of one value per member, rounded. Empty if suppressed."),
        new Field("notice_version", "text", "Version of the consent notice in effect."),
        new Field("dictionary_version", "text", "Version of this dictionary when the week was calculated."));

    static final ResearchDictionary CURRENT = new ResearchDictionary(VERSION, ResearchPolicy.MIN_CONTRIBUTORS,
        ResearchPolicy.CONTRIBUTOR_ROUNDING,
        "For later statistical analysis only. Do not use it for AI training or advertising, do not try to identify"
            + " members, and do not combine it with other data about individuals.",
        List.of(
            "Only members who opted in are included, so the values do not represent all members.",
            "A member counts only for weeks that began after the opt-in and only while the opt-in is in effect.",
            "Each member has equal weight. Values are limited to the range of the metric before averaging.",
            "Records entered after the week was calculated are not included. A week is never recalculated.",
            "A suppressed value is not zero. Leave it out instead of replacing it.",
            "The members behind each metric and week can differ, so do not subtract or add values across them."),
        FIELDS,
        Arrays.stream(ResearchMetric.values())
            .map(metric -> new Metric(metric.code(), metric.purpose(), metric.unit(), 0, metric.max(),
                metric.roundingStep(), metric.description()))
            .toList());
}
