package com.fitcore.api.domain.research;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fitcore.api.domain.research.ResearchReportBuilder.Average;

/** 문서와 코드가 같은 말을 하는지, 그리고 평균 하나를 보여 줘도 되는지의 규칙. */
class ResearchDictionaryTest {

    @Test
    void theDocumentListsExactlyWhatTheCodePublishes() throws IOException {
        List<String> lines = Files.readAllLines(Path.of("docs", "research-data-dictionary.md"));
        String text = String.join("\n", lines);
        ResearchDictionary dictionary = ResearchDictionary.CURRENT;

        assertThat(text).contains("Dictionary version: `" + dictionary.version() + "`")
            .contains("fewer than " + dictionary.minContributors() + " members")
            .contains("rounded down to a multiple of " + dictionary.contributorRounding())
            .contains("after " + ResearchPolicy.REPORT_RETENTION_DAYS + " days");
        assertThat(tableAfter(lines, "## Columns of the CSV export"))
            .containsExactlyElementsOf(dictionary.fields().stream()
                .map(field -> "`" + field.name() + "` | " + field.type()).toList());
        assertThat(tableAfter(lines, "## Metrics", 5))
            .containsExactlyElementsOf(dictionary.metrics().stream()
                .map(metric -> "`" + metric.metric() + "` | `" + metric.purpose() + "` | " + metric.unit() + " | "
                    + metric.min() + "-" + metric.max() + " | " + metric.roundingStep()).toList());
    }

    @Test
    void everyPurposeHasMetricsAndNoticesQuoteTheRealLimits() {
        for (ResearchPurpose purpose : ResearchPurpose.values()) {
            assertThat(ResearchMetric.of(purpose)).isNotEmpty();
            assertThat(purpose.notice().recipient()).contains(ResearchPolicy.MIN_CONTRIBUTORS + "명 이상");
            assertThat(purpose.notice().retention()).contains(ResearchPolicy.REPORT_RETENTION_DAYS + "일");
        }
    }

    @ParameterizedTest(name = "{0} people, {1} to {2}, total {3}")
    @CsvSource({
        "9,  1, 3,   18", // 기준에 못 미친다
        "10, 2, 2,   20", // 모두 같아 평균이 곧 각자의 값이다
        "10, 0, 0,   0",
        "10, 0, 100, 100", // 한 사람의 값이 전부다
        "10, 1, 11,  21" // 절반을 조금 넘는다
    })
    void hidesAnAverageThatWouldDescribeAPerson(long people, BigDecimal lowest, BigDecimal highest, BigDecimal total) {
        assertThat(Average.of(BigDecimal.ONE, people, lowest, highest, total)).isEqualTo(Average.SUPPRESSED);
    }

    @ParameterizedTest(name = "{0} people, total {1}, step {2}")
    @CsvSource({
        "10, 20,    0.5, 10, 2.00",
        "14, 31,    0.5, 10, 2.00", // 2.21
        "15, 34,    0.5, 15, 2.50", // 2.27
        "19, 38,    0.5, 15, 2.00",
        "10, 20260, 50,  10, 2050.00"
    })
    void roundsTheHeadcountDownAndTheAverageToItsStep(
        long people, BigDecimal total, BigDecimal step, int contributors, BigDecimal mean) {
        assertThat(Average.of(step, people, BigDecimal.ZERO, BigDecimal.TEN, total))
            .isEqualTo(new Average(contributors, mean));
    }

    /** 월요일 0시(KST)는 일요일 15시(UTC)다. */
    @ParameterizedTest(name = "{0}Z")
    @CsvSource({
        "2020-01-05T14:59:59, 2020-01-06", // 일요일 23:59 KST
        "2020-01-05T15:00:00, 2020-01-13", // 월요일 00:00 KST. 이미 시작한 주는 세지 않는다.
        "2020-01-08T03:00:00, 2020-01-13"
    })
    void countsFromTheMondayAfterTheOptIn(LocalDateTime grantedAtUtc, LocalDate countedFrom) {
        assertThat(ResearchConsentService.countedFrom(grantedAtUtc)).isEqualTo(countedFrom);
    }

    private static List<String> tableAfter(List<String> lines, String heading) {
        return tableAfter(lines, heading, 2);
    }

    /** 제목 다음에 오는 첫 표의 본문. 앞의 몇 칸만 돌려준다. */
    private static List<String> tableAfter(List<String> lines, String heading, int columns) {
        return lines.stream().skip(lines.indexOf(heading) + 1L)
            .dropWhile(line -> !line.startsWith("|")).takeWhile(line -> line.startsWith("|")).skip(2)
            .map(row -> String.join(" | ", List.of(row.substring(2).split(" \\| ")).subList(0, columns)))
            .toList();
    }
}
