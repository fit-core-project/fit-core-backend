package com.fitcore.api.global.auth.session;

import java.time.Instant;

/** login_sessions 한 행. rotatedAt 과 해시 말고는 로그인할 때 정해져 바뀌지 않는다. */
record LoginSession(
    String sessionId, String loginId, String userId, String socialAccountId, long accessEpoch,
    Instant loginAt, Instant expiresAt, String currentHash, String previousHash, Instant rotatedAt, boolean revoked) {
}
