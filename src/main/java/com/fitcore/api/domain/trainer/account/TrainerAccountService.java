package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerMe;

/** 본인의 역할 조회와 트레이너 신청. 신청만으로는 어떤 권한도 생기지 않는다. */
@Service
@RequiredArgsConstructor
public class TrainerAccountService {
    private static final Duration REAPPLY_DELAY = Duration.ofHours(24);
    /** 자격을 확인한 것처럼 보이는 활동명은 받지 않는다. */
    private static final List<String> RESERVED_WORDS = List.of("인증", "공인", "공식", "관리자");

    private final AccountAccessStore accounts;
    private final TrainerApplicationStore applications;
    private final TrainerAccess trainerAccess;

    @Value("${app.trainer.applications-enabled:false}")
    private boolean applicationsEnabled = false;

    public record ApplyResult(TrainerApplicationResponse application, boolean created) {
    }

    @Transactional(readOnly = true)
    public TrainerMe me(String userId) {
        AccountSnapshot account = accounts.find(userId).orElseThrow(AccountAccessException::denied);
        // ADMIN 은 소유자 소셜 계정으로 로그인한 경우에만 알린다. 아니면 관리자 API 가 모두 403 이다.
        AccountRole role = trainerAccess.activeAdmin(SecurityContextHolder.getContext().getAuthentication())
            ? AccountRole.ADMIN
            : account.role() == AccountRole.TRAINER ? AccountRole.TRAINER : AccountRole.MEMBER;
        return new TrainerMe(role, applications.findLatest(userId)
            .map(TrainerApplicationStore.Row::status)
            .orElse(TrainerApplicationStatus.NONE));
    }

    /** 심사 중인 신청이 있으면 새로 만들지 않고 그대로 돌려준다. */
    @Transactional
    public ApplyResult apply(String userId, TrainerApplicationRequest request) {
        if (!applicationsEnabled) {
            throw AccountAccessException.applicationsClosed();
        }
        TrainerApplicationRequest normalized = normalize(request);
        accounts.lock(userId)
            .filter(account -> account.active() && account.role() == AccountRole.MEMBER)
            .orElseThrow(AccountAccessException::denied);

        Optional<TrainerApplicationStore.Row> latest = applications.findLatest(userId);
        if (latest.isPresent()) {
            TrainerApplicationStore.Row application = latest.get();
            if (application.status() == TrainerApplicationStatus.PENDING) {
                return new ApplyResult(application.toResponse(), false);
            }
            if (application.status() == TrainerApplicationStatus.REJECTED && application.decidedAt() != null
                && application.decidedAt().isAfter(Instant.now().minus(REAPPLY_DELAY))) {
                throw AccountAccessException.applicationCooldown();
            }
        }
        applications.insertPending(userId, normalized);
        return new ApplyResult(mine(userId), true);
    }

    @Transactional(readOnly = true)
    public TrainerApplicationResponse mine(String userId) {
        return applications.findLatest(userId)
            .map(TrainerApplicationStore.Row::toResponse)
            .orElseThrow(AccountAccessException::applicationNotFound);
    }

    /** 심사 중인 신청만 지운다. 이미 없으면 그대로 성공한다. */
    @Transactional
    public void cancel(String userId) {
        accounts.lock(userId).orElseThrow(AccountAccessException::denied);
        applications.deletePending(userId);
    }

    private static TrainerApplicationRequest normalize(TrainerApplicationRequest request) {
        String displayName = request.displayName().strip();
        String compact = displayName.replaceAll("\\s+", "");
        if (displayName.length() < 2 || RESERVED_WORDS.stream().anyMatch(compact::contains)) {
            throw AccountAccessException.badRequest("사용할 수 없는 활동명입니다.");
        }
        String introduction = request.introduction() == null || request.introduction().isBlank()
            ? null : request.introduction().strip();
        return new TrainerApplicationRequest(
            displayName, introduction, request.noticeVersion().strip(), request.confirmed());
    }
}
