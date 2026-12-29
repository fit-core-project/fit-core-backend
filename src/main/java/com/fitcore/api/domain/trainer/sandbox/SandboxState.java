package com.fitcore.api.domain.trainer.sandbox;

import java.util.List;

import com.fitcore.api.domain.trainer.account.AccountRole;

/** 샌드박스 제어 API 의 응답. 만들기 전이면 ready 는 false, personas 는 빈 목록이다. 계정 ID 는 담지 않는다. */
public record SandboxState(boolean ready, List<Persona> personas) {

    public record Persona(SandboxPersona key, AccountRole role, String nickname) {
    }
}
