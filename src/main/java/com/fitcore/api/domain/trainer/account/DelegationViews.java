package com.fitcore.api.domain.trainer.account;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 개별 권한, MFA, 화면 모드 API 의 요청/응답. 계약은 CONTRACT29.md 에 있다. 시각은 UTC 다.
 * enum 으로 받으면 숫자(순서)도 통하므로 이름은 글자로 받아 정확히 비교한다.
 */
public final class DelegationViews {
    private static final String TOKEN = "[0-9a-f]{64}";

    private DelegationViews() {
    }

    /** 소유자가 한 사람에게 하나씩 주는 권한. 역할(AccountRole)과 별개이고 서로 바꾸지 않는다. */
    public enum GrantType {
        OPERATOR, RESEARCHER
    }

    /** 낮은 것부터. 화면만 고르며 권한이 아니다. */
    public enum ViewMode {
        MEMBER, TRAINER, ADMIN
    }

    public enum DelegationAction {
        INVITE_CREATED, INVITE_CANCELLED, GRANT_ACTIVATED, GRANT_REVOKED, MFA_VERIFIED, MFA_LOCKED
    }

    public record InviteRequest(
        @NotBlank @Email @Size(max = 240) String email,
        @NotNull @Pattern(regexp = "OPERATOR|RESEARCHER") String grantType) {
    }

    /** inviteToken 은 이 응답에만 있다. 로그에 남지 않도록 toString 에서 뺀다. */
    public record InviteCreated(
        String inviteId, String inviteToken, String maskedEmail, GrantType grantType, Instant expiresAt) {
        @Override
        public String toString() {
            return "InviteCreated[" + inviteId + "]";
        }
    }

    public record Overview(List<GrantView> grants, List<InviteView> invites) {
    }

    /** active 가 false 면 정지·역할 변경 등으로 끝난 권한이다. 저절로 되살아나지 않는다. */
    public record GrantView(
        String grantId, String accountId, String nickname, String maskedEmail, GrantType grantType,
        boolean active, Instant grantedAt) {
    }

    public record InviteView(
        String inviteId, String maskedEmail, GrantType grantType, Instant createdAt, Instant expiresAt,
        boolean expired) {
    }

    public record AuditPage(List<AuditView> content, long totalElements) {
    }

    public record AuditView(
        String auditId, DelegationAction action, GrantType grantType, String inviteId,
        String actorId, String targetId, Instant createdAt) {
    }

    public record TokenRequest(@NotNull @Pattern(regexp = TOKEN) String inviteToken) {
    }

    public record ActivateRequest(
        @NotNull @Pattern(regexp = TOKEN) String inviteToken,
        @NotNull @Pattern(regexp = "[0-9]{6}") String code) {
    }

    public record CodeRequest(@NotNull @Pattern(regexp = "[0-9]{6}") String code) {
    }

    public record Preview(GrantType grantType, String maskedEmail, Instant expiresAt) {
    }

    /** enrolled 가 true 면 이미 쓰는 인증 앱이 있어 비밀 값을 다시 주지 않는다. */
    public record Enrollment(boolean enrolled, String secret, String otpauthUri, String issuer) {
        @Override
        public String toString() {
            return "Enrollment[" + enrolled + "]";
        }
    }

    public record Activated(GrantType grantType, Instant mfaVerifiedUntil) {
    }

    public record Verified(Instant mfaVerifiedUntil) {
    }

    public record ModeRequest(@NotNull @Pattern(regexp = "MEMBER|TRAINER|ADMIN") String mode) {
    }

    public record ModeView(
        ViewMode mode, List<ViewMode> availableModes, AccountRole accountRole, boolean owner,
        Set<GrantType> grants, Mfa mfa, Access access) {
    }

    public record Mfa(boolean required, boolean verified, Instant verifiedUntil) {
    }

    /** 지금 이 로그인을 받아 주는 API 묶음. */
    public record Access(boolean trainer, boolean admin, boolean operator, boolean research) {
    }
}
