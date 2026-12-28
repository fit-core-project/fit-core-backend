package com.fitcore.api.infrastructure.oauth.controller;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.components.UserComponent;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;

@RestController
@RequiredArgsConstructor
public class AuthController {
    private final UserComponent userComponent;
    private final TrainerAccess trainerAccess;

    @PostMapping("/api/v1/auth/set-link-mode")
    public void setLinkMode(HttpServletRequest request) {
        UserProfileEntity user = userComponent.findById()
            .orElseThrow(() -> new RuntimeException("유저를 찾을 수 없습니다."));

        // 연동을 마칠 때 epoch 가 달라졌으면(정지·권한 취소) 연동을 거부한다.
        OAuthLinkSession.start(request.getSession(), user.getUserId(), trainerAccess.epoch(user.getUserId()));
    }
}
