package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.membership.SandboxMemberships;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

/**
 * 소유자가 트레이너와 회원 화면을 직접 써 보는 샌드박스. 소유자마다 합성 트레이너 하나와 합성 회원 둘이 있다.
 *
 * <p>합성 계정에는 소셜 로그인이 없다. 소유자의 실제 로그인이 요청마다 확인되고, SandboxFilter 가 그 요청만 합성
 * 계정으로 바꾼다. OwnerSandboxEntry 가 주는 짧은 토큰도 같은 확인을 거친다. 실제 계정은 어떤 입력으로도 고를 수 없다.
 *
 * <p>계정은 지우지 않는다. 초기화는 합성 계정의 기록만 지우고 처음 상태로 되돌린다. 계정마다 따로 세는 AI 사용량은 그대로 남는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OwnerSandboxService {
    private final TrainerAccess trainerAccess;
    private final OwnerSandboxStore store;
    private final UserRepository users;
    private final WithdrawnUserDataPurger records;
    private final PrivacyConsentService consents;
    private final SandboxMemberships memberships;

    /** @return 지금 확인된 소유자의 ID. 위임받은 관리자를 포함해 소유자가 아니면 거부한다. */
    @Transactional(readOnly = true)
    public String requireOwner(Authentication login) {
        if (!trainerAccess.activeOwner(login)) {
            throw SandboxException.ownerOnly();
        }
        return ((PrincipalDetails) login.getPrincipal()).getUser().getUserId();
    }

    /** @param ownerId 방금 requireOwner 가 돌려준 ID */
    @Transactional(readOnly = true)
    public SandboxPrincipal principal(String ownerId, SandboxPersona persona) {
        return users.findBySandboxOwnerIdAndSandboxPersona(ownerId, persona)
            .map(account -> new SandboxPrincipal(account, ownerId))
            .orElseThrow(SandboxException::notReady);
    }

    @Transactional(readOnly = true)
    public SandboxState state(Authentication login) {
        return view(requireOwner(login));
    }

    /** 처음 한 번만 만든다. 이미 있으면 기록을 그대로 두고 상태만 돌려준다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SandboxState create(Authentication login) {
        String ownerId = lockOwner(login);
        if (store.accounts(ownerId).isEmpty()) {
            Map<SandboxPersona, String> ids = new HashMap<>();
            for (SandboxPersona persona : SandboxPersona.values()) {
                UserProfileEntity account = UserProfileEntity.builder()
                    .email("sandbox+" + UUID.randomUUID() + "@sandbox.fitcore.invalid").build();
                account.restoreSandboxProfile(persona.getNickname());
                String userId = users.saveAndFlush(account).getUserId();
                store.mark(userId, ownerId, persona);
                ids.put(persona, userId);
            }
            connect(ownerId, ids);
            log.info("event=owner_sandbox_created");
        }
        return view(ownerId);
    }

    /** 합성 계정 셋의 기록만 지우고 처음 상태로 되돌린다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SandboxState reset(Authentication login) {
        String ownerId = lockOwner(login);
        Map<SandboxPersona, String> ids = store.lockAccounts(ownerId);
        if (ids.size() != SandboxPersona.values().length) {
            throw SandboxException.notReady();
        }
        // 진행 중이던 샌드박스 요청이 기록을 잠그고 있을 수 있다. 여기서 시간이 초과돼도 다시 시도할 수 있는 실패로 알린다.
        PtSessionLocks.acquire(() -> {
            ids.values().forEach(records::deleteRecords);
            store.deleteCascadingRecords(ids.values());
            return null;
        });
        ids.forEach((persona, userId) -> {
            UserProfileEntity account = users.findById(userId).orElseThrow(SandboxException::notReady);
            account.restoreSandboxProfile(persona.getNickname());
            users.saveAndFlush(account);
        });
        store.raiseEpochs(ownerId);
        connect(ownerId, ids);
        log.info("event=owner_sandbox_reset");
        return view(ownerId);
    }

    /** 잠금을 기다리는 동안 소유자가 아니게 됐을 수 있으므로 잠근 뒤 다시 확인한다. */
    private String lockOwner(Authentication login) {
        String ownerId = requireOwner(login);
        store.lockOwner(ownerId);
        return requireOwner(login);
    }

    /** 두 회원이 이용 동의를 하고 트레이너가 승인한 상태로 만든다. 민감정보 동의와 공유는 직접 해 보도록 남겨 둔다. */
    private void connect(String ownerId, Map<SandboxPersona, String> ids) {
        List<String> members = List.of(ids.get(SandboxPersona.MEMBER_1), ids.get(SandboxPersona.MEMBER_2));
        members.forEach(memberId ->
            consents.grant(memberId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version()));
        memberships.connect(ownerId, ids.get(SandboxPersona.TRAINER), members);
    }

    private SandboxState view(String ownerId) {
        List<SandboxState.Persona> personas = store.accounts(ownerId).stream()
            .map(account -> new SandboxState.Persona(
                account.persona(), account.persona().getRole(), account.nickname())).toList();
        return new SandboxState(!personas.isEmpty(), personas);
    }
}
