package com.fitcore.api.domain.trainer.link.response;

import java.time.Instant;
import java.util.List;

import com.fitcore.api.domain.routine.dto.RoutineBlock;

public record InvitePreviewResponse(
    String inviteId,
    String trainerAlias,
    Instant expiresAt,
    List<RoutineBlock> routineBlocks,
    int totalEstimatedTime
) {
}
