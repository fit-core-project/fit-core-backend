package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.DelegationViews.ActivateRequest;
import com.fitcore.api.domain.trainer.account.DelegationViews.Activated;
import com.fitcore.api.domain.trainer.account.DelegationViews.CodeRequest;
import com.fitcore.api.domain.trainer.account.DelegationViews.Enrollment;
import com.fitcore.api.domain.trainer.account.DelegationViews.ModeRequest;
import com.fitcore.api.domain.trainer.account.DelegationViews.ModeView;
import com.fitcore.api.domain.trainer.account.DelegationViews.Preview;
import com.fitcore.api.domain.trainer.account.DelegationViews.TokenRequest;
import com.fitcore.api.domain.trainer.account.DelegationViews.Verified;
import com.fitcore.api.domain.trainer.account.DelegationViews.ViewMode;

/** 초대받은 본인의 활성화와 MFA, 화면 모드. 토큰은 접근 로그에 남지 않도록 언제나 본문으로 받는다. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Delegation API", description = "초대 수락, 인증 앱 등록·확인, 화면 모드")
public class DelegationController {
    private final DelegationService delegation;
    private final ViewModeService modes;

    /** 로그인하지 않아도 된다. SecurityConfig 가 이미 열어 둔 /auth/** 아래에 두어 규칙을 바꾸지 않는다. */
    @PostMapping("/auth/delegation/preview")
    public Preview preview(@Valid @RequestBody TokenRequest request) {
        return delegation.preview(request.inviteToken());
    }

    @PostMapping("/api/v1/auth/delegation/enroll")
    public Enrollment enroll(Authentication login, @Valid @RequestBody TokenRequest request) {
        return delegation.enroll(login, request.inviteToken());
    }

    @PostMapping("/api/v1/auth/delegation/activate")
    public Activated activate(Authentication login, @Valid @RequestBody ActivateRequest request) {
        return delegation.activate(login, request.inviteToken(), request.code());
    }

    @PostMapping("/api/v1/auth/delegation/challenge")
    public Verified challenge(Authentication login, @Valid @RequestBody CodeRequest request) {
        return delegation.challenge(login, request.code());
    }

    @GetMapping("/api/v1/auth/mode")
    @Operation(summary = "화면 모드", description = "고를 수 있는 화면과 지금 이 로그인을 받아 주는 API 묶음을 알려 줍니다.")
    public ModeView mode(Authentication login) {
        return modes.view(login);
    }

    @PutMapping("/api/v1/auth/mode")
    @Operation(summary = "화면 모드 바꾸기", description = "화면만 고릅니다. 역할과 권한은 바뀌지 않습니다.")
    public ModeView choose(Authentication login, @Valid @RequestBody ModeRequest request) {
        return modes.choose(login, ViewMode.valueOf(request.mode()));
    }
}
