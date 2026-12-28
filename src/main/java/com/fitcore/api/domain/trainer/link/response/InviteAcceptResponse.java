package com.fitcore.api.domain.trainer.link.response;

import com.fitcore.api.domain.routine.response.RoutineFinalResponse;

public record InviteAcceptResponse(String linkId, RoutineFinalResponse routine) {
}
