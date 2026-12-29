package com.fitcore.api.domain.trainer.paid;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 금액 예약에 쓸 requestId. 화면이 Idempotency-Key 를 보냈으면 같은 사람이 같은 기능에 다시 보낸 키는 늘 같은 ID 가 되고,
 * V22 의 유일 제약이 두 번째 예약을 막는다. 키는 저장하지 않는다.
 *
 * @param requestId 소문자 UUID
 * @param keyed     화면이 정한 키에서 나왔는지. 아니면 매번 새 값이라 겹치지 않는다.
 */
record PaidAiRequestKey(String requestId, boolean keyed) {
    static final String HEADER = "Idempotency-Key";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{16,64}");

    /**
     * @param secondStage 코치 둘째 단계인지. 회원 요청 하나가 두 번 부르므로 단계마다 다른 ID 를 쓴다.
     * @throws PaidAiException 키의 형식이 다르거나 둘 이상일 때
     */
    static PaidAiRequestKey of(String userId, PaidAiRoute route, boolean secondStage) {
        List<String> keys = incomingKeys();
        if (keys.isEmpty()) {
            return new PaidAiRequestKey(UUID.randomUUID().toString(), false);
        }
        if (keys.size() != 1 || !KEY.matcher(keys.getFirst()).matches()) {
            throw PaidAiException.invalidRequestKey();
        }
        // 앞의 값에는 '|' 가 없어서 서로 다른 요청이 같은 글자가 되지 않는다.
        return new PaidAiRequestKey(
            uuid(userId + '|' + route.name() + '|' + (secondStage ? 2 : 1) + '|' + keys.getFirst()), true);
    }

    private static List<String> incomingKeys() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes incoming
            ? Collections.list(incoming.getRequest().getHeaders(HEADER)) : List.of();
    }

    /** SHA-256 앞 128비트를 UUID(버전 8, 직접 정한 값) 모양으로 만든다. */
    private static String uuid(String text) {
        try {
            ByteBuffer hash = ByteBuffer.wrap(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
            long high = hash.getLong() & ~0xF000L | 0x8000L;
            long low = hash.getLong() & 0x3FFFFFFFFFFFFFFFL | 0x8000000000000000L;
            return new UUID(high, low).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
