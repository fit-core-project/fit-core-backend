package com.fitcore.api.domain.trainer.membership;

import java.time.Instant;
import java.util.List;

import com.fitcore.api.domain.trainer.account.AccountRole;

/** /api/trainer/relationships 의 요청과 응답. 상대의 사용자 ID 는 담지 않는다. 필드의 뜻은 CONTRACT29.md 에 있다. */
public final class RelationshipContract {
    private RelationshipContract() {
    }

    public enum RelationshipStatus { ACTIVE, PAUSED, ENDED }

    public enum Action { PAUSE, RESUME, END }

    public enum TransferStatus { APPROVAL_REQUIRED, APPROVED }

    /** @param resumeNoticeVersion 다시 시작할 때 회원이 확인할 안내의 버전. 트레이너에게는 null */
    public record RelationshipList(AccountRole role, List<Relationship> relationships, List<Transfer> transfers,
                                   String resumeNoticeVersion) {
    }

    /** @param duplicate 이 규칙이 생기기 전부터 트레이너가 둘 이상인 회원 본인에게만 true */
    public record Relationship(String linkId, RelationshipStatus status, String partnerAlias, Instant startedAt,
                               Instant pausedAt, Instant endedAt, boolean duplicate, List<Action> actions) {

        /** 별칭이 로그에 남지 않게 한다. */
        @Override
        public String toString() {
            return "Relationship[" + linkId + ", " + status + "]";
        }
    }

    /** 다른 트레이너에게 한 대기 중인 신청. from 은 승인되면 끝날 지금의 연결이고, 하나로 정할 수 없으면 null 이다. */
    public record Transfer(String applicationId, String partnerAlias, String fromLinkId, String fromAlias,
                           TransferStatus status) {

        /** 별칭이 로그에 남지 않게 한다. */
        @Override
        public String toString() {
            return "Transfer[" + applicationId + ", " + status + "]";
        }
    }

    public record ResumeRequest(Boolean confirmed, String noticeVersion) {
    }

    public record TransferRequest(String applicationId, String fromLinkId, Boolean confirmed) {
    }
}
