package com.fitcore.api.domain.trainer.paid;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpResponse;

import com.fitcore.api.domain.trainer.cost.BudgetHold;

/**
 * AI 서버가 응답 헤더로 알려 주는 사용량. 누락, 중복, 불일치, 상한 초과 중 하나라도 있으면 UNKNOWN 이고,
 * 그러면 예약한 최대 금액을 계속 차감한다.
 */
record PaidAiReceipt(String usage, Integer inputTokens, Integer outputTokens) {
    static final PaidAiReceipt UNKNOWN = new PaidAiReceipt("UNKNOWN", null, null);
    private static final PaidAiReceipt UNUSED = new PaidAiReceipt("UNUSED", null, null);

    private static final String USAGE_HEADER = "X-Fitcore-Usage";
    private static final String INPUT_TOKENS_HEADER = "X-Fitcore-Input-Tokens";
    private static final String OUTPUT_TOKENS_HEADER = "X-Fitcore-Output-Tokens";
    private static final Pattern POSITIVE_INTEGER = Pattern.compile("[1-9][0-9]{0,8}");

    /** 예외를 던지지 않는다. 영수증을 읽지 못해도 이미 받은 응답은 회원에게 전달해야 한다. */
    static PaidAiReceipt read(ClientHttpResponse response, BudgetHold hold) {
        try {
            return response.getStatusCode().is2xxSuccessful() ? read(response.getHeaders(), hold) : UNKNOWN;
        } catch (IOException | RuntimeException e) {
            return UNKNOWN;
        }
    }

    private static PaidAiReceipt read(HttpHeaders headers, BudgetHold hold) {
        if (!hold.reservationId().equals(single(headers, PaidAiInterceptor.RESERVATION_ID_HEADER))) {
            return UNKNOWN;
        }
        String usage = single(headers, USAGE_HEADER);
        if (UNUSED.usage().equals(usage)) {
            // 쓰지 않았다면서 토큰 수를 보냈다면 서로 어긋난 영수증이다.
            boolean conflicting = headers.get(INPUT_TOKENS_HEADER) != null || headers.get(OUTPUT_TOKENS_HEADER) != null;
            return conflicting ? UNKNOWN : UNUSED;
        }
        Integer input = tokens(headers, INPUT_TOKENS_HEADER, hold.maxInput());
        Integer output = tokens(headers, OUTPUT_TOKENS_HEADER, hold.maxOutput());
        if (!"SETTLED".equals(usage) || input == null || output == null) {
            return UNKNOWN;
        }
        return new PaidAiReceipt(usage, input, output);
    }

    private static Integer tokens(HttpHeaders headers, String name, int max) {
        String value = single(headers, name);
        if (value == null || !POSITIVE_INTEGER.matcher(value).matches()) {
            return null;
        }
        int tokens = Integer.parseInt(value);
        return tokens <= max ? tokens : null;
    }

    private static String single(HttpHeaders headers, String name) {
        List<String> values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }
}
