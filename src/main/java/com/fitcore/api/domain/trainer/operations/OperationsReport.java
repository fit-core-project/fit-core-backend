package com.fitcore.api.domain.trainer.operations;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fitcore.api.domain.trainer.operations.MemoryGauge.Sample;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Run;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Settlement;

/**
 * GET /api/trainer/admin/operations 응답. 건수, 시각, 단계만 있다. 계정 식별자, 회원 기록, 금액은 넣지 않는다.
 *
 * <p>읽지 못한 항목은 level 이 UNKNOWN 이고 측정값이 null 이다. 기준값은 화면이 그대로 보여 주도록 항상 함께 보낸다.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record OperationsReport(
    Instant generatedAt, OperationsLevel level, AiUsage aiUsage, AiSettlement aiSettlement, Memory memory,
    Backup backup, RestoreDrill restoreDrill, Membership membership, ConsentRevision consentRevision, Audit audit) {

    static OperationsReport of(
        Instant generatedAt, AiUsage aiUsage, AiSettlement aiSettlement, Memory memory, Backup backup,
        RestoreDrill restoreDrill, Membership membership, ConsentRevision consentRevision, Audit audit) {
        OperationsLevel worst = OperationsLevel.worst(Stream.of(
            aiUsage.level(), aiSettlement.level(), memory.level(), backup.level(), restoreDrill.level(),
            membership.level(), consentRevision.level(), audit.level()));
        return new OperationsReport(generatedAt, worst, aiUsage, aiSettlement, memory, backup, restoreDrill,
            membership, consentRevision, audit);
    }

    /** 전체 하루 한도의 사용률. limitCalls 가 0 이면 유료 AI 가 닫혀 있다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AiUsage(OperationsLevel level, LocalDate date, Integer usedCalls, int limitCalls, Integer usedPercent,
                          int warningPercent, int criticalPercent) {
        private static final int WARNING_PERCENT = 70;
        private static final int CRITICAL_PERCENT = 90;

        static AiUsage of(LocalDate date, int used, int limit) {
            if (limit <= 0) {
                return new AiUsage(OperationsLevel.OK, date, used, 0, null, WARNING_PERCENT, CRITICAL_PERCENT);
            }
            // 버림한 정수 비율로 비교해도 기준이 정수라 결과가 같다.
            long percent = used * 100L / limit;
            OperationsLevel level = percent >= CRITICAL_PERCENT ? OperationsLevel.CRITICAL
                : percent >= WARNING_PERCENT ? OperationsLevel.WARNING : OperationsLevel.OK;
            return new AiUsage(level, date, used, limit, (int) Math.min(Integer.MAX_VALUE, percent),
                WARNING_PERCENT, CRITICAL_PERCENT);
        }

        static AiUsage unreadable(LocalDate date, int limit) {
            return new AiUsage(OperationsLevel.UNKNOWN, date, null, Math.max(0, limit), null,
                WARNING_PERCENT, CRITICAL_PERCENT);
        }
    }

    /** 결과를 기다리는 예약. unknownCount 는 비용을 확인하지 못해 전액을 계속 차감하는 예약이며 단계에 넣지 않는다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AiSettlement(OperationsLevel level, Integer overdueCount, Long oldestOverdueMinutes,
                               long overdueAfterMinutes, Integer unknownCount) {
        static final Duration OVERDUE_AFTER = Duration.ofMinutes(10);

        static AiSettlement of(Settlement found, Instant now) {
            return new AiSettlement(found.overdue() > 0 ? OperationsLevel.WARNING : OperationsLevel.OK,
                found.overdue(), found.oldest() == null ? null : Duration.between(found.oldest(), now).toMinutes(),
                OVERDUE_AFTER.toMinutes(), found.unknown());
        }

        static AiSettlement unreadable() {
            return new AiSettlement(OperationsLevel.UNKNOWN, null, null, OVERDUE_AFTER.toMinutes(), null);
        }
    }

    /** 서버의 가용 메모리. 잠깐 낮아진 것은 알리지 않고 lowSeconds 로만 보여 준다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Memory(OperationsLevel level, Long availableMiB, Long lowSeconds, long lowBelowMiB,
                         long criticalAfterSeconds, Instant sampledAt) {
        static final Duration CRITICAL_AFTER = Duration.ofMinutes(5);

        static Memory of(Optional<Sample> sample) {
            return sample.map(found -> new Memory(
                    found.lowFor().compareTo(CRITICAL_AFTER) >= 0 ? OperationsLevel.CRITICAL : OperationsLevel.OK,
                    found.availableMiB(), found.lowFor().toSeconds(), MemoryGauge.LOW_BELOW_MIB,
                    CRITICAL_AFTER.toSeconds(), found.at()))
                .orElseGet(() -> new Memory(OperationsLevel.UNKNOWN, null, null, MemoryGauge.LOW_BELOW_MIB,
                    CRITICAL_AFTER.toSeconds(), null));
        }
    }

    /** 기록이 하나도 없으면 백업이 있다는 근거가 없으므로 오래된 것과 똑같이 CRITICAL 이다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Backup(OperationsLevel level, Instant lastSucceededAt, Long ageHours, long maxAgeHours,
                         Boolean lastRunFailed) {
        private static final Duration MAX_AGE = Duration.ofHours(26);

        static Backup of(Optional<Run> last, Optional<Run> lastSucceeded, Instant now) {
            boolean failed = failed(last);
            Duration age = lastSucceeded.map(run -> age(run, now)).orElse(null);
            OperationsLevel level = age == null || age.compareTo(MAX_AGE) > 0 ? OperationsLevel.CRITICAL
                : failed ? OperationsLevel.WARNING : OperationsLevel.OK;
            return new Backup(level, lastSucceeded.map(Run::finishedAt).orElse(null),
                age == null ? null : age.toHours(), MAX_AGE.toHours(), failed);
        }

        static Backup unreadable() {
            return new Backup(OperationsLevel.UNKNOWN, null, null, MAX_AGE.toHours(), null);
        }
    }

    /** 별도 DB 에 되살려 모든 표의 건수를 맞춰 본 기록. 정해진 시간 안에 끝나야 정상이다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RestoreDrill(OperationsLevel level, Instant lastPassedAt, Long ageDays, long maxAgeDays,
                               Long durationSeconds, long maxDurationSeconds, Boolean lastRunFailed) {
        private static final Duration MAX_AGE = Duration.ofDays(30);
        private static final Duration MAX_DURATION = Duration.ofMinutes(60);

        static RestoreDrill of(Optional<Run> last, Optional<Run> lastPassed, Instant now) {
            boolean failed = failed(last);
            Duration age = lastPassed.map(run -> age(run, now)).orElse(null);
            Duration took = lastPassed.map(run -> Duration.between(run.startedAt(), run.finishedAt())).orElse(null);
            boolean proven = !failed && age != null && age.compareTo(MAX_AGE) <= 0 && took.compareTo(MAX_DURATION) <= 0;
            return new RestoreDrill(proven ? OperationsLevel.OK : OperationsLevel.WARNING,
                lastPassed.map(Run::finishedAt).orElse(null), age == null ? null : age.toDays(), MAX_AGE.toDays(),
                took == null ? null : took.toSeconds(), MAX_DURATION.toSeconds(), failed);
        }

        static RestoreDrill unreadable() {
            return new RestoreDrill(OperationsLevel.UNKNOWN, null, null, MAX_AGE.toDays(), null,
                MAX_DURATION.toSeconds(), null);
        }
    }

    /**
     * 실제 계정만 세고 중지한 연결은 어디에도 넣지 않는다. activeMemberships 는 정원과 같은 기준의 활성 연결 수라 트레이너 둘과
     * 이어진 회원은 두 번 센다. membersWithMultipleLinks 는 중지하지 않은 연결이 둘 이상인 회원 수다. 중지한 연결도 행은 열려
     * 있으므로, 0 이라고 회원당 연결 하나를 고유키로 강제할 수 있다는 뜻은 아니다.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Membership(OperationsLevel level, Integer activeTrainers, Integer activeMemberships,
                             Integer trainersAtCapacity, Integer trainersWithoutCapacity,
                             Integer membersWithMultipleLinks) {
        static Membership unreadable() {
            return new Membership(OperationsLevel.UNKNOWN, null, null, null, null, null);
        }
    }

    /** 지금 유예 없이 SERVICE 안내문 버전을 올리면 끝나는 활성 연결 수(중지한 연결은 빼고)와, 이미 예전 버전에 머문 회원 수. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConsentRevision(OperationsLevel level, String noticeVersion, Integer affectedMemberships,
                                  Integer outdatedConsents) {
    }

    /** 관리 이력의 종류별 건수. 누가 누구에게 했는지는 넣지 않는다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Audit(OperationsLevel level, long windowDays, List<AuditCount> counts) {
        static final Duration WINDOW = Duration.ofDays(30);

        static Audit of(List<AuditCount> counts) {
            return new Audit(OperationsLevel.OK, WINDOW.toDays(), counts);
        }

        static Audit unreadable() {
            return new Audit(OperationsLevel.UNKNOWN, WINDOW.toDays(), List.of());
        }
    }

    public record AuditCount(String action, int count) {
    }

    private static boolean failed(Optional<Run> last) {
        return last.filter(run -> !run.succeeded()).isPresent();
    }

    /** 기록한 서버의 시계가 조금 앞서면 음수가 될 수 있다. */
    private static Duration age(Run run, Instant now) {
        Duration age = Duration.between(run.finishedAt(), now);
        return age.isNegative() ? Duration.ZERO : age;
    }
}
