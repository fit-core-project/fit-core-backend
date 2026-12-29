package com.fitcore.api.domain.trainer.operations;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.operations.MemoryGauge.Sample;

/** /proc/meminfo 와 같은 모양의 합성 파일로 확인한다. */
class MemoryGaugeTest {
    private static final long LOW = 399 * 1024;
    private static final long ENOUGH = 400 * 1024;

    @TempDir
    private Path directory;
    private Path meminfo;
    private MemoryGauge gauge;
    private final MovingClock clock = new MovingClock();

    private static final class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-12-29T03:00:00Z");

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @BeforeEach
    void setUp() {
        meminfo = directory.resolve("meminfo");
        gauge = new MemoryGauge(meminfo, clock);
    }

    @Test
    void readsMemAvailableAndNotMemFree() throws IOException {
        measure(949 * 1024 + 1000);
        Sample sample = gauge.current().orElseThrow();
        assertThat(sample.availableMiB()).isEqualTo(949);
        assertThat(sample.lowFor()).isZero();
        assertThat(sample.at()).isEqualTo(clock.now);
    }

    @Test
    void lowTimeAddsUpAndStartsAgainAfterARecovery() throws IOException {
        measure(LOW);
        assertThat(lowFor()).isZero();
        for (int i = 0; i < 20; i++) {
            pass(Duration.ofSeconds(15));
            measure(LOW);
        }
        assertThat(lowFor()).isEqualTo(Duration.ofMinutes(5));

        pass(Duration.ofSeconds(15));
        measure(ENOUGH);
        assertThat(lowFor()).isZero();
        pass(Duration.ofSeconds(15));
        measure(LOW);
        assertThat(lowFor()).isZero();
    }

    /** 측정이 멈춘 동안에도 계속 부족했다고 볼 수 없다. */
    @Test
    void aGapDoesNotCountAsLowTime() throws IOException {
        measure(LOW);
        pass(MemoryGauge.STALE_AFTER);
        measure(LOW);
        assertThat(lowFor()).isEqualTo(MemoryGauge.STALE_AFTER);
        pass(MemoryGauge.STALE_AFTER.plusSeconds(1));
        measure(LOW);
        assertThat(lowFor()).isZero();
    }

    @Test
    void anOldValueIsNotTheCurrentState() throws IOException {
        measure(ENOUGH);
        pass(MemoryGauge.STALE_AFTER);
        assertThat(gauge.current()).isPresent();
        pass(Duration.ofSeconds(1));
        assertThat(gauge.current()).isEmpty();
    }

    @Test
    void aClockSetBackIsNotTrusted() throws IOException {
        measure(LOW);
        pass(Duration.ofMinutes(-10));
        assertThat(gauge.current()).isEmpty();
        measure(LOW);
        assertThat(lowFor()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "MemFree: 100 kB\n", "MemAvailable: many kB\n", "MemAvailable: 100 MB\n",
        "MemAvailable: 99999999999999999999 kB\n"})
    void anythingUnreadableIsUnknownInsteadOfAnError(String text) throws IOException {
        measure(LOW);
        Files.writeString(meminfo, text);
        gauge.sample();
        assertThat(gauge.current()).isEmpty();
    }

    @Test
    void aMissingFileIsUnknown() {
        gauge.sample();
        assertThat(gauge.current()).isEmpty();
    }

    private void measure(long availableKiB) throws IOException {
        Files.writeString(meminfo, "MemTotal:        2014332 kB\nMemFree:            1024 kB\nMemAvailable:   "
            + availableKiB + " kB\nBuffers:           20480 kB\n");
        gauge.sample();
    }

    private void pass(Duration time) {
        clock.now = clock.now.plus(time);
    }

    private Duration lowFor() {
        return gauge.current().orElseThrow().lowFor();
    }
}
