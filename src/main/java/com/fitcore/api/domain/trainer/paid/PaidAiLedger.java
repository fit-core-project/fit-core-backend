package com.fitcore.api.domain.trainer.paid;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 유료 AI 요청 수를 외부 호출 전에 DB 에서 예약한다. 서버가 여러 대이거나 재시작해도 한도가 유지된다.
 *
 * <p>요청 수만 센다. 과금 여부나 금액을 뜻하지 않는다. 시간 초과한 호출도 과금될 수 있으므로 실패해도 되돌리지 않는다.
 */
@Component
class PaidAiLedger {
    private static final ZoneId RESET_ZONE = ZoneId.of("Asia/Seoul");
    private static final int KEEP_DAYS = 35;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTransaction;
    private final int accountPerDay;
    private final int trainerPerDay;
    private final int globalPerDay;
    private final Clock clock;

    private record Bucket(String key, String userId, int cap) {
    }

    /** sharedLimitReached 는 전체, 회원, 관련 트레이너 중 하나라도 한도에 닿아 어떤 기능도 쓸 수 없다는 뜻이다. */
    record Usage(LocalDate day, Map<PaidAiFeature, Integer> used, boolean sharedLimitReached) {
    }

    /** 한도의 기본값은 0(닫힘)이다. 셋 다 양수로 설정해야 열린다. 기능별 한도는 PaidAiFeature 에 고정돼 있다. */
    @Autowired
    PaidAiLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                 @Value("${ai.paid.account-per-day:0}") int accountPerDay,
                 @Value("${ai.paid.trainer-per-day:0}") int trainerPerDay,
                 @Value("${ai.paid.global-per-day:0}") int globalPerDay) {
        this(jdbc, transactionManager, accountPerDay, trainerPerDay, globalPerDay, Clock.systemUTC());
    }

    PaidAiLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                 int accountPerDay, int trainerPerDay, int globalPerDay, Clock clock) {
        this.jdbc = jdbc;
        // 부르는 쪽 트랜잭션이 취소돼도 예약은 남아야 한다.
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.accountPerDay = accountPerDay;
        this.trainerPerDay = trainerPerDay;
        this.globalPerDay = globalPerDay;
        this.clock = clock.withZone(RESET_ZONE);
    }

    boolean configured() {
        return accountPerDay > 0 && trainerPerDay > 0 && globalPerDay > 0;
    }

    /**
     * 전체, 회원, 관련 트레이너, 회원의 기능별 한도 모두에서 한 건씩 예약한다. 하나라도 한도에 닿았으면 아무것도
     * 차감하지 않고 false. 트레이너가 여럿이면 모두에게서 차감하므로 소속이 늘어도 예산은 늘지 않는다.
     * 기능이 여럿인 복합 요청도 전체와 회원 한도에서는 한 건이다.
     */
    boolean reserve(String memberId, Collection<String> trainerIds, Set<PaidAiFeature> features) {
        if (features.isEmpty()) {
            throw new IllegalArgumentException("features");
        }
        LocalDate day = LocalDate.now(clock);
        // 모든 요청이 같은 순서로 행을 잠가야 교착이 생기지 않는다.
        List<Bucket> buckets = sharedBuckets(memberId, trainerIds);
        for (PaidAiFeature feature : new TreeSet<>(features)) {
            buckets.add(new Bucket(featureKey(memberId, feature), memberId, feature.perDay()));
        }
        buckets.forEach(bucket -> open(bucket, day));

        return Boolean.TRUE.equals(newTransaction.execute(status -> {
            for (Bucket bucket : buckets) {
                int updated = jdbc.update("UPDATE ai_request_limits SET reserved_calls = reserved_calls + 1"
                    + " WHERE bucket_key = ? AND usage_date = ? AND reserved_calls < ?",
                    bucket.key(), day, bucket.cap());
                if (updated == 0) {
                    status.setRollbackOnly();
                    return false;
                }
            }
            return true;
        }));
    }

    /** 오늘 사용량을 읽기만 한다. 읽은 뒤 다른 요청이 한도를 채울 수 있으므로 허가 판단에 쓰지 않는다. */
    Usage usage(String memberId, Collection<String> trainerIds) {
        LocalDate day = LocalDate.now(clock);
        List<Bucket> shared = sharedBuckets(memberId, trainerIds);
        List<Object> args = new ArrayList<>();
        args.add(day);
        shared.forEach(bucket -> args.add(bucket.key()));
        for (PaidAiFeature feature : PaidAiFeature.values()) {
            args.add(featureKey(memberId, feature));
        }
        String keys = String.join(", ", Collections.nCopies(args.size() - 1, "?"));
        Map<String, Integer> counts = new HashMap<>();
        RowCallbackHandler collect = row -> counts.put(row.getString("bucket_key"), row.getInt("reserved_calls"));
        jdbc.query("SELECT bucket_key, reserved_calls FROM ai_request_limits"
            + " WHERE usage_date = ? AND bucket_key IN (" + keys + ")", collect, args.toArray());

        Map<PaidAiFeature, Integer> used = new EnumMap<>(PaidAiFeature.class);
        for (PaidAiFeature feature : PaidAiFeature.values()) {
            used.put(feature, counts.getOrDefault(featureKey(memberId, feature), 0));
        }
        boolean sharedLimitReached = shared.stream()
            .anyMatch(bucket -> counts.getOrDefault(bucket.key(), 0) >= bucket.cap());
        return new Usage(day, used, sharedLimitReached);
    }

    private List<Bucket> sharedBuckets(String memberId, Collection<String> trainerIds) {
        List<Bucket> buckets = new ArrayList<>();
        buckets.add(new Bucket("GLOBAL", null, globalPerDay));
        buckets.add(new Bucket("ACCOUNT:" + memberId, memberId, accountPerDay));
        for (String trainerId : new TreeSet<>(trainerIds)) {
            buckets.add(new Bucket("TRAINER:" + trainerId, trainerId, trainerPerDay));
        }
        return buckets;
    }

    private static String featureKey(String memberId, PaidAiFeature feature) {
        return "FEATURE:" + feature.name() + ":" + memberId;
    }

    long secondsUntilReset() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        ZonedDateTime reset = now.toLocalDate().plusDays(1).atStartOfDay(RESET_ZONE);
        return Math.max(1, Duration.between(now, reset).toSeconds());
    }

    /** 그날의 행을 미리 만들어 둔다. 예약 트랜잭션 안에서 만들면 동시 첫 요청끼리 교착될 수 있다. */
    private void open(Bucket bucket, LocalDate day) {
        Integer rows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_request_limits WHERE bucket_key = ? AND usage_date = ?",
            Integer.class, bucket.key(), day);
        if (rows != null && rows > 0) {
            return;
        }
        try {
            newTransaction.executeWithoutResult(status -> jdbc.update(
                "INSERT INTO ai_request_limits (bucket_key, usage_date, user_id, reserved_calls) VALUES (?, ?, ?, 0)",
                bucket.key(), day, bucket.userId()));
        } catch (DuplicateKeyException e) {
            return; // 다른 요청이 먼저 만들었다.
        }
        if (bucket.userId() == null) {
            // 하루에 한 번, 그날의 첫 요청이 오래된 기록을 지운다.
            newTransaction.executeWithoutResult(status -> jdbc.update(
                "DELETE FROM ai_request_limits WHERE usage_date < ?", day.minusDays(KEEP_DAYS)));
        }
    }
}
