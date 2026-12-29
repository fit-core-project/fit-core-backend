package com.fitcore.api.domain.trainer.invitation;

import java.time.Instant;

import com.fitcore.api.domain.trainer.membership.Membership;

/** 요청과 응답. 코드가 들어 있는 것은 로그에 남지 않게 toString 을 바꾼다. 상대의 사용자 ID 는 담지 않는다. */
public final class InvitationViews {
    private InvitationViews() {
    }

    public record IssueRequest(InvitationKind kind) {
    }

    public record PreviewRequest(String code) {
        @Override
        public String toString() {
            return "PreviewRequest[code=***]";
        }
    }

    /** @param serviceConsentVersion 화면에서 동의한 SERVICE 안내문의 버전. 이미 동의했으면 null */
    public record ClaimRequest(String code, String serviceConsentVersion) {
        @Override
        public String toString() {
            return "ClaimRequest[code=***]";
        }
    }

    public record AcceptRequest(String serviceConsentVersion) {
    }

    /** 일회용 코드는 이 응답에서만 볼 수 있다. */
    public record Issued(String invitationId, InvitationKind kind, String code, String url, Instant expiresAt) {
        @Override
        public String toString() {
            return "Issued[" + invitationId + ", " + kind + "]";
        }
    }

    public record ApplicationQr(String invitationId, String code, String url, Instant createdAt) {
        @Override
        public String toString() {
            return "ApplicationQr[" + invitationId + "]";
        }
    }

    public enum Status {
        ACTIVE,
        /** 가입하면서 썼지만 아직 동의하지 않아 연결되지 않았다. */
        CLAIMED,
        COMPLETED,
        REVOKED,
        EXPIRED
    }

    public record Listed(
        String invitationId, InvitationKind kind, Status status, Instant createdAt, Instant expiresAt) {
    }

    /** @param expiresAt QR 이면 null */
    public record Preview(InvitationKind kind, String inviterName, Instant expiresAt) {
    }

    /**
     * 가입하면서 쓴 초대. 동의하면 MEMBER 는 연결되고, APPLICATION 은 트레이너의 승인을 기다리는 신청이 된다.
     *
     * @param expiresAt APPLICATION 이면 원래 QR 과 같이 null
     */
    public record Pending(String invitationId, InvitationKind kind, String inviterName, Instant expiresAt) {
    }

    public enum Result {
        TRAINER_GRANTED,
        MEMBER_LINKED,
        APPLICATION_PENDING
    }

    /**
     * @param reauthenticate 역할이 바뀌어 지금까지의 로그인이 모두 끝났는지
     * @param membership 트레이너가 된 경우 null
     */
    public record Claimed(Result result, boolean reauthenticate, Membership membership) {
    }
}
