package com.fitcore.api.infrastructure.oauth.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.response.ErrorResponse;

@RestController
public class AuthController {

    /** 세션만으로 다음 로그인을 연결하던 예전 방식. 이제 /api/v1/auth/owner-link 로만 연결한다. */
    @PostMapping("/api/v1/auth/set-link-mode")
    public ResponseEntity<ErrorResponse> setLinkMode() {
        return ResponseEntity.status(HttpStatus.GONE).body(ErrorResponse.builder()
            .status(HttpStatus.GONE.value())
            .error(HttpStatus.GONE.name())
            .code("LINK_MODE_DISABLED")
            .message("더 이상 지원하지 않는 연결 방식입니다. 앱을 새로고침한 뒤 다시 시도해 주세요.")
            .build());
    }
}
