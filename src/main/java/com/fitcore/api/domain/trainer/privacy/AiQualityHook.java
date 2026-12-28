package com.fitcore.api.domain.trainer.privacy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

import lombok.extern.slf4j.Slf4j;

/**
 * AI 호출과 수정 유형을 받는 유일한 입구. 정해진 enum 과 숫자만 받고, 별도 스레드 하나에서 저장하므로 부르는 쪽의
 * 응답, 트랜잭션, 커넥션에 영향을 주지 않는다. 밀리거나 실패한 기록은 버린다.
 *
 * <p>호출 집계에 넘긴 userId 는 최소 집단 기준을 세는 동안 메모리에만 두고 저장하거나 로그에 쓰지 않는다.
 */
@Slf4j
@Component
public class AiQualityHook implements DisposableBean {

    private static final int QUEUE_CAPACITY = 1_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final PrivacyAccessGate access;
    private final boolean enabled;
    private final ThreadPoolExecutor worker;

    /** 오늘 기능별 이용자. 기준 인원까지만 담고 날짜가 바뀌면 비운다. */
    private final Map<AiFeature, Set<String>> seenToday = new EnumMap<>(AiFeature.class);
    private LocalDate seenDay;

    AiQualityHook(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, PrivacyAccessGate access,
                  @Value("${fit.trainer.enabled:false}") boolean trainerEnabled,
                  @Value("${fit.trainer.analytics-enabled:false}") boolean analyticsEnabled) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.access = access;
        this.enabled = trainerEnabled && analyticsEnabled;
        this.worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            task -> {
                Thread thread = new Thread(task, "trainer-quality");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.DiscardPolicy());
        this.worker.allowCoreThreadTimeOut(true);
    }

    /** @param latencyMs 재지 못했으면 음수 */
    public void recordCall(String userId, AiFeature feature, GenerationStatus outcome, StatusReasonCode code,
                           long latencyMs) {
        if (skip(userId) || feature == null || outcome == null) {
            return;
        }
        LocalDate day = LocalDate.now(PrivacyPolicy.KST);
        StatusReasonCode reason = code == null ? StatusReasonCode.unknown_ai_error : code;
        submit(() -> saveCall(userId, feature, outcome, reason, LatencyBucket.of(latencyMs), day));
    }

    /** 품질 개선에 동의한 회원만 저장한다. 동의하기 전에 고친 것은 저장하지 않는다. */
    public void recordCorrections(String userId, AiFeature feature, Set<CorrectionType> types) {
        if (skip(userId) || feature == null || types == null || types.isEmpty()) {
            return;
        }
        Set<CorrectionType> copy = Set.copyOf(types);
        Instant occurredAt = Instant.now();
        submit(() -> saveCorrections(userId, feature, copy, occurredAt));
    }

    /** 두 루틴은 이 메서드 안에서 비교만 하고 넘기지 않는다. */
    public void recordRoutineCorrections(String userId, List<RoutineBlock> aiDraft, List<RoutineBlock> confirmed) {
        if (skip(userId)) {
            return;
        }
        try {
            recordCorrections(userId, AiFeature.ROUTINE, RoutineCorrectionClassifier.classify(aiDraft, confirmed));
        } catch (RuntimeException e) {
            logFailure(e);
        }
    }

    void saveCall(String userId, AiFeature feature, GenerationStatus outcome, StatusReasonCode code,
                  LatencyBucket latency, LocalDate day) {
        int contributors = addContributor(userId, feature, day);
        if (contributors > 0) {
            updateOrInsert(
                "UPDATE trainer_privacy_ai_contributors SET contributors = GREATEST(contributors, ?)"
                    + " WHERE metric_date = ? AND feature = ?",
                "INSERT INTO trainer_privacy_ai_contributors (contributors, metric_date, feature) VALUES (?, ?, ?)",
                contributors, day, feature.name());
        }
        updateOrInsert(
            "UPDATE trainer_privacy_ai_daily SET call_count = call_count + 1 WHERE metric_date = ? AND feature = ?"
                + " AND outcome = ? AND reason_code = ? AND latency_bucket = ?",
            "INSERT INTO trainer_privacy_ai_daily"
                + " (metric_date, feature, outcome, reason_code, latency_bucket, call_count) VALUES (?, ?, ?, ?, ?, 1)",
            day, feature.name(), outcome.name(), code.name(), latency.name());
    }

    void saveCorrections(String userId, AiFeature feature, Set<CorrectionType> types, Instant occurredAt) {
        transaction.executeWithoutResult(status -> {
            OptionalLong epoch = access.activeMemberEpoch(userId);
            if (epoch.isEmpty()) {
                return;
            }
            // 철회와 같은 행을 잠근다. 철회가 끝난 뒤 늦게 도착한 기록이 저장되지 않는다.
            List<String> subjectKeys = jdbc.queryForList(
                "SELECT subject_key FROM trainer_privacy_consents WHERE user_id = ? AND purpose = ? AND granted = 1"
                    + " AND notice_version = ? AND access_epoch = ? AND granted_at <= ? FOR UPDATE",
                String.class, userId, ConsentPurpose.QUALITY.name(), ConsentPurpose.QUALITY.version(),
                epoch.getAsLong(), LocalDateTime.ofInstant(occurredAt, ZoneOffset.UTC));
            if (subjectKeys.isEmpty()) {
                return;
            }
            LocalDate day = LocalDate.ofInstant(occurredAt, PrivacyPolicy.KST);
            for (CorrectionType type : types) {
                try {
                    jdbc.update("INSERT INTO trainer_privacy_corrections"
                            + " (subject_key, occurred_on, feature, correction_type) VALUES (?, ?, ?, ?)",
                        subjectKeys.getFirst(), day, feature.name(), type.name());
                } catch (DuplicateKeyException e) {
                    // 같은 날 같은 유형은 한 번만 남긴다.
                }
            }
        });
    }

    /** 처음 본 이용자면 지금까지 센 인원, 아니면 0. 재시작하면 다시 세므로 실제보다 적을 수는 있어도 많지 않다. */
    private synchronized int addContributor(String userId, AiFeature feature, LocalDate day) {
        if (!day.equals(seenDay)) {
            seenToday.clear();
            seenDay = day;
        }
        Set<String> users = seenToday.computeIfAbsent(feature, key -> new HashSet<>());
        return users.size() < PrivacyPolicy.MIN_COHORT && users.add(userId) ? users.size() : 0;
    }

    /** 두 SQL 의 파라미터 순서가 같아야 한다. */
    private void updateOrInsert(String update, String insert, Object... args) {
        if (jdbc.update(update, args) == 0) {
            try {
                jdbc.update(insert, args);
            } catch (DuplicateKeyException e) {
                jdbc.update(update, args);
            }
        }
    }

    private boolean skip(String userId) {
        return !enabled || userId == null || userId.isBlank() || JwtFilter.DEMO_USER_ID.equals(userId);
    }

    private void submit(Runnable task) {
        worker.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                logFailure(e);
            }
        });
    }

    private void logFailure(RuntimeException e) {
        log.warn("event=trainer_quality_record_failed type={}", e.getClass().getSimpleName());
    }

    @Override
    public void destroy() {
        worker.shutdown();
    }
}
