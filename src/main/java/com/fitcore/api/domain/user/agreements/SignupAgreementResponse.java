package com.fitcore.api.domain.user.agreements;

/** 지금 유효한 버전과, 본인이 그 버전에 동의했는지. */
public record SignupAgreementResponse(String termsVersion, String privacyVersion, boolean accepted) {
}
