package com.fitcore.api.domain.trainer.privacy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

import lombok.extern.slf4j.Slf4j;

/**
 * AI 호출과 수정 유형을 받는 유일한 입구. 정해진 enum 과 숫자만 받고, 별도 스레드 하나에서 저장하므로 부르는 쪽의
 * 저장을 지연시키지 않는다. 수정 유형은 요청 중에 현재 동의 키를 한 번 읽고, 저장 전 같은 키인지 다시 본다.
 * 밀리거나 실패한 기록은 버린다.
 *
 * <p>호출 집계에 넘긴 userId 는 최소 집단 기준을 세는 동안 메모리에만 두고 저장하거나 로그에 쓰지 않는다.
 */
@Slf4j
@Component
public class AiQualityHook implements DisposableBean {

    /** 기능 전체 이용자를 센 행의 reason_code. */
    static final String ALL_CODES = "ALL";
    private static final int QUEUE_CAPACITY = 1_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final PrivacyAccessGate access;
    private final boolean enabled;
    private final ThreadPoolExecutor worker;

    /** 오늘 기능·오류 코드별 이용자. 기준 인원까지만 담고 날짜가 바뀌면 비운다. */
    private final Map<String, Set<String>> seenToday = new HashMap<>();
    /** seenToday 의 인원 중 DB 에 저장한 값. */
    private final Map<String, Integer> savedToday = new HashMap<>();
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
        // 샌드박스의 합성 계정들은 소유자 한 사람이다. 따로 세면 최소 집단 기준이 실제보다 많은 사람으로 채워진다.
        String person = SandboxPrincipal.payer(userId);
        submit(() -> saveCall(person, feature, outcome, reason, LatencyBucket.of(latencyMs), day));
    }

    /**
     * 품질 개선에 동의한 회원만 저장한다. 부른 시점이 동의하기 전이면 저장하지 않는다.
     * 트랜잭션 안에서 부르면 커밋된 뒤에 저장하고, 롤백되면 버린다.
     */
    public void recordCorrections(String userId, AiFeature feature, Set<CorrectionType> types) {
        if (types != null && !types.isEmpty()) capture(userId, feature, () -> types);
    }

    /** 동의한 회원의 두 루틴은 호출 스레드에서만 비교한다. 큐에는 유형과 동의 키만 보낸다. */
    public void recordRoutineCorrections(String userId, List<RoutineBlock> aiDraft, List<RoutineBlock> confirmed) {
        capture(userId, AiFeature.ROUTINE, () -> RoutineCorrectionClassifier.classify(aiDraft, confirmed));
    }

    String currentSubject(String userId) {
        return jdbc.queryForList("SELECT subject_key FROM trainer_privacy_consents WHERE user_id = ?"
                + " AND purpose = 'QUALITY' AND granted = 1 AND notice_version = ? AND subject_key IS NOT NULL",
            String.class, userId, ConsentPurpose.QUALITY.version()).stream().findFirst().orElse(null);
    }

    private void capture(String userId, AiFeature feature, Supplier<Set<CorrectionType>> classify) {
        // 합성 계정의 수정은 실제 회원의 수정 유형에 섞지 않는다.
        if (skip(userId) || feature == null || SandboxPrincipal.active()) return;
        try {
            Instant occurredAt = Instant.now();
            String subject = currentSubject(userId);
            if (subject == null) return;
            Set<CorrectionType> types = Set.copyOf(classify.get());
            if (types.isEmpty()) return;
            Runnable save = () -> saveCorrections(userId, subject, feature, types, occurredAt);
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        submit(save);
                    }
                });
            } else {
                submit(save);
            }
        } catch (RuntimeException e) {
            logFailure(e);
        }
    }

    void saveCall(String userId, AiFeature feature, GenerationStatus outcome, StatusReasonCode code,
                  LatencyBucket latency, LocalDate day) {
        // 호출을 먼저 저장한다. 저장하지 못한 호출의 이용자까지 세면 10명보다 적은 사람의 기록이 보고서에 나온다.
        updateOrInsert(
            "UPDATE trainer_privacy_ai_daily SET call_count = call_count + 1 WHERE metric_date = ? AND feature = ?"
                + " AND outcome = ? AND reason_code = ? AND latency_bucket = ?",
            "INSERT INTO trainer_privacy_ai_daily"
                + " (metric_date, feature, outcome, reason_code, latency_bucket, call_count) VALUES (?, ?, ?, ?, ?, 1)",
            day, feature.name(), outcome.name(), code.name(), latency.name());
        countPerson(userId, feature,
            outcome == GenerationStatus.success ? List.of(ALL_CODES) : List.of(ALL_CODES, code.name()), day);
    }

    void saveCorrections(String userId, String subject, AiFeature feature, Set<CorrectionType> types, Instant occurredAt) {
        if (subject == null) return;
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
            // 기기 시계 해상도 안에 철회·재동의가 끝나도 직전 동의로 보낸 기록은 폐기한다.
            if (subjectKeys.isEmpty() || !subject.equals(subjectKeys.getFirst())) {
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

    /**
     * 호출이 저장된 이용자를 센다. 인원 저장에 실패하면 같은 항목의 다음 호출이 누구 것이든 그때 다시 저장한다.
     * 재시작하면 다시 세므로 실제보다 적을 수는 있어도 많지 않다.
     */
    private synchronized void countPerson(String userId, AiFeature feature, List<String> codes, LocalDate day) {
        if (!day.equals(seenDay)) {
            seenToday.clear();
            savedToday.clear();
            seenDay = day;
        }
        // 앞 항목의 저장이 실패해도 뒤 항목에서 빠지지 않도록 먼저 모두 넣는다.
        for (String code : codes) {
            Set<String> users = seenToday.computeIfAbsent(feature.name() + ":" + code, key -> new HashSet<>());
            if (users.size() < PrivacyPolicy.MIN_COHORT) {
                users.add(userId);
            }
        }
        for (String code : codes) {
            String group = feature.name() + ":" + code;
            int people = seenToday.get(group).size();
            if (people > savedToday.getOrDefault(group, 0)) {
                updateOrInsert(
                    "UPDATE trainer_privacy_ai_contributors SET contributors = GREATEST(contributors, ?)"
                        + " WHERE metric_date = ? AND feature = ? AND reason_code = ?",
                    "INSERT INTO trainer_privacy_ai_contributors (contributors, metric_date, feature, reason_code)"
                        + " VALUES (?, ?, ?, ?)",
                    people, day, feature.name(), code);
                savedToday.put(group, people);
            }
        }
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
