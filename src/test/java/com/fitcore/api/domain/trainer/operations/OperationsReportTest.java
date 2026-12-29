package com.fitcore.api.domain.trainer.operations;

import static com.fitcore.api.domain.trainer.operations.OperationsLevel.CRITICAL;
import static com.fitcore.api.domain.trainer.operations.OperationsLevel.OK;
import static com.fitcore.api.domain.trainer.operations.OperationsLevel.UNKNOWN;
import static com.fitcore.api.domain.trainer.operations.OperationsLevel.WARNING;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fitcore.api.domain.trainer.operations.MemoryGauge.Sample;
import com.fitcore.api.domain.trainer.operations.OperationsReport.AiSettlement;
import com.fitcore.api.domain.trainer.operations.OperationsReport.AiUsage;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Backup;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Memory;
import com.fitcore.api.domain.trainer.operations.OperationsReport.RestoreDrill;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Run;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Settlement;

/** 경보 기준의 경계값. */
class OperationsReportTest {
    private static final Instant NOW = Instant.parse("2026-12-29T03:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    @ParameterizedTest
    @CsvSource({"0, 0, OK", "699, 69, OK", "700, 70, WARNING", "899, 89, WARNING", "900, 90, CRITICAL",
        "1200, 120, CRITICAL"})
    void aiUsageWarnsAt70AndIsCriticalAt90(int used, int percent, OperationsLevel level) {
        assertThat(AiUsage.of(DAY, used, 1000)).isEqualTo(new AiUsage(level, DAY, used, 1000, percent, 70, 90));
    }

    /** 69.9% 를 70% 로 올려 보여 주면서 정상이라고 하지 않는다. */
    @Test
    void aiUsagePercentIsNeverRoundedUp() {
        assertThat(AiUsage.of(DAY, 6999, 10_000)).satisfies(usage -> {
            assertThat(usage.usedPercent()).isEqualTo(69);
            assertThat(usage.level()).isEqualTo(OK);
        });
        assertThat(AiUsage.of(DAY, Integer.MAX_VALUE, Integer.MAX_VALUE).usedPercent()).isEqualTo(100);
        assertThat(AiUsage.of(DAY, Integer.MAX_VALUE, 1).usedPercent()).isEqualTo(Integer.MAX_VALUE);
    }

    @ParameterizedTest
    @CsvSource({"0", "-1"})
    void closedPaidAiIsNotAnAlarm(int limit) {
        assertThat(AiUsage.of(DAY, 0, limit)).isEqualTo(new AiUsage(OK, DAY, 0, 0, null, 70, 90));
    }

    @Test
    void oneOverdueCallWarnsAndUnknownResultsDoNot() {
        assertThat(AiSettlement.of(new Settlement(0, null, 7), NOW)).isEqualTo(new AiSettlement(OK, 0, null, 10, 7));
        assertThat(AiSettlement.of(new Settlement(1, NOW.minus(Duration.ofSeconds(899)), 0), NOW))
            .isEqualTo(new AiSettlement(WARNING, 1, 14L, 10, 0));
    }

    @ParameterizedTest
    @CsvSource({"0, OK", "299, OK", "300, CRITICAL", "9000, CRITICAL"})
    void memoryIsCriticalOnlyAfterFiveMinutes(long lowSeconds, OperationsLevel level) {
        Sample sample = new Sample(NOW, 399 * 1024 + 1023, NOW.minusSeconds(lowSeconds));
        assertThat(Memory.of(Optional.of(sample))).isEqualTo(new Memory(level, 399L, lowSeconds, 400, 300, NOW));
    }

    @Test
    void unmeasuredMemoryIsUnknown() {
        assertThat(Memory.of(Optional.empty())).isEqualTo(new Memory(UNKNOWN, null, null, 400, 300, null));
        assertThat(Memory.of(Optional.of(new Sample(NOW, 949 * 1024, null))).level()).isEqualTo(OK);
    }

    @ParameterizedTest
    @CsvSource({"PT0S, 0, OK", "PT26H, 26, OK", "PT26H1S, 26, CRITICAL", "PT-4M, 0, OK"})
    void backupIsCriticalAfter26Hours(Duration age, long hours, OperationsLevel level) {
        Optional<Run> run = run(true, age, Duration.ofMinutes(3));
        assertThat(Backup.of(run, run, NOW))
            .isEqualTo(new Backup(level, NOW.minus(age), hours, 26, false));
    }

    @Test
    void aFailedOrMissingBackupIsNeverOk() {
        Optional<Run> failed = run(false, Duration.ofHours(1), Duration.ofMinutes(1));
        assertThat(Backup.of(Optional.empty(), Optional.empty(), NOW))
            .isEqualTo(new Backup(CRITICAL, null, null, 26, false));
        assertThat(Backup.of(failed, Optional.empty(), NOW)).isEqualTo(new Backup(CRITICAL, null, null, 26, true));
        assertThat(Backup.of(failed, run(true, Duration.ofHours(5), Duration.ZERO), NOW).level()).isEqualTo(WARNING);
        assertThat(Backup.of(failed, run(true, Duration.ofHours(27), Duration.ZERO), NOW).level()).isEqualTo(CRITICAL);
    }

    @ParameterizedTest
    @CsvSource({"P9D, PT21M, OK", "P30D, PT60M, OK", "P30DT1S, PT21M, WARNING", "P9D, PT60M1S, WARNING"})
    void drillMustBeRecentAndQuick(Duration age, Duration took, OperationsLevel level) {
        Optional<Run> run = run(true, age, took);
        assertThat(RestoreDrill.of(run, run, NOW)).isEqualTo(
            new RestoreDrill(level, NOW.minus(age), age.toDays(), 30, took.toSeconds(), 3600, false));
    }

    @Test
    void aFailedOrMissingDrillWarns() {
        Optional<Run> failed = run(false, Duration.ofDays(1), Duration.ofMinutes(1));
        assertThat(RestoreDrill.of(Optional.empty(), Optional.empty(), NOW))
            .isEqualTo(new RestoreDrill(WARNING, null, null, 30, null, 3600, false));
        assertThat(RestoreDrill.of(failed, run(true, Duration.ofDays(9), Duration.ofMinutes(21)), NOW))
            .isEqualTo(new RestoreDrill(WARNING, NOW.minus(Duration.ofDays(9)), 9L, 30, 1260L, 3600, true));
    }

    /** 확인하지 못한 항목이 있으면 전체도 정상이 아니고, 확인된 경보를 가리지도 않는다. */
    @Test
    void theWorstLevelWins() {
        assertThat(OperationsLevel.worst(Stream.of(OK, OK))).isEqualTo(OK);
        assertThat(OperationsLevel.worst(Stream.of(OK, UNKNOWN, OK))).isEqualTo(UNKNOWN);
        assertThat(OperationsLevel.worst(Stream.of(UNKNOWN, WARNING))).isEqualTo(WARNING);
        assertThat(OperationsLevel.worst(Stream.of(CRITICAL, WARNING, UNKNOWN))).isEqualTo(CRITICAL);
        assertThat(OperationsLevel.worst(Stream.empty())).isEqualTo(UNKNOWN);
    }

    private static Optional<Run> run(boolean succeeded, Duration age, Duration took) {
        Instant finished = NOW.minus(age);
        return Optional.of(new Run(succeeded, finished.minus(took), finished));
    }
}
