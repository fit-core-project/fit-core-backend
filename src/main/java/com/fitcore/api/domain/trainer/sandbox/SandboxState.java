package com.fitcore.api.domain.trainer.sandbox;

import java.util.List;

import com.fitcore.api.domain.trainer.account.AccountRole;

/**
 * 샌드박스 제어 API 의 응답. ready 는 모든 합성 계정이 있을 때만 true 이고 personas 는 지금 있는 계정이다. 만들기 전이면 빈
 * 목록, 회원이 둘이던 때의 샌드박스면 그 셋이며, 둘 다 만들기를 부르면 채워진다. 계정 ID 는 담지 않는다.
 */
public record SandboxState(boolean ready, List<Persona> personas) {

    public record Persona(SandboxPersona key, AccountRole role, String nickname) {
    }
}
