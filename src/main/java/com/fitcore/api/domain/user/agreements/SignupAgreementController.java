package com.fitcore.api.domain.user.agreements;

import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.auth.PrincipalDetails;

/** 본인의 가입 동의만 다룬다. 대상 사용자 id 를 요청에서 받지 않는다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/auth/agreements")
public class SignupAgreementController {
    private final SignupAgreementService agreements;

    @GetMapping
    public ResponseEntity<SignupAgreementResponse> current(@AuthenticationPrincipal PrincipalDetails login) {
        return respond(agreements.current(login));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SignupAgreementResponse> accept(
        @AuthenticationPrincipal PrincipalDetails login, @RequestBody SignupAgreementRequest request) {
        return respond(agreements.accept(login, request));
    }

    private static ResponseEntity<SignupAgreementResponse> respond(SignupAgreementResponse body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
