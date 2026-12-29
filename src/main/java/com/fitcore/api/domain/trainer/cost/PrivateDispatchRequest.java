package com.fitcore.api.domain.trainer.cost;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 서버가 보내는 한 줄. 표기가 하나라도 다르면 읽지 않는다.
 *
 * <pre>
 * CLAIM|unixSeconds|nonce|reservationId|feature|model|maxInput|maxOutput
 * UNUSED|unixSeconds|nonce|reservationId
 * </pre>
 *
 * @param claim true 면 CLAIM. UNUSED 는 feature 와 model 이 null, 토큰 수가 0
 */
record PrivateDispatchRequest(boolean claim, long seconds, String nonce, String reservationId, String feature,
                              String model, int maxInput, int maxOutput) {
    static final long MAX_SKEW_SECONDS = 30;

    private static final String HEAD =
        "\\|([1-9][0-9]{0,10})\\|([0-9a-f]{32})\\|([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})";
    private static final Pattern CLAIM = Pattern.compile("CLAIM" + HEAD
        + "\\|(WORKOUT|DIET|ROUTINE|SUPPLEMENT)\\|([A-Za-z0-9][A-Za-z0-9._:-]{0,79})"
        + "\\|([1-9][0-9]{0,8})\\|([1-9][0-9]{0,8})");
    private static final Pattern UNUSED = Pattern.compile("UNUSED" + HEAD);

    static Optional<PrivateDispatchRequest> parse(byte[] body) {
        // 바이트와 글자가 1:1 이라 ASCII 가 아닌 바이트가 다른 글자로 바뀌어 통과하지 않는다.
        String text = new String(body, StandardCharsets.ISO_8859_1);
        Matcher claim = CLAIM.matcher(text);
        if (claim.matches()) {
            return Optional.of(new PrivateDispatchRequest(true, Long.parseLong(claim.group(1)), claim.group(2),
                claim.group(3), claim.group(4), claim.group(5), Integer.parseInt(claim.group(6)),
                Integer.parseInt(claim.group(7))));
        }
        Matcher unused = UNUSED.matcher(text);
        if (unused.matches()) {
            return Optional.of(new PrivateDispatchRequest(false, Long.parseLong(unused.group(1)), unused.group(2),
                unused.group(3), null, null, 0, 0));
        }
        return Optional.empty();
    }

    boolean freshAt(Instant now) {
        return Math.abs(now.getEpochSecond() - seconds) <= MAX_SKEW_SECONDS;
    }
}
