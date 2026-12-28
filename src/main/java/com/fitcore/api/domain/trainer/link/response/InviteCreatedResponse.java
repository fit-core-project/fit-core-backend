package com.fitcore.api.domain.trainer.link.response;

import java.time.Instant;

/** The only response that ever carries the code. */
public record InviteCreatedResponse(String inviteId, String code, Instant expiresAt) {
    @Override
    public String toString() {
        return "InviteCreatedResponse[inviteId=" + inviteId + ", code=***, expiresAt=" + expiresAt + "]";
    }
}
