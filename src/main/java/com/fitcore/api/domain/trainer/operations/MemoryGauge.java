package com.fitcore.api.domain.trainer.operations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 서버의 가용 메모리를 주기적으로 읽어 얼마나 오래 부족했는지 기억한다. 화면을 열지 않아도 이어서 재야 하므로 요청과 따로 돈다.
 *
 * <p>리눅스의 MemAvailable 을 쓴다. 비어 있는 메모리만 세면 캐시 때문에 늘 부족해 보인다. 컨테이너 안에서도 서버 전체의 값이며
 * 컨테이너에 따로 건 메모리 제한은 보지 않는다. 읽을 수 없는 환경에서는 값이 없다. 서버 메모리에만 두므로 다시 시작하면 새로 잰다.
 */
@Component
class MemoryGauge {
    static final long LOW_BELOW_MIB = 400;
    /** 이보다 오래된 값은 지금의 상태로 볼 수 없고, 그 사이 계속 부족했다고도 볼 수 없다. */
    static final Duration STALE_AFTER = Duration.ofMinutes(2);
    private static final Path MEMINFO = Path.of("/proc/meminfo");
    private static final Pattern AVAILABLE = Pattern.compile("MemAvailable:\\s+(\\d{1,15}) kB");

    private final Path source;
    private final Clock clock;
    private volatile Sample last;

    /** @param lowSince 끊기지 않고 부족하기 시작한 측정 시각. 부족하지 않으면 null */
    record Sample(Instant at, long availableKiB, Instant lowSince) {
        long availableMiB() {
            return availableKiB / 1024;
        }

        /** 측정으로 확인된 시간만 센다. 마지막 측정 뒤로는 모른다. */
        Duration lowFor() {
            return lowSince == null ? Duration.ZERO : Duration.between(lowSince, at);
        }
    }

    MemoryGauge() {
        this(MEMINFO, Clock.systemUTC());
    }

    MemoryGauge(Path source, Clock clock) {
        this.source = source;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 15, timeUnit = TimeUnit.SECONDS)
    void sample() {
        Instant now = clock.instant();
        OptionalLong available = readAvailableKiB();
        if (available.isEmpty()) {
            last = null;
            return;
        }
        Sample before = last;
        boolean low = available.getAsLong() < LOW_BELOW_MIB * 1024;
        boolean continued = before != null && before.lowSince() != null && fresh(before, now);
        last = new Sample(now, available.getAsLong(), !low ? null : continued ? before.lowSince() : now);
    }

    /** 아직 재지 않았거나 읽을 수 없거나 측정이 멈췄으면 비어 있다. */
    Optional<Sample> current() {
        return Optional.ofNullable(last).filter(sample -> fresh(sample, clock.instant()));
    }

    /** 시계가 뒤로 간 경우도 이어진 것으로 보지 않는다. */
    private static boolean fresh(Sample sample, Instant now) {
        Duration age = Duration.between(sample.at(), now);
        return !age.isNegative() && age.compareTo(STALE_AFTER) <= 0;
    }

    private OptionalLong readAvailableKiB() {
        List<String> lines;
        try {
            lines = Files.readAllLines(source, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            return OptionalLong.empty();
        }
        return lines.stream().map(line -> AVAILABLE.matcher(line.strip())).filter(Matcher::matches)
            .mapToLong(match -> Long.parseLong(match.group(1))).findFirst();
    }
}
