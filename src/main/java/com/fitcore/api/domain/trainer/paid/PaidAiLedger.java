package com.fitcore.api.domain.trainer.paid;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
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
 *
 * <p>확인된 소유자와 그 소유자가 고른 합성 계정의 본인 횟수는 막지 않고 계정마다 세기만 한다. 전체 한도는 누구에게나 같다.
 *
 * <p>전체와 요청한 본인의 한도에서만 차감한다. V21 주석에 있는 TRAINER 행은 더 만들지도 읽지도 않으며 보관 기간이 지나면
 * 지워진다.
 */
@Component
class PaidAiLedger {
    private static final ZoneId RESET_ZONE = ZoneId.of("Asia/Seoul");
    private static final int KEEP_DAYS = 35;
    private static final String GLOBAL = "GLOBAL";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTransaction;
    private final int accountPerDay;
    private final int globalPerDay;
    private final Clock clock;

    private record Bucket(String key, String userId, int cap) {
    }

    /** 전체나 본인의 하루 한도에 닿으면 어떤 기능도 쓸 수 없다. 본인 한도가 없는 요청에는 전체 한도만 적용된다. */
    record Usage(LocalDate day, Map<PaidAiFeature, Integer> used, boolean globalLimitReached,
                 boolean accountLimitReached) {
    }

    /**
     * 한도의 기본값은 0(닫힘)이다. 둘 다 양수로 설정해야 열린다. 역할별 한도는 없고, 기능별 한도는 PaidAiFeature 에
     * 고정돼 있다. 예전 설정 ai.paid.trainer-per-day 는 읽지 않는다.
     */
    @Autowired
    PaidAiLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                 @Value("${ai.paid.account-per-day:0}") int accountPerDay,
                 @Value("${ai.paid.global-per-day:0}") int globalPerDay) {
        this(jdbc, transactionManager, accountPerDay, globalPerDay, Clock.systemUTC());
    }

    PaidAiLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                 int accountPerDay, int globalPerDay, Clock clock) {
        this.jdbc = jdbc;
        // 부르는 쪽 트랜잭션이 취소돼도 예약은 남아야 한다.
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.accountPerDay = accountPerDay;
        this.globalPerDay = globalPerDay;
        this.clock = clock.withZone(RESET_ZONE);
    }

    boolean configured() {
        return accountPerDay > 0 && globalPerDay > 0;
    }

    /**
     * 전체, 본인, 본인의 기능별 한도 모두에서 한 건씩 예약한다. 하나라도 한도에 닿았으면 아무것도 차감하지 않고 false.
     * 기능이 여럿인 복합 요청도 전체와 본인 한도에서는 한 건이다.
     */
    boolean reserve(String userId, Set<PaidAiFeature> features) {
        return reserve(userId, features, false);
    }

    /** 확인된 소유자와 그 소유자가 고른 합성 계정만. 전체 한도는 그대로 지키고, 본인의 횟수는 한도를 넘어도 이어서 센다. */
    boolean reserveUnlimited(String userId, Set<PaidAiFeature> features) {
        return reserve(userId, features, true);
    }

    private boolean reserve(String userId, Set<PaidAiFeature> features, boolean unlimited) {
        if (features.isEmpty()) {
            throw new IllegalArgumentException("features");
        }
        LocalDate day = LocalDate.now(clock);
        // 모든 요청이 같은 순서로 행을 잠가야 교착이 생기지 않는다.
        List<Bucket> buckets = new ArrayList<>();
        buckets.add(new Bucket(GLOBAL, null, globalPerDay));
        buckets.add(new Bucket(accountKey(userId), userId, unlimited ? Integer.MAX_VALUE : accountPerDay));
        for (PaidAiFeature feature : new TreeSet<>(features)) {
            buckets.add(new Bucket(featureKey(userId, feature), userId,
                unlimited ? Integer.MAX_VALUE : feature.perDay()));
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
    Usage usage(String userId) {
        LocalDate day = LocalDate.now(clock);
        List<Object> args = new ArrayList<>(List.of(day, GLOBAL, accountKey(userId)));
        for (PaidAiFeature feature : PaidAiFeature.values()) {
            args.add(featureKey(userId, feature));
        }
        String keys = String.join(", ", Collections.nCopies(args.size() - 1, "?"));
        Map<String, Integer> counts = new HashMap<>();
        RowCallbackHandler collect = row -> counts.put(row.getString("bucket_key"), row.getInt("reserved_calls"));
        jdbc.query("SELECT bucket_key, reserved_calls FROM ai_request_limits"
            + " WHERE usage_date = ? AND bucket_key IN (" + keys + ")", collect, args.toArray());

        Map<PaidAiFeature, Integer> used = new EnumMap<>(PaidAiFeature.class);
        for (PaidAiFeature feature : PaidAiFeature.values()) {
            used.put(feature, counts.getOrDefault(featureKey(userId, feature), 0));
        }
        return new Usage(day, used, counts.getOrDefault(GLOBAL, 0) >= globalPerDay,
            counts.getOrDefault(accountKey(userId), 0) >= accountPerDay);
    }

    private static String accountKey(String userId) {
        return "ACCOUNT:" + userId;
    }

    private static String featureKey(String userId, PaidAiFeature feature) {
        return "FEATURE:" + feature.name() + ":" + userId;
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
