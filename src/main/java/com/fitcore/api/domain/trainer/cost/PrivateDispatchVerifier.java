package com.fitcore.api.domain.trainer.cost;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 서명, 형식, 시각, nonce 를 차례로 확인한 요청만 원장에 묻는다. 로그에는 거절 이유만 남긴다. */
@Slf4j
@RequiredArgsConstructor
final class PrivateDispatchVerifier {
    /** 넘치면 새 요청을 거절한다. 서명이 맞는 요청만 세므로 외부에서 채울 수 없다. */
    static final int MAX_NONCES = 4_096;

    private final PrivateDispatchMac mac;
    private final PrivateDispatchLedger ledger;
    private final Clock clock;
    /** nonce 와 그 요청을 받아 줄 수 있는 마지막 초 */
    private final Map<String, Long> nonces = new HashMap<>();

    /** 승인하면 응답 서명, 아니면 빈 값. */
    Optional<String> approve(byte[] body, String signature) {
        if (!mac.signed(body, signature)) {
            return denied("SIGNATURE");
        }
        Optional<PrivateDispatchRequest> request = PrivateDispatchRequest.parse(body);
        if (request.isEmpty()) {
            return denied("FORMAT");
        }
        if (!firstUse(request.get())) {
            return denied("STALE_OR_REPLAYED");
        }
        if (!ledger.approve(request.get())) {
            return denied("RESERVATION");
        }
        return Optional.of(mac.approval(body));
    }

    /** 시각 확인과 nonce 정리를 한 잠금 안에서 한다. 나누면 방금 지운 nonce 가 늦게 온 재전송으로 통과할 수 있다. */
    private synchronized boolean firstUse(PrivateDispatchRequest request) {
        Instant now = clock.instant();
        if (!request.freshAt(now)) {
            return false;
        }
        nonces.values().removeIf(last -> last < now.getEpochSecond());
        return nonces.size() < MAX_NONCES
            && nonces.putIfAbsent(request.nonce(), request.seconds() + PrivateDispatchRequest.MAX_SKEW_SECONDS) == null;
    }

    private static Optional<String> denied(String reason) {
        log.warn("event=ai_dispatch_denied reason={}", reason);
        return Optional.empty();
    }
}
