package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.EnumMap;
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
 * 소유자가 트레이너와 회원 화면을 직접 써 보는 샌드박스. 소유자마다 합성 트레이너 하나와 합성 회원 열이 있다.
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

    /**
     * 없는 계정만 만든다. 모두 있으면 기록을 그대로 두고 상태만 돌려준다.
     *
     * <p>회원이 둘이던 때의 샌드박스에는 나머지 회원만 더하고, 원래 셋의 계정·기록·연결·정원·사용량은 바꾸지 않는다.
     * 그 밖에 일부만 있는 구성은 무엇이 맞는지 알 수 없으므로 고치지 않고 거부한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SandboxState create(Authentication login) {
        String ownerId = lockOwner(login);
        if (!complete(store.accounts(ownerId).size())) {
            addMissing(ownerId);
        }
        return view(ownerId);
    }

    private void addMissing(String ownerId) {
        // 원래 계정으로 진행 중인 요청이 있으면 끝난 뒤에 잇는다. 정원보다 계정을 먼저 잠그는 순서는 다른 모듈과 같다.
        Map<SandboxPersona, String> existing = store.lockAccounts(ownerId);
        boolean first = existing.isEmpty();
        boolean known = first || existing.keySet().equals(SandboxPersona.ORIGINAL);
        if (!known || store.hasClosedAccount(ownerId)) {
            throw SandboxException.incomplete();
        }
        Map<SandboxPersona, String> added = new EnumMap<>(SandboxPersona.class);
        for (SandboxPersona persona : SandboxPersona.values()) {
            if (!existing.containsKey(persona)) {
                added.put(persona, add(ownerId, persona));
            }
        }
        if (first) {
            connect(ownerId, added);
        } else if (!memberships.extend(existing.get(SandboxPersona.TRAINER), agreedMembers(added))) {
            throw SandboxException.incomplete();
        }
        log.info("event={}", first ? "owner_sandbox_created" : "owner_sandbox_extended");
    }

    private String add(String ownerId, SandboxPersona persona) {
        UserProfileEntity account = UserProfileEntity.builder()
            .email("sandbox+" + UUID.randomUUID() + "@sandbox.fitcore.invalid").build();
        account.restoreSandboxProfile(persona.getNickname());
        String userId = users.saveAndFlush(account).getUserId();
        store.mark(userId, ownerId, persona);
        return userId;
    }

    /** 모든 합성 계정의 기록만 지우고 처음 상태로 되돌린다. 계정이 다 있지 않으면 지우지 않고 먼저 만들게 한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SandboxState reset(Authentication login) {
        String ownerId = lockOwner(login);
        Map<SandboxPersona, String> ids = store.lockAccounts(ownerId);
        if (!complete(ids.size())) {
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

    /** 모든 회원이 이용 동의를 하고 트레이너가 승인한 상태로 만든다. 민감정보 동의와 공유는 직접 해 보도록 남겨 둔다. */
    private void connect(String ownerId, Map<SandboxPersona, String> ids) {
        memberships.connect(ownerId, ids.get(SandboxPersona.TRAINER), agreedMembers(ids));
    }

    /** 이 가운데 회원들이 이용 동의를 하게 하고 그 ID 를 선언 순서로 돌려준다. */
    private List<String> agreedMembers(Map<SandboxPersona, String> ids) {
        List<String> members = Arrays.stream(SandboxPersona.values())
            .filter(persona -> persona != SandboxPersona.TRAINER && ids.containsKey(persona))
            .map(ids::get).toList();
        members.forEach(memberId ->
            consents.grant(memberId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version()));
        return members;
    }

    private static boolean complete(int accounts) {
        return accounts == SandboxPersona.values().length;
    }

    /** 읽기만 한다. 일부만 있으면 있는 계정을 보여 주되 ready 는 false 라서 화면이 만들기를 부르게 된다. */
    private SandboxState view(String ownerId) {
        List<SandboxState.Persona> personas = store.accounts(ownerId).stream()
            .map(account -> new SandboxState.Persona(
                account.persona(), account.persona().getRole(), account.nickname())).toList();
        return new SandboxState(complete(personas.size()), personas);
    }
}
