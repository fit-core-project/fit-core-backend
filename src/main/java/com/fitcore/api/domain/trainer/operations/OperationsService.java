package com.fitcore.api.domain.trainer.operations;

import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.AccountAuditAction;
import com.fitcore.api.domain.trainer.account.OperatorGuard;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.trainer.operations.OperationsReport.AiSettlement;
import com.fitcore.api.domain.trainer.operations.OperationsReport.AiUsage;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Audit;
import com.fitcore.api.domain.trainer.operations.OperationsReport.AuditCount;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Backup;
import com.fitcore.api.domain.trainer.operations.OperationsReport.ConsentRevision;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Membership;
import com.fitcore.api.domain.trainer.operations.OperationsReport.Memory;
import com.fitcore.api.domain.trainer.operations.OperationsReport.RestoreDrill;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Kind;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

/**
 * 소유자와 운영자에게 보여 줄 운영 지표를 모은다. 읽기만 하며 아무것도 바꾸거나 자동으로 정리하지 않는다.
 *
 * <p>항목마다 따로 읽는다. 하나를 읽지 못해도 나머지는 보여야 장애 중에 쓸 수 있다.
 */
@Slf4j
@Service
class OperationsService {
    /** 전체 한도는 한국 시간 자정에 새로 시작한다. */
    private static final ZoneId RESET_ZONE = ZoneId.of("Asia/Seoul");
    private static final Duration CLOCK_TOLERANCE = Duration.ofMinutes(5);
    private static final String CAPACITY_CHANGED = "CAPACITY_CHANGED";

    private final TrainerAccess trainerAccess;
    private final ObjectProvider<OperatorGuard> operatorGuard;
    private final TrainerMemberships memberships;
    private final OperationsStore store;
    private final MemoryGauge memory;
    private final TransactionTemplate snapshot;
    private final int globalPerDay;
    private final Clock clock;

    @Autowired
    OperationsService(TrainerAccess trainerAccess, ObjectProvider<OperatorGuard> operatorGuard,
                      TrainerMemberships memberships, OperationsStore store, MemoryGauge memory,
                      PlatformTransactionManager transactionManager,
                      @Value("${ai.paid.global-per-day:0}") int globalPerDay) {
        this(trainerAccess, operatorGuard, memberships, store, memory, transactionManager, globalPerDay,
            Clock.systemUTC());
    }

    OperationsService(TrainerAccess trainerAccess, ObjectProvider<OperatorGuard> operatorGuard,
                      TrainerMemberships memberships, OperationsStore store, MemoryGauge memory,
                      PlatformTransactionManager transactionManager, int globalPerDay, Clock clock) {
        this.trainerAccess = trainerAccess;
        this.operatorGuard = operatorGuard;
        this.memberships = memberships;
        this.store = store;
        this.memory = memory;
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setReadOnly(true);
        this.globalPerDay = globalPerDay;
        this.clock = clock;
    }

    /**
     * 확인된 소유자와 OperatorGuard 가 허용한 운영자만. 경로가 /api/admin 아래가 아니라 SecurityConfig 가 막아 주지 않으므로
     * 여기서 반드시 확인한다.
     */
    OperationsReport report(String actorId) {
        requireReader(actorId);
        Instant now = clock.instant();
        Instant notAfter = now.plus(CLOCK_TOLERANCE);
        LocalDate day = LocalDate.ofInstant(now, RESET_ZONE);

        Membership membership = read("membership", this::membership, Membership.unreadable());
        return OperationsReport.of(now.truncatedTo(ChronoUnit.SECONDS),
            read("aiUsage", () -> AiUsage.of(day, store.globalAiCalls(day), globalPerDay),
                AiUsage.unreadable(day, globalPerDay)),
            read("aiSettlement", () -> AiSettlement.of(store.settlement(now.minus(AiSettlement.OVERDUE_AFTER)), now),
                AiSettlement.unreadable()),
            Memory.of(memory.current()),
            read("backup", () -> Backup.of(store.lastRun(Kind.BACKUP, notAfter),
                store.lastSuccess(Kind.BACKUP, notAfter), now), Backup.unreadable()),
            read("restoreDrill", () -> RestoreDrill.of(store.lastRun(Kind.RESTORE_DRILL, notAfter),
                store.lastSuccess(Kind.RESTORE_DRILL, notAfter), now), RestoreDrill.unreadable()),
            membership,
            consentRevision(membership),
            read("audit", () -> audit(now), Audit.unreadable()));
    }

    /**
     * 결과를 저장하지 않고 요청마다 다시 확인하므로 권한이 끝나면 바로 막힌다. ADMIN 역할이나 소유자의 위임만으로는 볼 수 없다.
     * 소유자를 먼저 보아 OperatorGuard 가 없거나 실패해도 소유자는 볼 수 있다. 거부는 모두 requireOwner 가 한다.
     */
    private void requireReader(String actorId) {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        if (!trainerAccess.activeOwner(login) && operator(login, actorId)) {
            return;
        }
        trainerAccess.requireOwner(actorId);
    }

    /**
     * 지금 로그인한 본인이고 이번 로그인의 소셜 계정이 아직 연결돼 있을 때만 OperatorGuard 에 묻는다. 샌드박스 요청은 묻지 않고
     * 거부한다. OperatorGuard 가 정확히 하나 있지 않으면 운영자는 없다.
     */
    private boolean operator(Authentication login, String actorId) {
        if (login == null || !login.isAuthenticated()
            || !(login.getPrincipal() instanceof PrincipalDetails details)
            || details instanceof SandboxPrincipal || details.getUser() == null
            || actorId == null || !actorId.equals(details.getUser().getUserId())
            || !trainerAccess.linkedLogin(actorId, details.getSocialAccountId())) {
            return false;
        }
        OperatorGuard guard = operatorGuard.getIfUnique();
        return guard != null && guard.allowed(actorId);
    }

    /**
     * 활성 연결의 기준은 TrainerMemberships 하나뿐이다. 여기에 조건을 옮겨 적으면 기준이 바뀔 때 정원과 다른 수가 나온다.
     * 그래서 트레이너마다 따로 묻는다.
     */
    private Membership membership() {
        List<String> trainerIds = store.activeTrainerIds();
        int active = 0;
        int full = 0;
        int unset = 0;
        for (String trainerId : trainerIds) {
            Capacity capacity = memberships.capacity(trainerId);
            active += capacity.activeCount();
            if (capacity.maxMembers() == null) {
                unset++;
            } else if (capacity.remaining() == 0) {
                full++;
            }
        }
        return new Membership(OperationsLevel.OK, trainerIds.size(), active, full, unset,
            store.membersWithMultipleLinks());
    }

    /** 활성 연결은 모두 지금 버전의 SERVICE 동의에 기대고 있어, 유예 없이 버전을 올리면 전부 끝난다. */
    private ConsentRevision consentRevision(Membership membership) {
        String version = ConsentPurpose.SERVICE.version();
        ConsentRevision unreadable = new ConsentRevision(OperationsLevel.UNKNOWN, version, null, null);
        return membership.level() == OperationsLevel.UNKNOWN ? unreadable
            : read("consentRevision", () -> new ConsentRevision(OperationsLevel.OK, version,
                membership.activeMemberships(), store.outdatedServiceConsents()), unreadable);
    }

    /** 0 건인 종류도 모두 보여 준다. 화면 목록에서 빠져 있던 역할 부여·회수도 여기서는 빠지지 않는다. */
    private Audit audit(Instant now) {
        Instant since = now.minus(Audit.WINDOW);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AccountAuditAction action : AccountAuditAction.values()) {
            counts.put(action.name(), 0);
        }
        counts.putAll(store.accountAudits(since));
        counts.put(CAPACITY_CHANGED, store.capacityAudits(since));
        return Audit.of(counts.entrySet().stream()
            .map(entry -> new AuditCount(entry.getKey(), entry.getValue())).toList());
    }

    /** DB 예외 메시지에는 값이 섞일 수 있어 종류만 남긴다. */
    private <T> T read(String section, Supplier<T> work, T unreadable) {
        try {
            return snapshot.execute(status -> work.get());
        } catch (DataAccessException | TransactionException e) {
            log.warn("event=operations_section_unreadable section={} type={}", section, e.getClass().getSimpleName());
            return unreadable;
        }
    }
}
