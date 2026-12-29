package com.fitcore.api.domain.user.agreements;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 화면에서 본 버전과 명시적인 동의.
 *
 * @param accepted JSON true 만 동의로 본다. Boolean 으로 받으면 "true" 나 1 도 true 로 바뀌므로 원래 값을 그대로 받는다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SignupAgreementRequest(String termsVersion, String privacyVersion, Object accepted) {

    boolean complete() {
        return termsVersion != null && privacyVersion != null && Boolean.TRUE.equals(accepted);
    }
}
