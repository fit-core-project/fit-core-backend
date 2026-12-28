package com.fitcore.api.domain.trainer.link.response;

import java.time.Instant;

import com.fitcore.api.domain.trainer.link.entity.TrainerInviteStatus;

public record InviteResponse(String inviteId, String routineFinalId, Instant expiresAt, TrainerInviteStatus status) {
}
