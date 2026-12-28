package com.fitcore.api.domain.trainer.link.service;

import lombok.Getter;

@Getter
public class InviteRateLimitException extends RuntimeException {
    private final long retryAfterSeconds;

    InviteRateLimitException(long retryAfterSeconds) {
        super("Too many invite requests");
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
