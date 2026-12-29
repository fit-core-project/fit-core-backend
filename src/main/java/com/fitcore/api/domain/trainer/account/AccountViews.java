package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 계정·신청·이력 API 의 요청/응답. 시각은 UTC 다.
 * 실명, 원본 이메일, 건강·운동·식단 정보는 어떤 형태에도 넣지 않는다.
 */
public final class AccountViews {

    private AccountViews() {
    }

    public enum AccountQueryType {
        EMAIL_EXACT, NICKNAME_PREFIX
    }

    /** owner 는 설정된 소유자의 로그인일 때만 true. 위임받은 관리자는 role=ADMIN, owner=false 다. */
    public record TrainerMe(AccountRole role, TrainerApplicationStatus applicationStatus, boolean owner) {
    }

    public record TrainerApplicationResponse(
        String applicationId,
        String displayName,
        String introduction,
        TrainerApplicationStatus status,
        AdminReasonCode reasonCode,
        Instant submittedAt,
        Instant decidedAt) {
    }

    /** page 는 0부터, size 는 1~50(기본 20). 범위를 벗어나면 가까운 값으로 맞춘다. */
    public record AdminAccountSearchRequest(
        AccountQueryType queryType,
        @Size(max = 255) String query,
        AccountRole role,
        UserStatus status,
        Integer page,
        Integer size) {
    }

    /** owner 는 설정된 카카오 계정이 지금 연결된 계정인지. 이 계정은 누구도 바꿀 수 없다. */
    public record AdminAccountSummary(
        String accountId,
        String nickname,
        String maskedEmail,
        UserStatus status,
        AccountRole role,
        TrainerStatus trainerStatus,
        Instant createdAt,
        boolean owner) {
    }

    public record AdminDecisionRequest(@NotNull AdminReasonCode reasonCode) {
    }

    /** enum 으로 받으면 숫자 0, 1 도 역할로 바뀌어 통과하므로 문자열 그대로 비교한다. 누락과 null 도 400 이다. */
    public record AdminRoleRequest(
        @NotNull @Pattern(regexp = "TRAINER|MEMBER|ADMIN", message = "TRAINER, MEMBER, ADMIN 만 지정할 수 있습니다.")
        String role) {
    }

    /**
     * maxMembers 를 Integer 로 받으면 10.5 나 "10" 이 10 으로 바뀌어 통과하므로,
     * JSON 값을 그대로 받아 서비스에서 1~10000 의 정수인지 확인한다. 누락과 null 도 400 이다.
     */
    public record AdminCapacityRequest(
        @Schema(type = "integer", minimum = "1", maximum = "10000", requiredMode = Schema.RequiredMode.REQUIRED)
        Object maxMembers) {
    }

    /** restoreTrainer 를 true 로 보낸 경우에만 정지 전 트레이너 자격을 유지한다. */
    public record AdminRestoreRequest(@NotNull AdminReasonCode reasonCode, Boolean restoreTrainer) {
    }

    /** changed=false 는 이미 같은 상태여서 바꾸거나 이력을 남기지 않았다는 뜻이다. */
    public record AdminActionResponse(
        String accountId,
        UserStatus status,
        AccountRole role,
        TrainerStatus trainerStatus,
        boolean changed) {
    }

    public record AdminAuditLogResponse(
        String auditId,
        AccountAuditAction action,
        String actorId,
        String targetId,
        AdminReasonCode reasonCode,
        String beforeState,
        String afterState,
        Instant createdAt) {
    }
}
