package com.fitcore.api.domain.user.agreements;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 이용약관·개인정보 처리방침 동의 기록. accept 를 부를 때만 기록하며 로그인이나 조회로는 만들지 않는다.
 * 역할은 보지 않고, 실제 계정 로그인으로 들어온 활성 사용자인지만 매번 DB 에서 확인한다.
 */
@Service
@RequiredArgsConstructor
public class SignupAgreementService {
    static final String TERMS_VERSION = "2026-12-30.1";
    static final String PRIVACY_VERSION = "2026-12-30.1";

    private static final String SELECT_STATUS =
        "SELECT status FROM user_profiles WHERE user_id = ? AND is_deleted = 0";

    private final JdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public SignupAgreementResponse current(PrincipalDetails login) {
        String userId = requireSignedIn(login, "");
        Integer receipts = jdbc.queryForObject(
            "SELECT COUNT(*) FROM signup_agreements WHERE user_id = ? AND terms_version = ? AND privacy_version = ?",
            Integer.class, userId, TERMS_VERSION, PRIVACY_VERSION);
        return response(receipts != null && receipts > 0);
    }

    /**
     * 사용자 행을 먼저 잠가 탈퇴·정지·계정 통합과 순서를 정한다. MariaDB 의 기본 REPEATABLE READ 에서는 잠금을 기다린
     * 뒤에도 예전 값을 읽을 수 있어 READ COMMITTED 로 처리한다. 다시 동의해도 처음 기록을 바꾸지 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SignupAgreementResponse accept(PrincipalDetails login, SignupAgreementRequest request) {
        String userId = requireSignedIn(login, " FOR UPDATE");
        if (!request.complete()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (!TERMS_VERSION.equals(request.termsVersion()) || !PRIVACY_VERSION.equals(request.privacyVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        jdbc.update("INSERT INTO signup_agreements (user_id, terms_version, privacy_version, accepted_at)"
                + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE user_id = user_id",
            userId, TERMS_VERSION, PRIVACY_VERSION,
            LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS));
        return response(true);
    }

    /** 데모와 소셜 계정을 모르는 토큰, 그 사이 탈퇴·정지되었거나 소셜 계정이 옮겨진 로그인은 모두 같은 401 로 거부한다. */
    private String requireSignedIn(PrincipalDetails login, String lock) {
        if (login == null || login.getUser() == null || login.getUser().getUserId() == null
            || login.getSocialAccountId() == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED_ACCESS);
        }
        String userId = login.getUser().getUserId();
        boolean active = jdbc.queryForList(SELECT_STATUS + lock, String.class, userId)
            .contains(UserStatus.ACTIVE.name());
        if (!active || !jdbc.queryForList("SELECT user_id FROM social_accounts WHERE id = ?",
            String.class, login.getSocialAccountId()).contains(userId)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED_ACCESS);
        }
        return userId;
    }

    private static SignupAgreementResponse response(boolean accepted) {
        return new SignupAgreementResponse(TERMS_VERSION, PRIVACY_VERSION, accepted);
    }
}
